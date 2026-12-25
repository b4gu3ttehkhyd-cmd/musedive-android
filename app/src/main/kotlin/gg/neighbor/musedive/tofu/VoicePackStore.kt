// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import gg.neighbor.musedive.museDive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

enum class CustomVoiceKind {
    /** Supertonic voice style JSON (`style_ttl` + `style_dp`), with optional bundled Supertonic ONNX models. */
    SUPERTONIC_STYLE,
    /** Piper/VITS ONNX model (.onnx + .onnx.json). */
    PIPER_ONNX,
    /** Reference-audio WAV pack (voice.json + reference.wav / samples WAVs + optional phrase WAVs). */
    REFERENCE_PACK,
}

data class CustomVoiceMeta(
    val name: String,
    val kind: CustomVoiceKind,
    val modelFile: String? = null,
    val configFile: String? = null,
    val styleFile: String? = null,
    val hasBundledSupertonic: Boolean = false,
    val referenceF0Hz: Float? = null,
    val recommendedPitch: Float? = null,
    val recommendedSpeed: Float? = null,
    val phrases: Map<String, String> = emptyMap(),
)

sealed class VoiceImportResult {
    data class Ok(val meta: CustomVoiceMeta) : VoiceImportResult()
    data class Error(val message: String) : VoiceImportResult()
}

/**
 * Manages Jeffrey's imported custom voice packs in app-private storage.
 * Zero models, voice samples, or secret keys are bundled in the repository.
 */
object VoicePackStore {
    private const val DIR_NAME = "tofu_voice_custom"
    private const val META_FILE = "pack_meta.json"
    private const val MAX_ZIP_ENTRIES = 128
    private const val MAX_TOTAL_BYTES = 360L * 1024L * 1024L
    private const val BASE_FEMALE_F0_HZ = 220f

    fun customDir(context: Context): File = File(context.filesDir, DIR_NAME)

    fun loadMeta(context: Context): CustomVoiceMeta? {
        val file = File(customDir(context), META_FILE)
        if (!file.isFile) return null
        return runCatching { parseStoredMeta(file.readText()) }.getOrNull()
    }

    fun clearCustom(context: Context) {
        customDir(context).deleteRecursively()
        context.museDive.prefs.resetVoiceToBuiltIn()
    }

    fun importFromUri(context: Context, uri: Uri): VoiceImportResult {
        val displayName = queryDisplayName(context, uri) ?: "Custom Voice"
        val stem = displayName.substringBeforeLast('.').ifBlank { "Custom Voice" }
        val lower = displayName.lowercase()
        val mime = context.contentResolver.getType(uri)?.lowercase().orEmpty()

        val staging = File(context.cacheDir, "tofu_voice_staging_${System.nanoTime()}")
        staging.mkdirs()
        return try {
            val meta = when {
                lower.endsWith(".zip") || mime.contains("zip") -> importZip(context, uri, staging, stem)
                lower.endsWith(".json") || mime.contains("json") -> importStyleJson(context, uri, staging, stem)
                lower.endsWith(".wav") || mime.contains("wav") -> importSingleWavReference(context, uri, staging, stem)
                else -> throw IllegalArgumentException(
                    "Unsupported file. Import a .zip voice pack (Supertonic, Piper ONNX, or Reference WAV pack), a Supertonic style .json, or a reference .wav.",
                )
            }
            writeStoredMeta(File(staging, META_FILE), meta)
            val target = customDir(context)
            target.deleteRecursively()
            if (!staging.renameTo(target)) {
                target.mkdirs()
                staging.copyRecursively(target, overwrite = true)
                staging.deleteRecursively()
            }
            val prefs = context.museDive.prefs
            prefs.setCustomVoice(meta.name, select = true)
            meta.recommendedPitch?.let(prefs::setVoicePitch)
            meta.recommendedSpeed?.let(prefs::setVoiceSpeed)
            VoiceImportResult.Ok(meta)
        } catch (e: Exception) {
            staging.deleteRecursively()
            VoiceImportResult.Error(e.message ?: "Could not import voice pack.")
        }
    }

    private fun importStyleJson(context: Context, uri: Uri, dir: File, stem: String): CustomVoiceMeta {
        val bytes = context.contentResolver.openInputStream(uri)?.use { readCapped(it, 8L * 1024L * 1024L) }
            ?: throw IllegalArgumentException("Could not open JSON file.")
        val text = bytes.decodeToString()
        if (!isSupertonicStyleJson(text)) {
            throw IllegalArgumentException("JSON file is missing Supertonic style_ttl / style_dp tensors.")
        }
        File(dir, "style.json").writeText(text)
        return CustomVoiceMeta(name = stem, kind = CustomVoiceKind.SUPERTONIC_STYLE, styleFile = "style.json")
    }

    private fun importSingleWavReference(context: Context, uri: Uri, dir: File, stem: String): CustomVoiceMeta {
        val bytes = context.contentResolver.openInputStream(uri)?.use { readCapped(it, 32L * 1024L * 1024L) }
            ?: throw IllegalArgumentException("Could not open WAV file.")
        val f0 = estimateWavPitchHz(bytes)
            ?: throw IllegalArgumentException("WAV file must be uncompressed 16-bit PCM audio.")
        File(dir, "reference.wav").writeBytes(bytes)
        return CustomVoiceMeta(
            name = stem,
            kind = CustomVoiceKind.REFERENCE_PACK,
            referenceF0Hz = f0,
            recommendedPitch = pitchMultiplierFromF0(f0),
        )
    }

    private fun importZip(context: Context, uri: Uri, dir: File, stem: String): CustomVoiceMeta {
        var entries = 0
        var totalBytes = 0L
        val files = ArrayList<String>()

        context.contentResolver.openInputStream(uri)?.use { stream ->
            ZipInputStream(stream).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    entries++
                    if (entries > MAX_ZIP_ENTRIES) throw IllegalArgumentException("ZIP pack has too many files (max $MAX_ZIP_ENTRIES).")
                    val safe = TofuAvatarStore.sanitizeZipEntry(entry.name) ?: continue
                    val out = File(dir, safe)
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            totalBytes += n
                            if (totalBytes > MAX_TOTAL_BYTES) throw IllegalArgumentException("Voice pack exceeds 360 MB limit.")
                            fos.write(buf, 0, n)
                        }
                    }
                    files += safe
                }
            }
        } ?: throw IllegalArgumentException("Could not open ZIP file.")

        if (files.isEmpty()) throw IllegalArgumentException("Voice ZIP pack is empty.")

        // Optional voice.json manifest
        val manifestFile = files.firstOrNull { it.substringAfterLast('/').equals("voice.json", ignoreCase = true) }
        val manifestObj = manifestFile?.let { runCatching { Json.parseToJsonElement(File(dir, it).readText()).jsonObject }.getOrNull() }
        val packName = manifestObj?.get("name")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: stem
        val manifestPitch = manifestObj?.get("pitch")?.jsonPrimitive?.floatOrNull
        val manifestSpeed = manifestObj?.get("speed")?.jsonPrimitive?.floatOrNull

        // Check for Supertonic style JSON + optional bundled Supertonic ONNX models
        val hasBundledSupertonic = SupertonicEngine.REQUIRED_ONNX_FILES.all { req ->
            files.any { it == req || it.endsWith("/$req") }
        }
        val styleCandidate = files.firstOrNull { rel ->
            rel.endsWith(".json", ignoreCase = true) &&
                !rel.endsWith("voice.json", true) &&
                !rel.endsWith("tts.json", true) &&
                !rel.endsWith("unicode_indexer.json", true) &&
                !rel.endsWith(".onnx.json", true) &&
                runCatching { isSupertonicStyleJson(File(dir, rel).readText()) }.getOrDefault(false)
        }
        if (styleCandidate != null) {
            if (hasBundledSupertonic) flattenSupertonicModels(dir, files)
            return CustomVoiceMeta(
                name = packName,
                kind = CustomVoiceKind.SUPERTONIC_STYLE,
                styleFile = styleCandidate,
                hasBundledSupertonic = hasBundledSupertonic,
                recommendedPitch = manifestPitch,
                recommendedSpeed = manifestSpeed,
            )
        }

        // Check for Piper / VITS ONNX pack (*.onnx + *.onnx.json)
        val piperOnnx = files.firstOrNull { it.endsWith(".onnx", ignoreCase = true) }
        val piperCfg = files.firstOrNull { it.endsWith(".onnx.json", ignoreCase = true) }
            ?: files.firstOrNull { it.endsWith("config.json", ignoreCase = true) }
        if (piperOnnx != null && piperCfg != null) {
            return CustomVoiceMeta(
                name = packName,
                kind = CustomVoiceKind.PIPER_ONNX,
                modelFile = piperOnnx,
                configFile = piperCfg,
                recommendedPitch = manifestPitch,
                recommendedSpeed = manifestSpeed,
            )
        }

        // Check for Reference-Audio WAV pack (reference.wav / samples/*.wav / phrases/*.wav)
        val wavFiles = files.filter { it.endsWith(".wav", ignoreCase = true) }
        if (wavFiles.isEmpty()) {
            throw IllegalArgumentException(
                "No supported voice model found in ZIP. Include a Supertonic style .json, a Piper .onnx + .onnx.json, or reference .wav samples.",
            )
        }
        val pitches = wavFiles
            .filterNot { it.lowercase().contains("phrases/") }
            .ifEmpty { wavFiles }
            .take(8)
            .mapNotNull { rel -> runCatching { estimateWavPitchHz(File(dir, rel).readBytes()) }.getOrNull() }
            .sorted()
        val medianF0 = pitches.takeIf { it.isNotEmpty() }?.let { it[it.size / 2] }

        val phrases = HashMap<String, String>()
        manifestObj?.get("phrases")?.jsonObject?.forEach { (phrase, el) ->
            val path = el.jsonPrimitive.content
            if (File(dir, path).isFile) phrases[phrase.trim().lowercase()] = path
        }
        for (wav in wavFiles) {
            if (wav.lowercase().contains("phrases/")) {
                val key = wav.substringAfterLast('/').substringBeforeLast('.').replace('_', ' ').trim().lowercase()
                if (key.isNotEmpty() && key !in phrases) phrases[key] = wav
            }
        }

        return CustomVoiceMeta(
            name = packName,
            kind = CustomVoiceKind.REFERENCE_PACK,
            referenceF0Hz = medianF0,
            recommendedPitch = manifestPitch ?: medianF0?.let(::pitchMultiplierFromF0),
            recommendedSpeed = manifestSpeed,
            phrases = phrases,
        )
    }

    private fun flattenSupertonicModels(dir: File, files: List<String>) {
        for (req in SupertonicEngine.REQUIRED_ONNX_FILES) {
            val dest = File(dir, req)
            if (dest.isFile) continue
            val srcRel = files.firstOrNull { it.endsWith("/$req") } ?: continue
            File(dir, srcRel).copyTo(dest, overwrite = true)
        }
    }

    internal fun isSupertonicStyleJson(text: String): Boolean = runCatching {
        val obj = Json.parseToJsonElement(text).jsonObject
        obj["style_ttl"]?.jsonObject?.get("data") != null && obj["style_dp"]?.jsonObject?.get("data") != null
    }.getOrDefault(false)

    /**
     * Estimates median fundamental frequency (F0 in Hz) of uncompressed 16-bit PCM WAV reference audio
     * via autocorrelation so a reference-audio pack auto-calibrates pitch cleanly on device.
     */
    fun estimateWavPitchHz(wavBytes: ByteArray): Float? {
        if (wavBytes.size < 44) return null
        val header = String(wavBytes, 0, 4, Charsets.US_ASCII)
        val wave = String(wavBytes, 8, 4, Charsets.US_ASCII)
        if (header != "RIFF" || wave != "WAVE") return null

        val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 1
        var sampleRate = 16000
        var bitsPerSample = 16
        var dataStart = -1
        var dataLen = 0
        while (pos + 8 <= wavBytes.size) {
            val id = String(wavBytes, pos, 4, Charsets.US_ASCII)
            val size = bb.getInt(pos + 4)
            pos += 8
            if (size < 0 || pos + size > wavBytes.size) break
            if (id == "fmt " && size >= 16) {
                val audioFormat = bb.getShort(pos).toInt() and 0xFFFF
                if (audioFormat != 1) return null
                channels = bb.getShort(pos + 2).toInt() and 0xFFFF
                sampleRate = bb.getInt(pos + 4)
                bitsPerSample = bb.getShort(pos + 14).toInt() and 0xFFFF
            } else if (id == "data") {
                dataStart = pos
                dataLen = size
                break
            }
            pos += size + (size and 1)
        }
        if (dataStart < 0 || bitsPerSample != 16 || channels !in 1..2 || sampleRate !in 8000..48000) return null

        val totalFrames = minOf(dataLen / (2 * channels), sampleRate * 5)
        if (totalFrames < sampleRate / 10) return null
        val mono = FloatArray(totalFrames)
        var p = dataStart
        for (i in 0 until totalFrames) {
            val left = bb.getShort(p).toFloat() / 32768f
            mono[i] = if (channels == 2) (left + bb.getShort(p + 2).toFloat() / 32768f) * 0.5f else left
            p += 2 * channels
        }

        val win = (sampleRate * 0.04f).toInt()
        val hop = win / 2
        val minLag = (sampleRate / 420).coerceAtLeast(16)
        val maxLag = (sampleRate / 95).coerceAtMost(win - 1)
        val estimates = ArrayList<Float>()
        var offset = 0
        while (offset + win <= mono.size) {
            var energy = 0f
            for (i in 0 until win) energy += mono[offset + i] * mono[offset + i]
            if (energy / win > 0.0005f) {
                var bestLag = -1
                var bestCorr = 0f
                for (lag in minLag..maxLag) {
                    var corr = 0f
                    val limit = win - lag
                    for (i in 0 until limit) corr += mono[offset + i] * mono[offset + i + lag]
                    if (corr > bestCorr) {
                        bestCorr = corr
                        bestLag = lag
                    }
                }
                if (bestLag > 0 && bestCorr > energy * 0.35f) {
                    estimates += sampleRate.toFloat() / bestLag
                }
            }
            offset += hop
        }
        if (estimates.isEmpty()) return BASE_FEMALE_F0_HZ
        estimates.sort()
        return estimates[estimates.size / 2]
    }

    /** Computes a bounded pitch multiplier relative to a 220 Hz female baseline voice. */
    fun pitchMultiplierFromF0(f0Hz: Float): Float =
        (f0Hz / BASE_FEMALE_F0_HZ).coerceIn(0.75f, 1.35f)

    internal fun parseStoredMeta(json: String): CustomVoiceMeta {
        val obj = Json.parseToJsonElement(json).jsonObject
        val phrases = HashMap<String, String>()
        obj["phrases"]?.jsonObject?.forEach { (k, v) -> phrases[k] = v.jsonPrimitive.content }
        return CustomVoiceMeta(
            name = obj["name"]!!.jsonPrimitive.content,
            kind = CustomVoiceKind.valueOf(obj["kind"]!!.jsonPrimitive.content),
            modelFile = obj["modelFile"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() },
            configFile = obj["configFile"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() },
            styleFile = obj["styleFile"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() },
            hasBundledSupertonic = obj["hasBundledSupertonic"]?.jsonPrimitive?.content?.toBoolean() ?: false,
            referenceF0Hz = obj["referenceF0Hz"]?.jsonPrimitive?.floatOrNull,
            recommendedPitch = obj["recommendedPitch"]?.jsonPrimitive?.floatOrNull,
            recommendedSpeed = obj["recommendedSpeed"]?.jsonPrimitive?.floatOrNull,
            phrases = phrases,
        )
    }

    private fun writeStoredMeta(file: File, meta: CustomVoiceMeta) {
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        map["name"] = JsonPrimitive(meta.name)
        map["kind"] = JsonPrimitive(meta.kind.name)
        meta.modelFile?.let { map["modelFile"] = JsonPrimitive(it) }
        meta.configFile?.let { map["configFile"] = JsonPrimitive(it) }
        meta.styleFile?.let { map["styleFile"] = JsonPrimitive(it) }
        map["hasBundledSupertonic"] = JsonPrimitive(meta.hasBundledSupertonic)
        meta.referenceF0Hz?.let { map["referenceF0Hz"] = JsonPrimitive(it) }
        meta.recommendedPitch?.let { map["recommendedPitch"] = JsonPrimitive(it) }
        meta.recommendedSpeed?.let { map["recommendedSpeed"] = JsonPrimitive(it) }
        if (meta.phrases.isNotEmpty()) {
            map["phrases"] = JsonObject(meta.phrases.mapValues { JsonPrimitive(it.value) })
        }
        file.writeText(JsonObject(map).toString())
    }

    private fun readCapped(input: java.io.InputStream, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > limit) throw IllegalArgumentException("File exceeds allowed size.")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}

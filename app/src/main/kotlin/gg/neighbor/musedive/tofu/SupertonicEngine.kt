// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.text.Normalizer
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request

/** PCM waveform synthesized by an on-device neural TTS engine. */
class SynthesizedAudio(val pcm16: ShortArray, val sampleRate: Int)

/**
 * On-device Supertonic-2 neural TTS engine (44.1 kHz, OpenRAIL-M open weights, zero API keys).
 * Runs completely offline once the open-weight ONNX files are downloaded to app-private storage.
 * Note: This is an open-weight Supertonic voice, not Muse's app voice.
 */
class SupertonicEngine(private val modelDir: File) {
    private data class ModelConfig(
        val sampleRate: Int,
        val baseChunkSize: Int,
        val chunkCompressFactor: Int,
        val latentDim: Int,
    )

    private class LoadedStyle(
        val ttlData: FloatArray,
        val ttlShape: LongArray,
        val dpData: FloatArray,
        val dpShape: LongArray,
    )

    private val lock = Any()
    private var env: OrtEnvironment? = null
    private var config: ModelConfig? = null
    private var indexer: LongArray? = null
    private var dpSession: OrtSession? = null
    private var textEncSession: OrtSession? = null
    private var vectorEstSession: OrtSession? = null
    private var vocoderSession: OrtSession? = null
    private val styleCache = HashMap<String, LoadedStyle>()

    fun isReady(): Boolean = REQUIRED_ONNX_FILES.all { File(modelDir, it).isFile }

    fun synthesize(text: String, styleFile: File, speed: Float = 1.0f, lang: String = "en", steps: Int = 6): SynthesizedAudio? {
        if (!isReady() || !styleFile.isFile) return null
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        return synchronized(lock) {
            ensureLoaded()
            val e = env ?: return null
            val cfg = config ?: return null
            val idx = indexer ?: return null
            val style = loadStyle(styleFile) ?: return null

            val chunks = splitSentencesForSpeech(cleaned, 140)
            if (chunks.isEmpty()) return null
            val allSamples = ArrayList<ShortArray>(chunks.size)
            val silenceGap = ShortArray((cfg.sampleRate * 0.10f).toInt())
            val neuralSpeed = speed.coerceIn(NEURAL_MIN_SPEED, NEURAL_MAX_SPEED)

            val ttlTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(style.ttlData), style.ttlShape)
            val dpTensor = OnnxTensor.createTensor(e, FloatBuffer.wrap(style.dpData), style.dpShape)
            try {
                for ((i, chunk) in chunks.withIndex()) {
                    val wav = inferChunk(e, cfg, idx, chunk, lang, ttlTensor, dpTensor, steps, neuralSpeed)
                    if (wav.isNotEmpty()) {
                        if (i > 0 && allSamples.isNotEmpty()) allSamples += silenceGap
                        allSamples += floatToPcm16(wav)
                    }
                }
            } finally {
                ttlTensor.close()
                dpTensor.close()
            }
            val total = allSamples.sumOf { it.size }
            if (total == 0) return null
            val merged = ShortArray(total)
            var pos = 0
            for (part in allSamples) {
                part.copyInto(merged, pos)
                pos += part.size
            }
            SynthesizedAudio(merged, cfg.sampleRate)
        }
    }

    fun close() = synchronized(lock) {
        runCatching { dpSession?.close() }
        runCatching { textEncSession?.close() }
        runCatching { vectorEstSession?.close() }
        runCatching { vocoderSession?.close() }
        dpSession = null
        textEncSession = null
        vectorEstSession = null
        vocoderSession = null
        styleCache.clear()
    }

    private fun ensureLoaded() {
        if (dpSession != null && textEncSession != null && vectorEstSession != null && vocoderSession != null) return
        val e = OrtEnvironment.getEnvironment()
        val cfgRoot = Json.parseToJsonElement(File(modelDir, "tts.json").readText()).jsonObject
        val ae = cfgRoot["ae"]!!.jsonObject
        val ttl = cfgRoot["ttl"]!!.jsonObject
        val loadedConfig = ModelConfig(
            sampleRate = ae["sample_rate"]!!.jsonPrimitive.int,
            baseChunkSize = ae["base_chunk_size"]!!.jsonPrimitive.int,
            chunkCompressFactor = ttl["chunk_compress_factor"]!!.jsonPrimitive.int,
            latentDim = ttl["latent_dim"]!!.jsonPrimitive.int,
        )
        val idxArr = Json.parseToJsonElement(File(modelDir, "unicode_indexer.json").readText()).jsonArray
        val loadedIndexer = LongArray(idxArr.size) { i -> idxArr[i].jsonPrimitive.long }

        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        dpSession = e.createSession(File(modelDir, "duration_predictor.onnx").absolutePath, opts)
        textEncSession = e.createSession(File(modelDir, "text_encoder.onnx").absolutePath, opts)
        vectorEstSession = e.createSession(File(modelDir, "vector_estimator.onnx").absolutePath, opts)
        vocoderSession = e.createSession(File(modelDir, "vocoder.onnx").absolutePath, opts)
        env = e
        config = loadedConfig
        indexer = loadedIndexer
    }

    private fun loadStyle(file: File): LoadedStyle? {
        val key = "${file.absolutePath}:${file.lastModified()}"
        styleCache[key]?.let { return it }
        val root = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull() ?: return null
        val ttlObj = root["style_ttl"]?.jsonObject ?: return null
        val dpObj = root["style_dp"]?.jsonObject ?: return null
        val ttlDims = ttlObj["dims"]?.jsonArray?.map { it.jsonPrimitive.long }?.toLongArray() ?: return null
        val dpDims = dpObj["dims"]?.jsonArray?.map { it.jsonPrimitive.long }?.toLongArray() ?: return null
        val ttlFlat = flattenFloats(ttlObj["data"] ?: return null)
        val dpFlat = flattenFloats(dpObj["data"] ?: return null)
        if (ttlDims.size != 3 || dpDims.size != 3) return null
        val loaded = LoadedStyle(ttlFlat, ttlDims, dpFlat, dpDims)
        styleCache[key] = loaded
        return loaded
    }

    private fun inferChunk(
        env: OrtEnvironment,
        cfg: ModelConfig,
        indexer: LongArray,
        rawText: String,
        lang: String,
        ttlTensor: OnnxTensor,
        dpTensor: OnnxTensor,
        totalStep: Int,
        speed: Float,
    ): FloatArray {
        val processed = preprocessText(rawText, lang)
        if (processed.isEmpty()) return FloatArray(0)
        val cps = processed.codePoints().toArray()
        if (cps.isEmpty()) return FloatArray(0)
        // Skip out-of-vocab characters instead of injecting 0 (PAD) tokens mid-sentence.
        val mappedList = ArrayList<Long>(cps.size)
        for (cp in cps) {
            if (cp in indexer.indices) {
                val mapped = indexer[cp]
                if (mapped >= 0L) mappedList += mapped
            }
        }
        if (mappedList.isEmpty()) return FloatArray(0)
        val textIds = mappedList.toLongArray()
        val textMask = FloatArray(textIds.size) { 1.0f }

        val textIdsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(textIds), longArrayOf(1L, textIds.size.toLong()))
        val textMaskTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(textMask), longArrayOf(1L, 1L, textIds.size.toLong()))
        var dpResult: OrtSession.Result? = null
        var textEncResult: OrtSession.Result? = null
        var totalStepTensor: OnnxTensor? = null
        var finalLatentTensor: OnnxTensor? = null
        var vocoderResult: OrtSession.Result? = null

        try {
            dpResult = dpSession!!.run(
                mapOf(
                    "text_ids" to textIdsTensor,
                    "style_dp" to dpTensor,
                    "text_mask" to textMaskTensor,
                ),
            )
            val dpVal = dpResult[0].value
            val rawDuration = when (dpVal) {
                is Array<*> -> (dpVal[0] as FloatArray)[0]
                is FloatArray -> dpVal[0]
                else -> 1.0f
            }
            // Add a small +120ms cushion (1-2 latent frames) so final syllables never run out of room at faster speeds.
            val durationSec = (rawDuration / speed) + 0.12f

            textEncResult = textEncSession!!.run(
                mapOf(
                    "text_ids" to textIdsTensor,
                    "style_ttl" to ttlTensor,
                    "text_mask" to textMaskTensor,
                ),
            )
            val textEmbTensor = textEncResult[0] as OnnxTensor

            val wavLen = max(1L, (durationSec * cfg.sampleRate).toLong())
            val chunkSize = cfg.baseChunkSize * cfg.chunkCompressFactor
            val latentLen = max(1, ((wavLen + chunkSize - 1) / chunkSize).toInt())
            val latentDim = cfg.latentDim * cfg.chunkCompressFactor

            var xt = FloatArray(latentDim * latentLen)
            val rng = Random()
            for (i in xt.indices) {
                val u1 = max(1e-10, rng.nextDouble())
                val u2 = rng.nextDouble()
                xt[i] = (sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)).toFloat()
            }
            val latentMask = FloatArray(latentLen) { 1.0f }
            val latentShape = longArrayOf(1L, latentDim.toLong(), latentLen.toLong())
            val latentMaskShape = longArrayOf(1L, 1L, latentLen.toLong())

            totalStepTensor = OnnxTensor.createTensor(env, floatArrayOf(totalStep.toFloat()))
            for (step in 0 until totalStep) {
                val curStepTensor = OnnxTensor.createTensor(env, floatArrayOf(step.toFloat()))
                val noisyTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(xt), latentShape)
                val lMaskTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(latentMask), latentMaskShape)
                val vecRes = vectorEstSession!!.run(
                    mapOf(
                        "noisy_latent" to noisyTensor,
                        "text_emb" to textEmbTensor,
                        "style_ttl" to ttlTensor,
                        "latent_mask" to lMaskTensor,
                        "text_mask" to textMaskTensor,
                        "current_step" to curStepTensor,
                        "total_step" to totalStepTensor,
                    ),
                )
                try {
                    val out3d = vecRes[0].value as Array<Array<FloatArray>>
                    val next = FloatArray(latentDim * latentLen)
                    var k = 0
                    for (d in 0 until latentDim) {
                        val row = out3d[0][d]
                        row.copyInto(next, k, 0, min(row.size, latentLen))
                        k += latentLen
                    }
                    xt = next
                } finally {
                    curStepTensor.close()
                    noisyTensor.close()
                    lMaskTensor.close()
                    vecRes.close()
                }
            }

            finalLatentTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(xt), latentShape)
            vocoderResult = vocoderSession!!.run(mapOf("latent" to finalLatentTensor))
            val wavBatch = vocoderResult[0].value as Array<FloatArray>
            // Return the complete vocoder waveform without slicing off any trailing samples.
            return wavBatch[0].copyOf()
        } finally {
            textIdsTensor.close()
            textMaskTensor.close()
            dpResult?.close()
            textEncResult?.close()
            totalStepTensor?.close()
            finalLatentTensor?.close()
            vocoderResult?.close()
        }
    }

    companion object {
        const val NEURAL_MIN_SPEED = 0.85f
        const val NEURAL_MAX_SPEED = 1.10f

        val PRESETS = listOf(
            "F1" to "Tofu Bright (F1)",
            "F2" to "Tofu Warm (F2)",
            "F3" to "Tofu Soft (F3)",
        )

        val REQUIRED_ONNX_FILES = listOf(
            "tts.json",
            "unicode_indexer.json",
            "duration_predictor.onnx",
            "text_encoder.onnx",
            "vector_estimator.onnx",
            "vocoder.onnx",
        )

        fun flattenFloats(el: JsonElement): FloatArray {
            val out = ArrayList<Float>(1024)
            fun walk(node: JsonElement) {
                when (node) {
                    is JsonArray -> node.forEach(::walk)
                    is JsonPrimitive -> node.floatOrNull?.let(out::add)
                    else -> Unit
                }
            }
            walk(el)
            return out.toFloatArray()
        }

        fun floatToPcm16(wav: FloatArray): ShortArray {
            var peak = 0f
            for (v in wav) {
                val a = kotlin.math.abs(v)
                if (a > peak) peak = a
            }
            // Gently cap hot neural peaks at 0.72 so output matches normal TTS loudness without blasting tablet mics.
            val scale = if (peak > 0.72f) (0.72f / peak) else 1f
            return ShortArray(wav.size) { i ->
                ((wav[i] * scale).coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
        }

        internal fun preprocessText(input: String, lang: String): String {
            var text = Normalizer.normalize(input, Normalizer.Form.NFKD)
            val noEmoji = StringBuilder(text.length)
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                val emoji = cp in 0x1F300..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x1F1E6..0x1F1FF
                if (!emoji) noEmoji.appendCodePoint(cp)
            }
            text = noEmoji.toString()
                .replace("…", "...")
                .replace("–", "-").replace("‑", "-").replace("—", "-")
                .replace("_", " ").replace("*", " ").replace("~", " ").replace("•", " ")
                .replace("\u201C", "\"").replace("\u201D", "\"")
                .replace("\u2018", "'").replace("\u2019", "'")
                .replace("´", "'").replace("`", "'")
                .replace("[", " ").replace("]", " ").replace("|", " ")
                .replace("/", " ").replace("#", " ").replace("→", " ").replace("←", " ")
                .replace(Regex("[♥☆♡©\\\\]"), "")
                .replace("@", " at ")
                .replace("e.g.,", "for example, ")
                .replace("i.e.,", "that is, ")
                .replace(Regex("\\s+([.,!?;:'])"), "$1")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (text.isEmpty()) return ""
            if (!text.last().let { it in ".!?;:,'\")]}…。」』】" }) text += "."
            val safeLang = if (lang in setOf("en", "ko", "es", "pt", "fr")) lang else "en"
            return "<$safeLang>$text</$safeLang>"
        }

        /**
         * Splits text into individual sentences (one sentence per neural synthesis pass, capped at [maxLen])
         * so Supertonic-2 never drops or skips later sentences in multi-sentence replies.
         */
        fun splitSentencesForSpeech(text: String, maxLen: Int = 140): List<String> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyList()
            val result = ArrayList<String>()
            val paragraphs = trimmed.split(Regex("\\r?\\n+"))
            for (para in paragraphs) {
                val cleanPara = para.trim()
                if (cleanPara.isEmpty()) continue
                val sentences = cleanPara.split(Regex("(?<=[.!?。！？;])\\s+|(?<=[。！？])"))
                for (raw in sentences) {
                    val piece = raw.trim()
                    if (piece.isEmpty()) continue
                    if (piece.length <= maxLen) {
                        result += piece
                    } else {
                        splitLongSentence(piece, maxLen, result)
                    }
                }
            }
            return result
        }

        fun chunkText(text: String, maxLen: Int): List<String> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyList()
            val result = ArrayList<String>()
            val paragraphs = trimmed.split(Regex("\\r?\\n+"))
            for (para in paragraphs) {
                val cleanPara = para.trim()
                if (cleanPara.isEmpty()) continue
                val sentences = cleanPara.split(Regex("(?<=[.!?。！？])\\s+|(?<=[。！？])"))
                val cur = StringBuilder()
                for (rawSentence in sentences) {
                    val piece = rawSentence.trim()
                    if (piece.isEmpty()) continue
                    if (cur.isNotEmpty() && cur.length + piece.length + 1 > maxLen) {
                        result += cur.toString()
                        cur.setLength(0)
                    }
                    if (piece.length > maxLen) {
                        if (cur.isNotEmpty()) {
                            result += cur.toString()
                            cur.setLength(0)
                        }
                        splitLongSentence(piece, maxLen, result)
                    } else {
                        if (cur.isNotEmpty()) cur.append(' ')
                        cur.append(piece)
                    }
                }
                if (cur.isNotEmpty()) result += cur.toString()
            }
            return result
        }

        private fun splitLongSentence(sentence: String, maxLen: Int, out: MutableList<String>) {
            val words = sentence.split(Regex("\\s+"))
            val cur = StringBuilder()
            for (word in words) {
                if (word.isEmpty()) continue
                if (cur.isNotEmpty() && cur.length + word.length + 1 > maxLen) {
                    out += cur.toString()
                    cur.setLength(0)
                }
                if (word.length > maxLen) {
                    if (cur.isNotEmpty()) {
                        out += cur.toString()
                        cur.setLength(0)
                    }
                    var start = 0
                    while (start < word.length) {
                        val end = min(word.length, start + maxLen)
                        out += word.substring(start, end)
                        start = end
                    }
                } else {
                    if (cur.isNotEmpty()) cur.append(' ')
                    cur.append(word)
                }
            }
            if (cur.isNotEmpty()) out += cur.toString()
        }
    }
}

/**
 * Lightweight on-device Piper/VITS ONNX synthesizer for custom voices fine-tuned by Jeffrey
 * (for example via Piper VITS on Google Colab). Uses the model's `phoneme_id_map` from `*.onnx.json`.
 */
class PiperVitsEngine(private val onnxFile: File, private val configFile: File) {
    private val lock = Any()
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var sampleRate: Int = 22050
    private var noiseScale: Float = 0.667f
    private var lengthScale: Float = 1.0f
    private var noiseW: Float = 0.8f
    private var phonemeMap: Map<String, LongArray> = emptyMap()
    private var hasSid: Boolean = false

    fun synthesize(text: String, speed: Float = 1.0f): SynthesizedAudio? {
        if (!onnxFile.isFile || !configFile.isFile) return null
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        return synchronized(lock) {
            ensureLoaded()
            val e = env ?: return null
            val s = session ?: return null
            val ids = textToPhonemeIds(cleaned, phonemeMap)
            if (ids.size < 3) return null

            val inputTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(ids), longArrayOf(1L, ids.size.toLong()))
            val lenTensor = OnnxTensor.createTensor(e, longArrayOf(ids.size.toLong()))
            val scaledLength = lengthScale / speed.coerceIn(0.6f, 1.6f)
            val scalesTensor = OnnxTensor.createTensor(e, floatArrayOf(noiseScale, scaledLength, noiseW))
            val sidTensor = if (hasSid) OnnxTensor.createTensor(e, longArrayOf(0L)) else null
            val inputs = HashMap<String, OnnxTensor>().apply {
                put("input", inputTensor)
                put("input_lengths", lenTensor)
                put("scales", scalesTensor)
                if (sidTensor != null) put("sid", sidTensor)
            }
            val result = s.run(inputs)
            try {
                val wav = extractFloatWaveform(result[0].value) ?: return null
                SynthesizedAudio(SupertonicEngine.floatToPcm16(wav), sampleRate)
            } finally {
                result.close()
                inputTensor.close()
                lenTensor.close()
                scalesTensor.close()
                sidTensor?.close()
            }
        }
    }

    fun close() = synchronized(lock) {
        runCatching { session?.close() }
        session = null
    }

    private fun ensureLoaded() {
        if (session != null) return
        val root = Json.parseToJsonElement(configFile.readText()).jsonObject
        sampleRate = root["audio"]?.jsonObject?.get("sample_rate")?.jsonPrimitive?.intOrNull ?: 22050
        root["inference"]?.jsonObject?.let { inf ->
            noiseScale = inf["noise_scale"]?.jsonPrimitive?.floatOrNull ?: 0.667f
            lengthScale = inf["length_scale"]?.jsonPrimitive?.floatOrNull ?: 1.0f
            noiseW = inf["noise_w"]?.jsonPrimitive?.floatOrNull ?: 0.8f
        }
        val mapObj = root["phoneme_id_map"]?.jsonObject ?: JsonObject(emptyMap())
        val parsedMap = HashMap<String, LongArray>(mapObj.size)
        for ((k, v) in mapObj) {
            if (v is JsonArray) parsedMap[k] = v.map { it.jsonPrimitive.long }.toLongArray()
        }
        phonemeMap = parsedMap
        val e = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) }
        val loaded = e.createSession(onnxFile.absolutePath, opts)
        hasSid = "sid" in loaded.inputNames
        env = e
        session = loaded
    }

    private fun extractFloatWaveform(value: Any?): FloatArray? = when (value) {
        is FloatArray -> value
        is Array<*> -> if (value.isNotEmpty()) extractFloatWaveform(value[0]) else null
        else -> null
    }

    companion object {
        /** Maps English text to Piper phoneme_id_map token IDs (BOS + interleaved PAD + EOS). */
        internal fun textToPhonemeIds(text: String, map: Map<String, LongArray>): LongArray {
            val pad = map["_"]?.firstOrNull() ?: 0L
            val bos = map["^"]?.firstOrNull()
            val eos = map["$"]?.firstOrNull()
            val ids = ArrayList<Long>(text.length * 2 + 4)
            if (bos != null) {
                ids += bos
                ids += pad
            }
            val approxIpa = englishApproxPhonemes(text)
            for (ch in approxIpa) {
                val key = ch.toString()
                val mapped = map[key] ?: map[key.lowercase()]
                if (mapped != null) {
                    for (id in mapped) {
                        ids += id
                        ids += pad
                    }
                }
            }
            if (eos != null) ids += eos
            return ids.toLongArray()
        }

        private fun englishApproxPhonemes(text: String): String {
            val sb = StringBuilder(text.length)
            val s = text.lowercase()
            var i = 0
            while (i < s.length) {
                val two = if (i + 1 < s.length) s.substring(i, i + 2) else ""
                when (two) {
                    "sh" -> { sb.append('ʃ'); i += 2 }
                    "ch" -> { sb.append("tʃ"); i += 2 }
                    "th" -> { sb.append('θ'); i += 2 }
                    "ng" -> { sb.append('ŋ'); i += 2 }
                    "oo" -> { sb.append('u'); i += 2 }
                    "ee" -> { sb.append('i'); i += 2 }
                    "ai", "ay" -> { sb.append("eɪ"); i += 2 }
                    "ou", "ow" -> { sb.append("aʊ"); i += 2 }
                    else -> {
                        val c = s[i]
                        when (c) {
                            'c' -> sb.append(if (i + 1 < s.length && s[i + 1] in "eiy") 's' else 'k')
                            'j' -> sb.append("dʒ")
                            'q' -> sb.append('k')
                            'x' -> sb.append("ks")
                            'y' -> sb.append(if (i == 0 || s[i - 1] == ' ') 'j' else 'i')
                            else -> sb.append(c)
                        }
                        i++
                    }
                }
            }
            return sb.toString()
        }
    }
}

/** Downloads open-weight Supertonic-2 neural TTS files on demand from Hugging Face (no API key). */
object SupertonicDownloader {
    sealed class State {
        data object NotDownloaded : State()
        data class Downloading(val label: String, val fraction: Float) : State()
        data object Ready : State()
        data class Error(val message: String) : State()
    }

    private const val BASE_URL = "https://huggingface.co/Supertone/supertonic-2/resolve/main"
    private val MODEL_FILES = listOf(
        "onnx/tts.json" to "tts.json",
        "onnx/unicode_indexer.json" to "unicode_indexer.json",
        "onnx/duration_predictor.onnx" to "duration_predictor.onnx",
        "onnx/text_encoder.onnx" to "text_encoder.onnx",
        "onnx/vector_estimator.onnx" to "vector_estimator.onnx",
        "onnx/vocoder.onnx" to "vocoder.onnx",
        "voice_styles/F1.json" to "styles/F1.json",
        "voice_styles/F2.json" to "styles/F2.json",
        "voice_styles/F3.json" to "styles/F3.json",
    )

    private val _state = MutableStateFlow<State>(State.NotDownloaded)
    val state: StateFlow<State> = _state.asStateFlow()

    fun modelDir(context: Context): File = File(context.filesDir, "tofu_voice_supertonic2")

    fun styleFile(context: Context, preset: String): File {
        val safe = if (preset in setOf("F1", "F2", "F3")) preset else "F1"
        return File(modelDir(context), "styles/$safe.json")
    }

    fun refreshState(context: Context): Boolean {
        val dir = modelDir(context)
        val ok = MODEL_FILES.all { (_, rel) -> File(dir, rel).isFile }
        if (_state.value !is State.Downloading) {
            _state.value = if (ok) State.Ready else State.NotDownloaded
        }
        return ok
    }

    suspend fun download(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (_state.value is State.Downloading) return@withContext false
        val dir = modelDir(context)
        dir.mkdirs()
        File(dir, "styles").mkdirs()
        val client = OkHttpClient.Builder().followRedirects(true).build()
        try {
            for ((index, pair) in MODEL_FILES.withIndex()) {
                val (remotePath, localRel) = pair
                val dest = File(dir, localRel)
                if (dest.isFile && dest.length() > 0L) continue
                val part = File(dir, "$localRel.part")
                part.parentFile?.mkdirs()
                _state.value = State.Downloading(
                    label = dest.name,
                    fraction = index.toFloat() / MODEL_FILES.size,
                )
                val req = Request.Builder().url("$BASE_URL/$remotePath").build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code} downloading ${dest.name}")
                    val body = resp.body ?: throw IllegalStateException("Empty body for ${dest.name}")
                    val total = body.contentLength()
                    var readTotal = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(part).use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                readTotal += n
                                val fileFrac = if (total > 0L) readTotal.toFloat() / total else 0.5f
                                val overall = (index + fileFrac) / MODEL_FILES.size
                                _state.value = State.Downloading(dest.name, overall.coerceIn(0f, 0.99f))
                            }
                        }
                    }
                }
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
            }
            _state.value = State.Ready
            true
        } catch (e: Exception) {
            _state.value = State.Error(e.message ?: "Download failed")
            false
        }
    }

    fun deleteDownloaded(context: Context) {
        modelDir(context).deleteRecursively()
        _state.value = State.NotDownloaded
    }
}

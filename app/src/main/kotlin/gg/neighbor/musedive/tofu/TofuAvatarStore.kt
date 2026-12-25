// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.tofu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import gg.neighbor.musedive.AppPrefs
import gg.neighbor.musedive.museDive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Parsed manifest for a custom avatar sprite/animation pack or single image. */
data class AvatarPackSpec(
    val name: String,
    val fps: Float = 8f,
    val idle: List<String> = emptyList(),
    val blink: List<String> = emptyList(),
    val talk: List<String> = emptyList(),
    val listen: List<String> = emptyList(),
    val think: List<String> = emptyList(),
    val off: List<String> = emptyList(),
    val error: List<String> = emptyList(),
)

/** Decoded bitmaps ready for zero-allocation Canvas drawing. */
class CustomAvatarPack(
    val name: String,
    val fps: Float,
    val idle: List<Bitmap>,
    val blink: List<Bitmap>,
    val talk: List<Bitmap>,
    val listen: List<Bitmap>,
    val think: List<Bitmap>,
    val off: List<Bitmap>,
    val error: List<Bitmap>,
) {
    val isSingleImage: Boolean =
        idle.size == 1 && blink.isEmpty() && talk.isEmpty() && listen.isEmpty() && think.isEmpty() && off.isEmpty() && error.isEmpty()
}

sealed class AvatarImportResult {
    data class Ok(val name: String, val frameCount: Int) : AvatarImportResult()
    data class Error(val message: String) : AvatarImportResult()
}

/**
 * Stores and loads Jeffrey's imported custom avatar (single PNG/JPG/WebP image or ZIP sprite pack)
 * inside app-private storage so it persists across restarts with no storage permissions needed.
 */
object TofuAvatarStore {
    private const val DIR_NAME = "tofu_avatar_custom"
    private const val MANIFEST_FILE = "avatar.json"
    private const val MAX_ZIP_ENTRIES = 40
    private const val MAX_TOTAL_BYTES = 16L * 1024L * 1024L
    private const val MAX_IMAGE_DIM = 512

    @Volatile private var cachedRevision: Int = -1
    @Volatile private var cachedPack: CustomAvatarPack? = null

    fun customDir(context: Context): File = File(context.filesDir, DIR_NAME)

    fun hasCustom(context: Context): Boolean = File(customDir(context), MANIFEST_FILE).isFile

    /** Returns the active custom pack when avatarMode == custom, or null to draw built-in Tofu. */
    fun activePack(context: Context): CustomAvatarPack? {
        val prefs = context.museDive.prefs
        if (prefs.avatarMode.value != AppPrefs.AVATAR_CUSTOM) return null
        val rev = prefs.avatarRevision.value
        if (cachedRevision == rev) return cachedPack
        val loaded = loadCustomPack(context)
        cachedPack = loaded
        cachedRevision = rev
        return loaded
    }

    fun loadCustomPack(context: Context): CustomAvatarPack? {
        val dir = customDir(context)
        val manifestFile = File(dir, MANIFEST_FILE)
        if (!manifestFile.isFile) return null
        val spec = runCatching { parseManifest(manifestFile.readText(), dir.name) }.getOrNull() ?: return null
        val cache = HashMap<String, Bitmap>()
        fun loadList(names: List<String>): List<Bitmap> = names.mapNotNull { rel ->
            cache[rel] ?: decodeScaled(File(dir, rel))?.also { cache[rel] = it }
        }
        val idle = loadList(spec.idle)
        if (idle.isEmpty()) return null
        return CustomAvatarPack(
            name = spec.name,
            fps = spec.fps.coerceIn(1f, 24f),
            idle = idle,
            blink = loadList(spec.blink),
            talk = loadList(spec.talk),
            listen = loadList(spec.listen),
            think = loadList(spec.think),
            off = loadList(spec.off),
            error = loadList(spec.error),
        )
    }

    fun resetToBuiltIn(context: Context) {
        cachedPack = null
        cachedRevision = -1
        context.museDive.prefs.setAvatarSelection(AppPrefs.AVATAR_TOFU, "Tofu")
    }

    fun importFromUri(context: Context, uri: Uri): AvatarImportResult {
        val displayName = queryDisplayName(context, uri) ?: "Custom Avatar"
        val lower = displayName.lowercase()
        val mime = context.contentResolver.getType(uri)?.lowercase().orEmpty()
        val isZip = lower.endsWith(".zip") || mime.contains("zip")

        val staging = File(context.cacheDir, "tofu_avatar_staging_${System.nanoTime()}")
        staging.mkdirs()
        return try {
            val spec = if (isZip) {
                importZip(context, uri, staging, displayName.substringBeforeLast('.'))
            } else {
                importSingleImage(context, uri, staging, displayName.substringBeforeLast('.'))
            }
            if (spec.idle.isEmpty()) {
                return AvatarImportResult.Error("No valid PNG/JPG/WebP image found.")
            }
            writeManifest(File(staging, MANIFEST_FILE), spec)
            val target = customDir(context)
            target.deleteRecursively()
            if (!staging.renameTo(target)) {
                target.mkdirs()
                staging.copyRecursively(target, overwrite = true)
                staging.deleteRecursively()
            }
            cachedPack = null
            cachedRevision = -1
            context.museDive.prefs.setAvatarSelection(AppPrefs.AVATAR_CUSTOM, spec.name)
            val totalFrames = (spec.idle + spec.blink + spec.talk + spec.listen + spec.think + spec.off + spec.error).toSet().size
            AvatarImportResult.Ok(spec.name, totalFrames)
        } catch (e: Exception) {
            staging.deleteRecursively()
            AvatarImportResult.Error(e.message ?: "Could not import avatar file.")
        }
    }

    private fun importSingleImage(context: Context, uri: Uri, dir: File, label: String): AvatarPackSpec {
        val raw = context.contentResolver.openInputStream(uri)?.use { readCapped(it, MAX_TOTAL_BYTES) }
            ?: throw IllegalArgumentException("Could not open selected image.")
        val bmp = decodeScaledBytes(raw) ?: throw IllegalArgumentException("Unsupported image format.")
        val out = File(dir, "idle.png")
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return AvatarPackSpec(name = label.ifBlank { "Custom Avatar" }, idle = listOf("idle.png"))
    }

    private fun importZip(context: Context, uri: Uri, dir: File, fallbackName: String): AvatarPackSpec {
        val extracted = mutableListOf<String>()
        var rawManifest: String? = null
        var entries = 0
        var totalBytes = 0L

        context.contentResolver.openInputStream(uri)?.use { stream ->
            ZipInputStream(stream).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    entries++
                    if (entries > MAX_ZIP_ENTRIES) throw IllegalArgumentException("ZIP pack has too many files (max $MAX_ZIP_ENTRIES).")
                    val safeName = sanitizeZipEntry(entry.name) ?: continue
                    val data = readCapped(zis, MAX_TOTAL_BYTES - totalBytes)
                    totalBytes += data.size
                    if (totalBytes > MAX_TOTAL_BYTES) throw IllegalArgumentException("ZIP pack is too large (max 16 MB).")

                    if (safeName.equals(MANIFEST_FILE, ignoreCase = true)) {
                        rawManifest = data.decodeToString()
                    } else if (isImageFile(safeName)) {
                        val bmp = decodeScaledBytes(data) ?: continue
                        val flatName = safeName.replace('/', '_')
                        val outFile = File(dir, flatName)
                        FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        extracted += flatName
                    }
                }
            }
        } ?: throw IllegalArgumentException("Could not open ZIP file.")

        if (extracted.isEmpty()) throw IllegalArgumentException("ZIP pack contains no PNG/JPG/WebP images.")
        val parsed = rawManifest?.let { parseManifest(it, fallbackName) }
        return if (parsed != null) {
            val available = extracted.toSet()
            fun mapNames(list: List<String>) = list.map { it.trim().replace('/', '_') }.filter { it in available }
            val idle = mapNames(parsed.idle).ifEmpty { listOf(extracted.first()) }
            parsed.copy(
                idle = idle,
                blink = mapNames(parsed.blink),
                talk = mapNames(parsed.talk),
                listen = mapNames(parsed.listen),
                think = mapNames(parsed.think),
                off = mapNames(parsed.off),
                error = mapNames(parsed.error),
            )
        } else {
            discoverSpritePack(fallbackName.ifBlank { "Custom Pack" }, extracted)
        }
    }

    /** Pure manifest parser (unit-tested on JVM). */
    fun parseManifest(jsonText: String, fallbackName: String): AvatarPackSpec {
        val root = Json.parseToJsonElement(jsonText).jsonObject
        fun stringList(key: String): List<String> {
            val el = root[key] ?: return emptyList()
            return when (el) {
                is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
                is JsonPrimitive -> listOfNotNull(el.content.takeIf(String::isNotBlank))
                else -> emptyList()
            }
        }
        val name = (root["name"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: fallbackName
        val fps = (root["fps"] as? JsonPrimitive)?.floatOrNull?.coerceIn(1f, 24f) ?: 8f
        return AvatarPackSpec(
            name = name,
            fps = fps,
            idle = stringList("idle"),
            blink = stringList("blink"),
            talk = stringList("talk").ifEmpty { stringList("speaking") },
            listen = stringList("listen").ifEmpty { stringList("listening") },
            think = stringList("think").ifEmpty { stringList("thinking") },
            off = stringList("off").ifEmpty { stringList("sleep") },
            error = stringList("error"),
        )
    }

    /** Auto-discovers sprite pack states by standard filenames when avatar.json is omitted. */
    fun discoverSpritePack(name: String, files: List<String>): AvatarPackSpec {
        val sorted = files.sorted()
        fun pick(vararg prefixes: String) = sorted.filter { file ->
            val stem = file.substringAfterLast('/').substringBeforeLast('.').lowercase()
            prefixes.any { p -> stem == p || stem.startsWith("${p}_") || stem.startsWith("$p-") || (stem.startsWith(p) && stem.drop(p.length).all(Char::isDigit)) }
        }
        val idle = pick("idle", "neutral", "default").ifEmpty { listOfNotNull(sorted.firstOrNull()) }
        return AvatarPackSpec(
            name = name,
            fps = 8f,
            idle = idle,
            blink = pick("blink"),
            talk = pick("talk", "speak", "speaking", "mouth"),
            listen = pick("listen", "listening"),
            think = pick("think", "thinking", "work", "working"),
            off = pick("off", "sleep", "sleeping", "paused"),
            error = pick("error", "worried"),
        )
    }

    internal fun sanitizeZipEntry(rawName: String): String? {
        val clean = rawName.replace('\\', '/').trimStart('/')
        if (clean.isEmpty() || clean.startsWith("__MACOSX/") || clean.contains("..")) return null
        return clean
    }

    private fun isImageFile(name: String): Boolean {
        val l = name.lowercase()
        return l.endsWith(".png") || l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".webp")
    }

    private fun writeManifest(file: File, spec: AvatarPackSpec) {
        fun arr(list: List<String>) = JsonArray(list.map { JsonPrimitive(it) })
        val obj = JsonObject(
            mapOf(
                "name" to JsonPrimitive(spec.name),
                "fps" to JsonPrimitive(spec.fps),
                "idle" to arr(spec.idle),
                "blink" to arr(spec.blink),
                "talk" to arr(spec.talk),
                "listen" to arr(spec.listen),
                "think" to arr(spec.think),
                "off" to arr(spec.off),
                "error" to arr(spec.error),
            ),
        )
        file.writeText(obj.toString())
    }

    private fun decodeScaled(file: File): Bitmap? {
        if (!file.isFile) return null
        return runCatching { FileInputStream(file).use { decodeScaledBytes(it.readBytes()) } }.getOrNull()
    }

    private fun decodeScaledBytes(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > MAX_IMAGE_DIM * 2 || bounds.outHeight / sample > MAX_IMAGE_DIM * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val maxSide = maxOf(decoded.width, decoded.height)
        if (maxSide <= MAX_IMAGE_DIM) return decoded
        val scale = MAX_IMAGE_DIM.toFloat() / maxSide
        return Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }

    private fun readCapped(input: java.io.InputStream, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > limit) throw IllegalArgumentException("File exceeds maximum allowed size.")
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

package com.antigravity.remoteapp

import android.content.ClipData
import android.net.Uri
import java.util.Locale

/**
 * Pure helpers for attachment MIME/name normalization and clipboard image detection.
 *
 * The string/name based methods are deliberately free of Android framework calls so they can be
 * exercised by plain JUnit 4 tests on the JVM. Only [extractClipboardImageUris] and
 * [hasPlainTextContent] touch Android types (and they are never called from JVM unit tests).
 */
object AttachmentUtils {

    private val IMAGE_EXTENSIONS = setOf(
        "png", "jpg", "jpeg", "webp", "heic", "heif", "bmp", "gif"
    )

    /** Target extension per canonical image MIME type. */
    private val IMAGE_MIME_TO_EXT = mapOf(
        "image/jpeg" to "jpg",
        "image/png" to "png",
        "image/gif" to "gif",
        "image/webp" to "webp",
        "image/bmp" to "bmp",
        "image/heic" to "heic"
    )

    private val EXT_TO_MIME = mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "heic" to "image/heic",
        "heif" to "image/heic",
        "bmp" to "image/bmp",
        "pdf" to "application/pdf",
        "json" to "application/json",
        "txt" to "text/plain",
        "md" to "text/plain",
        "log" to "text/plain",
        "csv" to "text/csv",
        "zip" to "application/zip"
    )

    private const val OCTET_STREAM = "application/octet-stream"

    fun guessMimeFromName(name: String): String {
        val ext = extensionOf(name)
        if (ext.isEmpty()) return OCTET_STREAM
        return EXT_TO_MIME[ext] ?: OCTET_STREAM
    }

    fun isImageMime(mime: String?): Boolean {
        if (mime == null) return false
        return mime.trim().lowercase(Locale.US).startsWith("image/")
    }

    fun normalizeFileNameForMime(
        rawName: String?,
        finalMime: String,
        fallbackPrefix: String = "image"
    ): String {
        val mime = finalMime.trim().lowercase(Locale.US)
        val imageMime = isImageMime(mime)

        var sanitized = sanitize(rawName)
        if (sanitized.isBlank()) {
            sanitized = if (imageMime) "${fallbackPrefix}_${System.currentTimeMillis()}" else ""
        } else if (imageMime && sanitized.equals("file", ignoreCase = true)) {
            sanitized = "${fallbackPrefix}_${System.currentTimeMillis()}"
        }

        if (!imageMime) {
            return sanitized.ifBlank { "file" }
        }

        val targetExt = IMAGE_MIME_TO_EXT[mime]
            ?: return sanitized.ifBlank { "${fallbackPrefix}_${System.currentTimeMillis()}" }

        val currentExt = extensionOf(sanitized)
        if (currentExt.isEmpty()) {
            return "$sanitized.$targetExt"
        }
        if (currentExt == targetExt || (targetExt == "jpg" && currentExt == "jpeg")) {
            return sanitized
        }
        if (currentExt in IMAGE_EXTENSIONS) {
            val base = sanitized.substring(0, sanitized.length - currentExt.length - 1)
            return "$base.$targetExt"
        }
        return "$sanitized.$targetExt"
    }

    fun isLikelyImageUri(
        uriString: String?,
        resolvedMime: String?,
        clipDescriptionHasImageMime: Boolean
    ): Boolean {
        if (isImageMime(resolvedMime)) return true
        if (isImageMime(guessMimeFromName(uriString.orEmpty()))) return true
        if (clipDescriptionHasImageMime && !uriString.isNullOrBlank()) {
            if (uriString.startsWith("content://", ignoreCase = true) ||
                uriString.startsWith("file://", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    fun extractClipboardImageUris(clip: ClipData?, resolveMime: (Uri) -> String?): List<Uri> {
        if (clip == null || clip.itemCount == 0) return emptyList()
        val description = clip.description
        val mimeTypeCount = description?.mimeTypeCount ?: 0
        val descHasImage = (0 until mimeTypeCount).any { isImageMime(description?.getMimeType(it)) }
        val out = LinkedHashSet<Uri>()
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i)?.uri ?: continue
            val resolved = resolveMime(uri)
            if (isLikelyImageUri(uri.toString(), resolved, descHasImage)) {
                out.add(uri)
            }
        }
        return out.toList()
    }

    fun hasPlainTextContent(clip: ClipData?): Boolean {
        if (clip == null || clip.itemCount == 0) return false
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i) ?: continue
            if (!item.text.isNullOrBlank() || !item.htmlText.isNullOrBlank()) return true
        }
        return false
    }

    /** Lower-cased extension (without the dot) of a name/path-like string, or "" when absent. */
    private fun extensionOf(raw: String): String {
        val cleaned = raw.trim()
        if (cleaned.isEmpty()) return ""
        val slash = cleaned.lastIndexOf('/')
        val base = if (slash >= 0) cleaned.substring(slash + 1) else cleaned
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot == base.length - 1) return ""
        val ext = base.substring(dot + 1)
        if (ext.any { it.isWhitespace() || it == '/' || it == '\\' || it == '?' || it == '#' }) return ""
        return ext.lowercase(Locale.US)
    }

    /** Takes the substring after the last '/', trims, and strips control characters. */
    private fun sanitize(rawName: String?): String {
        if (rawName == null) return ""
        val slash = rawName.lastIndexOf('/')
        val tail = if (slash >= 0) rawName.substring(slash + 1) else rawName
        val builder = StringBuilder(tail.length)
        for (ch in tail) {
            if (ch.code < 0x20 || ch.code == 0x7F) continue
            builder.append(ch)
        }
        return builder.toString().trim()
    }
}

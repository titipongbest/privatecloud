package com.pocketcloud.shared

import kotlinx.serialization.json.Json
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.DecimalFormat
import kotlin.math.log10
import kotlin.math.pow

object CloudProtocol {
    const val PROTOCOL_VERSION = "1.1"
    const val HEADER_TOKEN = "X-Cloud-Token"
    const val NSD_SERVICE_TYPE = "_pocketcloud._tcp"
    const val DEFAULT_PORT = 8080
    const val DISCOVERY_UDP_PORT = 45678
    const val DISCOVERY_PROBE_TEXT = "POCKETCLOUD_DISCOVER_V1"

    const val FRAME_REQ_CHUNK: Byte = 0x01
    const val FRAME_RES_CHUNK: Byte = 0x02

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    /**
     * Normalizes a relative path and rejects any path traversal attempts.
     * Returns null if the path is invalid/unsafe.
     */
    fun normalizeSafePath(rawPath: String?): String? {
        if (rawPath.isNullOrBlank()) return ""
        if (rawPath.contains('\u0000') || rawPath.contains('\\')) return null
        val cleaned = rawPath.trim().trim('/')
        if (cleaned.isEmpty()) return ""
        val segments = cleaned.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                return null
            }
        }
        return segments.joinToString("/")
    }

    fun isSafeSingleName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val trimmed = name.trim()
        if (trimmed == "." || trimmed == "..") return false
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000')) return false
        return true
    }

    fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000]"), "_").trim()
        if (cleaned.isBlank()) return "file"
        return if (cleaned == "." || cleaned == "..") "_$cleaned" else cleaned
    }

    fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    fun urlDecode(value: String): String =
        runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(value)

    fun parseQueryParams(query: String?): Map<String, String> {
        if (query.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            if (idx >= 0) {
                val key = urlDecode(pair.substring(0, idx))
                val value = urlDecode(pair.substring(idx + 1))
                result[key] = value
            } else {
                result[urlDecode(pair)] = ""
            }
        }
        return result
    }

    fun buildConnectionLink(
        url: String,
        pin: String,
        name: String,
        cloudId: String = "",
        tlsCertSha256: String = ""
    ): String {
        val cleanUrl = url.trim().trimEnd('/')
        val sb = StringBuilder("pocketcloud://connect?url=${urlEncode(cleanUrl)}&pin=${urlEncode(pin)}&name=${urlEncode(name)}")
        if (cloudId.isNotBlank()) sb.append("&cid=").append(urlEncode(cloudId.trim()))
        val fp = TlsCertManager.normalizeFingerprint(tlsCertSha256)
        if (fp.isNotBlank()) sb.append("&fp=").append(urlEncode(fp))
        return sb.toString()
    }

    fun parseConnectionLink(raw: String): ConnectionPayload? = runCatching {
        val trimmed = raw.trim()
        if (trimmed.startsWith("pocketcloud://connect?", ignoreCase = true)) {
            val query = trimmed.substringAfter('?')
            val params = parseQueryParams(query)
            val url = params["url"]?.trim()?.trimEnd('/').orEmpty()
            val pin = params["pin"]?.trim().orEmpty()
            val name = params["name"]?.trim().orEmpty().ifBlank { "PocketCloud" }
            val cloudId = params["cid"]?.trim().orEmpty()
            val fp = TlsCertManager.normalizeFingerprint(params["fp"])
            if (url.isBlank() && cloudId.isBlank()) return@runCatching null
            return@runCatching ConnectionPayload(
                url = url,
                pin = pin,
                name = name,
                cloudId = cloudId,
                tlsCertSha256 = fp
            )
        }
        if (trimmed.startsWith("{")) {
            return@runCatching json.decodeFromString<ConnectionPayload>(trimmed)
        }
        null
    }.getOrNull()

    fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "heic", "heif" -> "image/heic"
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "pdf" -> "application/pdf"
            "txt", "log" -> "text/plain"
            "md" -> "text/markdown"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js" -> "application/javascript"
            "kt", "java", "py", "c", "cpp", "h", "sh", "yaml", "yml" -> "text/plain"
            "zip" -> "application/zip"
            "rar" -> "application/vnd.rar"
            "7z" -> "application/x-7z-compressed"
            "apk" -> "application/vnd.android.package-archive"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> "application/octet-stream"
        }
    }

    fun isImageMime(mimeType: String, fileName: String = ""): Boolean {
        if (mimeType.startsWith("image/", ignoreCase = true)) return true
        return guessMimeType(fileName).startsWith("image/")
    }

    fun isVideoMime(mimeType: String, fileName: String = ""): Boolean {
        if (mimeType.startsWith("video/", ignoreCase = true)) return true
        return guessMimeType(fileName).startsWith("video/")
    }

    fun isAudioMime(mimeType: String, fileName: String = ""): Boolean {
        if (mimeType.startsWith("audio/", ignoreCase = true)) return true
        return guessMimeType(fileName).startsWith("audio/")
    }

    fun isMediaStreamable(mimeType: String, fileName: String = ""): Boolean =
        isVideoMime(mimeType, fileName) || isAudioMime(mimeType, fileName)

    fun isTextPreviewable(mimeType: String, fileName: String = ""): Boolean {
        if (mimeType.startsWith("text/", ignoreCase = true)) return true
        if (mimeType == "application/json" || mimeType == "application/xml") return true
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in setOf("txt", "md", "json", "xml", "log", "csv", "kt", "java", "py", "js", "ts", "html", "css", "yaml", "yml", "sh")
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (log10(bytes.toDouble()) / log10(1024.0)).toInt().coerceIn(0, units.lastIndex)
        return DecimalFormat("#,##0.#").format(bytes / 1024.0.pow(digitGroups.toDouble())) + " " + units[digitGroups]
    }
}

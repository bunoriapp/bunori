package com.halovoid.bunori.data.indexing

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest

const val CHAPTER_HEADER_PREFIX = "<!--bunori:"
const val CHAPTER_HEADER_SUFFIX = "-->"
const val CHAPTER_HEADER_VERSION = 2

val IndexJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
}

val PrettyIndexJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    coerceInputValues = true
    prettyPrint = true
}

@Serializable
data class ChapterFileHeader(
    val v: Int = CHAPTER_HEADER_VERSION,
    val novelUrl: String = "",
    val novelTitle: String = "",
    val url: String = "",
    val index: Int = 0,
    val title: String = "",
    val source: String = "Not Provided"
)

fun encodeChapterHeader(header: ChapterFileHeader): String {
    val normalized = header.copy(v = CHAPTER_HEADER_VERSION)
    return "$CHAPTER_HEADER_PREFIX${IndexJson.encodeToString(normalized)}$CHAPTER_HEADER_SUFFIX"
}

fun decodeChapterHeader(firstLine: String?): ChapterFileHeader? {
    val line = firstLine?.trim() ?: return null
    if (!line.startsWith(CHAPTER_HEADER_PREFIX) || !line.endsWith(CHAPTER_HEADER_SUFFIX)) {
        return null
    }
    val jsonString = line.removePrefix(CHAPTER_HEADER_PREFIX).removeSuffix(CHAPTER_HEADER_SUFFIX)
    val decoded = try {
        IndexJson.decodeFromString<ChapterFileHeader>(jsonString)
    } catch (_: Exception) {
        return null
    }
    if (decoded.url.isBlank()) return null

    return decoded.copy(source = decoded.source.ifBlank { "Not Provided" })
}

fun stripChapterHeader(content: String): String {
    val trimmedStart = content.trimStart()
    if (!trimmedStart.startsWith(CHAPTER_HEADER_PREFIX)) return content
    val newlineIdx = trimmedStart.indexOf('\n')
    if (newlineIdx == -1) {
        return if (decodeChapterHeader(trimmedStart) != null) "" else content
    }
    val firstLine = trimmedStart.substring(0, newlineIdx)
    return if (decodeChapterHeader(firstLine) != null) {
        trimmedStart.substring(newlineIdx + 1)
    } else {
        content
    }
}

fun prependChapterHeader(content: String, header: ChapterFileHeader): String {
    return "${encodeChapterHeader(header)}\n${stripChapterHeader(content)}"
}

fun shortUrlHash(url: String, length: Int = 12): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        sb.append(((b.toInt() ushr 4) and 0xF).toString(16))
        sb.append((b.toInt() and 0xF).toString(16))
    }
    return sb.substring(0, length.coerceAtMost(sb.length))
}

fun buildChapterFileName(chapterIndex: Int, chapterUrl: String): String {
    val paddedIndex = chapterIndex.coerceAtLeast(0).toString().padStart(4, '0')
    return "${paddedIndex}_${shortUrlHash(chapterUrl)}.html.gz"
}

package com.incremental.reading

import android.media.MediaMetadataRetriever
import android.webkit.WebResourceResponse
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream

/** 校验实际音视频轨道，按 WebView 请求的字节范围提供私有媒体。 */
internal object CardMedia {
    fun inspect(file: File): String {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.path)
            val hasVideo = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            check(hasVideo || hasAudio)
            val kind = if (hasVideo) "video" else "audio"
            val mime = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()
            return when {
                mime == "audio/x-wav" -> "audio/wav"
                mime == "application/ogg" -> "$kind/ogg"
                mime == "video/mp4" && kind == "audio" -> "audio/mp4"
                mime.startsWith("$kind/") -> mime
                else -> error("未知媒体类型")
            }
        } finally {
            reader.release()
        }
    }

    private class Part(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
        override fun available() = minOf(remaining, super.available().toLong()).toInt()
        override fun read(): Int {
            if (remaining == 0L) return -1
            return super.read().also { if (it >= 0) remaining-- }
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return -1
            return super.read(buffer, offset, minOf(remaining, length.toLong()).toInt())
                .also { if (it > 0) remaining -= it }
        }
        override fun skip(n: Long): Long = super.skip(minOf(n, remaining)).also { remaining -= it }
    }

    fun serve(file: File, mime: String, range: String?): WebResourceResponse {
        val size = file.length()
        val headers = mutableMapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff",
            "Accept-Ranges" to "bytes")
        val match = range?.let { Regex("bytes=(\\d*)-(\\d*)").matchEntire(it.trim()) }
        val start = match?.groupValues?.get(1)
        val end = match?.groupValues?.get(2)?.toLongOrNull()
        val from = if (start == "") maxOf(0L, size - (end ?: 0L)) else start?.toLongOrNull() ?: 0L
        val to = if (start == "" || end == null) size - 1 else minOf(size - 1, end)
        if (range != null && (match == null || from > to)) {
            headers["Content-Range"] = "bytes */$size"
            return WebResourceResponse("text/plain", "UTF-8", 416, "Range Not Satisfiable", headers, null)
        }
        if (match != null) headers["Content-Range"] = "bytes $from-$to/$size"
        val length = to - from + 1
        headers["Content-Length"] = length.toString()
        val input = FileInputStream(file)
        try {
            input.channel.position(from)
            return WebResourceResponse(mime, null, if (match == null) 200 else 206,
                if (match == null) "OK" else "Partial Content", headers, Part(input, length))
        } catch (e: Exception) {
            input.close()
            throw e
        }
    }
}

package com.incremental.reading

import android.media.MediaMetadataRetriever
import android.webkit.WebResourceResponse
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream

/** 校验实际音视频轨道，按 WebView 请求的字节范围提供私有媒体。 */
internal object CardMedia {
    /** 快速核对前 64 字节魔数，避免对 PDF / 大体积非媒体二进制触发 MediaMetadataRetriever 全文件扫描。 */
    private fun mightBeMedia(file: File): Boolean {
        val header = ByteArray(64)
        val n = try {
            FileInputStream(file).use { it.read(header) }
        } catch (_: Exception) {
            return false
        }
        if (n < 4) return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        // MP4 / M4A / M4V / MOV / 3GP (ISO BMFF atoms at offset 4)
        if (n >= 8 && (
            (header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() && header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()) ||
            (header[4] == 'm'.code.toByte() && header[5] == 'o'.code.toByte() && header[6] == 'o'.code.toByte() && header[7] == 'v'.code.toByte()) ||
            (header[4] == 'm'.code.toByte() && header[5] == 'd'.code.toByte() && header[6] == 'a'.code.toByte() && header[7] == 't'.code.toByte()) ||
            (header[4] == 'w'.code.toByte() && header[5] == 'i'.code.toByte() && header[6] == 'd'.code.toByte() && header[7] == 'e'.code.toByte()) ||
            (header[4] == 'f'.code.toByte() && header[5] == 'r'.code.toByte() && header[6] == 'e'.code.toByte() && header[7] == 'e'.code.toByte())
        )) return true
        // RIFF (WAV / AVI)
        if (b0 == 'R'.code && b1 == 'I'.code && b2 == 'F'.code && b3 == 'F'.code) return true
        // OGG
        if (b0 == 'O'.code && b1 == 'g'.code && b2 == 'g'.code && b3 == 'S'.code) return true
        // FLAC
        if (b0 == 'f'.code && b1 == 'L'.code && b2 == 'a'.code && b3 == 'C'.code) return true
        // WebM / Matroska (EBML)
        if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return true
        // MP3 (ID3 tag or MPEG / AAC ADTS frame sync)
        if (b0 == 'I'.code && b1 == 'D'.code && b2 == '3'.code) return true
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return true
        // AMR
        if (b0 == '#'.code && b1 == '!'.code && b2 == 'A'.code && b3 == 'M'.code) return true
        // ASF / WMA / WMV
        if (b0 == 0x30 && b1 == 0x26 && b2 == 0xB2 && b3 == 0x75) return true
        // AIFF / FORM
        if (b0 == 'F'.code && b1 == 'O'.code && b2 == 'R'.code && b3 == 'M'.code) return true
        // MIDI
        if (b0 == 'M'.code && b1 == 'T'.code && b2 == 'h'.code && b3 == 'd'.code) return true
        // MPEG-PS / MPEG-TS
        if (b0 == 0x00 && b1 == 0x00 && b2 == 0x01 && (b3 == 0xBA || b3 == 0xB3)) return true
        if (b0 == 0x47 && n >= 4) return true
        return false
    }

    fun inspect(file: File): String {
        check(mightBeMedia(file)) { "非媒体文件" }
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
        val headers = mutableMapOf("Cache-Control" to "private, max-age=31536000, immutable",
            "X-Content-Type-Options" to "nosniff", "Accept-Ranges" to "bytes")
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
            if (from > 0L) input.channel.position(from)
            val buffered = java.io.BufferedInputStream(input, 65536)
            return WebResourceResponse(mime, null, if (match == null) 200 else 206,
                if (match == null) "OK" else "Partial Content", headers, Part(buffered, length))
        } catch (e: Exception) {
            input.close()
            throw e
        }
    }
}

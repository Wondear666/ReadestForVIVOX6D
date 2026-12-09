package com.wdr.readestx6d.engine

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.text.Normalizer

/**
 * Upstream Readest / KOReader compatible book hashing utilities.
 *
 * `partialMd5` samples at most 12 x 1024-byte slices (<= 12 KB total) at exponentially spaced
 * offsets so hashing even a 2 GB PDF/CBZ takes < 2ms on MT6752 with negligible RAM/I/O.
 */
object BookHash {

    private const val CHUNK_SIZE = 1024L
    private const val STEP_BASE = 1024L
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    /**
     * Exact match to upstream Readest / KOReader JS `partialMD5`:
     * for i in -1..10:
     *   in JS, `1024 << (2 * -1)` wraps 32-bit int to 0;
     *   for i >= 0, `1024 << (2 * i)` = `1024L shl (2 * i)`.
     * Returns half-open byte intervals `[start, end)`.
     */
    fun partialMd5Ranges(fileSize: Long): List<Pair<Long, Long>> {
        if (fileSize <= 0L) return emptyList()
        val ranges = ArrayList<Pair<Long, Long>>(12)
        for (i in -1..10) {
            val rawStart = if (i == -1) 0L else STEP_BASE shl (2 * i)
            val start = minOf(fileSize, rawStart)
            if (start >= fileSize) break
            val end = minOf(start + CHUNK_SIZE, fileSize)
            if (end > start) {
                ranges.add(start to end)
            }
        }
        return ranges
    }

    /**
     * Streaming partial MD5 using `RandomAccessFile`, reading <= 12 KB regardless of file size.
     */
    fun partialMd5(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        val fileSize = file.length()
        val ranges = partialMd5Ranges(fileSize)
        if (ranges.isEmpty()) {
            return bytesToHex(md.digest())
        }
        val buffer = ByteArray(CHUNK_SIZE.toInt())
        RandomAccessFile(file, "r").use { raf ->
            for ((start, end) in ranges) {
                raf.seek(start)
                var remaining = (end - start).toInt()
                while (remaining > 0) {
                    val read = raf.read(buffer, 0, remaining)
                    if (read <= 0) break
                    md.update(buffer, 0, read)
                    remaining -= read
                }
            }
        }
        return bytesToHex(md.digest())
    }

    /**
     * Partial MD5 over an in-memory byte array (used for covers and unit tests).
     */
    fun partialMd5Bytes(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("MD5")
        val ranges = partialMd5Ranges(bytes.size.toLong())
        for ((start, end) in ranges) {
            md.update(bytes, start.toInt(), (end - start).toInt())
        }
        return bytesToHex(md.digest())
    }

    /**
     * NFC-normalized metadata hash compatible with Readest cloud library deduplication.
     */
    fun metaHash(
        title: String,
        authors: List<String>,
        identifiers: List<String>,
        filename: String? = null
    ): String {
        val raw = buildString {
            append(title)
            append('|')
            append(authors.joinToString(","))
            append('|')
            append(identifiers.joinToString(","))
            if (filename != null) {
                append('|')
                append(filename)
            }
        }
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
        return md5Hex(normalized)
    }

    /**
     * Standard UTF-8 lowercase 32-char hex MD5 (also used for KOSync password hashing).
     */
    fun md5Hex(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        return bytesToHex(md.digest(input.toByteArray(Charsets.UTF_8)))
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}

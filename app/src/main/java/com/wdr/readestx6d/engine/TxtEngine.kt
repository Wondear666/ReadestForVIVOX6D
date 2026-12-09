package com.wdr.readestx6d.engine

import android.graphics.Bitmap
import com.wdr.readestx6d.perf.Mt6752Executors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * High-performance streaming TXT engine for Vivo X6D (MT6752).
 *
 * - Smart charset detection on the first 16 KB sample: UTF-8 BOM, UTF-16LE/BE BOM,
 *   strict UTF-8 validation, falling back to GB18030 (GBK/GB2312/GB18030).
 * - Single-pass byte-offset chapter indexer with automatic ~24 KB segmentation for
 *   headerless files or chapters > 40 KB so pagination stays < 40ms.
 * - Never loads the whole TXT file into RAM; [loadChapter] seeks directly via [RandomAccessFile].
 */
class TxtEngine(private val file: File) : BookDocument {

    internal data class ChapterSlice(
        val index: Int,
        val title: String,
        val startByte: Long,
        val endByte: Long
    )

    private val rafLock = Any()
    private val raf = RandomAccessFile(file, "r")
    @Volatile
    private var closed = false

    val charset: Charset
    private val bomBytes: Int
    internal val slices: List<ChapterSlice>

    override val format: BookFormat = BookFormat.TXT
    override val contentKind: ContentKind = ContentKind.REFLOWABLE_TEXT
    override val title: String = file.nameWithoutExtension.ifBlank { "未命名文档" }
    override val author: String = ""
    override val chapters: List<ChapterInfo>

    init {
        val detected = detectCharset(file)
        charset = detected.first
        bomBytes = detected.second
        slices = indexChapters(file, charset, bomBytes)
        chapters = slices.map { slice ->
            ChapterInfo(
                index = slice.index,
                title = slice.title,
                href = "slice:${slice.index}"
            )
        }
    }

    override suspend fun loadChapter(chapterIndex: Int): ChapterContent =
        withContext(Mt6752Executors.ioDispatcher) {
            if (closed || chapterIndex !in slices.indices) {
                return@withContext ChapterContent(
                    chapterIndex = chapterIndex,
                    title = chapters.getOrNull(chapterIndex)?.title ?: "",
                    blocks = emptyList(),
                    plainText = ""
                )
            }

            val slice = slices[chapterIndex]
            val rawText = readSliceText(slice)
            parseSliceContent(chapterIndex, slice.title, rawText)
        }

    override suspend fun loadImage(imageKey: String, reqWidth: Int, reqHeight: Int): Bitmap? = null

    override suspend fun search(query: String, maxResults: Int): List<SearchHit> =
        withContext(Mt6752Executors.ioDispatcher) {
            val trimmed = query.trim()
            if (closed || trimmed.isEmpty() || maxResults <= 0) return@withContext emptyList()

            val results = ArrayList<SearchHit>(minOf(maxResults, 32))
            for (slice in slices) {
                currentCoroutineContext().ensureActive()
                if (results.size >= maxResults) break

                val content = parseSliceContent(slice.index, slice.title, readSliceText(slice))
                val text = content.plainText
                if (text.isEmpty()) continue

                var searchFrom = 0
                while (results.size < maxResults) {
                    val idx = text.indexOf(trimmed, startIndex = searchFrom, ignoreCase = true)
                    if (idx < 0) break
                    results.add(
                        SearchHit(
                            chapterIndex = slice.index,
                            chapterTitle = slice.title,
                            charOffset = idx,
                            snippet = buildSnippet(text, idx, trimmed.length)
                        )
                    )
                    searchFrom = idx + trimmed.length
                }
            }
            results
        }

    override fun close() {
        synchronized(rafLock) {
            if (!closed) {
                closed = true
                try {
                    raf.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun readSliceText(slice: ChapterSlice): String {
        val len = (slice.endByte - slice.startByte).toInt()
        if (len <= 0) return ""
        val buf = ByteArray(len)
        synchronized(rafLock) {
            if (closed) return ""
            raf.seek(slice.startByte)
            var offset = 0
            while (offset < len) {
                val read = raf.read(buf, offset, len - offset)
                if (read <= 0) break
                offset += read
            }
            return String(buf, 0, offset, charset)
        }
    }

    private fun parseSliceContent(
        chapterIndex: Int,
        chapterTitle: String,
        rawText: String
    ): ChapterContent {
        if (rawText.isEmpty()) {
            return ChapterContent(chapterIndex, chapterTitle, emptyList(), "")
        }

        val blocks = ArrayList<ContentBlock>(64)
        val plainBuilder = StringBuilder(rawText.length)
        var firstNonBlankSeen = false

        for (rawLine in rawText.lineSequence()) {
            val cleaned = rawLine.trim('\r', '\uFEFF').trim()
            if (cleaned.isEmpty()) continue

            if (plainBuilder.isNotEmpty()) {
                plainBuilder.append('\n')
            }
            val start = plainBuilder.length
            plainBuilder.append(cleaned)
            val end = plainBuilder.length

            if (!firstNonBlankSeen && CHAPTER_HEADING_REGEX.matches(cleaned)) {
                blocks.add(ContentBlock.HeadingBlock(level = 2, text = cleaned, startOffset = start, endOffset = end))
            } else {
                blocks.add(ContentBlock.ParagraphBlock(text = cleaned, startOffset = start, endOffset = end))
            }
            firstNonBlankSeen = true
        }

        return ChapterContent(
            chapterIndex = chapterIndex,
            title = chapterTitle,
            blocks = blocks,
            plainText = plainBuilder.toString()
        )
    }

    companion object {
        private const val SAMPLE_BYTES = 16 * 1024
        private const val STREAM_BUFFER_BYTES = 32 * 1024
        private const val MAX_CHAPTER_BYTES = 40 * 1024L
        private const val SPLIT_SEGMENT_BYTES = 24 * 1024L
        private const val MAX_HEADING_LINE_BYTES = 240

        val CHAPTER_HEADING_REGEX = Regex(
            """^\s*(第[零一二三四五六七八九十百千万两0-9]+[章节回卷部篇集].{0,40}|Chapter\s+\d+.*|CHAPTER\s+\d+.*|卷[零一二三四五六七八九十0-9]+.{0,30}|序章|楔子|尾声|番外.{0,20})$"""
        )

        private val GB18030_CHARSET: Charset = try {
            Charset.forName("GB18030")
        } catch (_: Throwable) {
            try {
                Charset.forName("GBK")
            } catch (_: Throwable) {
                Charsets.UTF_8
            }
        }

        fun extractMetadata(file: File): ParsedBookMetadata {
            return ParsedBookMetadata(
                format = BookFormat.TXT,
                title = file.nameWithoutExtension.ifBlank { "未命名文档" },
                author = ""
            )
        }

        /**
         * Detects charset on the first 16 KB of [file].
         * Returns `(charset, bomByteLength)`.
         */
        fun detectCharset(file: File): Pair<Charset, Int> {
            val fileLen = file.length()
            if (fileLen <= 0L) return Charsets.UTF_8 to 0
            val sampleLen = minOf(fileLen, SAMPLE_BYTES.toLong()).toInt()
            val sample = ByteArray(sampleLen)
            var totalRead = 0
            FileInputStream(file).use { fis ->
                while (totalRead < sampleLen) {
                    val read = fis.read(sample, totalRead, sampleLen - totalRead)
                    if (read <= 0) break
                    totalRead += read
                }
            }
            val actualSample = if (totalRead == sampleLen) sample else sample.copyOf(totalRead)
            return detectCharsetFromSample(actualSample, isTruncated = fileLen > totalRead)
        }

        internal fun detectCharsetFromSample(
            sample: ByteArray,
            isTruncated: Boolean = false
        ): Pair<Charset, Int> {
            if (sample.size >= 3 &&
                (sample[0].toInt() and 0xFF) == 0xEF &&
                (sample[1].toInt() and 0xFF) == 0xBB &&
                (sample[2].toInt() and 0xFF) == 0xBF
            ) {
                return Charsets.UTF_8 to 3
            }
            if (sample.size >= 2) {
                val b0 = sample[0].toInt() and 0xFF
                val b1 = sample[1].toInt() and 0xFF
                if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE to 2
                if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE to 2
            }

            // Trim potentially incomplete trailing UTF-8 multi-byte character when sample is truncated
            val checkLen = if (isTruncated) trimTrailingIncompleteUtf8(sample) else sample.size
            if (isStrictUtf8(sample, checkLen)) {
                return Charsets.UTF_8 to 0
            }
            return GB18030_CHARSET to 0
        }

        private fun trimTrailingIncompleteUtf8(bytes: ByteArray): Int {
            var len = bytes.size
            if (len == 0) return 0
            // Walk back at most 3 bytes to drop a cut multi-byte sequence at the end of a sample
            val minIdx = (len - 4).coerceAtLeast(0)
            var idx = len - 1
            while (idx >= minIdx && (bytes[idx].toInt() and 0xC0) == 0x80) {
                idx--
            }
            if (idx >= minIdx) {
                val lead = bytes[idx].toInt() and 0xFF
                val expectedSeqLen = when {
                    lead and 0x80 == 0 -> 1
                    lead and 0xE0 == 0xC0 -> 2
                    lead and 0xF0 == 0xE0 -> 3
                    lead and 0xF8 == 0xF0 -> 4
                    else -> 1
                }
                if (idx + expectedSeqLen > len) {
                    len = idx
                }
            }
            return len
        }

        private fun isStrictUtf8(bytes: ByteArray, length: Int): Boolean {
            if (length <= 0) return true
            return try {
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                decoder.decode(ByteBuffer.wrap(bytes, 0, length))
                true
            } catch (_: Throwable) {
                false
            }
        }

        private data class RawChapter(
            val title: String?,
            val startByte: Long,
            val endByte: Long,
            val splitPoints: List<Long>
        )

        /**
         * Single-pass streaming byte-offset chapter indexer.
         */
        private fun indexChapters(
            file: File,
            charset: Charset,
            bomBytes: Int
        ): List<ChapterSlice> {
            val fileSize = file.length()
            if (fileSize <= bomBytes.toLong()) return emptyList()

            val isUtf16Le = charset == Charsets.UTF_16LE
            val isUtf16Be = charset == Charsets.UTF_16BE
            val isUtf16 = isUtf16Le || isUtf16Be

            val rawChapters = ArrayList<RawChapter>(64)
            var currentTitle: String? = null
            var currentStart = bomBytes.toLong()
            var currentHasContent = false
            var splitPoints = ArrayList<Long>()
            var lastSplitMark = currentStart

            val lineBuf = ByteArrayOutputStream(MAX_HEADING_LINE_BYTES + 8)
            var lineTooLong = false
            var lineStartByte = bomBytes.toLong()

            fun onLineComplete(lineEndByte: Long) {
                val byteLen = lineEndByte - lineStartByte
                if (byteLen > 0) {
                    var matchedHeading: String? = null
                    if (!lineTooLong && lineBuf.size() > 0) {
                        val lineText = String(lineBuf.toByteArray(), charset)
                            .trim('\r', '\n', '\uFEFF')
                            .trim()
                        if (lineText.isNotEmpty()) {
                            if (CHAPTER_HEADING_REGEX.matches(lineText)) {
                                matchedHeading = lineText
                            } else {
                                currentHasContent = true
                            }
                        }
                    } else {
                        currentHasContent = true
                    }

                    if (matchedHeading != null) {
                        if (currentHasContent || currentTitle != null) {
                            if (lineStartByte > currentStart) {
                                rawChapters.add(
                                    RawChapter(currentTitle, currentStart, lineStartByte, splitPoints)
                                )
                            }
                        }
                        currentTitle = matchedHeading
                        currentStart = lineStartByte
                        currentHasContent = true
                        splitPoints = ArrayList()
                        lastSplitMark = lineStartByte
                    } else if (lineEndByte - lastSplitMark >= SPLIT_SEGMENT_BYTES) {
                        splitPoints.add(lineEndByte)
                        lastSplitMark = lineEndByte
                    }
                }
                lineBuf.reset()
                lineTooLong = false
                lineStartByte = lineEndByte
            }

            BufferedInputStream(FileInputStream(file), STREAM_BUFFER_BYTES).use { input ->
                // Skip BOM
                var skipped = 0L
                while (skipped < bomBytes) {
                    val s = input.skip(bomBytes - skipped)
                    if (s <= 0L) break
                    skipped += s
                }

                val ioBuf = ByteArray(STREAM_BUFFER_BYTES)
                var pos = bomBytes.toLong()

                if (!isUtf16) {
                    // UTF-8 and GB18030: 0x0A ('\n') never appears inside multi-byte sequences
                    while (true) {
                        val read = input.read(ioBuf)
                        if (read <= 0) break
                        for (i in 0 until read) {
                            val b = ioBuf[i]
                            pos++
                            if (b == 0x0A.toByte()) {
                                onLineComplete(pos)
                            } else if (!lineTooLong) {
                                if (lineBuf.size() < MAX_HEADING_LINE_BYTES) {
                                    lineBuf.write(b.toInt() and 0xFF)
                                } else {
                                    lineTooLong = true
                                }
                            }
                        }
                    }
                } else {
                    // UTF-16LE (0x0A, 0x00) / UTF-16BE (0x00, 0x0A)
                    var hasPrev = false
                    var prevByte = 0
                    while (true) {
                        val read = input.read(ioBuf)
                        if (read <= 0) break
                        var i = 0
                        while (i < read) {
                            val cur = ioBuf[i].toInt() and 0xFF
                            i++
                            pos++
                            if (!hasPrev) {
                                prevByte = cur
                                hasPrev = true
                            } else {
                                val isLf = if (isUtf16Le) {
                                    prevByte == 0x0A && cur == 0x00
                                } else {
                                    prevByte == 0x00 && cur == 0x0A
                                }
                                hasPrev = false
                                if (isLf) {
                                    onLineComplete(pos)
                                } else if (!lineTooLong) {
                                    if (lineBuf.size() + 2 <= MAX_HEADING_LINE_BYTES) {
                                        lineBuf.write(prevByte)
                                        lineBuf.write(cur)
                                    } else {
                                        lineTooLong = true
                                    }
                                }
                            }
                        }
                    }
                }

                if (pos > lineStartByte) {
                    onLineComplete(pos)
                }
            }

            if (fileSize > currentStart) {
                rawChapters.add(RawChapter(currentTitle, currentStart, fileSize, splitPoints))
            }

            // Expand any chapter exceeding 40 KB into ~24 KB slices on newline boundaries
            val finalSlices = ArrayList<ChapterSlice>(rawChapters.size)
            var unnamedCounter = 1
            for (raw in rawChapters) {
                val span = raw.endByte - raw.startByte
                if (span <= 0L) continue

                if (span <= MAX_CHAPTER_BYTES) {
                    val label = raw.title ?: "第 ${unnamedCounter++} 节"
                    finalSlices.add(ChapterSlice(finalSlices.size, label, raw.startByte, raw.endByte))
                } else {
                    val subBounds = buildSubBounds(file, charset, raw)
                    val baseTitle = raw.title
                    for ((partIdx, pair) in subBounds.withIndex()) {
                        val label = when {
                            baseTitle != null && subBounds.size > 1 -> "$baseTitle (${partIdx + 1})"
                            baseTitle != null -> baseTitle
                            else -> "第 ${unnamedCounter++} 节"
                        }
                        finalSlices.add(ChapterSlice(finalSlices.size, label, pair.first, pair.second))
                    }
                }
            }

            return finalSlices
        }

        private fun buildSubBounds(
            file: File,
            charset: Charset,
            raw: RawChapter
        ): List<Pair<Long, Long>> {
            val segments = ArrayList<Pair<Long, Long>>()
            var segStart = raw.startByte
            for (point in raw.splitPoints) {
                if (point > segStart && point < raw.endByte) {
                    segments.add(segStart to point)
                    segStart = point
                }
            }
            if (segStart < raw.endByte) {
                segments.add(segStart to raw.endByte)
            }

            // Fallback if any segment still exceeds MAX_CHAPTER_BYTES (e.g., giant single line without newlines)
            val refined = ArrayList<Pair<Long, Long>>(segments.size)
            for ((s, e) in segments) {
                if (e - s <= MAX_CHAPTER_BYTES) {
                    refined.add(s to e)
                } else {
                    refined.addAll(splitLineWithoutNewlines(file, charset, s, e))
                }
            }
            return refined
        }

        private fun splitLineWithoutNewlines(
            file: File,
            charset: Charset,
            start: Long,
            end: Long
        ): List<Pair<Long, Long>> {
            val result = ArrayList<Pair<Long, Long>>()
            val isUtf16 = charset == Charsets.UTF_16LE || charset == Charsets.UTF_16BE
            val isUtf8 = charset == Charsets.UTF_8

            RandomAccessFile(file, "r").use { raf ->
                var cur = start
                while (cur < end) {
                    if (end - cur <= MAX_CHAPTER_BYTES) {
                        result.add(cur to end)
                        break
                    }
                    var cut = cur + SPLIT_SEGMENT_BYTES
                    if (isUtf16) {
                        // Align on 2-byte boundary relative to start
                        if ((cut - start) % 2L != 0L) cut++
                    } else if (isUtf8) {
                        // Avoid splitting in the middle of a UTF-8 multi-byte character
                        raf.seek(cut)
                        var guard = 0
                        while (cut < end && guard < 4) {
                            val b = raf.read()
                            if (b < 0 || (b and 0xC0) != 0x80) break
                            cut++
                            guard++
                        }
                    }
                    cut = cut.coerceAtMost(end)
                    if (cut <= cur) cut = minOf(cur + SPLIT_SEGMENT_BYTES, end)
                    result.add(cur to cut)
                    cur = cut
                }
            }
            return result
        }

        private fun buildSnippet(text: String, matchIdx: Int, matchLen: Int): String {
            val start = (matchIdx - 36).coerceAtLeast(0)
            val end = (matchIdx + matchLen + 60).coerceAtMost(text.length)
            val prefix = if (start > 0) "…" else ""
            val suffix = if (end < text.length) "…" else ""
            val core = text.substring(start, end).replace('\n', ' ').trim()
            return "$prefix$core$suffix"
        }
    }
}

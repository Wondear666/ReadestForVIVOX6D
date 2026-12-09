package com.wdr.readestx6d.engine

import android.graphics.Bitmap
import com.wdr.readestx6d.perf.BitmapPoolCache
import com.wdr.readestx6d.perf.Mt6752Executors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Lightweight FictionBook 2 (`.fb2`, `.fb2.zip`, `.fbz`) reading engine using Jsoup XML parser.
 * Supports embedded `<binary>` cover and inline images with pure-Kotlin Base64 decoding
 * (strictly API 21+ compatible).
 */
class Fb2Engine(private val file: File) : BookDocument {

    private data class ParsedFb2(
        val title: String,
        val author: String,
        val identifier: String?,
        val language: String?,
        val coverId: String?,
        val chapters: List<ChapterContent>,
        val binaries: Map<String, String>
    )

    @Volatile
    private var closed = false
    private var parsedChapters: List<ChapterContent>
    private var binaryMap: Map<String, String>

    override val format: BookFormat = BookFormat.FB2
    override val contentKind: ContentKind = ContentKind.REFLOWABLE_TEXT
    override val title: String
    override val author: String
    override val chapters: List<ChapterInfo>

    init {
        val parsed = parseFile(file, includeBody = true)
        title = parsed.title
        author = parsed.author
        parsedChapters = parsed.chapters
        binaryMap = parsed.binaries
        chapters = parsed.chapters.map { ch ->
            ChapterInfo(
                index = ch.chapterIndex,
                title = ch.title,
                href = "section:${ch.chapterIndex}"
            )
        }
    }

    override suspend fun loadChapter(chapterIndex: Int): ChapterContent =
        withContext(Mt6752Executors.ioDispatcher) {
            if (closed || chapterIndex !in parsedChapters.indices) {
                ChapterContent(chapterIndex, "", emptyList(), "")
            } else {
                parsedChapters[chapterIndex]
            }
        }

    override suspend fun loadImage(imageKey: String, reqWidth: Int, reqHeight: Int): Bitmap? =
        withContext(Mt6752Executors.ioDispatcher) {
            if (closed || imageKey.isBlank()) return@withContext null
            val cleanId = imageKey.trimStart('#')
            val safeW = reqWidth.coerceIn(64, MAX_IMAGE_DIM)
            val safeH = reqHeight.coerceIn(64, MAX_IMAGE_DIM)
            val cacheKey = "fb2:${file.absolutePath}:$cleanId:${safeW}x${safeH}"
            BitmapPoolCache.get(cacheKey)?.let { return@withContext it }

            val base64 = binaryMap[cleanId] ?: return@withContext null
            val bytes = decodeBase64(base64)
            if (bytes.isEmpty()) return@withContext null

            val bitmap = BitmapPoolCache.decodeSampledBytes(
                bytes = bytes,
                reqWidth = safeW,
                reqHeight = safeH,
                preferRgb565 = true
            )
            if (bitmap != null) {
                BitmapPoolCache.put(cacheKey, bitmap)
            }
            bitmap
        }

    override suspend fun search(query: String, maxResults: Int): List<SearchHit> =
        withContext(Mt6752Executors.ioDispatcher) {
            val trimmed = query.trim()
            if (closed || trimmed.isEmpty() || maxResults <= 0) return@withContext emptyList()

            val results = ArrayList<SearchHit>(minOf(maxResults, 32))
            for (ch in parsedChapters) {
                currentCoroutineContext().ensureActive()
                if (results.size >= maxResults) break

                val text = ch.plainText
                if (text.isEmpty()) continue
                var from = 0
                while (results.size < maxResults) {
                    val idx = text.indexOf(trimmed, startIndex = from, ignoreCase = true)
                    if (idx < 0) break
                    results.add(
                        SearchHit(
                            chapterIndex = ch.chapterIndex,
                            chapterTitle = ch.title,
                            charOffset = idx,
                            snippet = buildSnippet(text, idx, trimmed.length)
                        )
                    )
                    from = idx + trimmed.length
                }
            }
            results
        }

    override fun close() {
        closed = true
        parsedChapters = emptyList()
        binaryMap = emptyMap()
    }

    companion object {
        private const val MAX_IMAGE_DIM = 2048
        private const val IMAGE_PLACEHOLDER = "\uFFFC"

        fun extractMetadata(file: File): ParsedBookMetadata {
            val parsed = parseFile(file, includeBody = false)
            val coverBytes = parsed.coverId?.let { id ->
                parsed.binaries[id]?.let { b64 -> decodeBase64(b64).takeIf { it.isNotEmpty() } }
            }
            return ParsedBookMetadata(
                format = BookFormat.FB2,
                title = parsed.title,
                author = parsed.author,
                identifier = parsed.identifier,
                language = parsed.language,
                coverBytes = coverBytes
            )
        }

        private fun parseFile(file: File, includeBody: Boolean): ParsedFb2 {
            val doc = loadXmlDocument(file)
            val fallbackTitle = file.name
                .removeSuffix(".fb2.zip")
                .removeSuffix(".FB2.ZIP")
                .substringBeforeLast('.')
                .ifBlank { "未命名图书" }

            val titleInfo = doc.selectFirst("description > title-info") ?: doc.selectFirst("title-info")
            val bookTitle = titleInfo?.selectFirst("book-title")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: fallbackTitle

            val authors = titleInfo?.select("author")?.mapNotNull { authorEl ->
                val parts = listOf(
                    authorEl.selectFirst("first-name")?.text()?.trim(),
                    authorEl.selectFirst("middle-name")?.text()?.trim(),
                    authorEl.selectFirst("last-name")?.text()?.trim()
                ).filter { !it.isNullOrEmpty() }
                if (parts.isNotEmpty()) {
                    parts.joinToString(" ")
                } else {
                    authorEl.selectFirst("nickname")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                }
            }?.distinct().orEmpty()
            val authorStr = authors.joinToString(", ")

            val language = titleInfo?.selectFirst("lang")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val identifier = doc.selectFirst("description > document-info > id")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }

            val coverImageEl = titleInfo?.selectFirst("coverpage > image")
                ?: titleInfo?.selectFirst("coverpage image")
            val coverId = extractImageRef(coverImageEl)

            // Collect <binary id="..."> map
            val binaries = HashMap<String, String>()
            for (bin in doc.select("binary[id]")) {
                val id = bin.attr("id").trim()
                if (id.isNotEmpty() && (includeBody || id == coverId)) {
                    binaries[id] = bin.text()
                }
            }

            val chapters = if (includeBody) parseBodyChapters(doc) else emptyList()

            return ParsedFb2(
                title = bookTitle,
                author = authorStr,
                identifier = identifier,
                language = language,
                coverId = coverId,
                chapters = chapters,
                binaries = binaries
            )
        }

        private fun loadXmlDocument(file: File): Document {
            if (isZipFile(file)) {
                ZipFile(file).use { zf ->
                    val entries = zf.entries()
                    var fb2EntryName: String? = null
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        if (!e.isDirectory && e.name.endsWith(".fb2", ignoreCase = true)) {
                            fb2EntryName = e.name
                            break
                        }
                    }
                    val entry = fb2EntryName?.let { zf.getEntry(it) }
                        ?: throw IOException("No .fb2 entry found inside archive: ${file.name}")
                    return zf.getInputStream(entry).use { stream ->
                        Jsoup.parse(stream, null, "", Parser.xmlParser())
                    }
                }
            }
            return FileInputStream(file).use { stream ->
                Jsoup.parse(stream, null, "", Parser.xmlParser())
            }
        }

        private fun isZipFile(file: File): Boolean {
            val lower = file.name.lowercase(Locale.US)
            if (lower.endsWith(".zip") || lower.endsWith(".fbz")) return true
            if (file.length() < 4L) return false
            val header = ByteArray(4)
            return try {
                FileInputStream(file).use { it.read(header) == 4 } &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            } catch (_: IOException) {
                false
            }
        }

        private fun parseBodyChapters(doc: Document): List<ChapterContent> {
            val bodies = doc.select("FictionBook > body").ifEmpty { doc.select("body") }
            val rawSections = ArrayList<Element>()
            for (body in bodies) {
                val topSections = body.children().toList().filter { it.tagName().equals("section", ignoreCase = true) }
                if (topSections.isEmpty()) {
                    rawSections.add(body)
                } else {
                    for (sec in topSections) {
                        collectSections(sec, rawSections)
                    }
                }
            }

            val chapters = ArrayList<ChapterContent>(rawSections.size)
            for (section in rawSections) {
                val idx = chapters.size
                val content = buildSectionContent(idx, section)
                if (content.blocks.isNotEmpty()) {
                    chapters.add(content)
                }
            }
            return chapters
        }

        private fun collectSections(section: Element, out: MutableList<Element>) {
            val childSections = section.children().toList().filter { it.tagName().equals("section", ignoreCase = true) }
            val hasDirectParagraphs = section.children().any {
                val tag = it.tagName().lowercase(Locale.US)
                tag == "p" || tag == "poem" || tag == "cite" || tag == "image"
            }
            if (childSections.isNotEmpty() && !hasDirectParagraphs) {
                for (child in childSections) {
                    collectSections(child, out)
                }
            } else {
                out.add(section)
            }
        }

        private fun buildSectionContent(index: Int, section: Element): ChapterContent {
            val blocks = ArrayList<ContentBlock>(32)
            val plainBuilder = StringBuilder(2048)
            var titleText: String? = null

            fun appendText(text: String, create: (Int, Int) -> ContentBlock) {
                val cleaned = text.replace(Regex("\\s+"), " ").trim()
                if (cleaned.isEmpty()) return
                if (plainBuilder.isNotEmpty()) plainBuilder.append('\n')
                val start = plainBuilder.length
                plainBuilder.append(cleaned)
                val end = plainBuilder.length
                blocks.add(create(start, end))
            }

            fun appendImage(imageEl: Element) {
                val ref = extractImageRef(imageEl) ?: return
                if (plainBuilder.isNotEmpty()) plainBuilder.append('\n')
                val start = plainBuilder.length
                plainBuilder.append(IMAGE_PLACEHOLDER)
                val end = plainBuilder.length
                blocks.add(
                    ContentBlock.ImageBlock(
                        imageKey = ref,
                        altText = imageEl.attr("alt").trim(),
                        startOffset = start,
                        endOffset = end
                    )
                )
            }

            fun walk(el: Element) {
                for (child in el.children()) {
                    when (child.tagName().lowercase(Locale.US)) {
                        "title" -> {
                            val t = child.select("p").joinToString(" ") { it.text().trim() }
                                .ifBlank { child.text().trim() }
                            if (t.isNotEmpty()) {
                                if (titleText == null) titleText = t
                                appendText(t) { s, e -> ContentBlock.HeadingBlock(2, t, s, e) }
                            }
                        }
                        "subtitle" -> {
                            val t = child.text().trim()
                            if (t.isNotEmpty()) {
                                appendText(t) { s, e -> ContentBlock.HeadingBlock(3, t, s, e) }
                            }
                        }
                        "p" -> {
                            val inlineImages = child.select("image")
                            val t = child.text().trim()
                            if (t.isNotEmpty()) {
                                appendText(t) { s, e -> ContentBlock.ParagraphBlock(t, s, e) }
                            }
                            for (img in inlineImages) {
                                appendImage(img)
                            }
                        }
                        "v" -> {
                            val t = child.text().trim()
                            if (t.isNotEmpty()) {
                                appendText(t) { s, e ->
                                    ContentBlock.ParagraphBlock(t, s, e, isItalic = true)
                                }
                            }
                        }
                        "image" -> appendImage(child)
                        "epigraph", "cite", "poem", "stanza", "section", "annotation" -> walk(child)
                        "empty-line" -> Unit
                    }
                }
            }

            walk(section)

            val finalTitle = titleText ?: "第 ${index + 1} 章"
            return ChapterContent(
                chapterIndex = index,
                title = finalTitle,
                blocks = blocks,
                plainText = plainBuilder.toString()
            )
        }

        private fun extractImageRef(imageEl: Element?): String? {
            if (imageEl == null) return null
            val raw = imageEl.attr("l:href")
                .ifBlank { imageEl.attr("xlink:href") }
                .ifBlank { imageEl.attr("href") }
                .trim()
            if (raw.isEmpty()) return null
            return raw.trimStart('#')
        }

        /**
         * Pure-Kotlin RFC 4648 Base64 decoder (works on Android API 21+ and JVM unit tests).
         */
        internal fun decodeBase64(input: String): ByteArray {
            if (input.isEmpty()) return ByteArray(0)
            val out = ByteArrayOutputStream((input.length * 3) / 4)
            var acc = 0
            var bits = 0
            for (ch in input) {
                val v = when (ch) {
                    in 'A'..'Z' -> ch.code - 'A'.code
                    in 'a'..'z' -> ch.code - 'a'.code + 26
                    in '0'..'9' -> ch.code - '0'.code + 52
                    '+' -> 62
                    '/' -> 63
                    '=' -> break
                    else -> continue // Ignore whitespace/newlines
                }
                acc = (acc shl 6) or v
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((acc ushr bits) and 0xFF)
                }
            }
            return out.toByteArray()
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

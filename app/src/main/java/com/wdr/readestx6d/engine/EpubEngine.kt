package com.wdr.readestx6d.engine

import android.graphics.Bitmap
import com.wdr.readestx6d.perf.BitmapPoolCache
import com.wdr.readestx6d.perf.Mt6752Executors
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Streaming EPUB 2 / EPUB 3 reading engine backed directly by [ZipFile].
 * Never extracts the archive to disk; reads chapters and images strictly on demand.
 */
class EpubEngine(private val file: File) : BookDocument {

    private data class ManifestItem(
        val id: String,
        val href: String,
        val mediaType: String,
        val properties: String
    )

    private data class SpineEntry(
        val index: Int,
        val id: String,
        val href: String
    )

    private data class TocEntry(
        val href: String,
        val title: String,
        val level: Int
    )

    private val zipLock = Any()
    private val zipFile = ZipFile(file)
    @Volatile
    private var closed = false

    private val entryIndexLower: Map<String, String>
    private val spineEntries: List<SpineEntry>

    override val format: BookFormat = BookFormat.EPUB
    override val contentKind: ContentKind = ContentKind.REFLOWABLE_TEXT
    override val title: String
    override val author: String
    override val chapters: List<ChapterInfo>

    init {
        entryIndexLower = buildEntryIndex(zipFile)
        val parsed = parsePackage(zipFile, entryIndexLower, file.nameWithoutExtension)
        title = parsed.title
        author = parsed.author
        spineEntries = parsed.spine
        chapters = parsed.chapters
    }

    override suspend fun loadChapter(chapterIndex: Int): ChapterContent =
        withContext(Mt6752Executors.ioDispatcher) {
            if (closed || chapterIndex !in spineEntries.indices) {
                return@withContext ChapterContent(
                    chapterIndex = chapterIndex,
                    title = chapters.getOrNull(chapterIndex)?.title ?: "",
                    blocks = emptyList(),
                    plainText = ""
                )
            }

            val spineItem = spineEntries[chapterIndex]
            val chapterTitle = chapters.getOrNull(chapterIndex)?.title ?: "第 ${chapterIndex + 1} 章"
            val bytes = readEntryBytesLocked(spineItem.href)
                ?: return@withContext ChapterContent(chapterIndex, chapterTitle, emptyList(), "")

            val chapterDir = parentDir(spineItem.href)
            val doc = ByteArrayInputStream(bytes).use { stream ->
                Jsoup.parse(stream, null, "")
            }
            val body = doc.body() ?: doc

            val blocks = ArrayList<ContentBlock>(64)
            val plainBuilder = StringBuilder(bytes.size.coerceAtMost(32768))

            fun appendBlockText(text: String, create: (start: Int, end: Int) -> ContentBlock) {
                if (text.isEmpty()) return
                if (plainBuilder.isNotEmpty()) {
                    plainBuilder.append('\n')
                }
                val start = plainBuilder.length
                plainBuilder.append(text)
                val end = plainBuilder.length
                blocks.add(create(start, end))
            }

            fun appendImage(rawSrc: String, alt: String) {
                if (rawSrc.isBlank() || rawSrc.startsWith("data:", ignoreCase = true)) return
                val resolved = resolvePath(chapterDir, rawSrc)
                if (resolved.isEmpty()) return
                if (plainBuilder.isNotEmpty()) {
                    plainBuilder.append('\n')
                }
                val start = plainBuilder.length
                plainBuilder.append(IMAGE_PLACEHOLDER)
                val end = plainBuilder.length
                blocks.add(ContentBlock.ImageBlock(resolved, alt.trim(), start, end))
            }

            fun flushInlineText(
                inlineBuf: StringBuilder,
                italic: Boolean,
                bold: Boolean
            ) {
                val cleaned = normalizeInlineText(inlineBuf.toString())
                inlineBuf.setLength(0)
                if (cleaned.isNotEmpty()) {
                    appendBlockText(cleaned) { s, e ->
                        ContentBlock.ParagraphBlock(cleaned, s, e, isItalic = italic, isBold = bold)
                    }
                }
            }

            fun extractElementContent(el: Element) {
                val tag = el.tagName().lowercase(Locale.US)
                when {
                    tag in SKIP_TAGS -> return
                    tag == "img" -> {
                        val src = el.attr("src").ifBlank { el.attr("data-src") }
                        appendImage(src, el.attr("alt"))
                        return
                    }
                    tag == "image" -> {
                        val src = el.attr("xlink:href")
                            .ifBlank { el.attr("href") }
                            .ifBlank { el.attr("l:href") }
                        appendImage(src, el.attr("alt"))
                        return
                    }
                    tag == "svg" -> {
                        val images = el.select("image")
                        for (img in images) {
                            val src = img.attr("xlink:href")
                                .ifBlank { img.attr("href") }
                            appendImage(src, "")
                        }
                        return
                    }
                    tag in HEADING_TAGS -> {
                        val level = tag.substring(1).toIntOrNull()?.coerceIn(1, 6) ?: 2
                        val imgs = el.select("img, image")
                        val text = normalizeInlineText(el.text())
                        if (text.isNotEmpty()) {
                            appendBlockText(text) { s, e ->
                                ContentBlock.HeadingBlock(level, text, s, e)
                            }
                        }
                        for (img in imgs) {
                            val src = img.attr("src")
                                .ifBlank { img.attr("xlink:href") }
                                .ifBlank { img.attr("href") }
                            appendImage(src, img.attr("alt"))
                        }
                        return
                    }
                    tag in LEAF_BLOCK_TAGS -> {
                        // Emit inline text and any embedded images in exact child order
                        val inlineBuf = StringBuilder()
                        val isBoldBlock = tag == "dt" || tag == "th"
                        val isItalicBlock = tag == "figcaption"

                        fun walkInline(node: Node) {
                            when (node) {
                                is TextNode -> inlineBuf.append(node.text())
                                is Element -> {
                                    val childTag = node.tagName().lowercase(Locale.US)
                                    when {
                                        childTag in SKIP_TAGS -> Unit
                                        childTag == "br" -> inlineBuf.append('\n')
                                        childTag == "img" -> {
                                            flushInlineText(inlineBuf, isItalicBlock, isBoldBlock)
                                            appendImage(
                                                node.attr("src").ifBlank { node.attr("data-src") },
                                                node.attr("alt")
                                            )
                                        }
                                        childTag == "image" -> {
                                            flushInlineText(inlineBuf, isItalicBlock, isBoldBlock)
                                            appendImage(
                                                node.attr("xlink:href").ifBlank { node.attr("href") },
                                                node.attr("alt")
                                            )
                                        }
                                        childTag in BLOCK_CONTAINER_TAGS || childTag in HEADING_TAGS -> {
                                            flushInlineText(inlineBuf, isItalicBlock, isBoldBlock)
                                            extractElementContent(node)
                                        }
                                        else -> {
                                            for (grandChild in node.childNodes()) {
                                                walkInline(grandChild)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        for (child in el.childNodes()) {
                            walkInline(child)
                        }
                        val hasOnlyItalic = isItalicBlock ||
                            (el.children().size == 1 && el.children()[0].tagName().lowercase(Locale.US) in ITALIC_TAGS)
                        val hasOnlyBold = isBoldBlock ||
                            (el.children().size == 1 && el.children()[0].tagName().lowercase(Locale.US) in BOLD_TAGS)
                        flushInlineText(inlineBuf, hasOnlyItalic, hasOnlyBold)
                        return
                    }
                    else -> {
                        // Container element (div, section, body, blockquote, ul, ol, table, etc.)
                        val inlineBuf = StringBuilder()
                        for (child in el.childNodes()) {
                            when (child) {
                                is TextNode -> {
                                    if (!child.isBlank) {
                                        inlineBuf.append(child.text())
                                    }
                                }
                                is Element -> {
                                    val childTag = child.tagName().lowercase(Locale.US)
                                    if (childTag in INLINE_TAGS) {
                                        if (childTag == "br") {
                                            inlineBuf.append('\n')
                                        } else if (childTag == "img") {
                                            flushInlineText(inlineBuf, italic = false, bold = false)
                                            appendImage(
                                                child.attr("src").ifBlank { child.attr("data-src") },
                                                child.attr("alt")
                                            )
                                        } else if (child.selectFirst("img, image") != null) {
                                            flushInlineText(inlineBuf, italic = false, bold = false)
                                            extractElementContent(child)
                                        } else {
                                            inlineBuf.append(child.text())
                                        }
                                    } else {
                                        flushInlineText(inlineBuf, italic = false, bold = false)
                                        extractElementContent(child)
                                    }
                                }
                            }
                        }
                        flushInlineText(inlineBuf, italic = false, bold = false)
                    }
                }
            }

            extractElementContent(body)

            if (blocks.isEmpty()) {
                val fallback = normalizeInlineText(body.text())
                if (fallback.isNotEmpty()) {
                    appendBlockText(fallback) { s, e ->
                        ContentBlock.ParagraphBlock(fallback, s, e)
                    }
                }
            }

            ChapterContent(
                chapterIndex = chapterIndex,
                title = chapterTitle,
                blocks = blocks,
                plainText = plainBuilder.toString()
            )
        }

    override suspend fun loadImage(imageKey: String, reqWidth: Int, reqHeight: Int): Bitmap? =
        withContext(Mt6752Executors.ioDispatcher) {
            if (closed || imageKey.isBlank()) return@withContext null
            val safeW = reqWidth.coerceIn(64, MAX_IMAGE_DIM)
            val safeH = reqHeight.coerceIn(64, MAX_IMAGE_DIM)
            val cacheKey = "epub:${file.absolutePath}:$imageKey:${safeW}x${safeH}"
            BitmapPoolCache.get(cacheKey)?.let { return@withContext it }

            val decoded = synchronized(zipLock) {
                if (closed) return@synchronized null
                val entry = findZipEntry(zipFile, entryIndexLower, imageKey) ?: return@synchronized null
                BitmapPoolCache.decodeSampledStream(
                    openStream = {
                        if (closed) null else zipFile.getInputStream(entry)
                    },
                    reqWidth = safeW,
                    reqHeight = safeH,
                    preferRgb565 = true
                )
            }
            if (decoded != null) {
                BitmapPoolCache.put(cacheKey, decoded)
            }
            decoded
        }

    override suspend fun search(query: String, maxResults: Int): List<SearchHit> =
        withContext(Mt6752Executors.ioDispatcher) {
            val trimmed = query.trim()
            if (closed || trimmed.isEmpty() || maxResults <= 0) return@withContext emptyList()

            val results = ArrayList<SearchHit>(minOf(maxResults, 32))
            for (i in spineEntries.indices) {
                currentCoroutineContext().ensureActive()
                if (results.size >= maxResults) break

                val chapter = loadChapter(i)
                val text = chapter.plainText
                if (text.isEmpty()) continue

                var searchFrom = 0
                while (results.size < maxResults) {
                    val idx = text.indexOf(trimmed, startIndex = searchFrom, ignoreCase = true)
                    if (idx < 0) break
                    results.add(
                        SearchHit(
                            chapterIndex = i,
                            chapterTitle = chapter.title,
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
        synchronized(zipLock) {
            if (!closed) {
                closed = true
                try {
                    zipFile.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun readEntryBytesLocked(path: String): ByteArray? = synchronized(zipLock) {
        if (closed) return null
        val entry = findZipEntry(zipFile, entryIndexLower, path) ?: return null
        try {
            zipFile.getInputStream(entry).use { it.readBytes() }
        } catch (_: IOException) {
            null
        }
    }

    private data class ParsedPackage(
        val title: String,
        val author: String,
        val identifier: String?,
        val language: String?,
        val coverHref: String?,
        val spine: List<SpineEntry>,
        val chapters: List<ChapterInfo>
    )

    companion object {
        private const val IMAGE_PLACEHOLDER = "\uFFFC"
        private const val MAX_IMAGE_DIM = 2048
        private const val MAX_COVER_BYTES = 8 * 1024 * 1024

        private val SKIP_TAGS = setOf("script", "style", "head", "title", "meta", "link", "noscript")
        private val HEADING_TAGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
        private val LEAF_BLOCK_TAGS = setOf("p", "li", "dt", "dd", "pre", "figcaption", "th", "td")
        private val BLOCK_CONTAINER_TAGS = setOf(
            "div", "section", "article", "main", "aside", "header", "footer",
            "blockquote", "ul", "ol", "dl", "table", "tbody", "thead", "tr", "figure"
        )
        private val INLINE_TAGS = setOf(
            "span", "a", "em", "i", "strong", "b", "u", "s", "small", "sub", "sup",
            "code", "abbr", "cite", "q", "ruby", "rt", "rp", "mark", "br", "img"
        )
        private val ITALIC_TAGS = setOf("em", "i", "cite")
        private val BOLD_TAGS = setOf("strong", "b")

        fun extractMetadata(file: File): ParsedBookMetadata {
            ZipFile(file).use { zf ->
                val index = buildEntryIndex(zf)
                val parsed = parsePackage(zf, index, file.nameWithoutExtension)
                val coverBytes = parsed.coverHref?.let { href ->
                    val entry = findZipEntry(zf, index, href)
                    if (entry != null && entry.size <= MAX_COVER_BYTES) {
                        try {
                            zf.getInputStream(entry).use { it.readBytes() }
                        } catch (_: IOException) {
                            null
                        }
                    } else {
                        null
                    }
                }
                return ParsedBookMetadata(
                    format = BookFormat.EPUB,
                    title = parsed.title,
                    author = parsed.author,
                    identifier = parsed.identifier,
                    language = parsed.language,
                    coverBytes = coverBytes,
                    pageCount = parsed.spine.size.takeIf { it > 0 }
                )
            }
        }

        private fun buildEntryIndex(zipFile: ZipFile): Map<String, String> {
            val map = HashMap<String, String>(64)
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.isDirectory) {
                    val normalized = normalizeZipPath(entry.name)
                    map[normalized.lowercase(Locale.US)] = entry.name
                }
            }
            return map
        }

        private fun findZipEntry(
            zipFile: ZipFile,
            lowerIndex: Map<String, String>,
            rawPath: String
        ): ZipEntry? {
            val clean = stripFragment(rawPath).trimStart('/')
            if (clean.isEmpty()) return null

            zipFile.getEntry(clean)?.let { return it }

            val decoded = decodeUrlPath(clean)
            if (decoded != clean) {
                zipFile.getEntry(decoded)?.let { return it }
            }

            val normalized = normalizeZipPath(decoded)
            zipFile.getEntry(normalized)?.let { return it }

            val realName = lowerIndex[normalized.lowercase(Locale.US)]
                ?: lowerIndex[normalizeZipPath(clean).lowercase(Locale.US)]
            return realName?.let { zipFile.getEntry(it) }
        }

        private fun readEntryText(
            zipFile: ZipFile,
            lowerIndex: Map<String, String>,
            path: String
        ): String? {
            val entry = findZipEntry(zipFile, lowerIndex, path) ?: return null
            return try {
                zipFile.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
            } catch (_: IOException) {
                null
            }
        }

        private fun parsePackage(
            zipFile: ZipFile,
            lowerIndex: Map<String, String>,
            fallbackTitle: String
        ): ParsedPackage {
            val opfPath = findOpfPath(zipFile, lowerIndex)
            val opfXml = opfPath?.let { readEntryText(zipFile, lowerIndex, it) }
            if (opfPath == null || opfXml == null) {
                return ParsedPackage(
                    title = fallbackTitle.ifBlank { "未命名图书" },
                    author = "",
                    identifier = null,
                    language = null,
                    coverHref = null,
                    spine = emptyList(),
                    chapters = emptyList()
                )
            }

            val opfDir = parentDir(opfPath)
            val opfDoc = Jsoup.parse(opfXml, "", Parser.xmlParser())

            val metadataEl = opfDoc.selectFirst("metadata") ?: opfDoc
            val bookTitle = firstNonBlankText(metadataEl, "dc|title", "title")
                ?: fallbackTitle.ifBlank { "未命名图书" }

            val creators = metadataEl.select("dc|creator, creator")
                .map { it.text().trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            val bookAuthor = creators.joinToString(", ")

            val identifier = firstNonBlankText(metadataEl, "dc|identifier", "identifier")
            val language = firstNonBlankText(metadataEl, "dc|language", "language")

            // Parse manifest
            val manifest = LinkedHashMap<String, ManifestItem>()
            for (itemEl in opfDoc.select("manifest > item, item[id][href]")) {
                val id = itemEl.attr("id").trim()
                val href = itemEl.attr("href").trim()
                if (id.isEmpty() || href.isEmpty()) continue
                val resolved = resolvePath(opfDir, href)
                manifest[id] = ManifestItem(
                    id = id,
                    href = resolved,
                    mediaType = itemEl.attr("media-type").trim().lowercase(Locale.US),
                    properties = itemEl.attr("properties").trim()
                )
            }

            // Determine cover href
            val coverHref = resolveCoverHref(opfDoc, metadataEl, manifest, opfDir)

            // Parse spine
            val spineEl = opfDoc.selectFirst("spine")
            val spineList = ArrayList<SpineEntry>()
            val itemRefs = spineEl?.select("itemref") ?: opfDoc.select("itemref")
            for (ref in itemRefs) {
                val idref = ref.attr("idref").trim()
                val item = manifest[idref] ?: continue
                spineList.add(SpineEntry(spineList.size, item.id, item.href))
            }
            if (spineList.isEmpty()) {
                for (item in manifest.values) {
                    if (item.mediaType.contains("html") || item.href.endsWith(".xhtml", true) ||
                        item.href.endsWith(".html", true)
                    ) {
                        spineList.add(SpineEntry(spineList.size, item.id, item.href))
                    }
                }
            }

            // Parse TOC (EPUB 3 nav preferred, fallback to EPUB 2 NCX)
            val tocEntries = parseEpub3Nav(zipFile, lowerIndex, manifest)
                .ifEmpty { parseEpub2Ncx(zipFile, lowerIndex, manifest, spineEl?.attr("toc")) }

            // Map TOC titles onto spine indices
            val tocByHref = LinkedHashMap<String, TocEntry>()
            for (entry in tocEntries) {
                val key = entry.href.lowercase(Locale.US)
                if (!tocByHref.containsKey(key)) {
                    tocByHref[key] = entry
                }
            }

            val chapters = spineList.map { spineItem ->
                val matched = tocByHref[spineItem.href.lowercase(Locale.US)]
                val label = matched?.title?.takeIf { it.isNotBlank() }
                    ?: "第 ${spineItem.index + 1} 章"
                ChapterInfo(
                    index = spineItem.index,
                    title = label,
                    href = spineItem.href,
                    level = matched?.level ?: 0
                )
            }

            return ParsedPackage(
                title = bookTitle,
                author = bookAuthor,
                identifier = identifier,
                language = language,
                coverHref = coverHref,
                spine = spineList,
                chapters = chapters
            )
        }

        private fun findOpfPath(zipFile: ZipFile, lowerIndex: Map<String, String>): String? {
            val containerXml = readEntryText(zipFile, lowerIndex, "META-INF/container.xml")
            if (containerXml != null) {
                val doc = Jsoup.parse(containerXml, "", Parser.xmlParser())
                val rootfile = doc.selectFirst("rootfile[full-path]")
                val fullPath = rootfile?.attr("full-path")?.trim()
                if (!fullPath.isNullOrEmpty()) {
                    return normalizeZipPath(fullPath)
                }
            }
            // Fallback: find any .opf file in the archive
            return lowerIndex.values.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
        }

        private fun resolveCoverHref(
            opfDoc: org.jsoup.nodes.Document,
            metadataEl: Element,
            manifest: Map<String, ManifestItem>,
            opfDir: String
        ): String? {
            // 1. EPUB 3: properties="cover-image"
            manifest.values.firstOrNull { item ->
                item.properties.split(Regex("\\s+")).any { it.equals("cover-image", ignoreCase = true) }
            }?.let { return it.href }

            // 2. EPUB 2: <meta name="cover" content="coverId">
            for (meta in metadataEl.select("meta")) {
                if (meta.attr("name").equals("cover", ignoreCase = true)) {
                    val content = meta.attr("content").trim()
                    if (content.isNotEmpty()) {
                        manifest[content]?.let { return it.href }
                        val resolved = resolvePath(opfDir, content)
                        if (manifest.values.any { it.href.equals(resolved, ignoreCase = true) }) {
                            return resolved
                        }
                    }
                }
            }

            // 3. Manifest item with "cover" in id/href and image media type
            manifest.values.firstOrNull { item ->
                item.mediaType.startsWith("image/") &&
                    (item.id.contains("cover", ignoreCase = true) ||
                        item.href.contains("cover", ignoreCase = true))
            }?.let { return it.href }

            // 4. First raster image in manifest as last resort
            return opfDoc.select("manifest > item")
                .mapNotNull { manifest[it.attr("id")] }
                .firstOrNull { it.mediaType.startsWith("image/") && !it.mediaType.contains("svg") }
                ?.href
        }

        private fun parseEpub3Nav(
            zipFile: ZipFile,
            lowerIndex: Map<String, String>,
            manifest: Map<String, ManifestItem>
        ): List<TocEntry> {
            val navItem = manifest.values.firstOrNull { item ->
                item.properties.split(Regex("\\s+")).any { it.equals("nav", ignoreCase = true) }
            } ?: return emptyList()

            val navHtml = readEntryText(zipFile, lowerIndex, navItem.href) ?: return emptyList()
            val navDir = parentDir(navItem.href)
            val doc = Jsoup.parse(navHtml)

            val tocNav = doc.select("nav").firstOrNull { nav ->
                val epubType = nav.attr("epub:type").ifBlank { nav.attr("type") }
                epubType.contains("toc", ignoreCase = true)
            } ?: doc.selectFirst("nav") ?: return emptyList()

            val rootList = tocNav.selectFirst("ol, ul") ?: return emptyList()
            val out = ArrayList<TocEntry>()

            fun walkList(listEl: Element, level: Int) {
                for (li in listEl.children()) {
                    if (!li.tagName().equals("li", ignoreCase = true)) continue
                    val anchor = li.children().firstOrNull { it.tagName().equals("a", ignoreCase = true) }
                        ?: li.selectFirst("a")
                    if (anchor != null) {
                        val href = anchor.attr("href").trim()
                        val label = anchor.text().trim()
                        if (href.isNotEmpty() && label.isNotEmpty()) {
                            out.add(TocEntry(resolvePath(navDir, href), label, level))
                        }
                    }
                    val subList = li.children().firstOrNull {
                        it.tagName().equals("ol", ignoreCase = true) ||
                            it.tagName().equals("ul", ignoreCase = true)
                    }
                    if (subList != null) {
                        walkList(subList, level + 1)
                    }
                }
            }

            walkList(rootList, 0)
            return out
        }

        private fun parseEpub2Ncx(
            zipFile: ZipFile,
            lowerIndex: Map<String, String>,
            manifest: Map<String, ManifestItem>,
            spineTocId: String?
        ): List<TocEntry> {
            val ncxItem = spineTocId?.takeIf { it.isNotBlank() }?.let { manifest[it] }
                ?: manifest.values.firstOrNull {
                    it.mediaType == "application/x-dtbncx+xml" ||
                        it.href.endsWith(".ncx", ignoreCase = true)
                }
                ?: return emptyList()

            val ncxXml = readEntryText(zipFile, lowerIndex, ncxItem.href) ?: return emptyList()
            val ncxDir = parentDir(ncxItem.href)
            val doc = Jsoup.parse(ncxXml, "", Parser.xmlParser())
            val navMap = doc.selectFirst("navMap") ?: return emptyList()

            val out = ArrayList<TocEntry>()

            fun walkNavPoints(parent: Element, level: Int) {
                for (child in parent.children()) {
                    if (!child.tagName().equals("navPoint", ignoreCase = true)) continue
                    val label = child.selectFirst("navLabel > text")?.text()?.trim().orEmpty()
                    val src = child.selectFirst("content")?.attr("src")?.trim().orEmpty()
                    if (src.isNotEmpty() && label.isNotEmpty()) {
                        out.add(TocEntry(resolvePath(ncxDir, src), label, level))
                    }
                    walkNavPoints(child, level + 1)
                }
            }

            walkNavPoints(navMap, 0)
            return out
        }

        private fun firstNonBlankText(root: Element, vararg selectors: String): String? {
            for (sel in selectors) {
                val text = root.selectFirst(sel)?.text()?.trim()
                if (!text.isNullOrEmpty()) return text
            }
            return null
        }

        private fun parentDir(path: String): String {
            val idx = path.lastIndexOf('/')
            return if (idx >= 0) path.substring(0, idx + 1) else ""
        }

        private fun stripFragment(path: String): String {
            val hashIdx = path.indexOf('#')
            val withoutHash = if (hashIdx >= 0) path.substring(0, hashIdx) else path
            val queryIdx = withoutHash.indexOf('?')
            return if (queryIdx >= 0) withoutHash.substring(0, queryIdx) else withoutHash
        }

        private fun decodeUrlPath(path: String): String {
            return try {
                URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
            } catch (_: Throwable) {
                path
            }
        }

        internal fun resolvePath(baseDir: String, relativeHref: String): String {
            val clean = decodeUrlPath(stripFragment(relativeHref).trim())
            if (clean.isEmpty()) return ""
            val combined = if (clean.startsWith("/")) {
                clean.trimStart('/')
            } else {
                baseDir + clean
            }
            return normalizeZipPath(combined)
        }

        private fun normalizeZipPath(path: String): String {
            val parts = path.replace('\\', '/').split('/')
            val stack = ArrayList<String>(parts.size)
            for (part in parts) {
                when {
                    part.isEmpty() || part == "." -> continue
                    part == ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    else -> stack.add(part)
                }
            }
            return stack.joinToString("/")
        }

        private fun normalizeInlineText(raw: String): String {
            if (raw.isEmpty()) return ""
            val lines = raw.split('\n')
            val sb = StringBuilder(raw.length)
            for (line in lines) {
                val collapsed = line.replace(Regex("[ \\t\\r\\u00A0]+"), " ").trim()
                if (collapsed.isNotEmpty()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(collapsed)
                }
            }
            return sb.toString()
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

package com.wdr.readestx6d.engine

import android.graphics.Bitmap
import com.wdr.readestx6d.perf.BitmapPoolCache
import com.wdr.readestx6d.perf.Mt6752Executors
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Streaming CBZ / ZIP comic archive reading engine.
 * Reads image entries on demand from [ZipFile] sorted in natural numeric order
 * (`page2.jpg` before `page10.jpg`), decoded directly into RGB_565 bitmaps.
 */
class CbzEngine(private val file: File) : BookDocument {

    private val zipLock = Any()
    private val zipFile = ZipFile(file)
    @Volatile
    private var closed = false

    private val imageEntries: List<String> = listSortedImageEntries(zipFile)

    override val format: BookFormat = BookFormat.CBZ
    override val contentKind: ContentKind = ContentKind.FIXED_IMAGE_PAGES
    override val title: String = file.nameWithoutExtension.ifBlank { "未命名漫画" }
    override val author: String = ""
    override val chapters: List<ChapterInfo> = imageEntries.mapIndexed { idx, _ ->
        ChapterInfo(
            index = idx,
            title = "第 ${idx + 1} 页",
            href = "page:$idx"
        )
    }

    override suspend fun loadChapter(chapterIndex: Int): ChapterContent =
        withContext(Mt6752Executors.ioDispatcher) {
            if (chapterIndex !in imageEntries.indices) {
                return@withContext ChapterContent(chapterIndex, "", emptyList(), "")
            }
            val label = "第 ${chapterIndex + 1} 页"
            ChapterContent(
                chapterIndex = chapterIndex,
                title = label,
                blocks = listOf(
                    ContentBlock.ImageBlock(
                        imageKey = "page:$chapterIndex",
                        altText = imageEntries[chapterIndex],
                        startOffset = 0,
                        endOffset = 1
                    )
                ),
                plainText = "\uFFFC"
            )
        }

    override suspend fun loadImage(imageKey: String, reqWidth: Int, reqHeight: Int): Bitmap? =
        withContext(Mt6752Executors.ioDispatcher) {
            if (closed) return@withContext null
            val entryName = resolveEntryName(imageKey) ?: return@withContext null
            val safeW = reqWidth.coerceIn(64, MAX_IMAGE_DIM)
            val safeH = reqHeight.coerceIn(64, MAX_IMAGE_DIM)
            val cacheKey = "cbz:${file.absolutePath}:$entryName:${safeW}x${safeH}"
            BitmapPoolCache.get(cacheKey)?.let { return@withContext it }

            val decoded = synchronized(zipLock) {
                if (closed) return@synchronized null
                val entry = zipFile.getEntry(entryName) ?: return@synchronized null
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

    override suspend fun search(query: String, maxResults: Int): List<SearchHit> = emptyList()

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

    private fun resolveEntryName(imageKey: String): String? {
        if (imageKey.startsWith("page:")) {
            val idx = imageKey.substring(5).toIntOrNull() ?: return null
            return imageEntries.getOrNull(idx)
        }
        return imageKey.takeIf { it.isNotBlank() }
    }

    companion object {
        private const val MAX_IMAGE_DIM = 2048
        private const val COVER_WIDTH_PX = 260
        private const val COVER_HEIGHT_PX = 390
        private const val MAX_RAW_COVER_FALLBACK = 512 * 1024

        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

        internal val NATURAL_ORDER_COMPARATOR = Comparator<String> { a, b ->
            compareNatural(a, b)
        }

        fun extractMetadata(file: File): ParsedBookMetadata {
            var pageCount: Int? = null
            var coverBytes: ByteArray? = null

            try {
                ZipFile(file).use { zf ->
                    val sorted = listSortedImageEntries(zf)
                    pageCount = sorted.size
                    val firstName = sorted.firstOrNull()
                    if (firstName != null) {
                        val entry = zf.getEntry(firstName)
                        if (entry != null) {
                            val bmp = try {
                                BitmapPoolCache.decodeSampledStream(
                                    openStream = { zf.getInputStream(entry) },
                                    reqWidth = COVER_WIDTH_PX,
                                    reqHeight = COVER_HEIGHT_PX,
                                    preferRgb565 = true
                                )
                            } catch (_: Throwable) {
                                null
                            }
                            if (bmp != null) {
                                try {
                                    val baos = ByteArrayOutputStream(16 * 1024)
                                    if (bmp.compress(Bitmap.CompressFormat.PNG, 90, baos)) {
                                        coverBytes = baos.toByteArray()
                                    }
                                } finally {
                                    bmp.recycle()
                                }
                            } else if (entry.size in 1..MAX_RAW_COVER_FALLBACK) {
                                coverBytes = zf.getInputStream(entry).use { it.readBytes() }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            return ParsedBookMetadata(
                format = BookFormat.CBZ,
                title = file.nameWithoutExtension.ifBlank { "未命名漫画" },
                author = "",
                coverBytes = coverBytes,
                pageCount = pageCount
            )
        }

        private fun listSortedImageEntries(zipFile: ZipFile): List<String> {
            val list = ArrayList<String>(64)
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (isIgnoredEntry(name)) continue
                val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext in IMAGE_EXTENSIONS) {
                    list.add(name)
                }
            }
            list.sortWith(NATURAL_ORDER_COMPARATOR)
            return list
        }

        private fun isIgnoredEntry(name: String): Boolean {
            val normalized = name.replace('\\', '/')
            if (normalized.startsWith("__MACOSX/") || normalized.contains("/__MACOSX/")) return true
            val baseName = normalized.substringAfterLast('/')
            return baseName.startsWith("._") || baseName.startsWith(".")
        }

        /**
         * Natural numeric comparator: `page2.jpg` < `page10.jpg`, `01.png` < `02.png`.
         */
        internal fun compareNatural(a: String, b: String): Int {
            var ia = 0
            var ib = 0
            val lenA = a.length
            val lenB = b.length

            while (ia < lenA && ib < lenB) {
                val ca = a[ia]
                val cb = b[ib]

                if (ca.isDigit() && cb.isDigit()) {
                    // Skip leading zeros while tracking count for tie-breaking
                    var za = ia
                    while (za < lenA && a[za] == '0') za++
                    var zb = ib
                    while (zb < lenB && b[zb] == '0') zb++

                    var endA = za
                    while (endA < lenA && a[endA].isDigit()) endA++
                    var endB = zb
                    while (endB < lenB && b[endB].isDigit()) endB++

                    val sigLenA = endA - za
                    val sigLenB = endB - zb
                    if (sigLenA != sigLenB) {
                        return sigLenA.compareTo(sigLenB)
                    }
                    for (k in 0 until sigLenA) {
                        val diff = a[za + k].compareTo(b[zb + k])
                        if (diff != 0) return diff
                    }
                    // Numeric values equal; shorter raw digit run comes first (e.g. "2" vs "02")
                    val rawLenA = endA - ia
                    val rawLenB = endB - ib
                    if (rawLenA != rawLenB) {
                        return rawLenA.compareTo(rawLenB)
                    }
                    ia = endA
                    ib = endB
                } else {
                    val la = ca.lowercaseChar()
                    val lb = cb.lowercaseChar()
                    if (la != lb) return la.compareTo(lb)
                    ia++
                    ib++
                }
            }

            if (ia < lenA || ib < lenB) {
                return (lenA - ia).compareTo(lenB - ib)
            }
            return a.compareTo(b)
        }
    }
}

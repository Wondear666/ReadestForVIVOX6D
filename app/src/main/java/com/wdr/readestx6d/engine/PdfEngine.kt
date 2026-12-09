package com.wdr.readestx6d.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.wdr.readestx6d.perf.BitmapPoolCache
import com.wdr.readestx6d.perf.Mt6752Executors
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Native PDF reading engine backed by Android 5.0+ framework [PdfRenderer] (API 21+).
 * Zero third-party native PDF binary bloat; renders pages on demand with Mali-T760 MP2
 * texture dimension caps and RGB_565 caching.
 */
class PdfEngine(private val file: File) : BookDocument {

    private val rendererLock = Any()
    private val pfd: ParcelFileDescriptor =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer: PdfRenderer = try {
        PdfRenderer(pfd)
    } catch (t: Throwable) {
        try {
            pfd.close()
        } catch (_: IOException) {
        }
        throw t
    }

    @Volatile
    private var closed = false

    val pageCount: Int = renderer.pageCount

    override val format: BookFormat = BookFormat.PDF
    override val contentKind: ContentKind = ContentKind.FIXED_IMAGE_PAGES
    override val title: String = file.nameWithoutExtension.ifBlank { "未命名 PDF" }
    override val author: String = ""
    override val chapters: List<ChapterInfo> = (0 until pageCount).map { idx ->
        ChapterInfo(
            index = idx,
            title = "第 ${idx + 1} 页",
            href = "page:$idx"
        )
    }

    override suspend fun loadChapter(chapterIndex: Int): ChapterContent =
        withContext(Mt6752Executors.ioDispatcher) {
            if (chapterIndex !in 0 until pageCount) {
                return@withContext ChapterContent(chapterIndex, "", emptyList(), "")
            }
            val label = "第 ${chapterIndex + 1} 页"
            ChapterContent(
                chapterIndex = chapterIndex,
                title = label,
                blocks = listOf(
                    ContentBlock.ImageBlock(
                        imageKey = "page:$chapterIndex",
                        altText = label,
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
            val pageIndex = parsePageIndex(imageKey) ?: return@withContext null
            if (pageIndex !in 0 until pageCount) return@withContext null

            val targetMaxW = reqWidth.coerceIn(64, MAX_TEXTURE_DIM)
            val targetMaxH = if (reqHeight > 0) reqHeight.coerceIn(64, MAX_TEXTURE_DIM) else MAX_TEXTURE_DIM
            val cacheKey = "pdf:${file.absolutePath}:$pageIndex:${targetMaxW}x${targetMaxH}"
            BitmapPoolCache.get(cacheKey)?.let { return@withContext it }

            val rendered = synchronized(rendererLock) {
                if (closed) return@synchronized null
                renderPageLocked(renderer, pageIndex, targetMaxW, targetMaxH, convertToRgb565 = true)
            }
            if (rendered != null) {
                BitmapPoolCache.put(cacheKey, rendered)
            }
            rendered
        }

    override suspend fun search(query: String, maxResults: Int): List<SearchHit> = emptyList()

    override fun close() {
        synchronized(rendererLock) {
            if (!closed) {
                closed = true
                try {
                    renderer.close()
                } catch (_: Throwable) {
                }
                try {
                    pfd.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    companion object {
        private const val MAX_TEXTURE_DIM = 2048
        private const val COVER_WIDTH_PX = 260
        private const val COVER_MAX_HEIGHT_PX = 420

        private fun parsePageIndex(imageKey: String): Int? {
            return if (imageKey.startsWith("page:")) {
                imageKey.substring(5).toIntOrNull()
            } else {
                imageKey.toIntOrNull()
            }
        }

        private fun computeTargetSize(
            pageWidth: Int,
            pageHeight: Int,
            maxWidth: Int,
            maxHeight: Int
        ): Pair<Int, Int> {
            val safePageW = pageWidth.coerceAtLeast(1)
            val safePageH = pageHeight.coerceAtLeast(1)
            var scale = maxWidth.toFloat() / safePageW.toFloat()
            if (safePageH * scale > maxHeight) {
                scale = maxHeight.toFloat() / safePageH.toFloat()
            }
            val outW = (safePageW * scale).toInt().coerceIn(1, MAX_TEXTURE_DIM)
            val outH = (safePageH * scale).toInt().coerceIn(1, MAX_TEXTURE_DIM)
            return outW to outH
        }

        private fun renderPageLocked(
            renderer: PdfRenderer,
            pageIndex: Int,
            maxWidth: Int,
            maxHeight: Int,
            convertToRgb565: Boolean
        ): Bitmap? {
            var page: PdfRenderer.Page? = null
            var argbBitmap: Bitmap? = null
            return try {
                page = renderer.openPage(pageIndex)
                val (outW, outH) = computeTargetSize(page.width, page.height, maxWidth, maxHeight)
                // Android PdfRenderer requires ARGB_8888 destination bitmap
                argbBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                Canvas(argbBitmap).drawColor(Color.WHITE)
                page.render(argbBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                if (convertToRgb565) {
                    try {
                        val rgb565 = argbBitmap.copy(Bitmap.Config.RGB_565, false)
                        if (rgb565 != null) {
                            argbBitmap.recycle()
                            argbBitmap = null
                            rgb565
                        } else {
                            argbBitmap
                        }
                    } catch (_: OutOfMemoryError) {
                        BitmapPoolCache.trimHalf()
                        argbBitmap
                    }
                } else {
                    argbBitmap
                }
            } catch (_: OutOfMemoryError) {
                BitmapPoolCache.clearAll()
                argbBitmap?.recycle()
                null
            } catch (_: Throwable) {
                argbBitmap?.recycle()
                null
            } finally {
                try {
                    page?.close()
                } catch (_: Throwable) {
                }
            }
        }

        fun extractMetadata(file: File): ParsedBookMetadata {
            var pfd: ParcelFileDescriptor? = null
            var renderer: PdfRenderer? = null
            var pageCount: Int? = null
            var coverBytes: ByteArray? = null
            try {
                pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                renderer = PdfRenderer(pfd)
                pageCount = renderer.pageCount
                if (pageCount > 0) {
                    val thumb = renderPageLocked(
                        renderer = renderer,
                        pageIndex = 0,
                        maxWidth = COVER_WIDTH_PX,
                        maxHeight = COVER_MAX_HEIGHT_PX,
                        convertToRgb565 = true
                    )
                    if (thumb != null) {
                        try {
                            val baos = ByteArrayOutputStream(16 * 1024)
                            if (thumb.compress(Bitmap.CompressFormat.PNG, 90, baos)) {
                                coverBytes = baos.toByteArray()
                            }
                        } finally {
                            thumb.recycle()
                        }
                    }
                }
            } catch (_: Throwable) {
                // Gracefully return filename metadata if PDF is corrupted or unrenderable
            } finally {
                try {
                    renderer?.close()
                } catch (_: Throwable) {
                }
                try {
                    pfd?.close()
                } catch (_: IOException) {
                }
            }

            return ParsedBookMetadata(
                format = BookFormat.PDF,
                title = file.nameWithoutExtension.ifBlank { "未命名 PDF" },
                author = "",
                coverBytes = coverBytes,
                pageCount = pageCount
            )
        }
    }
}

package com.wdr.readestx6d.reader

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.BatteryManager
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.wdr.readestx6d.data.ReaderTheme
import com.wdr.readestx6d.data.entity.BookNoteEntity
import com.wdr.readestx6d.ui.M3eMotion
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Flat, zero-overdraw native Canvas page view optimized for Vivo X6D (MT6752 + Mali-T760 MP2).
 *
 * Key GPU optimizations:
 * 1. Renders reflowable pages into reusable RGB_565 offscreen bitmaps (50% less texture bandwidth).
 * 2. During horizontal drag/swipe, blits cached RGB_565 current + adjacent pages at 60 FPS with
 *    zero StaticLayout allocations on UI frames.
 * 3. Supports fixed-image pages (PDF / CBZ) with smooth 1x <-> 2x double-tap zoom & pan.
 */
class BookPageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onNextPageRequested: (() -> Unit)? = null
    var onPrevPageRequested: (() -> Unit)? = null
    var onDragNextCompleted: (() -> Unit)? = null
    var onDragPrevCompleted: (() -> Unit)? = null
    var onCenterTap: (() -> Unit)? = null
    var onTextLongPressed: ((startOffset: Int, endOffset: Int, selectedText: String) -> Unit)? = null
    var onImageNeeded: ((imageKey: String, reqWidth: Int, reqHeight: Int) -> Unit)? = null
    var onViewportChanged: ((width: Int, height: Int) -> Unit)? = null

    /**
     * Controls Material 3 Expressive motion & offscreen RGB_565 page-turn caching.
     * Turning this off immediately frees ~4-8 MB of offscreen bitmaps and draws directly onto canvas.
     */
    var motionEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                cancelSlideAnimation(commitPending = false)
                dragOffsetX = 0f
                zeroMotionDragDx = 0f
                isDragging = false
                recycleOffscreenCaches()
                invalidate()
            }
        }

    private var theme: ReaderTheme = ReaderTheme.SEPIA
    private var metrics: PageMetrics? = null
    private var chapterTitle: String = ""
    private var footerProgressText: String = ""

    // Reflowable pages
    private var currentPage: RenderedPage? = null
    private var prevPage: RenderedPage? = null
    private var nextPage: RenderedPage? = null
    private var chapterNotes: List<BookNoteEntity> = emptyList()
    private val loadedImages = HashMap<String, Bitmap>()

    // Fixed-image mode (PDF / CBZ)
    private var fixedMode: Boolean = false
    private var fixedBitmap: Bitmap? = null
    private var fixedPrevBitmap: Bitmap? = null
    private var fixedNextBitmap: Bitmap? = null
    private var zoomScale: Float = 1f
    private var panX: Float = 0f
    private var panY: Float = 0f

    // RGB_565 offscreen page caches (Mali-T760 MP2 friendly)
    private var currentCacheBitmap: Bitmap? = null
    private var adjacentCacheBitmap: Bitmap? = null
    private var currentCacheDirty: Boolean = true
    private var cachedAdjacentDirection: Int = 0 // -1 = prev, 1 = next, 0 = none

    // Paints (reused, zero per-frame allocations)
    private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val headingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val chromePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * resources.displayMetrics.scaledDensity
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val placeholderStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * resources.displayMetrics.density
    }
    private val edgeDividerPaint = Paint().apply {
        color = 0x2C000000
    }
    private val dimOverlayPaint = Paint().apply {
        color = 0xFF000000.toInt()
    }
    private val pageFillPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private val dstRectF = RectF()
    private val drawMatrix = Matrix()

    // Touch & drag state
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false
    private var isPanningZoom = false
    private var dragOffsetX = 0f
    private var zeroMotionDragDx = 0f
    private var slideAnimator: ValueAnimator? = null
    private var pendingSlideComplete: (() -> Unit)? = null

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var cachedBatteryPct: Int = -1
    private var lastBatteryCheckMs: Long = 0L

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (isDragging) return false
            val w = width.toFloat().coerceAtLeast(1f)
            when {
                e.x < w * 0.30f -> onPrevPageRequested?.invoke()
                e.x > w * 0.70f -> onNextPageRequested?.invoke()
                else -> onCenterTap?.invoke()
            }
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!fixedMode || fixedBitmap == null) return false
            if (zoomScale > 1.05f) {
                zoomScale = 1f
                panX = 0f
                panY = 0f
            } else {
                zoomScale = 2.0f
                // Center zoom around tap point
                panX = (width * 0.5f - e.x) * (zoomScale - 1f)
                panY = (height * 0.5f - e.y) * (zoomScale - 1f)
                clampPan()
            }
            invalidate()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (fixedMode || isDragging) return
            val page = currentPage ?: return
            val m = metrics ?: return
            val contentY = e.y - m.paddingTop
            val hit = page.elements
                .filter { !it.text.isNullOrBlank() }
                .firstOrNull { contentY >= it.topY - 12f && contentY <= it.topY + it.height + 12f }
                ?: page.elements
                    .filter { !it.text.isNullOrBlank() }
                    .minByOrNull { abs((it.topY + it.height * 0.5f) - contentY) }
                ?: return

            val selected = hit.text?.toString()?.trim().orEmpty()
            if (selected.isNotEmpty()) {
                onTextLongPressed?.invoke(hit.startOffset, hit.endOffset, selected)
            }
        }
    })

    fun applyTheme(newTheme: ReaderTheme) {
        if (theme != newTheme) {
            theme = newTheme
            invalidatePageCaches()
            invalidate()
        }
    }

    fun setReflowableContent(
        page: RenderedPage?,
        prev: RenderedPage?,
        next: RenderedPage?,
        pageMetrics: PageMetrics,
        title: String,
        progressLabel: String,
        notes: List<BookNoteEntity>
    ) {
        fixedMode = false
        fixedBitmap = null
        fixedPrevBitmap = null
        fixedNextBitmap = null
        zoomScale = 1f
        panX = 0f
        panY = 0f

        currentPage = page
        prevPage = prev
        nextPage = next
        metrics = pageMetrics
        chapterTitle = title
        footerProgressText = progressLabel
        chapterNotes = notes

        invalidatePageCaches()
        invalidate()
    }

    fun setFixedPageBitmap(
        bitmap: Bitmap?,
        prevBmp: Bitmap?,
        nextBmp: Bitmap?,
        title: String,
        progressLabel: String
    ) {
        fixedMode = true
        currentPage = null
        prevPage = null
        nextPage = null
        fixedBitmap = bitmap
        fixedPrevBitmap = prevBmp
        fixedNextBitmap = nextBmp
        chapterTitle = title
        footerProgressText = progressLabel
        zoomScale = 1f
        panX = 0f
        panY = 0f
        invalidate()
    }

    fun updateNotes(notes: List<BookNoteEntity>) {
        chapterNotes = notes
        invalidatePageCaches()
        invalidate()
    }

    fun onImageLoaded(imageKey: String, bitmap: Bitmap) {
        if (!bitmap.isRecycled) {
            loadedImages[imageKey] = bitmap
            invalidatePageCaches()
            invalidate()
        }
    }

    fun clearLoadedImages() {
        loadedImages.clear()
        invalidatePageCaches()
    }

    private fun invalidatePageCaches() {
        currentCacheDirty = true
        cachedAdjacentDirection = 0
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            recycleOffscreenCaches()
            invalidatePageCaches()
            if (w > 0 && h > 0) {
                onViewportChanged?.invoke(w, h)
            }
        }
    }

    fun releaseOffscreenCachesForBackground() {
        cancelSlideAnimation(commitPending = false)
        recycleOffscreenCaches()
    }

    override fun onDetachedFromWindow() {
        cancelSlideAnimation(commitPending = false)
        recycleOffscreenCaches()
        loadedImages.clear()
        super.onDetachedFromWindow()
    }

    private fun recycleOffscreenCaches() {
        currentCacheBitmap?.let { if (!it.isRecycled) it.recycle() }
        currentCacheBitmap = null
        adjacentCacheBitmap?.let { if (!it.isRecycled) it.recycle() }
        adjacentCacheBitmap = null
        currentCacheDirty = true
        cachedAdjacentDirection = 0
    }

    private fun ensureOffscreenBitmap(existing: Bitmap?): Bitmap? {
        if (width <= 0 || height <= 0) return null
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            return existing
        }
        existing?.let { if (!it.isRecycled) it.recycle() }
        return try {
            Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return

        if (fixedMode) {
            drawFixedMode(canvas)
            return
        }

        val page = currentPage
        val m = metrics
        if (page == null || m == null) {
            canvas.drawColor(theme.bgColor)
            return
        }

        // Zero-Motion Ultra-Performance Mode: draw directly onto canvas with ZERO offscreen bitmaps
        if (!motionEnabled) {
            renderReflowablePageToCanvas(canvas, page, m, footerProgressText)
            return
        }

        // Render current page into RGB_565 offscreen cache if dirty
        if (currentCacheDirty || currentCacheBitmap == null || currentCacheBitmap!!.isRecycled) {
            currentCacheBitmap = ensureOffscreenBitmap(currentCacheBitmap)
            val bmp = currentCacheBitmap
            if (bmp != null) {
                val offCanvas = Canvas(bmp)
                renderReflowablePageToCanvas(offCanvas, page, m, footerProgressText)
                currentCacheDirty = false
            } else {
                // OOM fallback: render directly without cache
                renderReflowablePageToCanvas(canvas, page, m, footerProgressText)
                return
            }
        }

        val curBmp = currentCacheBitmap ?: return
        if (dragOffsetX == 0f) {
            canvas.drawBitmap(curBmp, 0f, 0f, null)
            return
        }

        val w = width.toFloat().coerceAtLeast(1f)
        // Smooth 60 FPS GPU-friendly RGB_565 horizontal swipe blitting with M3E depth touch
        if (dragOffsetX < 0f && nextPage != null) {
            if (cachedAdjacentDirection != 1) {
                adjacentCacheBitmap = ensureOffscreenBitmap(adjacentCacheBitmap)
                adjacentCacheBitmap?.let { adj ->
                    val adjLabel = "${nextPage!!.pageIndexInChapter + 1}/${nextPage!!.totalPagesInChapter}"
                    renderReflowablePageToCanvas(Canvas(adj), nextPage!!, m, adjLabel)
                    cachedAdjacentDirection = 1
                }
            }
            val progress = (abs(dragOffsetX) / w).coerceIn(0f, 1f)
            val underScale = UNDERLAY_MIN_SCALE + (1f - UNDERLAY_MIN_SCALE) * progress
            val dimAlpha = ((1f - progress) * MAX_DIM_ALPHA).toInt().coerceIn(0, MAX_DIM_ALPHA)
            val adj = adjacentCacheBitmap
            if (adj != null && !adj.isRecycled) {
                drawReflowableUnderlay(canvas, adj, underScale, dimAlpha)
            } else {
                canvas.drawColor(theme.bgColor)
            }
            canvas.drawBitmap(curBmp, dragOffsetX, 0f, null)
            drawEdgeDivider(canvas, w + dragOffsetX, progress)
        } else if (dragOffsetX > 0f && prevPage != null) {
            if (cachedAdjacentDirection != -1) {
                adjacentCacheBitmap = ensureOffscreenBitmap(adjacentCacheBitmap)
                adjacentCacheBitmap?.let { adj ->
                    val adjLabel = "${prevPage!!.pageIndexInChapter + 1}/${prevPage!!.totalPagesInChapter}"
                    renderReflowablePageToCanvas(Canvas(adj), prevPage!!, m, adjLabel)
                    cachedAdjacentDirection = -1
                }
            }
            val progress = (abs(dragOffsetX) / w).coerceIn(0f, 1f)
            val underScale = 1f - (1f - UNDERLAY_MIN_SCALE) * progress
            val dimAlpha = (progress * MAX_DIM_ALPHA).toInt().coerceIn(0, MAX_DIM_ALPHA)
            drawReflowableUnderlay(canvas, curBmp, underScale, dimAlpha)
            adjacentCacheBitmap?.takeIf { !it.isRecycled }?.let { adj ->
                val x = dragOffsetX - w
                canvas.drawBitmap(adj, x, 0f, null)
                drawEdgeDivider(canvas, dragOffsetX, 1f - progress)
            }
        } else {
            canvas.drawColor(theme.bgColor)
            canvas.drawBitmap(curBmp, dragOffsetX * 0.25f, 0f, null)
        }
    }

    private fun drawReflowableUnderlay(canvas: Canvas, bitmap: Bitmap, scale: Float, dimAlpha: Int) {
        canvas.drawColor(theme.bgColor)
        canvas.save()
        canvas.scale(scale, scale, width * 0.5f, height * 0.5f)
        canvas.drawBitmap(bitmap, 0f, 0f, bitmapPaint)
        canvas.restore()
        if (dimAlpha > 0) {
            dimOverlayPaint.color = 0xFF000000.toInt()
            dimOverlayPaint.alpha = dimAlpha
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimOverlayPaint)
        }
    }

    private fun drawEdgeDivider(canvas: Canvas, edgeX: Float, progress: Float) {
        val dividerWidth = 4f * resources.displayMetrics.density
        val alpha = ((1f - progress * 0.55f).coerceIn(0.2f, 1f) * 44f).toInt()
        edgeDividerPaint.color = 0xFF000000.toInt()
        edgeDividerPaint.alpha = alpha
        canvas.drawRect(edgeX, 0f, edgeX + dividerWidth, height.toFloat(), edgeDividerPaint)
    }

    private fun renderReflowablePageToCanvas(
        canvas: Canvas,
        page: RenderedPage,
        m: PageMetrics,
        progressLabel: String
    ) {
        // Single opaque background fill (zero overdraw)
        canvas.drawColor(theme.bgColor)

        val contentWidth = (m.widthPx - m.paddingLeft - m.paddingRight).coerceAtLeast(100)

        bodyPaint.color = theme.textColor
        bodyPaint.textSize = m.textSizePx
        bodyPaint.typeface = m.typeface

        headingPaint.color = theme.textColor
        headingPaint.typeface = Typeface.create(m.typeface, Typeface.BOLD)

        // Header: chapter title
        chromePaint.color = theme.secondaryTextColor
        chromePaint.textAlign = Paint.Align.LEFT
        if (chapterTitle.isNotEmpty()) {
            val ellipsized = TextUtils.ellipsize(
                chapterTitle,
                chromePaint,
                contentWidth.toFloat(),
                TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(ellipsized, m.paddingLeft.toFloat(), m.paddingTop * 0.62f, chromePaint)
        }

        // Page elements
        for (el in page.elements) {
            val topY = m.paddingTop + el.topY
            if (el.imageKey != null) {
                drawInlineImage(canvas, el, m.paddingLeft.toFloat(), topY, contentWidth.toFloat())
                continue
            }

            val text = el.text
            if (text.isNullOrEmpty()) continue

            val layout = el.precomputedLayout?.also {
                it.paint.color = theme.textColor
            } ?: run {
                val paint = if (el.isHeading) {
                    headingPaint.textSize = m.textSizePx * PagePaginator.headingScaleForLevel(el.headingLevel)
                    headingPaint
                } else {
                    bodyPaint
                }
                val lineMult = if (el.isHeading) {
                    (m.lineSpacingMult * 0.92f).coerceAtLeast(1.15f)
                } else {
                    m.lineSpacingMult
                }
                PagePaginator.createStaticLayout(text, paint, contentWidth, lineMult)
            }

            canvas.save()
            canvas.translate(m.paddingLeft.toFloat(), topY)

            // Draw overlapping highlights under text
            if (chapterNotes.isNotEmpty()) {
                drawHighlightsForElement(canvas, el, layout)
            }

            layout.draw(canvas)
            canvas.restore()
        }

        // Footer: progress on left, clock + battery on right
        val footerY = height - m.paddingBottom * 0.34f
        chromePaint.color = theme.secondaryTextColor
        chromePaint.textAlign = Paint.Align.LEFT
        if (progressLabel.isNotEmpty()) {
            canvas.drawText(progressLabel, m.paddingLeft.toFloat(), footerY, chromePaint)
        }

        chromePaint.textAlign = Paint.Align.RIGHT
        val statusRight = buildTimeAndBatteryString()
        canvas.drawText(statusRight, (width - m.paddingRight).toFloat(), footerY, chromePaint)
    }

    private fun drawHighlightsForElement(
        canvas: Canvas,
        el: PageElement,
        layout: android.text.StaticLayout
    ) {
        val textLen = el.text?.length ?: return
        if (textLen <= 0) return

        for (note in chapterNotes) {
            if (note.type == "bookmark" || note.deletedAt != null) continue
            if (note.endOffset <= el.startOffset || note.startOffset >= el.endOffset) continue

            val localStart = (note.startOffset - el.startOffset).coerceIn(0, textLen)
            val localEnd = (note.endOffset - el.startOffset).coerceIn(localStart, textLen)
            if (localEnd <= localStart) continue

            highlightPaint.color = highlightColorForName(note.color)
            val startLine = layout.getLineForOffset(localStart)
            val endLine = layout.getLineForOffset((localEnd - 1).coerceAtLeast(localStart))
            for (line in startLine..endLine) {
                val left = if (line == startLine) {
                    layout.getPrimaryHorizontal(localStart)
                } else {
                    layout.getLineLeft(line)
                }
                val right = if (line == endLine) {
                    if (localEnd >= layout.getLineEnd(line)) {
                        layout.getLineRight(line)
                    } else {
                        layout.getPrimaryHorizontal(localEnd)
                    }
                } else {
                    layout.getLineRight(line)
                }
                val top = layout.getLineTop(line).toFloat()
                val bottom = layout.getLineBottom(line).toFloat()
                if (right > left) {
                    canvas.drawRect(left, top, right, bottom, highlightPaint)
                }
            }
        }
    }

    private fun drawInlineImage(
        canvas: Canvas,
        el: PageElement,
        left: Float,
        top: Float,
        boxWidth: Float
    ) {
        val key = el.imageKey ?: return
        val bmp = loadedImages[key]?.takeIf { !it.isRecycled }
        if (bmp != null) {
            val scale = min(boxWidth / bmp.width.toFloat(), el.height / bmp.height.toFloat())
            val drawW = bmp.width * scale
            val drawH = bmp.height * scale
            val drawLeft = left + (boxWidth - drawW) * 0.5f
            val drawTop = top + (el.height - drawH) * 0.5f
            srcRect.set(0, 0, bmp.width, bmp.height)
            dstRectF.set(drawLeft, drawTop, drawLeft + drawW, drawTop + drawH)
            canvas.drawBitmap(bmp, srcRect, dstRectF, bitmapPaint)
        } else {
            placeholderStrokePaint.color = theme.secondaryTextColor
            dstRectF.set(left, top, left + boxWidth, top + el.height)
            canvas.drawRect(dstRectF, placeholderStrokePaint)
            val label = el.text?.toString()?.take(40) ?: "[图片加载中…]"
            chromePaint.color = theme.secondaryTextColor
            chromePaint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, left + boxWidth * 0.5f, top + el.height * 0.5f, chromePaint)
            onImageNeeded?.invoke(key, boxWidth.toInt().coerceAtLeast(120), el.height.toInt().coerceAtLeast(120))
        }
    }

    private fun drawFixedMode(canvas: Canvas) {
        canvas.drawColor(theme.bgColor)
        val bmp = fixedBitmap?.takeIf { !it.isRecycled }
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        if (bmp != null) {
            if (!motionEnabled || dragOffsetX == 0f) {
                drawFittedBitmap(canvas, bmp, 0f, zoomScale, panX, panY)
            } else if (dragOffsetX < 0f && fixedNextBitmap != null && !fixedNextBitmap!!.isRecycled) {
                val progress = (abs(dragOffsetX) / w).coerceIn(0f, 1f)
                val underScale = UNDERLAY_MIN_SCALE + (1f - UNDERLAY_MIN_SCALE) * progress
                val dimAlpha = ((1f - progress) * MAX_DIM_ALPHA).toInt().coerceIn(0, MAX_DIM_ALPHA)

                canvas.save()
                canvas.scale(underScale, underScale, w * 0.5f, h * 0.5f)
                drawFittedBitmap(canvas, fixedNextBitmap!!, 0f, 1f, 0f, 0f)
                canvas.restore()
                if (dimAlpha > 0) {
                    dimOverlayPaint.color = 0xFF000000.toInt()
                    dimOverlayPaint.alpha = dimAlpha
                    canvas.drawRect(0f, 0f, w, h, dimOverlayPaint)
                }

                val edge = w + dragOffsetX
                pageFillPaint.color = theme.bgColor
                canvas.drawRect(0f, 0f, edge, h, pageFillPaint)
                canvas.save()
                canvas.clipRect(0f, 0f, edge, h)
                drawFittedBitmap(canvas, bmp, dragOffsetX, zoomScale, panX, panY)
                canvas.restore()
                drawEdgeDivider(canvas, edge, progress)
            } else if (dragOffsetX > 0f && fixedPrevBitmap != null && !fixedPrevBitmap!!.isRecycled) {
                val progress = (abs(dragOffsetX) / w).coerceIn(0f, 1f)
                val underScale = 1f - (1f - UNDERLAY_MIN_SCALE) * progress
                val dimAlpha = (progress * MAX_DIM_ALPHA).toInt().coerceIn(0, MAX_DIM_ALPHA)

                canvas.save()
                canvas.scale(underScale, underScale, w * 0.5f, h * 0.5f)
                drawFittedBitmap(canvas, bmp, 0f, zoomScale, panX, panY)
                canvas.restore()
                if (dimAlpha > 0) {
                    dimOverlayPaint.color = 0xFF000000.toInt()
                    dimOverlayPaint.alpha = dimAlpha
                    canvas.drawRect(0f, 0f, w, h, dimOverlayPaint)
                }

                val edge = dragOffsetX
                pageFillPaint.color = theme.bgColor
                canvas.drawRect(0f, 0f, edge, h, pageFillPaint)
                canvas.save()
                canvas.clipRect(0f, 0f, edge, h)
                drawFittedBitmap(canvas, fixedPrevBitmap!!, dragOffsetX - w, 1f, 0f, 0f)
                canvas.restore()
                drawEdgeDivider(canvas, edge, 1f - progress)
            } else {
                drawFittedBitmap(canvas, bmp, dragOffsetX * 0.25f, zoomScale, panX, panY)
            }
        }

        // Minimal translucent footer
        val padH = 16f * resources.displayMetrics.density
        val footerY = height - 10f * resources.displayMetrics.density
        chromePaint.color = theme.secondaryTextColor
        chromePaint.textAlign = Paint.Align.LEFT
        if (footerProgressText.isNotEmpty()) {
            canvas.drawText(footerProgressText, padH, footerY, chromePaint)
        }
        chromePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(buildTimeAndBatteryString(), width - padH, footerY, chromePaint)
    }

    private fun drawFittedBitmap(
        canvas: Canvas,
        bmp: Bitmap,
        offsetX: Float,
        scaleZoom: Float,
        pX: Float,
        pY: Float
    ) {
        val baseScale = min(width.toFloat() / bmp.width.toFloat(), height.toFloat() / bmp.height.toFloat())
        val totalScale = baseScale * scaleZoom
        val drawW = bmp.width * totalScale
        val drawH = bmp.height * totalScale
        val dx = (width - drawW) * 0.5f + pX + offsetX
        val dy = (height - drawH) * 0.5f + pY
        drawMatrix.reset()
        drawMatrix.postScale(totalScale, totalScale)
        drawMatrix.postTranslate(dx, dy)
        canvas.drawBitmap(bmp, drawMatrix, bitmapPaint)
    }

    private fun clampPan() {
        val bmp = fixedBitmap ?: return
        val baseScale = min(width.toFloat() / bmp.width.toFloat(), height.toFloat() / bmp.height.toFloat())
        val drawW = bmp.width * baseScale * zoomScale
        val drawH = bmp.height * baseScale * zoomScale
        val maxPanX = max(0f, (drawW - width) * 0.5f)
        val maxPanY = max(0f, (drawH - height) * 0.5f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (slideAnimator?.isRunning == true) {
                    commitPendingAnimation()
                }
                downX = event.x
                downY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = false
                isPanningZoom = false
                zeroMotionDragDx = 0f
            }

            MotionEvent.ACTION_MOVE -> {
                val dxTotal = event.x - downX
                val dyTotal = event.y - downY
                val stepX = event.x - lastTouchX
                val stepY = event.y - lastTouchY
                lastTouchX = event.x
                lastTouchY = event.y

                if (fixedMode && zoomScale > 1.05f) {
                    if (!isPanningZoom && (abs(dxTotal) > touchSlop || abs(dyTotal) > touchSlop)) {
                        isPanningZoom = true
                    }
                    if (isPanningZoom) {
                        panX += stepX
                        panY += stepY
                        clampPan()
                        invalidate()
                    }
                } else {
                    if (!isDragging && abs(dxTotal) > touchSlop && abs(dxTotal) > abs(dyTotal) * 1.15f) {
                        isDragging = true
                    }
                    if (isDragging) {
                        if (motionEnabled) {
                            dragOffsetX = dxTotal
                            invalidate()
                        } else {
                            // Zero-Motion Mode: track gesture without drag animation redraws
                            zeroMotionDragDx = dxTotal
                        }
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                if (isDragging) {
                    val threshold = width * 0.18f
                    if (!motionEnabled) {
                        val dx = zeroMotionDragDx
                        zeroMotionDragDx = 0f
                        isDragging = false
                        isPanningZoom = false
                        when {
                            dx < -threshold -> (onDragNextCompleted ?: onNextPageRequested)?.invoke()
                            dx > threshold -> (onDragPrevCompleted ?: onPrevPageRequested)?.invoke()
                        }
                        return true
                    }

                    val goNext = dragOffsetX < -threshold && hasNextPage()
                    val goPrev = dragOffsetX > threshold && hasPrevPage()
                    when {
                        goNext -> animateDragFinish(-width.toFloat()) {
                            (onDragNextCompleted ?: onNextPageRequested)?.invoke()
                        }
                        goPrev -> animateDragFinish(width.toFloat()) {
                            (onDragPrevCompleted ?: onPrevPageRequested)?.invoke()
                        }
                        else -> animateDragFinish(0f, null)
                    }
                }
                isDragging = false
                isPanningZoom = false
                zeroMotionDragDx = 0f
            }

            MotionEvent.ACTION_CANCEL -> {
                if (isDragging && motionEnabled) {
                    animateDragFinish(0f, null)
                }
                isDragging = false
                isPanningZoom = false
                zeroMotionDragDx = 0f
            }
        }
        return true
    }

    fun hasNextPage(): Boolean = if (fixedMode) {
        fixedNextBitmap != null && !fixedNextBitmap!!.isRecycled
    } else {
        nextPage != null
    }

    fun hasPrevPage(): Boolean = if (fixedMode) {
        fixedPrevBitmap != null && !fixedPrevBitmap!!.isRecycled
    } else {
        prevPage != null
    }

    /**
     * Immediately finishes any running page-turn animation and invokes its pending callback so
     * rapid tap / volume-key page turns stay crisp and never drop a turn.
     */
    fun commitPendingAnimation() {
        cancelSlideAnimation(commitPending = true)
    }

    /**
     * Animates a forward page turn with M3E emphasized deceleration (210ms), or executes
     * [onComplete] immediately when [motionEnabled] is false or no adjacent page is ready.
     */
    fun animateNextPage(onComplete: () -> Unit) {
        if (!motionEnabled || width <= 0 || !hasNextPage()) {
            dragOffsetX = 0f
            onComplete()
            return
        }
        startSlideAnimation(
            startX = 0f,
            targetX = -width.toFloat(),
            durationMs = PAGE_TURN_DURATION_MS,
            onComplete = onComplete
        )
    }

    /**
     * Animates a backward page turn with M3E emphasized deceleration (210ms), or executes
     * [onComplete] immediately when [motionEnabled] is false or no adjacent page is ready.
     */
    fun animatePrevPage(onComplete: () -> Unit) {
        if (!motionEnabled || width <= 0 || !hasPrevPage()) {
            dragOffsetX = 0f
            onComplete()
            return
        }
        startSlideAnimation(
            startX = 0f,
            targetX = width.toFloat(),
            durationMs = PAGE_TURN_DURATION_MS,
            onComplete = onComplete
        )
    }

    private fun animateDragFinish(targetX: Float, onComplete: (() -> Unit)?) {
        if (!motionEnabled || width <= 0) {
            dragOffsetX = 0f
            onComplete?.invoke()
            invalidate()
            return
        }
        val startX = dragOffsetX
        val remainingFraction = (abs(targetX - startX) / width.toFloat().coerceAtLeast(1f)).coerceIn(0f, 1f)
        val durationMs = (130L + (PAGE_TURN_DURATION_MS - 130L) * remainingFraction).toLong()
        startSlideAnimation(startX, targetX, durationMs, onComplete)
    }

    private fun startSlideAnimation(
        startX: Float,
        targetX: Float,
        durationMs: Long,
        onComplete: (() -> Unit)?
    ) {
        cancelSlideAnimation(commitPending = false)
        pendingSlideComplete = onComplete
        var wasCanceled = false
        val anim = ValueAnimator.ofFloat(startX, targetX).apply {
            duration = durationMs
            interpolator = M3eMotion.EMPHASIZED_DECELERATE
            addUpdateListener { va ->
                dragOffsetX = va.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    wasCanceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (slideAnimator === animation) {
                        slideAnimator = null
                    }
                    if (!wasCanceled) {
                        dragOffsetX = 0f
                        val callback = pendingSlideComplete
                        pendingSlideComplete = null
                        callback?.invoke()
                        invalidate()
                    }
                }
            })
        }
        slideAnimator = anim
        anim.start()
    }

    private fun cancelSlideAnimation(commitPending: Boolean) {
        val running = slideAnimator
        val pending = pendingSlideComplete
        slideAnimator = null
        pendingSlideComplete = null
        running?.cancel()
        dragOffsetX = 0f
        if (commitPending && pending != null) {
            pending.invoke()
        }
        invalidate()
    }

    private fun buildTimeAndBatteryString(): String {
        val now = System.currentTimeMillis()
        if (cachedBatteryPct < 0 || now - lastBatteryCheckMs > 60_000L) {
            lastBatteryCheckMs = now
            cachedBatteryPct = readBatteryPercent()
        }
        val clock = timeFormat.format(Date(now))
        return if (cachedBatteryPct >= 0) "$clock · $cachedBatteryPct%" else clock
    }

    private fun readBatteryPercent(): Int {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) (level * 100) / scale else -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun highlightColorForName(color: String?): Int = when (color?.lowercase(Locale.ROOT)) {
        "green" -> 0x555BB974
        "blue" -> 0x555B9BD5
        "red" -> 0x55E06C75
        "violet", "purple" -> 0x55A882DD
        else -> 0x55E8C547
    }

    companion object {
        private const val PAGE_TURN_DURATION_MS = 210L
        private const val UNDERLAY_MIN_SCALE = 0.965f
        private const val MAX_DIM_ALPHA = 42
    }
}

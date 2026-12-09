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
import android.view.animation.DecelerateInterpolator
import com.wdr.readestx6d.data.ReaderTheme
import com.wdr.readestx6d.data.entity.BookNoteEntity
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
    var onCenterTap: (() -> Unit)? = null
    var onTextLongPressed: ((startOffset: Int, endOffset: Int, selectedText: String) -> Unit)? = null
    var onImageNeeded: ((imageKey: String, reqWidth: Int, reqHeight: Int) -> Unit)? = null
    var onViewportChanged: ((width: Int, height: Int) -> Unit)? = null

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
    private val shadowPaint = Paint().apply {
        color = 0x3A000000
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
    private var slideAnimator: ValueAnimator? = null

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var cachedBatteryPct: Int = -1
    private var lastBatteryCheckMs: Long = 0L

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (isDragging || slideAnimator?.isRunning == true) return false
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

    override fun onDetachedFromWindow() {
        slideAnimator?.cancel()
        slideAnimator = null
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

        // Smooth 60 FPS GPU-friendly RGB_565 horizontal swipe blitting
        if (dragOffsetX < 0f && nextPage != null) {
            if (cachedAdjacentDirection != 1) {
                adjacentCacheBitmap = ensureOffscreenBitmap(adjacentCacheBitmap)
                adjacentCacheBitmap?.let { adj ->
                    val adjLabel = "${nextPage!!.pageIndexInChapter + 1}/${nextPage!!.totalPagesInChapter}"
                    renderReflowablePageToCanvas(Canvas(adj), nextPage!!, m, adjLabel)
                    cachedAdjacentDirection = 1
                }
            }
            adjacentCacheBitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
                ?: canvas.drawColor(theme.bgColor)
            canvas.drawBitmap(curBmp, dragOffsetX, 0f, null)
            val edge = width + dragOffsetX
            canvas.drawRect(edge, 0f, edge + 6f * resources.displayMetrics.density, height.toFloat(), shadowPaint)
        } else if (dragOffsetX > 0f && prevPage != null) {
            if (cachedAdjacentDirection != -1) {
                adjacentCacheBitmap = ensureOffscreenBitmap(adjacentCacheBitmap)
                adjacentCacheBitmap?.let { adj ->
                    val adjLabel = "${prevPage!!.pageIndexInChapter + 1}/${prevPage!!.totalPagesInChapter}"
                    renderReflowablePageToCanvas(Canvas(adj), prevPage!!, m, adjLabel)
                    cachedAdjacentDirection = -1
                }
            }
            canvas.drawBitmap(curBmp, 0f, 0f, null)
            adjacentCacheBitmap?.let { adj ->
                val x = dragOffsetX - width
                canvas.drawBitmap(adj, x, 0f, null)
                canvas.drawRect(dragOffsetX, 0f, dragOffsetX + 6f * resources.displayMetrics.density, height.toFloat(), shadowPaint)
            }
        } else {
            canvas.drawColor(theme.bgColor)
            canvas.drawBitmap(curBmp, dragOffsetX * 0.25f, 0f, null)
        }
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

            val layout = PagePaginator.createStaticLayout(text, paint, contentWidth, lineMult)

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
        if (bmp != null) {
            if (dragOffsetX < 0f && fixedNextBitmap != null && !fixedNextBitmap!!.isRecycled) {
                drawFittedBitmap(canvas, fixedNextBitmap!!, 0f, 1f, 0f, 0f)
                drawFittedBitmap(canvas, bmp, dragOffsetX, zoomScale, panX, panY)
            } else if (dragOffsetX > 0f && fixedPrevBitmap != null && !fixedPrevBitmap!!.isRecycled) {
                drawFittedBitmap(canvas, bmp, 0f, zoomScale, panX, panY)
                drawFittedBitmap(canvas, fixedPrevBitmap!!, dragOffsetX - width, 1f, 0f, 0f)
            } else {
                drawFittedBitmap(canvas, bmp, dragOffsetX * 0.3f, zoomScale, panX, panY)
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
                slideAnimator?.cancel()
                downX = event.x
                downY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = false
                isPanningZoom = false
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
                        dragOffsetX = dxTotal
                        invalidate()
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    val threshold = width * 0.18f
                    val goNext = dragOffsetX < -threshold && hasNextPage()
                    val goPrev = dragOffsetX > threshold && hasPrevPage()
                    when {
                        goNext -> animateDragFinish(-width.toFloat()) { onNextPageRequested?.invoke() }
                        goPrev -> animateDragFinish(width.toFloat()) { onPrevPageRequested?.invoke() }
                        else -> animateDragFinish(0f, null)
                    }
                }
                isDragging = false
                isPanningZoom = false
            }
        }
        return true
    }

    private fun hasNextPage(): Boolean = if (fixedMode) fixedNextBitmap != null else nextPage != null
    private fun hasPrevPage(): Boolean = if (fixedMode) fixedPrevBitmap != null else prevPage != null

    private fun animateDragFinish(targetX: Float, onComplete: (() -> Unit)?) {
        slideAnimator?.cancel()
        val startX = dragOffsetX
        slideAnimator = ValueAnimator.ofFloat(startX, targetX).apply {
            duration = 140L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                dragOffsetX = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    dragOffsetX = 0f
                    onComplete?.invoke()
                    invalidate()
                }
            })
            start()
        }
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
}

package com.wdr.readestx6d.reader

import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.StyleSpan
import com.wdr.readestx6d.engine.ChapterContent
import com.wdr.readestx6d.engine.HeadingBlock
import com.wdr.readestx6d.engine.ImageBlock
import com.wdr.readestx6d.engine.ParagraphBlock

data class PageElement(
    val blockIndex: Int,
    val text: CharSequence?,
    val imageKey: String?,
    val isHeading: Boolean,
    val headingLevel: Int,
    val topY: Float,
    val height: Float,
    val startOffset: Int,
    val endOffset: Int,
    val precomputedLayout: StaticLayout? = null
)

data class RenderedPage(
    val chapterIndex: Int,
    val pageIndexInChapter: Int,
    val totalPagesInChapter: Int,
    val startOffset: Int,
    val endOffset: Int,
    val elements: List<PageElement>
)

data class PageMetrics(
    val widthPx: Int,
    val heightPx: Int,
    val paddingLeft: Int,
    val paddingTop: Int,
    val paddingRight: Int,
    val paddingBottom: Int,
    val textSizePx: Float,
    val lineSpacingMult: Float,
    val paragraphSpacingPx: Float,
    val typeface: Typeface
)

/**
 * Pure Android Canvas / StaticLayout chapter paginator tuned for MT6752 Cortex-A53.
 *
 * Strictly uses API-21-compatible StaticLayout constructor (StaticLayout.Builder was added in API 23)
 * so Android 5.1 (Vivo X6D) never hits NoSuchMethodError.
 * Intended to be invoked on Mt6752Executors.layoutDispatcher off the UI thread.
 */
object PagePaginator {

    fun headingScaleForLevel(level: Int): Float = when (level) {
        1 -> 1.34f
        2 -> 1.22f
        else -> 1.12f
    }

    @Suppress("DEPRECATION")
    internal fun createStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        lineSpacingMult: Float
    ): StaticLayout {
        return StaticLayout(
            text,
            paint,
            width.coerceAtLeast(1),
            Layout.Alignment.ALIGN_NORMAL,
            lineSpacingMult,
            0f,
            false
        )
    }

    fun paginate(chapter: ChapterContent, metrics: PageMetrics): List<RenderedPage> {
        val contentWidth = (metrics.widthPx - metrics.paddingLeft - metrics.paddingRight).coerceAtLeast(100)
        val contentHeight = (metrics.heightPx - metrics.paddingTop - metrics.paddingBottom).coerceAtLeast(120).toFloat()

        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = metrics.textSizePx
            typeface = metrics.typeface
        }

        val headingPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = Typeface.create(metrics.typeface, Typeface.BOLD)
        }

        val rawPages = ArrayList<MutableList<PageElement>>()
        var currentElements = ArrayList<PageElement>()
        var cursorY = 0f

        fun flushPage() {
            if (currentElements.isNotEmpty()) {
                rawPages.add(currentElements)
                currentElements = ArrayList()
                cursorY = 0f
            }
        }

        fun layoutTextBlock(
            blockIndex: Int,
            text: CharSequence,
            paint: TextPaint,
            lineMult: Float,
            isHeading: Boolean,
            headingLevel: Int,
            blockStartOffset: Int,
            spacingAfter: Float
        ) {
            if (text.isEmpty()) return
            val layout = createStaticLayout(text, paint, contentWidth, lineMult)
            val lineCount = layout.lineCount
            var lineIdx = 0

            while (lineIdx < lineCount) {
                val baseTop = layout.getLineTop(lineIdx)
                var endLine = lineIdx
                while (endLine < lineCount) {
                    val candidateHeight = (layout.getLineBottom(endLine) - baseTop).toFloat()
                    if (cursorY + candidateHeight <= contentHeight) {
                        endLine++
                    } else {
                        break
                    }
                }

                if (endLine == lineIdx) {
                    // Not even one line fits on the remaining space of this page
                    if (currentElements.isNotEmpty()) {
                        flushPage()
                        continue
                    } else {
                        // Force at least one line on an empty page to avoid infinite loop
                        endLine = lineIdx + 1
                    }
                }

                val lastIncludedLine = endLine - 1
                val chunkHeight = (layout.getLineBottom(lastIncludedLine) - baseTop).toFloat()
                val charStart = layout.getLineStart(lineIdx)
                val charEnd = layout.getLineEnd(lastIncludedLine)
                val rawSlice = text.subSequence(charStart, charEnd)
                val cleanSlice = trimTrailingLineBreaks(rawSlice)
                val isWholeBlock = lineIdx == 0 && endLine == lineCount && cleanSlice.length == text.length
                val sliceLayout = if (isWholeBlock) {
                    layout
                } else {
                    createStaticLayout(cleanSlice, paint, contentWidth, lineMult)
                }

                currentElements.add(
                    PageElement(
                        blockIndex = blockIndex,
                        text = cleanSlice,
                        imageKey = null,
                        isHeading = isHeading,
                        headingLevel = headingLevel,
                        topY = cursorY,
                        height = chunkHeight,
                        startOffset = blockStartOffset + charStart,
                        endOffset = blockStartOffset + charEnd,
                        precomputedLayout = sliceLayout
                    )
                )
                cursorY += chunkHeight
                lineIdx = endLine

                if (lineIdx < lineCount) {
                    flushPage()
                }
            }

            if (currentElements.isNotEmpty()) {
                cursorY += spacingAfter
                if (cursorY >= contentHeight) {
                    flushPage()
                }
            }
        }

        chapter.blocks.forEachIndexed { idx, block ->
            when (block) {
                is HeadingBlock -> {
                    val trimmed = block.text.trim()
                    if (trimmed.isNotEmpty()) {
                        val levelPaint = TextPaint(headingPaint).apply {
                            textSize = metrics.textSizePx * headingScaleForLevel(block.level)
                        }
                        if (currentElements.isNotEmpty()) {
                            cursorY += metrics.paragraphSpacingPx * 0.7f
                            // Avoid orphan heading at the very bottom of a page
                            if (cursorY + levelPaint.textSize * 3.2f > contentHeight) {
                                flushPage()
                            }
                        }
                        layoutTextBlock(
                            blockIndex = idx,
                            text = trimmed,
                            paint = levelPaint,
                            lineMult = (metrics.lineSpacingMult * 0.92f).coerceAtLeast(1.15f),
                            isHeading = true,
                            headingLevel = block.level,
                            blockStartOffset = block.startOffset,
                            spacingAfter = metrics.paragraphSpacingPx * 1.15f
                        )
                    }
                }

                is ParagraphBlock -> {
                    if (block.text.isNotBlank()) {
                        val styled: CharSequence = if (block.isBold || block.isItalic) {
                            val style = when {
                                block.isBold && block.isItalic -> Typeface.BOLD_ITALIC
                                block.isBold -> Typeface.BOLD
                                else -> Typeface.ITALIC
                            }
                            SpannableString(block.text).apply {
                                setSpan(StyleSpan(style), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        } else {
                            block.text
                        }
                        layoutTextBlock(
                            blockIndex = idx,
                            text = styled,
                            paint = bodyPaint,
                            lineMult = metrics.lineSpacingMult,
                            isHeading = false,
                            headingLevel = 0,
                            blockStartOffset = block.startOffset,
                            spacingAfter = metrics.paragraphSpacingPx
                        )
                    }
                }

                is ImageBlock -> {
                    val isStandaloneImagePage = chapter.blocks.size == 1 ||
                        (currentElements.isEmpty() && idx == chapter.blocks.lastIndex)
                    val desiredHeight = if (isStandaloneImagePage) {
                        contentHeight * 0.96f
                    } else {
                        (contentWidth * 0.78f).coerceIn(
                            contentHeight * 0.32f,
                            contentHeight * 0.78f
                        )
                    }
                    val minAcceptable = (contentHeight * 0.30f).coerceAtMost(desiredHeight)
                    if (currentElements.isNotEmpty() && cursorY + minAcceptable > contentHeight) {
                        flushPage()
                    }
                    val actualHeight = (contentHeight - cursorY).coerceAtMost(desiredHeight)
                        .coerceAtLeast(minAcceptable.coerceAtMost(contentHeight))

                    currentElements.add(
                        PageElement(
                            blockIndex = idx,
                            text = block.altText.takeIf { it.isNotBlank() },
                            imageKey = block.imageKey,
                            isHeading = false,
                            headingLevel = 0,
                            topY = cursorY,
                            height = actualHeight,
                            startOffset = block.startOffset,
                            endOffset = block.endOffset
                        )
                    )
                    cursorY += actualHeight + metrics.paragraphSpacingPx
                    if (isStandaloneImagePage || cursorY >= contentHeight) {
                        flushPage()
                    }
                }
            }
        }

        if (currentElements.isNotEmpty() || rawPages.isEmpty()) {
            rawPages.add(currentElements)
        }

        val total = rawPages.size
        return rawPages.mapIndexed { pageIdx, elems ->
            val startOff = elems.firstOrNull()?.startOffset ?: 0
            val endOff = elems.lastOrNull()?.endOffset ?: startOff
            RenderedPage(
                chapterIndex = chapter.chapterIndex,
                pageIndexInChapter = pageIdx,
                totalPagesInChapter = total,
                startOffset = startOff,
                endOffset = endOff,
                elements = elems
            )
        }
    }

    fun findPageForOffset(pages: List<RenderedPage>, charOffset: Int): Int {
        if (pages.isEmpty()) return 0
        if (charOffset <= 0) return 0
        for (i in pages.indices) {
            val page = pages[i]
            if (charOffset in page.startOffset..page.endOffset) {
                return i
            }
            if (charOffset < page.startOffset) {
                return (i - 1).coerceAtLeast(0)
            }
        }
        return pages.lastIndex
    }

    private fun trimTrailingLineBreaks(cs: CharSequence): CharSequence {
        var end = cs.length
        while (end > 0 && (cs[end - 1] == '\n' || cs[end - 1] == '\r')) {
            end--
        }
        return if (end == cs.length) cs else cs.subSequence(0, end)
    }
}

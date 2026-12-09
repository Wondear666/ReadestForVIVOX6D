package com.wdr.readestx6d.engine

import android.graphics.Bitmap
import java.io.Closeable
import java.util.Locale

enum class BookFormat {
    EPUB,
    TXT,
    PDF,
    CBZ,
    FB2;

    companion object {
        fun fromExtension(ext: String): BookFormat? {
            val clean = ext.trim().trimStart('.').lowercase(Locale.US)
            return when (clean) {
                "epub" -> EPUB
                "txt", "text" -> TXT
                "pdf" -> PDF
                "cbz", "zip" -> CBZ
                "fb2", "fbz", "fb2.zip" -> FB2
                else -> null
            }
        }

        fun fromFilename(filename: String): BookFormat? {
            val lower = filename.trim().lowercase(Locale.US)
            if (lower.endsWith(".fb2.zip")) return FB2
            val dot = lower.lastIndexOf('.')
            if (dot < 0 || dot == lower.lastIndex) return null
            return fromExtension(lower.substring(dot + 1))
        }
    }
}

enum class ContentKind {
    REFLOWABLE_TEXT,
    FIXED_IMAGE_PAGES
}

data class ChapterInfo(
    val index: Int,
    val title: String,
    val href: String = "",
    val level: Int = 0
)

sealed class ContentBlock {
    abstract val startOffset: Int
    abstract val endOffset: Int

    data class HeadingBlock(
        val level: Int,
        val text: String,
        override val startOffset: Int,
        override val endOffset: Int
    ) : ContentBlock()

    data class ParagraphBlock(
        val text: String,
        override val startOffset: Int,
        override val endOffset: Int,
        val isItalic: Boolean = false,
        val isBold: Boolean = false
    ) : ContentBlock()

    data class ImageBlock(
        val imageKey: String,
        val altText: String = "",
        override val startOffset: Int,
        override val endOffset: Int
    ) : ContentBlock()
}

typealias HeadingBlock = ContentBlock.HeadingBlock
typealias ParagraphBlock = ContentBlock.ParagraphBlock
typealias ImageBlock = ContentBlock.ImageBlock

data class ChapterContent(
    val chapterIndex: Int,
    val title: String,
    val blocks: List<ContentBlock>,
    val plainText: String
)

data class SearchHit(
    val chapterIndex: Int,
    val chapterTitle: String,
    val charOffset: Int,
    val snippet: String
)

data class ParsedBookMetadata(
    val format: BookFormat,
    val title: String,
    val author: String,
    val identifier: String? = null,
    val language: String? = null,
    val coverBytes: ByteArray? = null,
    val pageCount: Int? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParsedBookMetadata) return false
        return format == other.format &&
            title == other.title &&
            author == other.author &&
            identifier == other.identifier &&
            language == other.language &&
            coverBytes.contentEquals(other.coverBytes) &&
            pageCount == other.pageCount
    }

    override fun hashCode(): Int {
        var result = format.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + author.hashCode()
        result = 31 * result + (identifier?.hashCode() ?: 0)
        result = 31 * result + (language?.hashCode() ?: 0)
        result = 31 * result + (coverBytes?.contentHashCode() ?: 0)
        result = 31 * result + (pageCount ?: 0)
        return result
    }
}

interface BookDocument : Closeable {
    val format: BookFormat
    val contentKind: ContentKind
    val title: String
    val author: String
    val chapters: List<ChapterInfo>

    suspend fun loadChapter(chapterIndex: Int): ChapterContent

    /**
     * Decodes inline images for EPUB/FB2 or fixed pages (`imageKey = "page:$pageIndex"`) for PDF/CBZ.
     */
    suspend fun loadImage(imageKey: String, reqWidth: Int, reqHeight: Int): Bitmap?

    suspend fun search(query: String, maxResults: Int = 100): List<SearchHit>
}

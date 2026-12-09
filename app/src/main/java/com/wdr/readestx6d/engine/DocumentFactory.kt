package com.wdr.readestx6d.engine

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import com.google.gson.Gson
import com.wdr.readestx6d.data.entity.BookEntity
import com.wdr.readestx6d.perf.BitmapPoolCache
import com.wdr.readestx6d.perf.Mt6752Executors
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * Factory and importer for all supported native reading formats (EPUB, TXT, PDF, CBZ, FB2).
 */
object DocumentFactory {

    private const val COPY_BUFFER_SIZE = 16 * 1024
    private const val COVER_MAX_WIDTH = 360
    private const val COVER_MAX_HEIGHT = 540

    private val gson = Gson()

    fun openDocument(file: File, format: BookFormat): BookDocument {
        return when (format) {
            BookFormat.EPUB -> EpubEngine(file)
            BookFormat.TXT -> TxtEngine(file)
            BookFormat.PDF -> PdfEngine(file)
            BookFormat.CBZ -> CbzEngine(file)
            BookFormat.FB2 -> Fb2Engine(file)
        }
    }

    fun extractMetadata(file: File, format: BookFormat): ParsedBookMetadata {
        return when (format) {
            BookFormat.EPUB -> EpubEngine.extractMetadata(file)
            BookFormat.TXT -> TxtEngine.extractMetadata(file)
            BookFormat.PDF -> PdfEngine.extractMetadata(file)
            BookFormat.CBZ -> CbzEngine.extractMetadata(file)
            BookFormat.FB2 -> Fb2Engine.extractMetadata(file)
        }
    }

    /**
     * Imports a local [sourceFile] into app-private storage (`files/books/{bookHash}.{ext}`),
     * extracts metadata and compressed PNG cover (`files/covers/{bookHash}.png`), and returns
     * a ready-to-insert [BookEntity].
     */
    suspend fun importBook(
        context: Context,
        sourceFile: File,
        originalName: String? = null,
        copyToInternal: Boolean = false
    ): BookEntity = withContext(Mt6752Executors.ioDispatcher) {
        if (!sourceFile.exists() || !sourceFile.isFile) {
            throw IOException("Book file not found: ${sourceFile.absolutePath}")
        }

        val displayName = originalName?.takeIf { it.isNotBlank() } ?: sourceFile.name
        val format = BookFormat.fromFilename(displayName)
            ?: BookFormat.fromFilename(sourceFile.name)
            ?: throw IllegalArgumentException("Unsupported book format: $displayName")

        val bookHash = BookHash.partialMd5(sourceFile)
        val ext = canonicalExtension(displayName, format)

        val isInsideCache = sourceFile.canonicalPath.startsWith(context.cacheDir.canonicalPath)
        val targetFile: File = if (copyToInternal || isInsideCache) {
            val booksDir = File(context.filesDir, "books").apply { mkdirs() }
            val destFile = File(booksDir, "$bookHash.$ext")
            if (sourceFile.canonicalPath != destFile.canonicalPath) {
                copyFileStreaming(sourceFile, destFile)
            }
            destFile
        } else {
            // Zero-copy direct reference for /sdcard files: saves 50% storage, 10x faster batch import,
            // and guarantees pull-to-refresh immediately removes books deleted in system file manager.
            sourceFile
        }

        val metadata = extractMetadata(targetFile, format)
        val resolvedTitle = metadata.title.ifBlank {
            stripBookExtension(displayName).ifBlank { "未命名图书" }
        }
        val resolvedAuthor = AuthorParser.resolveAuthor(displayName, metadata.author)
            .ifBlank { metadata.author.trim() }

        var coverFile: File? = null
        var coverHash: String? = null
        val rawCover = metadata.coverBytes
        if (rawCover != null && rawCover.isNotEmpty()) {
            val coversDir = File(context.filesDir, "covers").apply { mkdirs() }
            val targetCover = File(coversDir, "$bookHash.png")
            if (saveCompressedCoverPng(rawCover, targetCover)) {
                coverFile = targetCover
                coverHash = BookHash.partialMd5(targetCover)
            }
        }

        val authorList = resolvedAuthor
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val identifiers = listOfNotNull(metadata.identifier?.takeIf { it.isNotBlank() })
        val metaHash = BookHash.metaHash(
            title = resolvedTitle,
            authors = authorList,
            identifiers = identifiers,
            filename = displayName
        )

        val metaMap = LinkedHashMap<String, Any>()
        metaMap["title"] = resolvedTitle
        if (resolvedAuthor.isNotBlank()) metaMap["author"] = resolvedAuthor
        metadata.identifier?.takeIf { it.isNotBlank() }?.let { metaMap["identifier"] = it }
        metadata.language?.takeIf { it.isNotBlank() }?.let { metaMap["language"] = it }
        metadata.pageCount?.let { metaMap["pageCount"] = it }

        val now = System.currentTimeMillis()
        BookEntity(
            bookHash = bookHash,
            metaHash = metaHash,
            format = format.name,
            title = resolvedTitle,
            author = resolvedAuthor,
            sourceTitle = metadata.title.ifBlank { null },
            originalFilename = displayName,
            coverHash = coverHash,
            coverUpdatedAt = if (coverHash != null) now else null,
            pageCount = metadata.pageCount,
            metadataJson = gson.toJson(metaMap),
            metadataUpdatedAt = now,
            localFilePath = targetFile.absolutePath,
            localCoverPath = coverFile?.absolutePath,
            fileSize = targetFile.length(),
            createdAt = now,
            updatedAt = now,
            dirty = true
        )
    }

    /**
     * Streams a SAF [Uri] directly to a temporary file (zero full-file RAM buffering)
     * and imports it via [importBook].
     */
    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        displayName: String? = null
    ): BookEntity = withContext(Mt6752Executors.ioDispatcher) {
        val resolvedName = displayName?.takeIf { it.isNotBlank() }
            ?: queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "imported.epub"

        val tmpDir = File(context.cacheDir, "import_tmp").apply { mkdirs() }
        val safeSuffix = "." + canonicalExtension(
            resolvedName,
            BookFormat.fromFilename(resolvedName) ?: BookFormat.EPUB
        )
        val tempFile = File.createTempFile("book_", safeSuffix, tmpDir)

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Unable to open input stream for URI: $uri")
            input.use { stream ->
                BufferedOutputStream(FileOutputStream(tempFile), COPY_BUFFER_SIZE).use { out ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                }
            }
            importBook(context, tempFile, resolvedName, copyToInternal = true)
        } finally {
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun copyFileStreaming(src: File, dst: File) {
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        try {
            BufferedInputStream(FileInputStream(src), COPY_BUFFER_SIZE).use { input ->
                BufferedOutputStream(FileOutputStream(tmp), COPY_BUFFER_SIZE).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                // Fallback direct copy if rename fails across mount points
                BufferedInputStream(FileInputStream(tmp), COPY_BUFFER_SIZE).use { input ->
                    BufferedOutputStream(FileOutputStream(dst), COPY_BUFFER_SIZE).use { output ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun saveCompressedCoverPng(rawBytes: ByteArray, destFile: File): Boolean {
        val bitmap = BitmapPoolCache.decodeSampledBytes(
            bytes = rawBytes,
            reqWidth = COVER_MAX_WIDTH,
            reqHeight = COVER_MAX_HEIGHT,
            preferRgb565 = true
        ) ?: return false

        return try {
            BufferedOutputStream(FileOutputStream(destFile), COPY_BUFFER_SIZE).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
            }
        } catch (_: Throwable) {
            destFile.delete()
            false
        } finally {
            bitmap.recycle()
        }
    }

    private fun canonicalExtension(filename: String, format: BookFormat): String {
        val lower = filename.lowercase(Locale.US)
        if (format == BookFormat.FB2 && lower.endsWith(".fb2.zip")) {
            return "fb2.zip"
        }
        return format.name.lowercase(Locale.US)
    }

    private fun stripBookExtension(filename: String): String {
        val lower = filename.lowercase(Locale.US)
        return if (lower.endsWith(".fb2.zip")) {
            filename.substring(0, filename.length - ".fb2.zip".length)
        } else {
            filename.substringBeforeLast('.')
        }
    }
}

package com.wdr.readestx6d.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "books",
    indices = [
        Index(value = ["metaHash"]),
        Index(value = ["updatedAt"]),
        Index(value = ["deletedAt"])
    ]
)
data class BookEntity(
    @PrimaryKey
    val bookHash: String,
    val metaHash: String? = null,
    val format: String, // EPUB, TXT, PDF, CBZ, FB2
    val title: String,
    val author: String = "",
    val sourceTitle: String? = null,
    val originalFilename: String? = null,
    val groupId: String? = null,
    val groupName: String? = null,
    val groupUpdatedAt: Long? = null,
    val tagsJson: String? = null, // JSON array of strings
    val progressCurrent: Int = 0,
    val progressTotal: Int = 0,
    val readingStatus: String = "unread", // unread, reading, finished, abandoned
    val readingStatusUpdatedAt: Long? = null,
    val coverHash: String? = null,
    val coverUpdatedAt: Long? = null,
    val pageCount: Int? = null,
    val metadataJson: String? = null,
    val metadataUpdatedAt: Long? = null,
    val localFilePath: String? = null, // null when cloud-only before download
    val localCoverPath: String? = null,
    val fileSize: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null,
    val uploadedAt: Long? = null,
    val syncedAt: Long? = null,
    val dirty: Boolean = true
) {
    val isDownloaded: Boolean
        get() = !localFilePath.isNullOrBlank() && java.io.File(localFilePath).exists()

    val progressFraction: Float
        get() = if (progressTotal > 0) (progressCurrent.toFloat() / progressTotal.toFloat()).coerceIn(0f, 1f) else 0f
}

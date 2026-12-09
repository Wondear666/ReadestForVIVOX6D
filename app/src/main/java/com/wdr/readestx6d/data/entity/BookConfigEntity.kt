package com.wdr.readestx6d.data.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "book_configs")
data class BookConfigEntity(
    @PrimaryKey
    val bookHash: String,
    val metaHash: String? = null,
    val location: String? = null, // EPUB CFI string compatible with Readest/foliate-js
    val xpointer: String? = null, // KOReader XPointer (optional)
    val progressCurrent: Int = 0,
    val progressTotal: Int = 0,
    val chapterIndex: Int = 0,
    val charOffset: Int = 0,
    val pdfPage: Int = 0,
    val updatedAt: Long = System.currentTimeMillis(),
    val serverUpdatedAt: Long? = null, // Used for baseUpdatedAts conflict guard on POST /api/sync
    val dirty: Boolean = true
)

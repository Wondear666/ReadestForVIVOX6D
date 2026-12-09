package com.wdr.readestx6d.data.entity

import androidx.room.Entity
import androidx.room.Index

@Entity(
    tableName = "book_notes",
    primaryKeys = ["bookHash", "id"],
    indices = [
        Index(value = ["bookHash"]),
        Index(value = ["updatedAt"])
    ]
)
data class BookNoteEntity(
    val id: String,
    val bookHash: String,
    val metaHash: String? = null,
    val type: String, // bookmark, annotation, excerpt
    val cfi: String? = null,
    val page: Int? = null,
    val chapterIndex: Int = 0,
    val startOffset: Int = 0,
    val endOffset: Int = 0,
    val text: String? = null,
    val style: String? = "highlight", // highlight, underline, squiggly
    val color: String? = "yellow", // yellow, green, blue, red, violet
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null,
    val dirty: Boolean = true
)

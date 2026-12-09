package com.wdr.readestx6d.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.wdr.readestx6d.data.entity.BookConfigEntity
import com.wdr.readestx6d.data.entity.BookEntity
import com.wdr.readestx6d.data.entity.BookNoteEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface BookDao {
    @Query("SELECT * FROM books WHERE deletedAt IS NULL ORDER BY updatedAt DESC")
    fun observeActiveBooks(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books WHERE deletedAt IS NULL ORDER BY updatedAt DESC")
    suspend fun getActiveBooks(): List<BookEntity>

    @Query("SELECT * FROM books WHERE bookHash = :hash LIMIT 1")
    suspend fun getByHash(hash: String): BookEntity?

    @Query("SELECT * FROM books WHERE dirty = 1")
    suspend fun getDirtyBooks(): List<BookEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(book: BookEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(books: List<BookEntity>)

    @Update
    suspend fun update(book: BookEntity)

    @Query("UPDATE books SET deletedAt = :deletedAt, updatedAt = :updatedAt, dirty = 1 WHERE bookHash = :hash")
    suspend fun softDelete(hash: String, deletedAt: Long, updatedAt: Long)

    @Query("UPDATE books SET localFilePath = :path, fileSize = :size WHERE bookHash = :hash")
    suspend fun updateLocalFile(hash: String, path: String, size: Long)

    @Query("UPDATE books SET localCoverPath = :coverPath, coverHash = :coverHash WHERE bookHash = :hash")
    suspend fun updateLocalCover(hash: String, coverPath: String, coverHash: String?)

    @Query("UPDATE books SET progressCurrent = :cur, progressTotal = :total, readingStatus = :status, updatedAt = :updatedAt, dirty = 1 WHERE bookHash = :hash")
    suspend fun updateProgress(hash: String, cur: Int, total: Int, status: String, updatedAt: Long)

    @Query("UPDATE books SET groupId = :groupId, groupName = :groupName, groupUpdatedAt = :now, updatedAt = :now, dirty = 1 WHERE bookHash = :hash")
    suspend fun updateGroup(hash: String, groupId: String?, groupName: String?, now: Long)

    @Query("UPDATE books SET groupName = :newName, groupUpdatedAt = :now, updatedAt = :now, dirty = 1 WHERE groupName = :oldName AND deletedAt IS NULL")
    suspend fun renameGroup(oldName: String, newName: String, now: Long)

    @Query("UPDATE books SET groupId = NULL, groupName = NULL, groupUpdatedAt = :now, updatedAt = :now, dirty = 1 WHERE groupName = :groupName AND deletedAt IS NULL")
    suspend fun clearGroup(groupName: String, now: Long)

    @Query("UPDATE books SET dirty = 0, syncedAt = :syncedAt WHERE bookHash IN (:hashes)")
    suspend fun markSynced(hashes: List<String>, syncedAt: Long)
}

@Dao
interface BookConfigDao {
    @Query("SELECT * FROM book_configs WHERE bookHash = :hash LIMIT 1")
    suspend fun getByHash(hash: String): BookConfigEntity?

    @Query("SELECT * FROM book_configs WHERE dirty = 1")
    suspend fun getDirtyConfigs(): List<BookConfigEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(config: BookConfigEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(configs: List<BookConfigEntity>)

    @Query("UPDATE book_configs SET dirty = 0, serverUpdatedAt = :serverUpdatedAt WHERE bookHash = :hash")
    suspend fun markSynced(hash: String, serverUpdatedAt: Long)
}

@Dao
interface BookNoteDao {
    @Query("SELECT * FROM book_notes WHERE bookHash = :hash AND deletedAt IS NULL ORDER BY chapterIndex ASC, startOffset ASC, createdAt DESC")
    fun observeNotesForBook(hash: String): Flow<List<BookNoteEntity>>

    @Query("SELECT * FROM book_notes WHERE bookHash = :hash AND deletedAt IS NULL ORDER BY chapterIndex ASC, startOffset ASC")
    suspend fun getNotesForBook(hash: String): List<BookNoteEntity>

    @Query("SELECT * FROM book_notes WHERE bookHash = :hash AND chapterIndex = :chapterIndex AND deletedAt IS NULL ORDER BY startOffset ASC")
    suspend fun getNotesForChapter(hash: String, chapterIndex: Int): List<BookNoteEntity>

    @Query("SELECT * FROM book_notes WHERE bookHash = :hash AND id = :id LIMIT 1")
    suspend fun getById(hash: String, id: String): BookNoteEntity?

    @Query("SELECT * FROM book_notes WHERE dirty = 1")
    suspend fun getDirtyNotes(): List<BookNoteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(note: BookNoteEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(notes: List<BookNoteEntity>)

    @Query("UPDATE book_notes SET deletedAt = :deletedAt, updatedAt = :updatedAt, dirty = 1 WHERE bookHash = :hash AND id = :id")
    suspend fun softDelete(hash: String, id: String, deletedAt: Long, updatedAt: Long)

    @Query("UPDATE book_notes SET dirty = 0 WHERE bookHash = :hash AND id = :id")
    suspend fun markSynced(hash: String, id: String)
}

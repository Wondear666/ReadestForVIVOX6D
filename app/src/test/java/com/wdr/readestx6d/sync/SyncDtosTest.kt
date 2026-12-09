package com.wdr.readestx6d.sync

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonPrimitive
import com.wdr.readestx6d.data.entity.BookConfigEntity
import com.wdr.readestx6d.data.entity.BookEntity
import com.wdr.readestx6d.data.entity.BookNoteEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SyncDtosTest {

    private val gson = Gson()

    @Test
    fun parseTimestampMs_handlesIsoUtcOffsetPostgresAndEpochMs() {
        val expectedWithMillis = Instant.parse("2026-01-15T08:30:00.123Z").toEpochMilli()
        val expectedWholeSec = Instant.parse("2026-01-15T08:30:00Z").toEpochMilli()

        assertEquals(expectedWithMillis, parseTimestampMs(JsonPrimitive("2026-01-15T08:30:00.123Z")))
        assertEquals(expectedWholeSec, parseTimestampMs(JsonPrimitive("2026-01-15T08:30:00+00:00")))
        assertEquals(expectedWithMillis, parseTimestampMs(JsonPrimitive("2026-01-15 08:30:00.123+00")))
        assertEquals(expectedWithMillis, parseTimestampMs(JsonPrimitive(expectedWithMillis)))
        assertEquals(expectedWithMillis, parseTimestampMs(JsonPrimitive(expectedWithMillis.toString())))
        assertNull(parseTimestampMs(JsonNull.INSTANCE))
        assertNull(parseTimestampMs(null))
        assertNull(parseTimestampMs(JsonPrimitive("   ")))
    }

    @Test
    fun parseProgressPair_handlesJsonArrayAndJsonString() {
        val arr = JsonArray().apply {
            add(12)
            add(100)
        }
        assertEquals(12 to 100, parseProgressPair(arr))
        assertEquals(12 to 100, parseProgressPair(JsonPrimitive("[12,100]")))
        assertEquals(45 to 320, parseProgressPair(JsonPrimitive("[45, 320]")))
        assertNull(parseProgressPair(JsonNull.INSTANCE))
        assertNull(parseProgressPair(null))
        assertNull(parseProgressPair(JsonPrimitive("")))
    }

    @Test
    fun syncPullResponse_deserializesRealReadestPayload() {
        val json = """
            {
              "books": [
                {
                  "book_hash": "a1b2c3d4e5f60718293a4b5c6d7e8f90",
                  "meta_hash": "meta1234",
                  "format": "EPUB",
                  "title": "三体",
                  "author": "刘慈欣",
                  "source_title": "Three Body",
                  "original_filename": "santi.epub",
                  "group_id": "grp-scifi",
                  "group_name": "科幻",
                  "tags": ["sci-fi", "favorite"],
                  "progress": [12, 100],
                  "reading_status": "reading",
                  "cover_hash": "cov999",
                  "page_count": 380,
                  "metadata": {"publisher": "重庆出版社"},
                  "created_at": "2026-01-10T01:00:00.000Z",
                  "updated_at": "2026-01-15T08:30:00.123Z",
                  "deleted_at": null,
                  "uploaded_at": 1768465800000,
                  "synced_at": "2026-01-15T08:31:00+00:00"
                }
              ],
              "configs": [
                {
                  "book_hash": "a1b2c3d4e5f60718293a4b5c6d7e8f90",
                  "meta_hash": "meta1234",
                  "location": "epubcfi(/6/14!/4/2/1:0)",
                  "xpointer": "/body/DocFragment[7]/body/p[2]",
                  "progress": "[12,100]",
                  "updated_at": "2026-01-15T08:30:00.123Z",
                  "deleted_at": null
                }
              ],
              "notes": [
                {
                  "book_hash": "a1b2c3d4e5f60718293a4b5c6d7e8f90",
                  "meta_hash": "meta1234",
                  "id": "note-1",
                  "type": "annotation",
                  "cfi": "epubcfi(/6/14!/4/2/1:10)",
                  "page": 42,
                  "text": "给岁月以文明",
                  "style": "highlight",
                  "color": "yellow",
                  "note": "经典名句",
                  "created_at": "2026-01-15T08:00:00Z",
                  "updated_at": "2026-01-15T08:30:00.123Z",
                  "deleted_at": null
                }
              ]
            }
        """.trimIndent()

        val resp = gson.fromJson(json, SyncPullResponse::class.java)
        assertNotNull(resp)
        assertEquals(1, resp.books?.size)
        assertEquals(1, resp.configs?.size)
        assertEquals(1, resp.notes?.size)

        val book = resp.books!![0]
        assertEquals("a1b2c3d4e5f60718293a4b5c6d7e8f90", book.bookHash)
        assertEquals("三体", book.title)
        assertEquals(listOf("sci-fi", "favorite"), book.tags)
        assertEquals(12 to 100, parseProgressPair(book.progress))
        assertEquals("{\"publisher\":\"重庆出版社\"}", book.metadata)
        assertEquals(1768465800000L, parseTimestampMs(book.uploadedAt))

        val cfg = resp.configs!![0]
        assertEquals("epubcfi(/6/14!/4/2/1:0)", cfg.location)
        assertEquals(12 to 100, parseProgressPair(cfg.progress))
        assertEquals(6, parseSpineIndexFromCfi(cfg.location))

        val note = resp.notes!![0]
        assertEquals("note-1", note.id)
        assertEquals("给岁月以文明", note.text)
        assertEquals("经典名句", note.note)
    }

    @Test
    fun mergeBook_newerRemoteWinsWithoutLosingLocalPaths() {
        val local = BookEntity(
            bookHash = "bookhash01",
            format = "EPUB",
            title = "Old Title",
            author = "Old Author",
            localFilePath = "/data/user/0/com.wdr.readestx6d/files/books/bookhash01.epub",
            localCoverPath = "/data/user/0/com.wdr.readestx6d/files/covers/bookhash01.png",
            fileSize = 2048000L,
            progressCurrent = 5,
            progressTotal = 100,
            readingStatus = "reading",
            createdAt = 1000L,
            updatedAt = 2000L,
            dirty = true
        )

        val remote = DbBookDto(
            bookHash = "bookhash01",
            format = "EPUB",
            title = "Updated Cloud Title",
            author = "Updated Author",
            progress = JsonPrimitive("[40,100]"),
            readingStatus = "reading",
            createdAt = JsonPrimitive(1000L),
            updatedAt = JsonPrimitive(5000L),
            uploadedAt = JsonPrimitive(4500L)
        )

        val merged = SyncMerge.mergeBook(
            local = local,
            remote = remote,
            tagsSerializer = { gson.toJson(it) },
            nowMs = 6000L
        )

        assertNotNull(merged)
        assertEquals("Updated Cloud Title", merged!!.title)
        assertEquals("Updated Author", merged.author)
        assertEquals(40, merged.progressCurrent)
        assertEquals(100, merged.progressTotal)
        assertEquals(local.localFilePath, merged.localFilePath)
        assertEquals(local.localCoverPath, merged.localCoverPath)
        assertEquals(2048000L, merged.fileSize)
        assertEquals(4500L, merged.uploadedAt)
        assertFalse(merged.dirty)
    }

    @Test
    fun mergeBook_ignoresDummyHash() {
        val dummy = DbBookDto(
            bookHash = READEST_DUMMY_BOOK_HASH,
            format = "EPUB",
            title = "Dummy"
        )
        assertNull(SyncMerge.mergeBook(null, dummy, { gson.toJson(it) }, 1000L))
    }

    @Test
    fun mergeBookNote_tombstoneWinsTies() {
        val local = BookNoteEntity(
            id = "n1",
            bookHash = "bookhash01",
            type = "annotation",
            cfi = "epubcfi(/6/6!/4/2:0)",
            text = "highlight",
            note = "local note",
            createdAt = 1000L,
            updatedAt = 3000L,
            deletedAt = null,
            dirty = true
        )

        val remoteDeletedSameTs = DbBookNoteDto(
            id = "n1",
            bookHash = "bookhash01",
            type = "annotation",
            cfi = "epubcfi(/6/6!/4/2:0)",
            text = "highlight",
            note = "local note",
            createdAt = JsonPrimitive(1000L),
            updatedAt = JsonPrimitive(3000L),
            deletedAt = JsonPrimitive(3000L)
        )

        val merged = SyncMerge.mergeBookNote(local, remoteDeletedSameTs, nowMs = 4000L)
        assertNotNull(merged)
        assertEquals(3000L, merged!!.deletedAt)
        assertFalse(merged.dirty)
    }

    @Test
    fun mergeBookConfig_preservesServerUpdatedAtWhenLocalIsNewer() {
        val local = BookConfigEntity(
            bookHash = "bookhash01",
            location = "epubcfi(/6/20!/4/2:0)",
            progressCurrent = 80,
            progressTotal = 100,
            chapterIndex = 9,
            updatedAt = 9000L,
            serverUpdatedAt = 4000L,
            dirty = true
        )

        val olderRemote = DbBookConfigDto(
            bookHash = "bookhash01",
            location = "epubcfi(/6/10!/4/2:0)",
            progress = JsonPrimitive("[30,100]"),
            updatedAt = JsonPrimitive(6000L)
        )

        val merged = SyncMerge.mergeBookConfig(local, olderRemote)
        assertNotNull(merged)
        assertEquals("epubcfi(/6/20!/4/2:0)", merged!!.location)
        assertEquals(80, merged.progressCurrent)
        assertEquals(9, merged.chapterIndex)
        assertEquals(6000L, merged.serverUpdatedAt)
        assertTrue(merged.dirty)
    }

    @Test
    fun koSyncMd5Hex_matchesRfc1321Vector() {
        assertEquals("5d41402abc4b2a76b9719d911017c592", KoSyncClient.md5Hex("hello"))
    }
}

package com.wdr.readestx6d.sync

import com.google.gson.JsonArray
import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.annotations.JsonAdapter
import com.google.gson.annotations.SerializedName
import com.wdr.readestx6d.data.entity.BookConfigEntity
import com.wdr.readestx6d.data.entity.BookEntity
import com.wdr.readestx6d.data.entity.BookNoteEntity
import java.lang.reflect.Type
import java.time.Instant
import java.time.OffsetDateTime

/** Dummy placeholder hash ignored by Readest sync clients. */
const val READEST_DUMMY_BOOK_HASH = "00000000000000000000000000000000"

/**
 * Summary returned by [SyncManager.syncAll].
 */
data class SyncReport(
    val booksPulled: Int,
    val booksPushed: Int,
    val configsPulled: Int,
    val configsPushed: Int,
    val notesPulled: Int,
    val notesPushed: Int,
    val error: String? = null
)

/**
 * RFC 8628 Device Authorization Grant payload returned by Readest `/api/auth/device/code`.
 */
data class DeviceCodeInfo(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String?,
    val expiresIn: Int,
    val interval: Int
)

/**
 * Authenticated Readest/Supabase session.
 */
data class AuthSession(
    val accessToken: String,
    val refreshToken: String?,
    val expiresAtSec: Long,
    val userId: String,
    val email: String?
)

// ============================================================================
// Outgoing POST /api/sync DTOs (camelCase — verified against readest/readest)
// ============================================================================

data class SyncPushRequest(
    val books: List<PushBookDto>? = null,
    val configs: List<PushBookConfigDto>? = null,
    val notes: List<PushBookNoteDto>? = null
)

data class PushBookDto(
    val hash: String,
    val metaHash: String? = null,
    val format: String,
    val title: String,
    val author: String = "",
    val sourceTitle: String? = null,
    val originalFilename: String? = null,
    val groupId: String? = null,
    val groupName: String? = null,
    val tags: List<String>? = null,
    val progress: List<Int>? = null,
    val readingStatus: String? = null,
    val coverHash: String? = null,
    val pageCount: Int? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val deletedAt: Long? = null,
    val uploadedAt: Long? = null
)

data class PushBookConfigDto(
    val bookHash: String,
    val metaHash: String? = null,
    val location: String? = null,
    val xpointer: String? = null,
    val progress: List<Int>? = null,
    val updatedAt: Long,
    val baseUpdatedAts: List<Long>? = null
)

data class PushBookNoteDto(
    val bookHash: String,
    val metaHash: String? = null,
    val id: String,
    val type: String,
    val cfi: String? = null,
    val page: Int? = null,
    val text: String? = null,
    val style: String? = null,
    val color: String? = null,
    val note: String = "",
    val createdAt: Long,
    val updatedAt: Long,
    val deletedAt: Long? = null
)

// ============================================================================
// Incoming GET/POST /api/sync DTOs (snake_case DBBook / DBBookConfig / DBBookNote)
// ============================================================================

data class SyncPullResponse(
    val books: List<DbBookDto>? = null,
    val configs: List<DbBookConfigDto>? = null,
    val notes: List<DbBookNoteDto>? = null,
    val error: String? = null
)

/**
 * Deserializes a JSON field that may arrive as either a JSON string or an embedded JSON object/array
 * into a String without throwing Gson type mismatch errors.
 */
class FlexibleJsonStringAdapter : JsonDeserializer<String?> {
    override fun deserialize(
        json: JsonElement?,
        typeOfT: Type?,
        context: JsonDeserializationContext?
    ): String? {
        if (json == null || json.isJsonNull) return null
        return if (json.isJsonPrimitive) json.asString else json.toString()
    }
}

data class DbBookDto(
    @SerializedName(value = "book_hash", alternate = ["hash"])
    val bookHash: String? = null,
    @SerializedName(value = "meta_hash", alternate = ["metaHash"])
    val metaHash: String? = null,
    @SerializedName("format")
    val format: String? = null,
    @SerializedName("title")
    val title: String? = null,
    @SerializedName("author")
    val author: String? = null,
    @SerializedName(value = "source_title", alternate = ["sourceTitle"])
    val sourceTitle: String? = null,
    @SerializedName(value = "original_filename", alternate = ["originalFilename"])
    val originalFilename: String? = null,
    @SerializedName(value = "group_id", alternate = ["groupId"])
    val groupId: String? = null,
    @SerializedName(value = "group_name", alternate = ["groupName"])
    val groupName: String? = null,
    @SerializedName(value = "group_updated_at", alternate = ["groupUpdatedAt"])
    val groupUpdatedAt: JsonElement? = null,
    @SerializedName("tags")
    val tags: List<String>? = null,
    @SerializedName("progress")
    val progress: JsonElement? = null,
    @SerializedName(value = "reading_status", alternate = ["readingStatus"])
    val readingStatus: String? = null,
    @SerializedName(value = "reading_status_updated_at", alternate = ["readingStatusUpdatedAt"])
    val readingStatusUpdatedAt: JsonElement? = null,
    @SerializedName(value = "cover_hash", alternate = ["coverHash"])
    val coverHash: String? = null,
    @SerializedName(value = "cover_updated_at", alternate = ["coverUpdatedAt"])
    val coverUpdatedAt: JsonElement? = null,
    @SerializedName(value = "page_count", alternate = ["pageCount"])
    val pageCount: Int? = null,
    @JsonAdapter(FlexibleJsonStringAdapter::class)
    @SerializedName("metadata")
    val metadata: String? = null,
    @SerializedName(value = "metadata_updated_at", alternate = ["metadataUpdatedAt"])
    val metadataUpdatedAt: JsonElement? = null,
    @SerializedName(value = "created_at", alternate = ["createdAt"])
    val createdAt: JsonElement? = null,
    @SerializedName(value = "updated_at", alternate = ["updatedAt"])
    val updatedAt: JsonElement? = null,
    @SerializedName(value = "deleted_at", alternate = ["deletedAt"])
    val deletedAt: JsonElement? = null,
    @SerializedName(value = "uploaded_at", alternate = ["uploadedAt"])
    val uploadedAt: JsonElement? = null,
    @SerializedName(value = "synced_at", alternate = ["syncedAt"])
    val syncedAt: JsonElement? = null
)

data class DbBookConfigDto(
    @SerializedName(value = "book_hash", alternate = ["bookHash"])
    val bookHash: String? = null,
    @SerializedName(value = "meta_hash", alternate = ["metaHash"])
    val metaHash: String? = null,
    @SerializedName("location")
    val location: String? = null,
    @SerializedName("xpointer")
    val xpointer: String? = null,
    @SerializedName("progress")
    val progress: JsonElement? = null,
    @SerializedName(value = "updated_at", alternate = ["updatedAt"])
    val updatedAt: JsonElement? = null,
    @SerializedName(value = "deleted_at", alternate = ["deletedAt"])
    val deletedAt: JsonElement? = null
)

data class DbBookNoteDto(
    @SerializedName(value = "book_hash", alternate = ["bookHash"])
    val bookHash: String? = null,
    @SerializedName(value = "meta_hash", alternate = ["metaHash"])
    val metaHash: String? = null,
    @SerializedName("id")
    val id: String? = null,
    @SerializedName("type")
    val type: String? = null,
    @SerializedName("cfi")
    val cfi: String? = null,
    @SerializedName("page")
    val page: Int? = null,
    @SerializedName("text")
    val text: String? = null,
    @SerializedName("style")
    val style: String? = null,
    @SerializedName("color")
    val color: String? = null,
    @SerializedName("note")
    val note: String? = null,
    @SerializedName(value = "created_at", alternate = ["createdAt"])
    val createdAt: JsonElement? = null,
    @SerializedName(value = "updated_at", alternate = ["updatedAt"])
    val updatedAt: JsonElement? = null,
    @SerializedName(value = "deleted_at", alternate = ["deletedAt"])
    val deletedAt: JsonElement? = null
)

// ============================================================================
// Storage API DTOs
// ============================================================================

data class StorageUploadResponse(
    @SerializedName(value = "uploadUrl", alternate = ["upload_url", "url"])
    val uploadUrl: String? = null,
    @SerializedName(value = "fileKey", alternate = ["file_key", "key"])
    val fileKey: String? = null,
    val error: String? = null
)

data class StorageDownloadResponse(
    @SerializedName(value = "downloadUrl", alternate = ["download_url", "url"])
    val downloadUrl: String? = null,
    val error: String? = null
)

// ============================================================================
// Wire parsing helpers (API 21+ safe via coreLibraryDesugaring)
// ============================================================================

/**
 * Parses a Readest/Supabase timestamp JsonElement that may be:
 * - Epoch milliseconds as a JSON number (e.g. `1736929800123`)
 * - Epoch milliseconds as a numeric string (e.g. `"1736929800123"`)
 * - ISO-8601 UTC or offset timestamp string (e.g. `"2026-01-15T08:30:00.123Z"`, `"2026-01-15T08:30:00+00:00"`,
 *   or Postgres space-separated `"2026-01-15 08:30:00.123+00"`).
 */
fun parseTimestampMs(el: JsonElement?): Long? {
    if (el == null || el is JsonNull || el.isJsonNull) return null
    if (!el.isJsonPrimitive) return null
    val prim = el.asJsonPrimitive
    if (prim.isNumber) {
        return try {
            prim.asBigDecimal.toLong()
        } catch (_: Throwable) {
            prim.asLong
        }
    }
    if (prim.isString) {
        val raw = prim.asString.trim()
        if (raw.isEmpty()) return null
        raw.toLongOrNull()?.let { return it }

        // Normalize Postgres space separator and short +00 / -05 offsets
        val normalized = normalizeIsoTimestamp(raw)
        try {
            return Instant.parse(normalized).toEpochMilli()
        } catch (_: Throwable) {
            // Try OffsetDateTime
        }
        try {
            return OffsetDateTime.parse(normalized).toInstant().toEpochMilli()
        } catch (_: Throwable) {
            return null
        }
    }
    return null
}

private fun normalizeIsoTimestamp(raw: String): String {
    var s = raw.trim()
    if (s.length > 10 && s[10] == ' ') {
        s = s.substring(0, 10) + "T" + s.substring(11)
    }
    // Convert trailing +00 or -05 (without :00) to +00:00 / -05:00 for strict OffsetDateTime parsing
    val len = s.length
    if (len >= 3) {
        val signIdx = len - 3
        val sign = s[signIdx]
        if ((sign == '+' || sign == '-') && s[len - 2].isDigit() && s[len - 1].isDigit()) {
            s = "$s:00"
        }
    }
    return s
}

/**
 * Parses Readest progress pair that may arrive as:
 * - JSON array `[cur, total]` (e.g. `[12, 100]`)
 * - JSON-encoded string `"[12,100]"`
 */
fun parseProgressPair(el: JsonElement?): Pair<Int, Int>? {
    if (el == null || el is JsonNull || el.isJsonNull) return null
    if (el.isJsonArray) {
        return parseProgressArray(el.asJsonArray)
    }
    if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
        val raw = el.asString.trim()
        if (raw.isEmpty()) return null
        try {
            val parsed = JsonParser.parseString(raw)
            if (parsed != null && parsed.isJsonArray) {
                return parseProgressArray(parsed.asJsonArray)
            }
        } catch (_: Throwable) {
            // Fallback for comma-separated "cur,total"
            val parts = raw.removePrefix("[").removeSuffix("]").split(",")
            if (parts.size >= 2) {
                val cur = parts[0].trim().toDoubleOrNull()?.toInt()
                val total = parts[1].trim().toDoubleOrNull()?.toInt()
                if (cur != null && total != null) return cur to total
            }
        }
    }
    return null
}

private fun parseProgressArray(arr: JsonArray): Pair<Int, Int>? {
    if (arr.size() < 2) return null
    val first = arr.get(0)
    val second = arr.get(1)
    if (first == null || second == null || first.isJsonNull || second.isJsonNull) return null
    return try {
        val cur = first.asDouble.toInt()
        val total = second.asDouble.toInt()
        cur to total
    } catch (_: Throwable) {
        null
    }
}

/**
 * Extracts a 0-based spine/chapter index from a standard EPUB CFI string such as
 * `epubcfi(/6/14!/4/2/1:0)` -> `(14 / 2) - 1 = 6`. Returns null if not an EPUB spine CFI.
 */
fun parseSpineIndexFromCfi(cfi: String?): Int? {
    if (cfi.isNullOrBlank()) return null
    val match = CFI_SPINE_REGEX.find(cfi) ?: return null
    val step = match.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
    if (step < 2 || step % 2 != 0) return null
    return (step / 2) - 1
}

private val CFI_SPINE_REGEX = Regex("""epubcfi\(/6/(\d+)""")

// ============================================================================
// Pure-Kotlin LWW Merge Helpers (tested independently of Android/Room)
// ============================================================================

object SyncMerge {

    /**
     * Merges a remote [DbBookDto] into an optional local [BookEntity] using Last-Write-Wins rules.
     *
     * Guarantees:
     * - Ignores dummy hash `00000000000000000000000000000000` or blank hashes.
     * - NEVER erases local `localFilePath`, `localCoverPath`, or `fileSize`.
     * - Tombstone (`deletedAt`) wins timestamp ties.
     */
    fun mergeBook(
        local: BookEntity?,
        remote: DbBookDto,
        tagsSerializer: (List<String>) -> String,
        nowMs: Long = System.currentTimeMillis()
    ): BookEntity? {
        val hash = remote.bookHash?.trim()
        if (hash.isNullOrEmpty() || hash == READEST_DUMMY_BOOK_HASH) return null

        val remoteUpdated = parseTimestampMs(remote.updatedAt) ?: nowMs
        val remoteCreated = parseTimestampMs(remote.createdAt) ?: remoteUpdated
        val remoteDeleted = parseTimestampMs(remote.deletedAt)
        val remoteUploaded = parseTimestampMs(remote.uploadedAt)
        val remoteSynced = parseTimestampMs(remote.syncedAt) ?: nowMs
        val remoteProgress = parseProgressPair(remote.progress)
        val remoteTagsJson = remote.tags?.let { tagsSerializer(it) }

        if (local == null) {
            return BookEntity(
                bookHash = hash,
                metaHash = remote.metaHash,
                format = (remote.format ?: "EPUB").uppercase(),
                title = remote.title?.takeIf { it.isNotBlank() } ?: hash,
                author = remote.author ?: "",
                sourceTitle = remote.sourceTitle,
                originalFilename = remote.originalFilename,
                groupId = remote.groupId,
                groupName = remote.groupName,
                groupUpdatedAt = parseTimestampMs(remote.groupUpdatedAt),
                tagsJson = remoteTagsJson,
                progressCurrent = remoteProgress?.first ?: 0,
                progressTotal = remoteProgress?.second ?: 0,
                readingStatus = remote.readingStatus ?: "unread",
                readingStatusUpdatedAt = parseTimestampMs(remote.readingStatusUpdatedAt),
                coverHash = remote.coverHash,
                coverUpdatedAt = parseTimestampMs(remote.coverUpdatedAt),
                pageCount = remote.pageCount,
                metadataJson = remote.metadata,
                metadataUpdatedAt = parseTimestampMs(remote.metadataUpdatedAt),
                localFilePath = null,
                localCoverPath = null,
                fileSize = 0L,
                createdAt = remoteCreated,
                updatedAt = remoteUpdated,
                deletedAt = remoteDeleted,
                uploadedAt = remoteUploaded,
                syncedAt = remoteSynced,
                dirty = false
            )
        }

        val remoteEffective = maxOf(remoteUpdated, remoteDeleted ?: 0L)
        val localEffective = maxOf(local.updatedAt, local.deletedAt ?: 0L)
        val remoteWins = remoteEffective > localEffective ||
            (remoteEffective == localEffective && remoteDeleted != null && local.deletedAt == null)

        val mergedUploadedAt = maxNullable(local.uploadedAt, remoteUploaded)

        return if (remoteWins) {
            local.copy(
                metaHash = remote.metaHash ?: local.metaHash,
                format = remote.format?.takeIf { it.isNotBlank() }?.uppercase() ?: local.format,
                title = remote.title?.takeIf { it.isNotBlank() } ?: local.title,
                author = remote.author ?: local.author,
                sourceTitle = remote.sourceTitle ?: local.sourceTitle,
                originalFilename = remote.originalFilename ?: local.originalFilename,
                groupId = remote.groupId ?: local.groupId,
                groupName = remote.groupName ?: local.groupName,
                groupUpdatedAt = parseTimestampMs(remote.groupUpdatedAt) ?: local.groupUpdatedAt,
                tagsJson = remoteTagsJson ?: local.tagsJson,
                progressCurrent = remoteProgress?.first ?: local.progressCurrent,
                progressTotal = remoteProgress?.second ?: local.progressTotal,
                readingStatus = remote.readingStatus ?: local.readingStatus,
                readingStatusUpdatedAt = parseTimestampMs(remote.readingStatusUpdatedAt)
                    ?: local.readingStatusUpdatedAt,
                coverHash = remote.coverHash ?: local.coverHash,
                coverUpdatedAt = parseTimestampMs(remote.coverUpdatedAt) ?: local.coverUpdatedAt,
                pageCount = remote.pageCount ?: local.pageCount,
                metadataJson = remote.metadata ?: local.metadataJson,
                metadataUpdatedAt = parseTimestampMs(remote.metadataUpdatedAt)
                    ?: local.metadataUpdatedAt,
                // Strictly preserve local file paths & size
                localFilePath = local.localFilePath,
                localCoverPath = local.localCoverPath,
                fileSize = local.fileSize,
                createdAt = minOf(local.createdAt, remoteCreated),
                updatedAt = remoteUpdated,
                deletedAt = remoteDeleted,
                uploadedAt = mergedUploadedAt,
                syncedAt = nowMs,
                dirty = false
            )
        } else {
            // Local is newer (or equal without remote tombstone): keep local edits, enrich cloud timestamps
            local.copy(
                metaHash = local.metaHash ?: remote.metaHash,
                uploadedAt = mergedUploadedAt,
                syncedAt = if (!local.dirty) nowMs else local.syncedAt
            )
        }
    }

    /**
     * Merges a remote [DbBookConfigDto] into an optional local [BookConfigEntity].
     */
    fun mergeBookConfig(
        local: BookConfigEntity?,
        remote: DbBookConfigDto
    ): BookConfigEntity? {
        val hash = remote.bookHash?.trim()
        if (hash.isNullOrEmpty() || hash == READEST_DUMMY_BOOK_HASH) return null

        val remoteUpdated = parseTimestampMs(remote.updatedAt) ?: 0L
        val remoteProgress = parseProgressPair(remote.progress)
        val parsedChapter = parseSpineIndexFromCfi(remote.location)

        if (local == null) {
            return BookConfigEntity(
                bookHash = hash,
                metaHash = remote.metaHash,
                location = remote.location,
                xpointer = remote.xpointer,
                progressCurrent = remoteProgress?.first ?: 0,
                progressTotal = remoteProgress?.second ?: 0,
                chapterIndex = parsedChapter ?: 0,
                charOffset = 0,
                pdfPage = 0,
                updatedAt = remoteUpdated,
                serverUpdatedAt = remoteUpdated,
                dirty = false
            )
        }

        val remoteWins = remoteUpdated > local.updatedAt ||
            (!local.dirty && remoteUpdated >= local.updatedAt)

        return if (remoteWins) {
            val locationChanged = remote.location != null && remote.location != local.location
            local.copy(
                metaHash = remote.metaHash ?: local.metaHash,
                location = remote.location ?: local.location,
                xpointer = remote.xpointer ?: local.xpointer,
                progressCurrent = remoteProgress?.first ?: local.progressCurrent,
                progressTotal = remoteProgress?.second ?: local.progressTotal,
                chapterIndex = if (locationChanged && parsedChapter != null) {
                    parsedChapter
                } else {
                    local.chapterIndex
                },
                updatedAt = remoteUpdated,
                serverUpdatedAt = remoteUpdated,
                dirty = false
            )
        } else {
            // Keep local newer reading position, but track serverUpdatedAt for baseUpdatedAts conflict guard
            local.copy(
                serverUpdatedAt = maxNullable(local.serverUpdatedAt, remoteUpdated)
            )
        }
    }

    /**
     * Merges a remote [DbBookNoteDto] into an optional local [BookNoteEntity].
     * Tombstone (`deletedAt != null`) wins ties on equal timestamps.
     */
    fun mergeBookNote(
        local: BookNoteEntity?,
        remote: DbBookNoteDto,
        nowMs: Long = System.currentTimeMillis()
    ): BookNoteEntity? {
        val hash = remote.bookHash?.trim()
        val id = remote.id?.trim()
        if (hash.isNullOrEmpty() || hash == READEST_DUMMY_BOOK_HASH || id.isNullOrEmpty()) {
            return null
        }

        val remoteUpdated = parseTimestampMs(remote.updatedAt) ?: nowMs
        val remoteCreated = parseTimestampMs(remote.createdAt) ?: remoteUpdated
        val remoteDeleted = parseTimestampMs(remote.deletedAt)
        val parsedChapter = parseSpineIndexFromCfi(remote.cfi)

        if (local == null) {
            return BookNoteEntity(
                id = id,
                bookHash = hash,
                metaHash = remote.metaHash,
                type = remote.type ?: "annotation",
                cfi = remote.cfi,
                page = remote.page,
                chapterIndex = parsedChapter ?: 0,
                startOffset = 0,
                endOffset = 0,
                text = remote.text,
                style = remote.style ?: "highlight",
                color = remote.color ?: "yellow",
                note = remote.note ?: "",
                createdAt = remoteCreated,
                updatedAt = remoteUpdated,
                deletedAt = remoteDeleted,
                dirty = false
            )
        }

        val remoteEff = maxOf(remoteUpdated, remoteDeleted ?: 0L)
        val localEff = maxOf(local.updatedAt, local.deletedAt ?: 0L)
        val remoteWins = remoteEff > localEff ||
            (remoteEff == localEff && remoteDeleted != null && local.deletedAt == null)

        return if (remoteWins) {
            val cfiChanged = remote.cfi != null && remote.cfi != local.cfi
            local.copy(
                metaHash = remote.metaHash ?: local.metaHash,
                type = remote.type ?: local.type,
                cfi = remote.cfi ?: local.cfi,
                page = remote.page ?: local.page,
                chapterIndex = if (cfiChanged && parsedChapter != null) {
                    parsedChapter
                } else {
                    local.chapterIndex
                },
                text = remote.text ?: local.text,
                style = remote.style ?: local.style,
                color = remote.color ?: local.color,
                note = remote.note ?: local.note,
                createdAt = minOf(local.createdAt, remoteCreated),
                updatedAt = remoteUpdated,
                deletedAt = remoteDeleted,
                dirty = false
            )
        } else {
            local
        }
    }

    private fun maxNullable(a: Long?, b: Long?): Long? {
        if (a == null) return b
        if (b == null) return a
        return maxOf(a, b)
    }
}

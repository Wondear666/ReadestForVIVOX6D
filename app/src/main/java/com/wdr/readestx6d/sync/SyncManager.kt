package com.wdr.readestx6d.sync

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.wdr.readestx6d.data.AppDatabase
import com.wdr.readestx6d.data.PreferencesStore
import com.wdr.readestx6d.data.entity.BookConfigEntity
import com.wdr.readestx6d.data.entity.BookEntity
import com.wdr.readestx6d.data.entity.BookNoteEntity
import com.wdr.readestx6d.perf.Mt6752Executors
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale

/**
 * Coordinates multi-device Readest Cloud Sync, Supabase GoTrue / Device-Code Auth,
 * R2/S3 book & cover file transfers, and optional KOReader Sync (KOSync).
 *
 * All heavy network and database operations execute on [Mt6752Executors.syncDispatcher]
 * (2 low-priority threads) so background sync never causes page-turn jank on MT6752.
 */
class SyncManager(
    private val context: Context,
    private val db: AppDatabase,
    private val prefs: PreferencesStore,
    private val httpClient: OkHttpClient
) {
    private val gson = Gson()
    private val authClient = ReadestAuthClient(prefs, httpClient, gson)
    private val syncClient = ReadestSyncClient(prefs, httpClient, gson)
    private val koSyncClient = KoSyncClient(httpClient, gson)

    private val tokenMutex = Mutex()
    private val syncMutex = Mutex()

    private val stringListType = object : TypeToken<List<String>>() {}.type

    // =========================================================================
    // Authentication API
    // =========================================================================

    suspend fun signInWithPassword(email: String, password: String): Result<String> =
        withContext(Mt6752Executors.syncDispatcher) {
            runCatching {
                val session = authClient.signInWithPassword(email, password)
                saveSession(session)
                session.email ?: session.userId
            }
        }

    suspend fun sendEmailOtp(email: String): Result<Unit> =
        withContext(Mt6752Executors.syncDispatcher) {
            runCatching {
                authClient.sendEmailOtp(email)
            }
        }

    suspend fun verifyEmailOtp(email: String, token: String): Result<String> =
        withContext(Mt6752Executors.syncDispatcher) {
            runCatching {
                val session = authClient.verifyEmailOtp(email, token)
                saveSession(session)
                session.email ?: session.userId
            }
        }

    suspend fun requestDeviceCode(): Result<DeviceCodeInfo> =
        withContext(Mt6752Executors.syncDispatcher) {
            runCatching {
                authClient.requestDeviceCode()
            }
        }

    suspend fun pollDeviceToken(deviceCode: String): Result<String?> =
        withContext(Mt6752Executors.syncDispatcher) {
            runCatching {
                val session = authClient.pollDeviceToken(deviceCode) ?: return@runCatching null
                saveSession(session)
                session.email ?: session.userId
            }
        }

    suspend fun signOut() = withContext(Mt6752Executors.syncDispatcher) {
        val currentToken = prefs.accessToken
        if (!currentToken.isNullOrBlank()) {
            authClient.logout(currentToken)
        }
        prefs.clearSession()
    }

    /**
     * Returns a valid access token, transparently refreshing via `refresh_token` if within
     * 120 seconds of expiry.
     */
    suspend fun ensureValidToken(): String = ensureValidTokenInternal(forceRefresh = false)

    private suspend fun ensureValidTokenInternal(forceRefresh: Boolean): String =
        tokenMutex.withLock {
            val token = prefs.accessToken
            if (token.isNullOrBlank()) {
                throw AuthException("尚未登录 Readest 账号")
            }

            val nowSec = System.currentTimeMillis() / 1000L
            val expiresAt = prefs.tokenExpiresAtSec
            val needsRefresh = forceRefresh || (expiresAt > 0L && nowSec >= expiresAt - TOKEN_REFRESH_LEAD_SEC)

            if (!needsRefresh) {
                return@withLock token
            }

            val refresh = prefs.refreshToken
            if (refresh.isNullOrBlank()) {
                if (forceRefresh) {
                    throw AuthException("登录已过期，请重新登录", statusCode = 401)
                }
                return@withLock token
            }

            val refreshed = authClient.refreshSession(refresh)
            saveSession(refreshed)
            refreshed.accessToken
        }

    private suspend fun <T> withAuthRetry(block: (token: String) -> T): T {
        val token = ensureValidTokenInternal(forceRefresh = false)
        return try {
            block(token)
        } catch (e: SyncHttpException) {
            if (e.statusCode == 401 && !prefs.refreshToken.isNullOrBlank()) {
                val newToken = ensureValidTokenInternal(forceRefresh = true)
                block(newToken)
            } else {
                throw e
            }
        }
    }

    private fun saveSession(session: AuthSession) {
        prefs.saveSession(
            accessToken = session.accessToken,
            refreshToken = session.refreshToken,
            expiresAtSec = session.expiresAtSec,
            userId = session.userId,
            email = session.email
        )
    }

    // =========================================================================
    // Full Library & Metadata Sync
    // =========================================================================

    suspend fun syncAll(): SyncReport = withContext(Mt6752Executors.syncDispatcher) {
        if (!prefs.isLoggedIn) {
            return@withContext SyncReport(0, 0, 0, 0, 0, 0, error = "未登录 Readest 账号")
        }

        syncMutex.withLock {
            try {
                val nowMs = System.currentTimeMillis()
                val sinceMs = computeSyncSinceMs(prefs.lastSyncedAtMs, nowMs)

                // 1. Pull remote books (paginated, limit=1000, ignoring dummy hash)
                val remoteBooks = pullAllBooks(sinceMs)
                val booksPulled = mergeRemoteBooks(remoteBooks, nowMs)

                // 2. Pull remote configs
                val configsResp = withAuthRetry { token ->
                    syncClient.pullChanges(token = token, sinceMs = sinceMs, type = "configs")
                }
                val configsPulled = mergeRemoteConfigs(configsResp.configs.orEmpty())

                // 3. Pull remote notes
                val notesResp = withAuthRetry { token ->
                    syncClient.pullChanges(token = token, sinceMs = sinceMs, type = "notes")
                }
                val notesPulled = mergeRemoteNotes(notesResp.notes.orEmpty(), nowMs)

                // 4. Push dirty local books, configs, notes
                val dirtyBooks = db.bookDao().getDirtyBooks()
                    .filter { it.bookHash.isNotBlank() && it.bookHash != READEST_DUMMY_BOOK_HASH }
                val dirtyConfigs = db.bookConfigDao().getDirtyConfigs()
                    .filter { it.bookHash.isNotBlank() && it.bookHash != READEST_DUMMY_BOOK_HASH }
                val dirtyNotes = db.bookNoteDao().getDirtyNotes()
                    .filter {
                        it.bookHash.isNotBlank() &&
                            it.bookHash != READEST_DUMMY_BOOK_HASH &&
                            it.id.isNotBlank()
                    }

                var booksPushed = 0
                var configsPushed = 0
                var notesPushed = 0

                if (dirtyBooks.isNotEmpty() || dirtyConfigs.isNotEmpty() || dirtyNotes.isNotEmpty()) {
                    val pushReq = SyncPushRequest(
                        books = dirtyBooks.map { it.toPushDto() }.takeIf { it.isNotEmpty() },
                        configs = dirtyConfigs.map { it.toPushDto() }.takeIf { it.isNotEmpty() },
                        notes = dirtyNotes.map { it.toPushDto() }.takeIf { it.isNotEmpty() }
                    )

                    val pushResp = withAuthRetry { token ->
                        syncClient.pushChanges(token, pushReq)
                    }

                    val pushCompletedMs = System.currentTimeMillis()
                    applyPushResponseAndClearDirty(
                        pushedBooks = dirtyBooks,
                        pushedConfigs = dirtyConfigs,
                        pushedNotes = dirtyNotes,
                        response = pushResp,
                        syncedAtMs = pushCompletedMs
                    )

                    booksPushed = dirtyBooks.size
                    configsPushed = dirtyConfigs.size
                    notesPushed = dirtyNotes.size
                }

                prefs.lastSyncedAtMs = System.currentTimeMillis()

                // 5. Best-effort background upload of newly imported local books if enabled
                if (prefs.uploadBooksToCloud) {
                    val pendingUploads = db.bookDao().getActiveBooks()
                        .filter { it.uploadedAt == null && it.isDownloaded }
                    for (book in pendingUploads) {
                        try {
                            uploadBookFileInternal(book)
                        } catch (_: Throwable) {
                            // Non-fatal: keep metadata sync successful even if one upload fails
                        }
                    }
                }

                SyncReport(
                    booksPulled = booksPulled,
                    booksPushed = booksPushed,
                    configsPulled = configsPulled,
                    configsPushed = configsPushed,
                    notesPulled = notesPulled,
                    notesPushed = notesPushed
                )
            } catch (e: Throwable) {
                SyncReport(
                    booksPulled = 0,
                    booksPushed = 0,
                    configsPulled = 0,
                    configsPushed = 0,
                    notesPulled = 0,
                    notesPushed = 0,
                    error = e.message ?: e.javaClass.simpleName
                )
            }
        }
    }

    /**
     * Fast single-book push+pull for reading progress and notes (e.g. on chapter turn / reader exit),
     * plus optional KOReader Sync (KOSync) when configured.
     */
    suspend fun syncBookProgress(bookHash: String): Result<Unit> =
        withContext(Mt6752Executors.syncDispatcher) {
            runCatching {
                if (bookHash.isBlank() || bookHash == READEST_DUMMY_BOOK_HASH) {
                    return@runCatching
                }

                var lastError: Throwable? = null

                // 1. Readest Cloud single-book sync
                if (prefs.isLoggedIn) {
                    try {
                        syncSingleBookWithReadest(bookHash)
                    } catch (e: Throwable) {
                        lastError = e
                    }
                }

                // 2. Optional KOSync
                if (prefs.kosyncEnabled &&
                    prefs.kosyncUsername.isNotBlank() &&
                    prefs.kosyncPasswordMd5.isNotBlank()
                ) {
                    try {
                        syncSingleBookWithKoSync(bookHash)
                    } catch (e: Throwable) {
                        if (lastError == null) lastError = e
                    }
                }

                if (lastError != null) throw lastError
            }
        }

    private suspend fun syncSingleBookWithReadest(bookHash: String) {
        val nowMs = System.currentTimeMillis()

        // Pull latest config & notes for this book
        val pullResp = withAuthRetry { token ->
            syncClient.pullChanges(token = token, sinceMs = 0L, bookHash = bookHash)
        }
        mergeRemoteBooks(pullResp.books.orEmpty(), nowMs)
        mergeRemoteConfigs(pullResp.configs.orEmpty())
        mergeRemoteNotes(pullResp.notes.orEmpty(), nowMs)

        // Push local dirty records for this book
        val localBook = db.bookDao().getByHash(bookHash)?.takeIf { it.dirty }
        val localConfig = db.bookConfigDao().getByHash(bookHash)?.takeIf { it.dirty }
        val localNotes = db.bookNoteDao().getDirtyNotes().filter { it.bookHash == bookHash }

        if (localBook != null || localConfig != null || localNotes.isNotEmpty()) {
            val pushBooks = listOfNotNull(localBook)
            val pushConfigs = listOfNotNull(localConfig)
            val pushReq = SyncPushRequest(
                books = pushBooks.map { it.toPushDto() }.takeIf { it.isNotEmpty() },
                configs = pushConfigs.map { it.toPushDto() }.takeIf { it.isNotEmpty() },
                notes = localNotes.map { it.toPushDto() }.takeIf { it.isNotEmpty() }
            )
            val pushResp = withAuthRetry { token ->
                syncClient.pushChanges(token, pushReq)
            }
            applyPushResponseAndClearDirty(
                pushedBooks = pushBooks,
                pushedConfigs = pushConfigs,
                pushedNotes = localNotes,
                response = pushResp,
                syncedAtMs = System.currentTimeMillis()
            )
        }
    }

    private suspend fun syncSingleBookWithKoSync(bookHash: String) {
        val serverUrl = prefs.kosyncServerUrl
        val user = prefs.kosyncUsername
        val passMd5 = prefs.kosyncPasswordMd5

        val localCfg = db.bookConfigDao().getByHash(bookHash)
        val localBook = db.bookDao().getByHash(bookHash)
        val remote = koSyncClient.getProgress(serverUrl, user, passMd5, bookHash)

        val remoteTsMs = (remote?.timestamp ?: 0L) * 1000L
        val localTsMs = localCfg?.updatedAt ?: localBook?.updatedAt ?: 0L

        if (remote != null && remoteTsMs > localTsMs) {
            val pct = (remote.percentage ?: 0.0).coerceIn(0.0, 1.0)
            val total = (localCfg?.progressTotal ?: localBook?.progressTotal ?: 0).let {
                if (it > 0) it else 1000
            }
            val current = (pct * total).toInt().coerceIn(0, total)
            val mergedCfg = (localCfg ?: BookConfigEntity(bookHash = bookHash)).copy(
                xpointer = remote.progress ?: localCfg?.xpointer,
                progressCurrent = current,
                progressTotal = total,
                updatedAt = remoteTsMs,
                dirty = true
            )
            db.bookConfigDao().upsert(mergedCfg)
            if (localBook != null) {
                val status = when {
                    pct >= 0.99 -> "finished"
                    pct > 0.0 -> "reading"
                    else -> localBook.readingStatus
                }
                db.bookDao().updateProgress(bookHash, current, total, status, remoteTsMs)
            }
        } else if (localCfg != null || localBook != null) {
            val cur = localCfg?.progressCurrent ?: localBook?.progressCurrent ?: 0
            val total = localCfg?.progressTotal ?: localBook?.progressTotal ?: 0
            val percentage = if (total > 0) (cur.toDouble() / total.toDouble()).coerceIn(0.0, 1.0) else 0.0
            val progressStr = localCfg?.xpointer
                ?: localCfg?.location
                ?: "$cur/$total"
            koSyncClient.putProgress(
                serverUrl = serverUrl,
                username = user,
                passwordMd5 = passMd5,
                documentDigest = bookHash,
                progress = progressStr,
                percentage = percentage
            )
        }
    }

    // =========================================================================
    // Book & Cover Cloud File Transfers
    // =========================================================================

    suspend fun downloadBookFile(
        book: BookEntity,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Result<File> = withContext(Mt6752Executors.syncDispatcher) {
        runCatching {
            val userId = prefs.userId
                ?: throw AuthException("尚未登录 Readest 账号")
            val ext = normalizeExtension(book.format)
            val booksDir = File(context.filesDir, "books").apply { mkdirs() }
            val destFile = File(booksDir, "${book.bookHash}.$ext")

            val candidateKeys = discoverBookFileKeys(userId, book, ext)
            if (candidateKeys.isEmpty()) {
                throw SyncHttpException(404, "云端未找到该书籍文件")
            }

            var lastError: Throwable? = null
            for (fileKey in candidateKeys) {
                try {
                    val downloadUrl = withAuthRetry { token ->
                        syncClient.requestDownloadUrl(token, fileKey)
                    }
                    syncClient.downloadFile(downloadUrl, destFile, onProgress)
                    db.bookDao().updateLocalFile(
                        hash = book.bookHash,
                        path = destFile.absolutePath,
                        size = destFile.length()
                    )
                    return@runCatching destFile
                } catch (e: Throwable) {
                    lastError = e
                }
            }

            throw lastError ?: SyncHttpException(404, "下载书籍文件失败")
        }
    }

    suspend fun downloadBookCover(book: BookEntity): Result<File?> =
        withContext(Mt6752Executors.syncDispatcher) {
            runCatching {
                val existingPath = book.localCoverPath
                if (!existingPath.isNullOrBlank()) {
                    val existingFile = File(existingPath)
                    if (existingFile.exists() && existingFile.length() > 0L) {
                        return@runCatching existingFile
                    }
                }

                val userId = prefs.userId ?: return@runCatching null
                val coversDir = File(context.filesDir, "covers").apply { mkdirs() }
                val destCover = File(coversDir, "${book.bookHash}.png")

                val coverKeys = LinkedHashSet<String>()
                coverKeys.add("$userId/Readest/Books/${book.bookHash}/cover.png")

                // Also discover alternate cover extensions (e.g. cover.jpg / cover.webp) if present
                try {
                    val listed = withAuthRetry { token ->
                        syncClient.listBookFiles(token, book.bookHash)
                    }
                    for (rawKey in listed) {
                        val lower = rawKey.lowercase(Locale.US)
                        val fileName = lower.substringAfterLast('/')
                        if (fileName.startsWith("cover.")) {
                            coverKeys.add(normalizeFullFileKey(userId, book.bookHash, rawKey))
                        }
                    }
                } catch (_: Throwable) {
                    // Best-effort discovery
                }

                for (key in coverKeys) {
                    try {
                        val url = withAuthRetry { token ->
                            syncClient.requestDownloadUrl(token, key)
                        }
                        syncClient.downloadFile(url, destCover)
                        if (destCover.exists() && destCover.length() > 0L) {
                            db.bookDao().updateLocalCover(
                                hash = book.bookHash,
                                coverPath = destCover.absolutePath,
                                coverHash = book.coverHash
                            )
                            return@runCatching destCover
                        }
                    } catch (e: SyncHttpException) {
                        if (e.statusCode == 404 || e.statusCode == 400) {
                            continue
                        }
                        throw e
                    }
                }

                null
            }
        }

    suspend fun uploadBookFile(book: BookEntity): Result<Unit> =
        withContext(Mt6752Executors.syncDispatcher) {
            runCatching {
                uploadBookFileInternal(book)
            }
        }

    private suspend fun uploadBookFileInternal(book: BookEntity) {
        val localPath = book.localFilePath
        if (localPath.isNullOrBlank()) {
            throw IllegalStateException("本地书籍文件路径为空")
        }
        val file = File(localPath)
        if (!file.exists() || !file.isFile) {
            throw IllegalStateException("本地书籍文件不存在: $localPath")
        }

        val ext = normalizeExtension(book.format)
        val safeFileName = book.originalFilename?.takeIf { it.isNotBlank() }
            ?: "${sanitizeFilename(book.title).ifBlank { book.bookHash }}.$ext"

        val uploadInfo = withAuthRetry { token ->
            syncClient.requestUploadUrl(
                token = token,
                fileName = safeFileName,
                fileSize = file.length(),
                bookHash = book.bookHash
            )
        }
        val uploadUrl = uploadInfo.uploadUrl
            ?: throw SyncHttpException(0, "上传链接为空")

        syncClient.putFileToPresignedUrl(
            uploadUrl = uploadUrl,
            file = file,
            contentType = mimeTypeForFormat(ext)
        )

        // Best-effort cover upload alongside the book
        val coverPath = book.localCoverPath
        if (!coverPath.isNullOrBlank()) {
            val coverFile = File(coverPath)
            if (coverFile.exists() && coverFile.length() > 0L) {
                try {
                    val coverUpload = withAuthRetry { token ->
                        syncClient.requestUploadUrl(
                            token = token,
                            fileName = "cover.png",
                            fileSize = coverFile.length(),
                            bookHash = book.bookHash
                        )
                    }
                    coverUpload.uploadUrl?.let { url ->
                        syncClient.putFileToPresignedUrl(url, coverFile, contentType = "image/png")
                    }
                } catch (_: Throwable) {
                    // Cover upload failure should not block book upload completion
                }
            }
        }

        val nowMs = System.currentTimeMillis()
        val updatedBook = book.copy(
            uploadedAt = nowMs,
            updatedAt = maxOf(book.updatedAt, nowMs),
            dirty = true
        )
        db.bookDao().upsert(updatedBook)

        // Immediately sync updated uploadedAt timestamp so other devices see the book in cloud
        try {
            val pushResp = withAuthRetry { token ->
                syncClient.pushChanges(token, SyncPushRequest(books = listOf(updatedBook.toPushDto())))
            }
            applyPushResponseAndClearDirty(
                pushedBooks = listOf(updatedBook),
                pushedConfigs = emptyList(),
                pushedNotes = emptyList(),
                response = pushResp,
                syncedAtMs = System.currentTimeMillis()
            )
        } catch (_: Throwable) {
            // Dirty flag remains true so next syncAll pushes uploadedAt
        }
    }

    suspend fun testKoSync(): Result<Unit> = withContext(Mt6752Executors.syncDispatcher) {
        runCatching {
            koSyncClient.testAuth(
                serverUrl = prefs.kosyncServerUrl,
                username = prefs.kosyncUsername,
                passwordMd5 = prefs.kosyncPasswordMd5
            )
        }
    }

    // =========================================================================
    // Internal Sync & Mapping Helpers
    // =========================================================================

    private suspend fun pullAllBooks(sinceMs: Long): List<DbBookDto> {
        val collected = ArrayList<DbBookDto>()
        val seenHashes = HashSet<String>()
        var offset = 0

        for (page in 0 until MAX_BOOK_PULL_PAGES) {
            val resp = withAuthRetry { token ->
                syncClient.pullChanges(
                    token = token,
                    sinceMs = sinceMs,
                    type = "books",
                    limit = ReadestSyncClient.DEFAULT_PULL_LIMIT,
                    offset = offset
                )
            }
            val batch = resp.books.orEmpty()
            if (batch.isEmpty()) break

            var newCount = 0
            for (dto in batch) {
                val h = dto.bookHash?.trim()
                if (h.isNullOrEmpty() || h == READEST_DUMMY_BOOK_HASH) continue
                if (seenHashes.add(h)) {
                    collected.add(dto)
                    newCount++
                }
            }

            if (batch.size < ReadestSyncClient.DEFAULT_PULL_LIMIT || newCount == 0) {
                break
            }
            offset += batch.size
        }

        return collected
    }

    private suspend fun mergeRemoteBooks(remoteBooks: List<DbBookDto>, nowMs: Long): Int {
        var count = 0
        for (remote in remoteBooks) {
            val hash = remote.bookHash?.trim()
            if (hash.isNullOrEmpty() || hash == READEST_DUMMY_BOOK_HASH) continue
            val local = db.bookDao().getByHash(hash)
            val merged = SyncMerge.mergeBook(
                local = local,
                remote = remote,
                tagsSerializer = { tags -> gson.toJson(tags) },
                nowMs = nowMs
            ) ?: continue
            db.bookDao().upsert(merged)
            count++
        }
        return count
    }

    private suspend fun mergeRemoteConfigs(remoteConfigs: List<DbBookConfigDto>): Int {
        var count = 0
        for (remote in remoteConfigs) {
            val hash = remote.bookHash?.trim()
            if (hash.isNullOrEmpty() || hash == READEST_DUMMY_BOOK_HASH) continue
            val local = db.bookConfigDao().getByHash(hash)
            val merged = SyncMerge.mergeBookConfig(local, remote) ?: continue
            db.bookConfigDao().upsert(merged)
            count++
        }
        return count
    }

    private suspend fun mergeRemoteNotes(remoteNotes: List<DbBookNoteDto>, nowMs: Long): Int {
        var count = 0
        for (remote in remoteNotes) {
            val hash = remote.bookHash?.trim()
            val id = remote.id?.trim()
            if (hash.isNullOrEmpty() || hash == READEST_DUMMY_BOOK_HASH || id.isNullOrEmpty()) continue
            val local = db.bookNoteDao().getById(hash, id)
            val merged = SyncMerge.mergeBookNote(local, remote, nowMs) ?: continue
            db.bookNoteDao().upsert(merged)
            count++
        }
        return count
    }

    private suspend fun applyPushResponseAndClearDirty(
        pushedBooks: List<BookEntity>,
        pushedConfigs: List<BookConfigEntity>,
        pushedNotes: List<BookNoteEntity>,
        response: SyncPullResponse,
        syncedAtMs: Long
    ) {
        // Apply authoritative server records first
        mergeRemoteBooks(response.books.orEmpty(), syncedAtMs)
        mergeRemoteConfigs(response.configs.orEmpty())
        mergeRemoteNotes(response.notes.orEmpty(), syncedAtMs)

        // Clear dirty flags for pushed items (chunked to respect SQLite bind limits on API 22)
        if (pushedBooks.isNotEmpty()) {
            val hashes = pushedBooks.map { it.bookHash }
            for (chunk in hashes.chunked(SQLITE_BIND_CHUNK_SIZE)) {
                db.bookDao().markSynced(chunk, syncedAtMs)
            }
        }

        val serverConfigTsByHash = HashMap<String, Long>()
        for (dto in response.configs.orEmpty()) {
            val hash = dto.bookHash?.trim() ?: continue
            val ts = parseTimestampMs(dto.updatedAt) ?: continue
            serverConfigTsByHash[hash] = ts
        }
        for (cfg in pushedConfigs) {
            val authoritativeTs = serverConfigTsByHash[cfg.bookHash] ?: cfg.updatedAt
            db.bookConfigDao().markSynced(cfg.bookHash, authoritativeTs)
        }

        for (note in pushedNotes) {
            db.bookNoteDao().markSynced(note.bookHash, note.id)
        }
    }

    private suspend fun discoverBookFileKeys(
        userId: String,
        book: BookEntity,
        ext: String
    ): List<String> {
        val candidates = LinkedHashSet<String>()

        // 1. Authoritative discovery via GET /api/storage/list?bookHash=...
        try {
            val listed = withAuthRetry { token ->
                syncClient.listBookFiles(token, book.bookHash)
            }
            val nonCoverKeys = listed
                .map { normalizeFullFileKey(userId, book.bookHash, it) }
                .filterNot { isCoverFileKey(it) }

            // Prefer matching extension first, then any other non-cover file
            nonCoverKeys
                .filter { it.lowercase(Locale.US).endsWith(".$ext") }
                .forEach { candidates.add(it) }
            nonCoverKeys.forEach { candidates.add(it) }
        } catch (_: Throwable) {
            // Fall through to deterministic path heuristics
        }

        // 2. Fallback deterministic Readest R2 key conventions
        val prefix = "$userId/Readest/Books/${book.bookHash}"
        book.originalFilename?.trim()?.takeIf { it.isNotEmpty() }?.let { orig ->
            candidates.add("$prefix/$orig")
        }
        val safeTitle = sanitizeFilename(book.title)
        if (safeTitle.isNotEmpty()) {
            candidates.add("$prefix/$safeTitle.$ext")
        }
        candidates.add("$prefix/${book.bookHash}.$ext")

        return candidates.toList()
    }

    private fun normalizeFullFileKey(userId: String, bookHash: String, rawKey: String): String {
        val cleaned = rawKey.trim().trimStart('/')
        return if ('/' in cleaned) {
            cleaned
        } else {
            "$userId/Readest/Books/$bookHash/$cleaned"
        }
    }

    private fun isCoverFileKey(key: String): Boolean {
        val fileName = key.lowercase(Locale.US).substringAfterLast('/')
        return fileName == "cover.png" ||
            fileName == "cover.jpg" ||
            fileName == "cover.jpeg" ||
            fileName == "cover.webp"
    }

    private fun BookEntity.toPushDto(): PushBookDto {
        val parsedTags: List<String>? = tagsJson?.takeIf { it.isNotBlank() }?.let { raw ->
            try {
                gson.fromJson<List<String>>(raw, stringListType)
            } catch (_: Throwable) {
                null
            }
        }
        return PushBookDto(
            hash = bookHash,
            metaHash = metaHash,
            format = format,
            title = title,
            author = author,
            sourceTitle = sourceTitle,
            originalFilename = originalFilename,
            groupId = groupId,
            groupName = groupName,
            tags = parsedTags,
            progress = if (progressTotal > 0) listOf(progressCurrent, progressTotal) else null,
            readingStatus = readingStatus,
            coverHash = coverHash,
            pageCount = pageCount,
            createdAt = createdAt,
            updatedAt = updatedAt,
            deletedAt = deletedAt,
            uploadedAt = uploadedAt
        )
    }

    private fun BookConfigEntity.toPushDto(): PushBookConfigDto {
        return PushBookConfigDto(
            bookHash = bookHash,
            metaHash = metaHash,
            location = location,
            xpointer = xpointer,
            progress = if (progressTotal > 0) listOf(progressCurrent, progressTotal) else null,
            updatedAt = updatedAt,
            baseUpdatedAts = listOfNotNull(serverUpdatedAt).takeIf { it.isNotEmpty() }
        )
    }

    private fun BookNoteEntity.toPushDto(): PushBookNoteDto {
        return PushBookNoteDto(
            bookHash = bookHash,
            metaHash = metaHash,
            id = id,
            type = type,
            cfi = cfi,
            page = page,
            text = text,
            style = style,
            color = color,
            note = note,
            createdAt = createdAt,
            updatedAt = updatedAt,
            deletedAt = deletedAt
        )
    }

    private fun computeSyncSinceMs(lastSyncedAtMs: Long, nowMs: Long): Long {
        if (lastSyncedAtMs <= 0L) return 0L
        if (nowMs - lastSyncedAtMs > FULL_RESYNC_THRESHOLD_MS) return 0L
        return (lastSyncedAtMs - SYNC_LOOKBACK_MS).coerceAtLeast(0L)
    }

    private fun normalizeExtension(format: String): String {
        val cleaned = format.trim().lowercase(Locale.US).removePrefix(".")
        return if (cleaned.isEmpty()) "epub" else cleaned
    }

    private fun sanitizeFilename(name: String): String {
        return name.trim()
            .replace(INVALID_FILENAME_CHARS, "_")
            .take(120)
            .trim('.', ' ')
    }

    private fun mimeTypeForFormat(ext: String): String = when (ext.lowercase(Locale.US)) {
        "epub" -> "application/epub+zip"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain; charset=utf-8"
        "cbz" -> "application/vnd.comicbook+zip"
        "fb2" -> "application/x-fictionbook+xml"
        else -> "application/octet-stream"
    }

    companion object {
        private const val TOKEN_REFRESH_LEAD_SEC = 120L
        private const val SYNC_LOOKBACK_MS = 86_400_000L // 1 day lookback matching upstream Readest
        private const val FULL_RESYNC_THRESHOLD_MS = 3L * 86_400_000L // 3 days -> full resync
        private const val MAX_BOOK_PULL_PAGES = 50
        private const val SQLITE_BIND_CHUNK_SIZE = 500
        private val INVALID_FILENAME_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F]""")
    }
}

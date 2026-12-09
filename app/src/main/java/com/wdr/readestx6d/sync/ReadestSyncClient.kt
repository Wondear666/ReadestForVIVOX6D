package com.wdr.readestx6d.sync

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wdr.readestx6d.data.PreferencesStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

class SyncHttpException(
    val statusCode: Int,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * Low-level HTTP client for Readest `/api/sync` and `/api/storage` endpoints.
 *
 * Designed for low-RAM Android 5.1 devices (Vivo X6D):
 * - Streams uploads directly from [File] via `asRequestBody`.
 * - Streams downloads directly to disk with a 16KB buffer + atomic `.part` rename.
 * - Batches `POST /api/sync` book arrays in chunks of [BOOKS_PUSH_BATCH_SIZE] (100).
 */
class ReadestSyncClient(
    private val prefs: PreferencesStore,
    private val httpClient: OkHttpClient,
    private val gson: Gson = Gson()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * `GET ${apiBaseUrl}/sync?since=...&type=...&book=...&limit=...&offset=...`
     */
    fun pullChanges(
        token: String,
        sinceMs: Long,
        type: String? = null,
        bookHash: String? = null,
        limit: Int? = null,
        offset: Int? = null
    ): SyncPullResponse {
        val baseUrl = "${prefs.apiBaseUrl.trimEnd('/')}/sync"
        val httpUrlBuilder = baseUrl.toHttpUrlOrNull()?.newBuilder()
            ?: throw SyncHttpException(0, "无效的同步服务器地址: $baseUrl")

        httpUrlBuilder.addQueryParameter("since", sinceMs.coerceAtLeast(0L).toString())
        if (!type.isNullOrBlank()) {
            httpUrlBuilder.addQueryParameter("type", type)
        }
        if (!bookHash.isNullOrBlank()) {
            httpUrlBuilder.addQueryParameter("book", bookHash)
        }
        if (limit != null && limit > 0) {
            httpUrlBuilder.addQueryParameter("limit", limit.toString())
        }
        if (offset != null && offset > 0) {
            httpUrlBuilder.addQueryParameter("offset", offset.toString())
        }

        val req = Request.Builder()
            .url(httpUrlBuilder.build())
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw SyncHttpException(resp.code, extractError(raw, "拉取同步数据失败 (${resp.code})"))
            }
            if (raw.isBlank()) return SyncPullResponse()
            return gson.fromJson(raw, SyncPullResponse::class.java) ?: SyncPullResponse()
        }
    }

    /**
     * `POST ${apiBaseUrl}/sync`
     *
     * Automatically batches `books` into chunks of [BOOKS_PUSH_BATCH_SIZE] (100), matching
     * upstream Readest behavior, and aggregates the authoritative responses.
     */
    fun pushChanges(token: String, request: SyncPushRequest): SyncPullResponse {
        val books = request.books.orEmpty()
        val configs = request.configs?.takeIf { it.isNotEmpty() }
        val notes = request.notes?.takeIf { it.isNotEmpty() }

        if (books.size <= BOOKS_PUSH_BATCH_SIZE) {
            val cleaned = SyncPushRequest(
                books = books.takeIf { it.isNotEmpty() },
                configs = configs,
                notes = notes
            )
            if (cleaned.books == null && cleaned.configs == null && cleaned.notes == null) {
                return SyncPullResponse()
            }
            return executeSinglePush(token, cleaned)
        }

        val mergedBooks = ArrayList<DbBookDto>()
        val mergedConfigs = ArrayList<DbBookConfigDto>()
        val mergedNotes = ArrayList<DbBookNoteDto>()

        val chunks = books.chunked(BOOKS_PUSH_BATCH_SIZE)
        for (idx in chunks.indices) {
            val isLast = idx == chunks.lastIndex
            val batchReq = SyncPushRequest(
                books = chunks[idx],
                configs = if (isLast) configs else null,
                notes = if (isLast) notes else null
            )
            val batchResp = executeSinglePush(token, batchReq)
            batchResp.books?.let { mergedBooks.addAll(it) }
            batchResp.configs?.let { mergedConfigs.addAll(it) }
            batchResp.notes?.let { mergedNotes.addAll(it) }
        }

        return SyncPullResponse(
            books = mergedBooks,
            configs = mergedConfigs,
            notes = mergedNotes
        )
    }

    private fun executeSinglePush(token: String, request: SyncPushRequest): SyncPullResponse {
        val url = "${prefs.apiBaseUrl.trimEnd('/')}/sync"
        val bodyJson = gson.toJson(request)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw SyncHttpException(resp.code, extractError(raw, "推送同步数据失败 (${resp.code})"))
            }
            if (raw.isBlank()) return SyncPullResponse()
            return gson.fromJson(raw, SyncPullResponse::class.java) ?: SyncPullResponse()
        }
    }

    /**
     * `POST ${apiBaseUrl}/storage/upload` -> presigned R2/S3 upload URL.
     */
    fun requestUploadUrl(
        token: String,
        fileName: String,
        fileSize: Long,
        bookHash: String
    ): StorageUploadResponse {
        val url = "${prefs.apiBaseUrl.trimEnd('/')}/storage/upload"
        val payload = JsonObject().apply {
            addProperty("fileName", fileName)
            addProperty("fileSize", fileSize)
            addProperty("bookHash", bookHash)
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(gson.toJson(payload).toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw SyncHttpException(resp.code, extractError(raw, "申请上传地址失败 (${resp.code})"))
            }
            val parsed = gson.fromJson(raw, StorageUploadResponse::class.java)
                ?: throw SyncHttpException(resp.code, "上传地址响应为空")
            if (parsed.uploadUrl.isNullOrBlank()) {
                throw SyncHttpException(resp.code, parsed.error ?: "缺少 uploadUrl")
            }
            return parsed
        }
    }

    /**
     * Uploads a local file directly to a presigned R2/S3 URL without loading it into memory.
     */
    fun putFileToPresignedUrl(
        uploadUrl: String,
        file: File,
        contentType: String = "application/octet-stream"
    ) {
        val req = Request.Builder()
            .url(uploadUrl)
            .put(file.asRequestBody(contentType.toMediaType()))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw SyncHttpException(
                    resp.code,
                    "文件上传失败 (${resp.code}): ${errBody.take(200)}"
                )
            }
        }
    }

    /**
     * `GET ${apiBaseUrl}/storage/download?fileKey=...` -> presigned download URL.
     */
    fun requestDownloadUrl(token: String, fileKey: String): String {
        val baseUrl = "${prefs.apiBaseUrl.trimEnd('/')}/storage/download"
        val httpUrl = baseUrl.toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("fileKey", fileKey)
            ?.build()
            ?: throw SyncHttpException(0, "无效的下载地址: $baseUrl")

        val req = Request.Builder()
            .url(httpUrl)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw SyncHttpException(resp.code, extractError(raw, "获取下载链接失败 (${resp.code})"))
            }
            val parsed = gson.fromJson(raw, StorageDownloadResponse::class.java)
            return parsed?.downloadUrl?.takeIf { it.isNotBlank() }
                ?: throw SyncHttpException(resp.code, parsed?.error ?: "下载链接为空")
        }
    }

    /**
     * `GET ${apiBaseUrl}/storage/list?bookHash=...&page=1&pageSize=20`
     *
     * Discovers exact R2/S3 `fileKey`s stored for [bookHash] regardless of whether the original
     * uploading client used `${title}.${ext}` or `${bookHash}.${ext}`.
     */
    fun listBookFiles(token: String, bookHash: String): List<String> {
        val baseUrl = "${prefs.apiBaseUrl.trimEnd('/')}/storage/list"
        val httpUrl = baseUrl.toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("bookHash", bookHash)
            ?.addQueryParameter("page", "1")
            ?.addQueryParameter("pageSize", "20")
            ?.build()
            ?: throw SyncHttpException(0, "无效的文件列表地址: $baseUrl")

        val req = Request.Builder()
            .url(httpUrl)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw SyncHttpException(resp.code, extractError(raw, "查询云端文件列表失败 (${resp.code})"))
            }
            return parseFileKeys(raw)
        }
    }

    /**
     * Streams a remote file directly to [destFile] using a 16KB buffer (zero OOM on large books).
     */
    fun downloadFile(
        url: String,
        destFile: File,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ) {
        destFile.parentFile?.mkdirs()
        val tempFile = File(destFile.parentFile, "${destFile.name}.part")

        val req = Request.Builder()
            .url(url)
            .get()
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw SyncHttpException(resp.code, "下载文件失败 (${resp.code})")
                }
                val body = resp.body ?: throw SyncHttpException(resp.code, "下载响应为空")
                val totalBytes = body.contentLength()
                var downloaded = 0L
                val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress?.invoke(downloaded, totalBytes)
                        }
                        output.flush()
                    }
                }
            }

            if (destFile.exists()) {
                destFile.delete()
            }
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }
        } catch (e: Throwable) {
            if (tempFile.exists()) {
                tempFile.delete()
            }
            throw e
        }
    }

    private fun parseFileKeys(rawJson: String): List<String> {
        if (rawJson.isBlank()) return emptyList()
        val result = ArrayList<String>()
        try {
            val root = JsonParser.parseString(rawJson)
            when {
                root.isJsonArray -> collectKeysFromArray(root.asJsonArray, result)
                root.isJsonObject -> {
                    val obj = root.asJsonObject
                    for (field in listOf("files", "items", "keys", "data")) {
                        val el = obj.get(field)
                        if (el != null && el.isJsonArray) {
                            collectKeysFromArray(el.asJsonArray, result)
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            return emptyList()
        }
        return result.distinct()
    }

    private fun collectKeysFromArray(arr: Iterable<JsonElement>, out: MutableList<String>) {
        for (item in arr) {
            if (item.isJsonPrimitive && item.asJsonPrimitive.isString) {
                val s = item.asString.trim()
                if (s.isNotEmpty()) out.add(s)
            } else if (item.isJsonObject) {
                val obj = item.asJsonObject
                val key = listOf("key", "fileKey", "file_key", "Key", "name", "path")
                    .firstNotNullOfOrNull { k ->
                        val v = obj.get(k)
                        if (v != null && v.isJsonPrimitive && v.asJsonPrimitive.isString) {
                            v.asString.trim().takeIf { it.isNotEmpty() }
                        } else {
                            null
                        }
                    }
                if (key != null) out.add(key)
            }
        }
    }

    private fun extractError(raw: String, fallback: String): String {
        if (raw.isBlank()) return fallback
        return try {
            val el = JsonParser.parseString(raw)
            if (el.isJsonObject) {
                val obj = el.asJsonObject
                listOf("error", "message", "msg").firstNotNullOfOrNull { k ->
                    val v = obj.get(k)
                    if (v != null && v.isJsonPrimitive) v.asString.takeIf { it.isNotBlank() } else null
                } ?: fallback
            } else {
                fallback
            }
        } catch (_: Throwable) {
            fallback
        }
    }

    companion object {
        const val BOOKS_PUSH_BATCH_SIZE = 100
        const val DEFAULT_PULL_LIMIT = 1000
        private const val DOWNLOAD_BUFFER_SIZE = 16 * 1024
    }
}

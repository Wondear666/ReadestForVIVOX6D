package com.wdr.readestx6d.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest

data class KoSyncProgress(
    @SerializedName("document") val document: String? = null,
    @SerializedName("progress") val progress: String? = null,
    @SerializedName("percentage") val percentage: Double? = null,
    @SerializedName("device") val device: String? = null,
    @SerializedName("device_id") val deviceId: String? = null,
    @SerializedName("timestamp") val timestamp: Long? = null
)

/**
 * Lightweight KOReader Progress Sync (`KOSync`) client.
 *
 * Compatible with `https://sync.koreader.rocks` and self-hosted kosync servers.
 * Authenticates via `X-Auth-User` + `X-Auth-Key` (lowercase MD5 of password).
 */
class KoSyncClient(
    private val httpClient: OkHttpClient,
    private val gson: Gson = Gson()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Tests credentials against `GET {serverUrl}/users/auth`.
     */
    fun testAuth(
        serverUrl: String,
        username: String,
        passwordMd5: String
    ) {
        requireCredentials(username, passwordMd5)
        val url = "${serverUrl.trimEnd('/')}/users/auth"
        val req = Request.Builder()
            .url(url)
            .header("X-Auth-User", username.trim())
            .header("X-Auth-Key", passwordMd5.trim().lowercase())
            .header("Accept", ACCEPT_HEADER)
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val msg = resp.body?.string().orEmpty().take(160)
                throw IOException("KOSync 认证失败 (${resp.code}): $msg")
            }
        }
    }

    /**
     * Fetches remote reading progress for [documentDigest] (`GET {serverUrl}/syncs/progress/{digest}`).
     * Returns `null` if no progress has been stored yet.
     */
    fun getProgress(
        serverUrl: String,
        username: String,
        passwordMd5: String,
        documentDigest: String
    ): KoSyncProgress? {
        requireCredentials(username, passwordMd5)
        val url = "${serverUrl.trimEnd('/')}/syncs/progress/$documentDigest"
        val req = Request.Builder()
            .url(url)
            .header("X-Auth-User", username.trim())
            .header("X-Auth-Key", passwordMd5.trim().lowercase())
            .header("Accept", ACCEPT_HEADER)
            .get()
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("KOSync 获取进度失败 (${resp.code}): ${raw.take(160)}")
            }
            if (raw.isBlank() || raw.trim() == "{}") return null
            val parsed = gson.fromJson(raw, KoSyncProgress::class.java)
            return if (parsed?.progress == null && parsed?.percentage == null) null else parsed
        }
    }

    /**
     * Uploads reading progress (`PUT {serverUrl}/syncs/progress`).
     */
    fun putProgress(
        serverUrl: String,
        username: String,
        passwordMd5: String,
        documentDigest: String,
        progress: String,
        percentage: Double,
        device: String = DEFAULT_DEVICE_NAME,
        deviceId: String = DEFAULT_DEVICE_ID
    ) {
        requireCredentials(username, passwordMd5)
        val url = "${serverUrl.trimEnd('/')}/syncs/progress"
        val payload = JsonObject().apply {
            addProperty("document", documentDigest)
            addProperty("progress", progress)
            addProperty("percentage", percentage.coerceIn(0.0, 1.0))
            addProperty("device", device)
            addProperty("device_id", deviceId)
        }
        val req = Request.Builder()
            .url(url)
            .header("X-Auth-User", username.trim())
            .header("X-Auth-Key", passwordMd5.trim().lowercase())
            .header("Accept", ACCEPT_HEADER)
            .header("Content-Type", "application/json")
            .put(gson.toJson(payload).toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val raw = resp.body?.string().orEmpty()
                throw IOException("KOSync 上传进度失败 (${resp.code}): ${raw.take(160)}")
            }
        }
    }

    private fun requireCredentials(username: String, passwordMd5: String) {
        if (username.isBlank() || passwordMd5.isBlank()) {
            throw IOException("请先填写 KOSync 用户名和密码")
        }
    }

    companion object {
        private const val ACCEPT_HEADER = "application/vnd.koreader.v1+json"
        const val DEFAULT_DEVICE_NAME = "Vivo X6D (ReadestX6D)"
        const val DEFAULT_DEVICE_ID = "readest-vivo-x6d"

        /**
         * Computes lowercase 32-character hex MD5 digest (used for KOSync `X-Auth-Key`).
         */
        fun md5Hex(input: String): String {
            val md = MessageDigest.getInstance("MD5")
            val digest = md.digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )
    }
}

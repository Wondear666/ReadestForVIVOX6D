package com.wdr.readestx6d.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.wdr.readestx6d.data.PreferencesStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class AuthException(message: String, val statusCode: Int = 0, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Readest Cloud Authentication Client.
 *
 * Implements Readest's Supabase GoTrue auth endpoints (password, email OTP, refresh, logout)
 * with Cloudflare proxy-first fallback (`auth-cf.readest.com` -> `supabase.co`), plus
 * RFC 8628 Device Code Grant (`/api/auth/device/code` + `/api/auth/device/token`).
 */
class ReadestAuthClient(
    private val prefs: PreferencesStore,
    private val httpClient: OkHttpClient,
    private val gson: Gson = Gson()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Password login: `POST /auth/v1/token?grant_type=password`.
     */
    fun signInWithPassword(email: String, password: String): AuthSession {
        val payload = JsonObject().apply {
            addProperty("email", email.trim())
            addProperty("password", password)
        }
        val body = executeGoTruePost(
            path = "/auth/v1/token?grant_type=password",
            bodyJson = gson.toJson(payload)
        )
        return parseAuthSession(body, fallbackEmail = email.trim())
    }

    /**
     * Sends a 6-digit email OTP: `POST /auth/v1/otp`.
     */
    fun sendEmailOtp(email: String) {
        val payload = JsonObject().apply {
            addProperty("email", email.trim())
            addProperty("create_user", false)
        }
        executeGoTruePost(
            path = "/auth/v1/otp",
            bodyJson = gson.toJson(payload)
        )
    }

    /**
     * Verifies an email OTP: `POST /auth/v1/verify`.
     */
    fun verifyEmailOtp(email: String, token: String): AuthSession {
        val payload = JsonObject().apply {
            addProperty("email", email.trim())
            addProperty("token", token.trim())
            addProperty("type", "email")
        }
        val body = executeGoTruePost(
            path = "/auth/v1/verify",
            bodyJson = gson.toJson(payload)
        )
        return parseAuthSession(body, fallbackEmail = email.trim())
    }

    /**
     * Refreshes an expiring access token: `POST /auth/v1/token?grant_type=refresh_token`.
     */
    fun refreshSession(refreshToken: String): AuthSession {
        val payload = JsonObject().apply {
            addProperty("refresh_token", refreshToken)
        }
        val body = executeGoTruePost(
            path = "/auth/v1/token?grant_type=refresh_token",
            bodyJson = gson.toJson(payload)
        )
        return parseAuthSession(body, fallbackEmail = prefs.userEmail)
    }

    /**
     * Starts RFC 8628 Device Authorization Grant: `POST ${apiBaseUrl}/auth/device/code`.
     */
    fun requestDeviceCode(): DeviceCodeInfo {
        val url = "${prefs.apiBaseUrl.trimEnd('/')}/auth/device/code"
        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post("{}".toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw AuthException(extractErrorMessage(raw, "设备码获取失败 (${resp.code})"), resp.code)
            }
            val obj = parseJsonObject(raw)
                ?: throw AuthException("设备码响应格式无效")
            val deviceCode = obj.str("device_code", "deviceCode")
                ?: throw AuthException("缺少 device_code")
            val userCode = obj.str("user_code", "userCode")
                ?: throw AuthException("缺少 user_code")
            val verificationUri = obj.str("verification_uri", "verificationUri")
                ?: "https://web.readest.com/auth/device"
            val verificationUriComplete =
                obj.str("verification_uri_complete", "verificationUriComplete")
            val expiresIn = obj.int("expires_in", "expiresIn") ?: 600
            val interval = (obj.int("interval", "pollInterval") ?: 5).coerceAtLeast(2)
            return DeviceCodeInfo(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUri = verificationUri,
                verificationUriComplete = verificationUriComplete,
                expiresIn = expiresIn,
                interval = interval
            )
        }
    }

    /**
     * Polls RFC 8628 Device Token endpoint: `POST ${apiBaseUrl}/auth/device/token`.
     *
     * @return `null` if authorization is still pending (`authorization_pending` / `slow_down`),
     *         [AuthSession] once approved, or throws [AuthException] on expiry/denial/error.
     */
    fun pollDeviceToken(deviceCode: String): AuthSession? {
        val url = "${prefs.apiBaseUrl.trimEnd('/')}/auth/device/token"
        val payload = JsonObject().apply {
            addProperty("device_code", deviceCode)
            addProperty("grant", "session")
        }
        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(gson.toJson(payload).toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val obj = parseJsonObject(raw)

            val errCode = obj?.str("error")
            if (errCode == "authorization_pending" || errCode == "slow_down") {
                return null
            }

            if (!resp.isSuccessful) {
                val msg = when (errCode) {
                    "expired_token" -> "设备授权码已过期，请重新获取"
                    "access_denied" -> "设备登录请求已被拒绝"
                    else -> extractErrorMessage(raw, "设备登录轮询失败 (${resp.code})")
                }
                throw AuthException(msg, resp.code)
            }

            if (errCode != null) {
                throw AuthException(extractErrorMessage(raw, errCode), resp.code)
            }

            // Support both flat { access_token, ... } and nested { session: { access_token, ... } }
            val sessionObj = obj?.objOrNull("session") ?: obj
                ?: throw AuthException("设备登录响应为空")
            return parseAuthSessionFromObject(sessionObj, fallbackUserObj = obj?.objOrNull("user"))
        }
    }

    /**
     * Best-effort logout: `POST /auth/v1/logout`. Swallows network errors.
     */
    fun logout(accessToken: String) {
        try {
            executeGoTruePost(
                path = "/auth/v1/logout",
                bodyJson = "{}",
                accessToken = accessToken
            )
        } catch (_: Throwable) {
            // Best-effort only
        }
    }

    private fun authBaseUrls(): List<String> {
        val configured = prefs.supabaseUrl.trimEnd('/')
        return if (configured.equals(PreferencesStore.DEFAULT_SUPABASE_URL, ignoreCase = true)) {
            listOf(PreferencesStore.DEFAULT_AUTH_PROXY_URL.trimEnd('/'), configured)
        } else {
            listOf(configured)
        }
    }

    private fun executeGoTruePost(
        path: String,
        bodyJson: String,
        accessToken: String? = null
    ): String {
        val bases = authBaseUrls()
        var lastError: Throwable? = null

        for (index in bases.indices) {
            val base = bases[index]
            val hasFallback = index < bases.lastIndex
            val reqBuilder = Request.Builder()
                .url("$base$path")
                .header("apikey", prefs.supabaseAnonKey)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .post(bodyJson.toRequestBody(jsonMediaType))

            if (!accessToken.isNullOrBlank()) {
                reqBuilder.header("Authorization", "Bearer $accessToken")
            }

            try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        return raw
                    }
                    // Fall back from Cloudflare proxy to direct Supabase on 5xx / gateway issues
                    if (hasFallback && resp.code >= 500) {
                        lastError = AuthException(
                            extractErrorMessage(raw, "认证代理错误 (${resp.code})"),
                            resp.code
                        )
                        return@use
                    }
                    throw AuthException(
                        extractErrorMessage(raw, "认证请求失败 (${resp.code})"),
                        resp.code
                    )
                }
            } catch (e: AuthException) {
                throw e
            } catch (e: IOException) {
                lastError = e
                if (!hasFallback) {
                    throw AuthException("认证网络连接失败: ${e.message ?: e.javaClass.simpleName}", cause = e)
                }
            }
        }

        throw AuthException(
            "认证服务不可用: ${lastError?.message ?: "unknown"}",
            cause = lastError
        )
    }

    private fun parseAuthSession(rawJson: String, fallbackEmail: String? = null): AuthSession {
        val obj = parseJsonObject(rawJson)
            ?: throw AuthException("无法解析认证会话响应")
        val nestedSession = obj.objOrNull("session")
        return parseAuthSessionFromObject(
            obj = nestedSession ?: obj,
            fallbackUserObj = obj.objOrNull("user"),
            fallbackEmail = fallbackEmail
        )
    }

    private fun parseAuthSessionFromObject(
        obj: JsonObject,
        fallbackUserObj: JsonObject? = null,
        fallbackEmail: String? = null
    ): AuthSession {
        val accessToken = obj.str("access_token", "accessToken")
            ?: throw AuthException("响应中缺少 access_token")
        val refreshToken = obj.str("refresh_token", "refreshToken")
        val nowSec = System.currentTimeMillis() / 1000L
        val expiresAtSec = obj.long("expires_at", "expiresAt")
            ?: obj.long("expires_in", "expiresIn")?.let { nowSec + it }
            ?: (nowSec + 3600L)

        val userObj = obj.objOrNull("user") ?: fallbackUserObj
        val userId = userObj?.str("id")
            ?: obj.str("user_id", "userId")
            ?: extractSubFromJwt(accessToken)
            ?: throw AuthException("响应中缺少用户 ID")
        val email = userObj?.str("email") ?: obj.str("email") ?: fallbackEmail

        return AuthSession(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtSec = expiresAtSec,
            userId = userId,
            email = email
        )
    }

    private fun parseJsonObject(raw: String): JsonObject? {
        if (raw.isBlank()) return null
        return try {
            val el = JsonParser.parseString(raw)
            if (el != null && el.isJsonObject) el.asJsonObject else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractErrorMessage(raw: String, fallback: String): String {
        val obj = parseJsonObject(raw) ?: return fallback
        return obj.str("error_description", "msg", "message", "error") ?: fallback
    }

    private fun JsonObject.objOrNull(key: String): JsonObject? {
        val el = get(key)
        return if (el != null && el.isJsonObject) el.asJsonObject else null
    }

    private fun JsonObject.str(vararg keys: String): String? {
        for (k in keys) {
            val el = get(k)
            if (el != null && !el.isJsonNull && el.isJsonPrimitive) {
                val s = el.asString
                if (s.isNotBlank()) return s
            }
        }
        return null
    }

    private fun JsonObject.int(vararg keys: String): Int? {
        for (k in keys) {
            val el = get(k)
            if (el != null && !el.isJsonNull && el.isJsonPrimitive) {
                try {
                    return el.asInt
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    private fun JsonObject.long(vararg keys: String): Long? {
        for (k in keys) {
            val el = get(k)
            if (el != null && !el.isJsonNull && el.isJsonPrimitive) {
                try {
                    return el.asLong
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    /**
     * Pure-Kotlin Base64URL JWT payload decoder (API 21+ & JVM unit-test safe).
     */
    private fun extractSubFromJwt(jwt: String): String? {
        val parts = jwt.split(".")
        if (parts.size < 2) return null
        return try {
            val decoded = base64UrlDecode(parts[1]).toString(Charsets.UTF_8)
            val obj = parseJsonObject(decoded)
            obj?.str("sub")
        } catch (_: Throwable) {
            null
        }
    }

    private fun base64UrlDecode(input: String): ByteArray {
        val clean = input.replace('-', '+').replace('_', '/')
        val pad = (4 - clean.length % 4) % 4
        val padded = clean + "=".repeat(pad)
        val out = ByteArray((padded.length * 3) / 4)
        var outLen = 0
        var i = 0
        while (i < padded.length) {
            val c0 = base64CharValue(padded[i])
            val c1 = base64CharValue(padded[i + 1])
            val c2 = if (padded[i + 2] == '=') -1 else base64CharValue(padded[i + 2])
            val c3 = if (padded[i + 3] == '=') -1 else base64CharValue(padded[i + 3])
            out[outLen++] = ((c0 shl 2) or (c1 shr 4)).toByte()
            if (c2 >= 0) {
                out[outLen++] = (((c1 and 0x0F) shl 4) or (c2 shr 2)).toByte()
            }
            if (c3 >= 0) {
                out[outLen++] = (((c2 and 0x03) shl 6) or c3).toByte()
            }
            i += 4
        }
        return out.copyOf(outLen)
    }

    private fun base64CharValue(c: Char): Int = when (c) {
        in 'A'..'Z' -> c - 'A'
        in 'a'..'z' -> c - 'a' + 26
        in '0'..'9' -> c - '0' + 52
        '+' -> 62
        '/' -> 63
        else -> 0
    }
}

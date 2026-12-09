package com.wdr.readestx6d.data

import android.content.Context
import android.content.SharedPreferences

enum class ReaderTheme(
    val id: String,
    val label: String,
    val bgColor: Int,
    val textColor: Int,
    val secondaryTextColor: Int
) {
    // Tuned for Vivo X6D 5.2" Super AMOLED: pure black saves power & maximizes contrast
    AMOLED_BLACK("amoled", "AMOLED 纯黑", 0xFF000000.toInt(), 0xFFD0D0D0.toInt(), 0xFF7A7A7A.toInt()),
    DARK("dark", "夜间深灰", 0xFF1A1C1E.toInt(), 0xFFD8DAE0.toInt(), 0xFF8A8E96.toInt()),
    SEPIA("sepia", "护眼羊皮", 0xFFF4ECD8.toInt(), 0xFF3A2F22.toInt(), 0xFF7D6B57.toInt()),
    LIGHT("light", "日间纯白", 0xFFFFFFFF.toInt(), 0xFF1E1E1E.toInt(), 0xFF6E6E6E.toInt());

    companion object {
        fun fromId(id: String?): ReaderTheme = values().firstOrNull { it.id == id } ?: SEPIA
    }
}

enum class ReadingMode(val id: String) {
    PAGINATED("paginated"),
    SCROLLED("scrolled");

    companion object {
        fun fromId(id: String?): ReadingMode = values().firstOrNull { it.id == id } ?: PAGINATED
    }
}

class PreferencesStore(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("readest_x6d_prefs", Context.MODE_PRIVATE)

    // --- Reader typography & display ---
    var readerTheme: ReaderTheme
        get() = ReaderTheme.fromId(sp.getString("reader_theme", ReaderTheme.SEPIA.id))
        set(value) = sp.edit().putString("reader_theme", value.id).apply()

    var readingMode: ReadingMode
        get() = ReadingMode.fromId(sp.getString("reading_mode", ReadingMode.PAGINATED.id))
        set(value) = sp.edit().putString("reading_mode", value.id).apply()

    var fontSizeSp: Float
        get() = sp.getFloat("font_size_sp", 19f)
        set(value) = sp.edit().putFloat("font_size_sp", value.coerceIn(12f, 36f)).apply()

    var lineHeightMultiplier: Float
        get() = sp.getFloat("line_height_mult", 1.55f)
        set(value) = sp.edit().putFloat("line_height_mult", value.coerceIn(1.1f, 2.4f)).apply()

    var paragraphSpacingDp: Float
        get() = sp.getFloat("para_spacing_dp", 10f)
        set(value) = sp.edit().putFloat("para_spacing_dp", value.coerceIn(0f, 32f)).apply()

    var marginHorizontalDp: Float
        get() = sp.getFloat("margin_h_dp", 18f)
        set(value) = sp.edit().putFloat("margin_h_dp", value.coerceIn(8f, 48f)).apply()

    var marginVerticalDp: Float
        get() = sp.getFloat("margin_v_dp", 22f)
        set(value) = sp.edit().putFloat("margin_v_dp", value.coerceIn(10f, 56f)).apply()

    var customFontPath: String?
        get() = sp.getString("custom_font_path", null)
        set(value) = sp.edit().putString("custom_font_path", value).apply()

    var volumeKeyPaging: Boolean
        get() = sp.getBoolean("volume_key_paging", true)
        set(value) = sp.edit().putBoolean("volume_key_paging", value).apply()

    var libraryGridMode: Boolean
        get() = sp.getBoolean("library_grid_mode", true)
        set(value) = sp.edit().putBoolean("library_grid_mode", value).apply()

    // Material 3 Expressive motion toggle (accessible from top of bookshelf)
    var motionEnabled: Boolean
        get() = sp.getBoolean("m3e_motion_enabled", true)
        set(value) = sp.edit().putBoolean("m3e_motion_enabled", value).apply()

    // User-created custom bookshelf categories (synced via BookEntity.groupName)
    var customCategories: List<String>
        get() = sp.getString("custom_categories_v1", "")
            .orEmpty()
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        set(value) {
            val cleaned = value.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            sp.edit().putString("custom_categories_v1", cleaned.joinToString("\n")).apply()
        }

    fun addCustomCategory(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        customCategories = customCategories + trimmed
    }

    fun renameCustomCategory(oldName: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        customCategories = customCategories.map { if (it == oldName) trimmed else it }
    }

    fun removeCustomCategory(name: String) {
        customCategories = customCategories.filterNot { it == name }
    }

    // Group bookshelf cards into 1-slot Author Folders (tap to enter 2nd-level author shelf)
    var groupByAuthor: Boolean
        get() = sp.getBoolean("group_by_author", false)
        set(value) = sp.edit().putBoolean("group_by_author", value).apply()

    // Track original external source path for imported local files so pull-to-refresh can prune deleted books
    fun setBookSourcePath(bookHash: String, path: String) {
        sp.edit().putString("book_src_$bookHash", path).apply()
    }

    fun getBookSourcePath(bookHash: String): String? = sp.getString("book_src_$bookHash", null)

    fun removeBookSourcePath(bookHash: String) {
        sp.edit().remove("book_src_$bookHash").apply()
    }

    // --- Readest Cloud Auth & Sync ---
    var apiBaseUrl: String
        get() = sp.getString("api_base_url", DEFAULT_API_BASE_URL) ?: DEFAULT_API_BASE_URL
        set(value) = sp.edit().putString("api_base_url", value.trimEnd('/')).apply()

    var supabaseUrl: String
        get() = sp.getString("supabase_url", DEFAULT_SUPABASE_URL) ?: DEFAULT_SUPABASE_URL
        set(value) = sp.edit().putString("supabase_url", value.trimEnd('/')).apply()

    var supabaseAnonKey: String
        get() = sp.getString("supabase_anon_key", DEFAULT_SUPABASE_ANON_KEY) ?: DEFAULT_SUPABASE_ANON_KEY
        set(value) = sp.edit().putString("supabase_anon_key", value.trim()).apply()

    var accessToken: String?
        get() = sp.getString("access_token", null)
        set(value) = sp.edit().putString("access_token", value).apply()

    var refreshToken: String?
        get() = sp.getString("refresh_token", null)
        set(value) = sp.edit().putString("refresh_token", value).apply()

    var tokenExpiresAtSec: Long
        get() = sp.getLong("token_expires_at", 0L)
        set(value) = sp.edit().putLong("token_expires_at", value).apply()

    var userId: String?
        get() = sp.getString("user_id", null)
        set(value) = sp.edit().putString("user_id", value).apply()

    var userEmail: String?
        get() = sp.getString("user_email", null)
        set(value) = sp.edit().putString("user_email", value).apply()

    var lastSyncedAtMs: Long
        get() = sp.getLong("last_synced_at_ms", 0L)
        set(value) = sp.edit().putLong("last_synced_at_ms", value).apply()

    var autoSyncOnOpen: Boolean
        get() = sp.getBoolean("auto_sync_on_open", true)
        set(value) = sp.edit().putBoolean("auto_sync_on_open", value).apply()

    var uploadBooksToCloud: Boolean
        get() = sp.getBoolean("upload_books_to_cloud", true)
        set(value) = sp.edit().putBoolean("upload_books_to_cloud", value).apply()

    // --- Optional KOSync ---
    var kosyncEnabled: Boolean
        get() = sp.getBoolean("kosync_enabled", false)
        set(value) = sp.edit().putBoolean("kosync_enabled", value).apply()

    var kosyncServerUrl: String
        get() = sp.getString("kosync_url", "https://sync.koreader.rocks") ?: "https://sync.koreader.rocks"
        set(value) = sp.edit().putString("kosync_url", value.trimEnd('/')).apply()

    var kosyncUsername: String
        get() = sp.getString("kosync_user", "") ?: ""
        set(value) = sp.edit().putString("kosync_user", value.trim()).apply()

    var kosyncPasswordMd5: String
        get() = sp.getString("kosync_pass_md5", "") ?: ""
        set(value) = sp.edit().putString("kosync_pass_md5", value.trim()).apply()

    val isLoggedIn: Boolean
        get() = !accessToken.isNullOrBlank() && !userId.isNullOrBlank()

    fun saveSession(
        accessToken: String,
        refreshToken: String?,
        expiresAtSec: Long,
        userId: String,
        email: String?
    ) {
        sp.edit()
            .putString("access_token", accessToken)
            .putString("refresh_token", refreshToken)
            .putLong("token_expires_at", expiresAtSec)
            .putString("user_id", userId)
            .putString("user_email", email)
            .apply()
    }

    fun clearSession() {
        sp.edit()
            .remove("access_token")
            .remove("refresh_token")
            .remove("token_expires_at")
            .remove("user_id")
            .remove("user_email")
            .remove("last_synced_at_ms")
            .apply()
    }

    companion object {
        const val DEFAULT_API_BASE_URL = "https://web.readest.com/api"
        const val DEFAULT_AUTH_PROXY_URL = "https://auth-cf.readest.com"
        const val DEFAULT_SUPABASE_URL = "https://vbsyxfusjjqdxkjqlysc.supabase.co"
        // Public Readest Supabase anon key (same public key embedded in official readest.koplugin & web app)
        const val DEFAULT_SUPABASE_ANON_KEY =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6InZic3l4ZnVzampxZHhramFseXNjIiwicm9sZSI6ImFub24iLCJpYXQiOjE3MzQxMjM2NzEsImV4cCI6MjA0OTY5OTY3MX0.3U5Uqaou_1SgrVe1eo9rApc0uKjqhpQdUXhvwUHmUfg"
    }
}

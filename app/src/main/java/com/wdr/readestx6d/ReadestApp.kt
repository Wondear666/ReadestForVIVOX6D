package com.wdr.readestx6d

import android.app.Application
import android.content.ComponentCallbacks2
import com.wdr.readestx6d.data.AppDatabase
import com.wdr.readestx6d.data.PreferencesStore
import com.wdr.readestx6d.perf.BitmapPoolCache
import com.wdr.readestx6d.perf.Mt6752Executors
import com.wdr.readestx6d.sync.Android5TlsClient
import com.wdr.readestx6d.sync.SyncManager
import org.conscrypt.Conscrypt
import java.security.Security

/**
 * Application entry point tuned for Vivo X6D (MediaTek MT6752 + Mali-T760 MP2 + Android 5.1 API 22).
 *
 * Key platform adaptations:
 * 1. Installs Conscrypt as highest-priority Security Provider so Android 5.1 supports TLS 1.3/1.2
 *    and modern AEAD ciphers required by Cloudflare/Supabase/R2 Readest sync endpoints.
 * 2. Initializes bounded thread pools calibrated for MT6752's 8x in-order Cortex-A53 cores.
 * 3. Registers aggressive memory trim callbacks to prevent Funtouch OS OOM kills.
 */
class ReadestApp : Application() {

    lateinit var database: AppDatabase
        private set

    lateinit var prefs: PreferencesStore
        private set

    lateinit var syncManager: SyncManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        installModernTlsForAndroid5()

        prefs = PreferencesStore(this)
        database = AppDatabase.getInstance(this)
        val okHttp = Android5TlsClient.create()
        syncManager = SyncManager(
            context = this,
            db = database,
            prefs = prefs,
            httpClient = okHttp
        )
    }

    private fun installModernTlsForAndroid5() {
        try {
            if (Security.getProvider("Conscrypt") == null) {
                Security.insertProviderAt(Conscrypt.newProvider(), 1)
            }
        } catch (_: Throwable) {
            // Fall back gracefully to platform provider + OkHttp TLS 1.2 specs
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                BitmapPoolCache.clearAll()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                BitmapPoolCache.trimToQuarter()
            }
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                BitmapPoolCache.trimHalf()
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        BitmapPoolCache.clearAll()
    }

    override fun onTerminate() {
        super.onTerminate()
        Mt6752Executors.shutdown()
    }

    companion object {
        @Volatile
        lateinit var instance: ReadestApp
            private set
    }
}

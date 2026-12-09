package com.wdr.readestx6d.sync

import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.Security
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * OkHttp client factory tailored for Android 5.1 (API 22 / Vivo X6D MT6752).
 *
 * Stock Android 5.1 lacks TLS 1.3 and several modern AEAD ciphers required by
 * Cloudflare/Supabase/R2 endpoints used by Readest Cloud Sync. This client:
 * - Prefers Conscrypt's bundled BoringSSL provider (TLS 1.3 + TLS 1.2 + modern ciphers).
 * - Falls back gracefully to a TLSv1.2-enabled platform SSLSocketFactory if Conscrypt
 *   cannot initialize on a custom ROM or JVM host.
 * - Keeps ConnectionSpec.CLEARTEXT enabled for self-hosted LAN sync/KOSync servers.
 */
object Android5TlsClient {

    private const val USER_AGENT = "ReadestForVIVOX6D/1.0 (Android 5.1; MT6752)"

    fun create(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionSpecs(
                listOf(
                    ConnectionSpec.MODERN_TLS,
                    ConnectionSpec.COMPATIBLE_TLS,
                    ConnectionSpec.CLEARTEXT
                )
            )
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", USER_AGENT)
                    .build()
                chain.proceed(req)
            }

        configureTls(builder)
        return builder.build()
    }

    private fun configureTls(builder: OkHttpClient.Builder) {
        val trustManager = defaultTrustManager() ?: return

        // 1. Prefer Conscrypt for TLS 1.3 + modern TLS 1.2 AEAD ciphers on Android 5.1
        try {
            ensureConscryptInstalled()
            val sslContext = SSLContext.getInstance("TLS", "Conscrypt")
            if (Conscrypt.isConscrypt(sslContext.provider)) {
                sslContext.init(null, arrayOf(trustManager), null)
                builder.sslSocketFactory(sslContext.socketFactory, trustManager)
                return
            }
        } catch (_: Throwable) {
            // Fall through to platform TLSv1.2 fallback
        }

        // 2. Fallback: force-enable TLSv1.2 on stock Android 5.1 SSLSocketFactory
        try {
            val sslContext = SSLContext.getInstance("TLSv1.2")
            sslContext.init(null, arrayOf(trustManager), null)
            builder.sslSocketFactory(Tls12SocketFactory(sslContext.socketFactory), trustManager)
        } catch (_: Throwable) {
            // Leave OkHttp default socket factory
        }
    }

    private fun ensureConscryptInstalled() {
        if (Security.getProvider("Conscrypt") == null) {
            Security.insertProviderAt(Conscrypt.newProvider(), 1)
        }
    }

    private fun defaultTrustManager(): X509TrustManager? {
        return try {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            tmf.trustManagers.firstOrNull { it is X509TrustManager } as? X509TrustManager
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Wraps a platform SSLSocketFactory so TLSv1.2 (and TLSv1.3 if supported) are
     * explicitly enabled on every created socket on API 21-22 devices.
     */
    private class Tls12SocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            enableModernTls(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String, port: Int): Socket =
            enableModernTls(delegate.createSocket(host, port))

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int
        ): Socket = enableModernTls(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            enableModernTls(delegate.createSocket(host, port))

        override fun createSocket(
            address: InetAddress,
            port: Int,
            localAddress: InetAddress,
            localPort: Int
        ): Socket = enableModernTls(delegate.createSocket(address, port, localAddress, localPort))

        private fun enableModernTls(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val supported = socket.supportedProtocols.toSet()
                val desired = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
                if (desired.isNotEmpty()) {
                    socket.enabledProtocols = desired.toTypedArray()
                }
            }
            return socket
        }
    }
}

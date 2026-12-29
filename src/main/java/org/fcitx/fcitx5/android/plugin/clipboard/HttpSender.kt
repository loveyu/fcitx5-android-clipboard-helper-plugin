package org.fcitx.fcitx5.android.plugin.clipboard

import android.util.Base64
import android.util.Log
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.security.cert.X509Certificate
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

private const val TAG = "ClipboardHttpSender"
private const val CONNECT_TIMEOUT_MS = 10_000
private const val READ_TIMEOUT_MS = 10_000
private const val MAX_DRAIN_BYTES = 8 * 1024

/**
 * Sends clipboard data as HTTP POST with a coalescing queue:
 * only one in-flight request at a time; if a newer clipboard text arrives while
 * one is in-flight (or waiting to retry), the newest value replaces any queued item.
 */
object HttpSender {

    internal val RETRY_DELAYS_MS = longArrayOf(1_000L, 3_000L)

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "clipboard-http-sender").also { it.isDaemon = true }
    }

    private val sleepLock = Object()

    /** Holds the next raw clipboard text to send (null = nothing queued). */
    private val pending = AtomicReference<String?>(null)

    /** True while the executor is actively running a send loop. */
    private val sending = AtomicBoolean(false)

    private val trustAllSslContext: SSLContext by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        SSLContext.getInstance("TLS").also { ctx ->
            ctx.init(null, arrayOf(trustAll), null)
        }
    }

    // Minimal internal hooks so JVM unit tests can exercise coalescing and retry without mocking Android runtime.
    internal var base64Encoder: (ByteArray) -> String = { bytes ->
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    internal var sleepFn: (Long) -> Unit = { ms -> waitInterruptibly(ms) }

    internal var transport: ((url: String, payload: String, ignoreCert: Boolean) -> Int)? = null

    internal var configProvider: (() -> Pair<String, Boolean>?)? = null

    internal var onClipboardProcessed: ((String) -> Unit)? = null

    /** Enqueue raw clipboard text for background preview persistence, Base64 encoding and HTTP POST. */
    fun enqueueClipboard(text: String) {
        pending.set(text)
        synchronized(sleepLock) { sleepLock.notifyAll() }
        if (sending.compareAndSet(false, true)) {
            executor.submit { sendLoop() }
        }
    }

    private fun waitInterruptibly(delayMs: Long) {
        if (delayMs <= 0L) return
        val deadline = System.nanoTime() + delayMs * 1_000_000L
        synchronized(sleepLock) {
            while (pending.get() == null) {
                val remainNs = deadline - System.nanoTime()
                if (remainNs <= 0L) break
                val remainMs = remainNs / 1_000_000L
                val extraNs = (remainNs % 1_000_000L).toInt()
                sleepLock.wait(remainMs, extraNs)
            }
        }
    }

    internal fun sendLoop() {
        try {
            while (true) {
                val text = pending.getAndSet(null) ?: break
                processClipboard(text)
            }
        } finally {
            sending.set(false)
            // Guard against a race: text may have arrived between the while-check and set(false).
            if (pending.get() != null && sending.compareAndSet(false, true)) {
                executor.submit { sendLoop() }
            }
        }
    }

    internal fun processClipboard(text: String) {
        val callback = onClipboardProcessed
        if (callback != null) {
            callback(text)
        } else {
            AppContextHolder.get()?.let { ctx ->
                PreferenceStore.saveLastClipboard(ctx, text)
            }
        }

        val config = resolveConfig() ?: return
        val (url, ignoreCert) = config
        if (url.isBlank()) {
            Log.w(TAG, "POST URL not configured, skipping send")
            return
        }
        if (!isValidHttpUrl(url)) {
            Log.e(TAG, "Invalid POST URL scheme or host, skipping send: url=${sanitizeUrlForLog(url)}")
            return
        }

        val payload = buildPayload(text)
        sendWithRetry(url, payload, ignoreCert)
    }

    private fun resolveConfig(): Pair<String, Boolean>? {
        configProvider?.let { return it() }
        val appContext = AppContextHolder.get() ?: run {
            Log.e(TAG, "No application context available, skipping send")
            return null
        }
        return PreferenceStore.getUrl(appContext) to PreferenceStore.getIgnoreCert(appContext)
    }

    private fun sendWithRetry(url: String, payload: String, ignoreCert: Boolean) {
        val safeUrl = sanitizeUrlForLog(url)
        val totalAttempts = RETRY_DELAYS_MS.size + 1
        for (attempt in 0 until totalAttempts) {
            val outcome = runCatching {
                val customTransport = transport
                if (customTransport != null) {
                    customTransport(url, payload, ignoreCert)
                } else {
                    executeHttpPost(url, payload, ignoreCert)
                }
            }

            if (outcome.isSuccess) {
                val code = outcome.getOrThrow()
                if (code in 200..299) {
                    Log.i(TAG, "POST success, HTTP $code")
                    return
                }
                val retryable = code >= 500
                if (!retryable || attempt == totalAttempts - 1) {
                    Log.e(TAG, "POST failed: HTTP $code, url=$safeUrl")
                    return
                }
                Log.w(TAG, "POST retryable HTTP $code (attempt ${attempt + 1}/$totalAttempts), url=$safeUrl")
            } else {
                val err = outcome.exceptionOrNull()!!
                val msg = "${err.javaClass.simpleName}: ${err.message}"
                if (attempt == totalAttempts - 1) {
                    Log.e(TAG, "POST failed: $msg, url=$safeUrl")
                    return
                }
                Log.w(TAG, "POST retryable error (attempt ${attempt + 1}/$totalAttempts): $msg, url=$safeUrl")
            }

            // If a newer clipboard entry has arrived, drop this stale retry immediately.
            if (pending.get() != null) return
            try {
                sleepFn(RETRY_DELAYS_MS[attempt])
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            if (pending.get() != null) return
        }
    }

    internal fun executeHttpPost(url: String, payload: String, ignoreCert: Boolean): Int {
        var connection: HttpURLConnection? = null
        var keepAliveReusable = false
        try {
            val parsedUrl = URL(url)
            // Loopback targets (e.g. local mfca HTTP input on 127.0.0.1) must bypass system Wi-Fi HTTP proxies.
            val rawConn = if (isLoopbackHost(parsedUrl.host)) {
                parsedUrl.openConnection(Proxy.NO_PROXY)
            } else {
                parsedUrl.openConnection()
            }
            val bodyBytes = payload.toByteArray(Charsets.UTF_8)
            connection = rawConn as HttpURLConnection
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bodyBytes.size)

            if (ignoreCert && connection is HttpsURLConnection) {
                connection.sslSocketFactory = trustAllSslContext.socketFactory
                connection.hostnameVerifier = HostnameVerifier { _, _ -> true }
            }

            connection.outputStream.use { it.write(bodyBytes) }

            val code = connection.responseCode
            val stream = runCatching {
                if (code in 200..399) connection.inputStream else connection.errorStream
            }.getOrNull()
            keepAliveReusable = if (stream != null) {
                drainQuietly(stream, MAX_DRAIN_BYTES)
            } else {
                true
            }
            return code
        } finally {
            // Only tear down the TCP socket on errors or oversized unread responses so HTTP Keep-Alive stays effective.
            if (!keepAliveReusable) {
                connection?.disconnect()
            }
        }
    }

    private fun drainQuietly(stream: InputStream, maxBytes: Int): Boolean {
        return runCatching {
            stream.use { input ->
                val buf = ByteArray(1024)
                var total = 0
                while (total <= maxBytes) {
                    val n = input.read(buf)
                    if (n < 0) return@use true
                    total += n
                }
                false
            }
        }.getOrDefault(false)
    }

    fun buildPayload(data: String): String {
        val encoded = base64Encoder(data.toByteArray(Charsets.UTF_8))
        return """{"base64":"$encoded"}"""
    }

    fun isValidHttpUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase()
            val portValid = uri.port == -1 || uri.port in 1..65535
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank() && portValid
        }.getOrDefault(false)
    }

    internal fun isLoopbackHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
        if (normalized == "localhost" || normalized == "::1") return true
        val parts = normalized.split('.')
        if (parts.size != 4 || parts[0] != "127") return false
        return parts.all { part ->
            val n = part.toIntOrNull()
            n != null && n in 0..255
        }
    }

    /** Strips userinfo, query values and fragment before writing URLs to logcat or UI logs. */
    fun sanitizeUrlForLog(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: return "<invalid-url>"
            val host = uri.host ?: return "<invalid-url>"
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            val pathPart = uri.rawPath.orEmpty()
            val queryPart = if (uri.rawQuery != null) "?***" else ""
            "$scheme://$host$portPart$pathPart$queryPart"
        }.getOrElse { "<invalid-url>" }
    }
}

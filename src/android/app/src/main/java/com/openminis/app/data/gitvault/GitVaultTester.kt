package com.openminis.app.data.gitvault

import com.openminis.app.network.NetworkHttp
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * [T-coding-m13-vault] The network half of the per-entry "Test": sends the probes
 * [GitVaultTokenCheck] describes and nothing else.
 *
 *  - Off the main thread ([Dispatchers.IO]), bounded by connect/read timeouts and
 *    one overall call timeout, and cancellable: cancelling the calling coroutine
 *    cancels the in-flight OkHttp call, so leaving the screen stops the request.
 *  - Routed like the app's other OkHttp traffic: [NetworkHttp.client] applies
 *    Settings > Network (proxy / Tailscale) for the default tag, and returns the
 *    base client untouched when nothing is configured.
 *  - Redirects are NOT followed. A redirect is reported as such; following one
 *    could carry `PRIVATE-TOKEN` to a different host (OkHttp only strips
 *    `Authorization` across hosts).
 *  - HTTPS only. The token is never sent in clear.
 *  - Nothing is logged here, and no exception message is surfaced: a failure is
 *    reduced to a [GitVaultTransportFailure] kind before it leaves this file.
 */
object GitVaultTester {

    private const val MAX_BODY_BYTES = 64L * 1024L

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /**
     * Test [token] against [host]. Suspends until an answer, a timeout or
     * cancellation; never throws for a network failure (that is a failed result).
     */
    suspend fun testToken(host: String, username: String, token: String): GitVaultTokenCheckResult =
        withContext(Dispatchers.IO) {
            val active = AtomicReference<Call?>(null)
            val cancelled = AtomicBoolean(false)
            // Cancels the blocking call when this coroutine is cancelled: the watcher
            // is a child, so it is cancelled with us and its finally runs right away.
            val watcher = launch {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.set(true)
                    active.get()?.cancel()
                }
            }
            try {
                GitVaultTokenCheck.run(host, username, token, OkHttpTransport(active, cancelled))
            } finally {
                // Only reached with `cancelled` already set (we were cancelled) or after
                // the last call finished, so flagging it here cannot stop a live probe.
                watcher.cancel()
            }
        }

    private class OkHttpTransport(
        private val active: AtomicReference<Call?>,
        private val cancelled: AtomicBoolean,
    ) : GitVaultTransport {
        override fun get(url: String, authHeader: String, authValue: String): GitVaultHttpAnswer {
            // Between two probes there is no call to cancel; do not start the next one.
            if (cancelled.get()) throw GitVaultTransportException(GitVaultTransportFailure.CANCELLED)
            val parsed = url.toHttpUrlOrNull()
                ?: throw GitVaultTransportException(GitVaultTransportFailure.BAD_HOST)
            if (!parsed.isHttps) throw GitVaultTransportException(GitVaultTransportFailure.BAD_HOST)
            val request = try {
                Request.Builder()
                    .url(parsed)
                    .header("Accept", "application/json")
                    .header("User-Agent", "OpenMinis/git-vault")
                    .header(authHeader, authValue)
                    .get()
                    .build()
            } catch (_: IllegalArgumentException) {
                // A token with a character that cannot go in a header (a pasted newline,
                // a non-ASCII quote). OkHttp's message would quote the value: drop it.
                throw GitVaultTransportException(GitVaultTransportFailure.OTHER)
            }
            val call = NetworkHttp.client(NetworkHttp.DEFAULT_TAG, baseClient).newCall(request)
            active.set(call)
            if (cancelled.get()) call.cancel()
            try {
                call.execute().use { response ->
                    val headers = HashMap<String, String>()
                    for (name in response.headers.names()) {
                        val value = response.header(name)
                        if (value != null) headers[name.lowercase()] = value
                    }
                    val body = try {
                        response.peekBody(MAX_BODY_BYTES).string()
                    } catch (_: Exception) {
                        ""
                    }
                    return GitVaultHttpAnswer(response.code, body, headers)
                }
            } catch (e: Exception) {
                throw GitVaultTransportException(failureKind(e, cancelled.get() || call.isCanceled()))
            } finally {
                active.compareAndSet(call, null)
            }
        }
    }

    /** Exception → kind. Only the class is looked at, never the message. */
    internal fun failureKind(e: Exception, cancelled: Boolean): GitVaultTransportFailure = when {
        cancelled -> GitVaultTransportFailure.CANCELLED
        e is SocketTimeoutException -> GitVaultTransportFailure.TIMEOUT
        e is InterruptedIOException -> GitVaultTransportFailure.TIMEOUT
        e is SSLException -> GitVaultTransportFailure.TLS
        e is UnknownHostException -> GitVaultTransportFailure.DNS
        e is ConnectException || e is NoRouteToHostException -> GitVaultTransportFailure.CONNECT
        else -> GitVaultTransportFailure.OTHER
    }
}

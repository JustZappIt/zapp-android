// SPDX-License-Identifier: AGPL-3.0-only
// SPDX-FileCopyrightText: 2025-2026 The Zapp Contributors

package xyz.justzappit.railgun

import android.net.Uri
import android.os.SystemClock
import android.webkit.WebResourceResponse
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Anon's archive of Railgun's history sends no CORS headers, so the page can't read it: the host fetches the page's
 * archive requests itself and answers them for the page's origin, as Veylor's does.
 */
internal object RailgunArchiveFetch {
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 20_000

    // The page gives up on a request after a minute, and so does the host, so a server that trickles can't hold a
    // WebView thread: the page's abort never reaches a read here.
    private const val DEADLINE_MS = 60_000L

    /** Far above the archive's largest file and far below the app's heap: a body past it is refused, never buffered. */
    const val MAX_BYTES = 16 * 1024 * 1024

    private const val BUFFER_BYTES = 64 * 1024
    private const val BAD_GATEWAY = 502
    private const val FIRST_OK = 200
    private const val LAST_OK = 299
    private const val FIRST_ERROR = 400
    private const val LAST_ERROR = 599
    private val OK_STATUS = FIRST_OK..LAST_OK
    private val ERROR_STATUS = FIRST_ERROR..LAST_ERROR

    /** Whether the host answers a request itself: a GET of the archive, on the default https port. */
    fun handles(
        scheme: String?,
        host: String?,
        port: Int,
        method: String,
    ): Boolean = scheme == "https" && port == -1 && host == RailgunEndpoints.ARCHIVE_HOST && method == "GET"

    /** Whether the framework takes [status] as an answer: it throws on a redirect, or anything that isn't a status. */
    fun servable(status: Int): Boolean = status in OK_STATUS || status in ERROR_STATUS

    /** [url] fetched; a failure is a 502, which the page takes as the archive's. */
    fun fetch(
        url: Uri,
        now: () -> Long = SystemClock::elapsedRealtime,
    ): WebResourceResponse {
        val headers = mapOf("Access-Control-Allow-Origin" to RailgunRequests.PAGE_ORIGIN, "Cache-Control" to "no-store")
        val connection =
            try {
                URL(url.toString()).openConnection() as HttpURLConnection
            } catch (_: IOException) {
                return empty(headers)
            }
        return try {
            answer(connection, headers, now() + DEADLINE_MS, now)
        } catch (_: Exception) {
            // The connection's failures, a body refused, or anything else it throws: never into the WebView.
            empty(headers)
        } finally {
            connection.disconnect()
        }
    }

    private fun answer(
        connection: HttpURLConnection,
        headers: Map<String, String>,
        deadline: Long,
        now: () -> Long,
    ): WebResourceResponse {
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = false
        // The files are gzip, checked against the archive's checksums as served: never unzipped on the way.
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.setRequestProperty("User-Agent", RailgunRequests.USER_AGENT)
        val status = connection.responseCode
        if (!servable(status)) return empty(headers)
        val stream = if (status in OK_STATUS) connection.inputStream else connection.errorStream
        val body = stream?.use { read(it, connection.contentLengthLong, deadline, now) } ?: ByteArray(0)
        val type = connection.contentType?.substringBefore(';') ?: "application/octet-stream"
        // The page reads no reason; the framework throws on an empty or non-ASCII one, so none is passed on.
        val reason = if (status in OK_STATUS) "OK" else "Error"
        return WebResourceResponse(type, null, status, reason, headers, body.inputStream())
    }

    /** [stream] read whole: refused past [MAX_BYTES], or a [declared] length past it, or once [deadline] passes. */
    fun read(
        stream: InputStream,
        declared: Long,
        deadline: Long,
        now: () -> Long,
    ): ByteArray {
        refuseUnless(declared <= MAX_BYTES, "the archive's answer is too large")
        val body = ByteArrayOutputStream(if (declared > 0) declared.toInt() else BUFFER_BYTES)
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            refuseUnless(now() <= deadline, "the archive answered too slowly")
            val read = stream.read(buffer)
            if (read < 0) return body.toByteArray()
            refuseUnless(body.size() + read <= MAX_BYTES, "the archive's answer is too large")
            body.write(buffer, 0, read)
        }
    }

    private fun refuseUnless(
        condition: Boolean,
        reason: String,
    ) {
        if (!condition) throw IOException(reason)
    }

    private fun empty(headers: Map<String, String>) =
        WebResourceResponse("text/plain", "utf-8", BAD_GATEWAY, "Bad Gateway", headers, ByteArray(0).inputStream())
}

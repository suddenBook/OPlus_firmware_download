package com.desmond.ofd.http

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class RequestTroubleTest {

    @Test fun a_failed_lookup_or_a_missing_route_means_offline() {
        for (failure in listOf(
            UnknownHostException("Unable to resolve host \"example.org\": No address associated with hostname"),
            NoRouteToHostException("No route to host"),
            connectFailure("connect failed: ENETUNREACH (Network is unreachable)"),
        )) {
            assertEquals("$failure", RequestTrouble.Offline, failure.toTrouble())
        }
    }

    @Test fun a_timeout_is_recognised_at_every_stage() {
        for (failure in listOf(
            SocketTimeoutException("failed to connect to example.org/203.0.113.7 (port 443) from /10.0.0.5 (port 41234) after 15000ms"),
            InterruptedIOException("timeout"),
            SSLHandshakeException("handshake failed").apply { initCause(SocketTimeoutException("Read timed out")) },
            // Of two addresses, tried side by side, one refused at once, and the other one never answered.
            connectFailure("isConnected failed: ECONNREFUSED (Connection refused)")
                .apply { addSuppressed(SocketTimeoutException("Connect timed out")) },
            connectFailure("connect failed: ENETUNREACH (Network is unreachable)")
                .apply { addSuppressed(SocketTimeoutException("Connect timed out")) },
        )) {
            assertEquals("$failure", RequestTrouble.Timeout, failure.toTrouble())
        }
    }

    @Test fun a_broken_connection_says_what_broke_without_any_address() {
        val untrusted = SSLHandshakeException("handshake failed").apply {
            initCause(CertificateException("Trust anchor for certification path not found."))
        }
        val expired = SSLHandshakeException("handshake failed").apply { initCause(CertificateExpiredException()) }
        for ((failure, detail) in listOf(
            connectFailure("isConnected failed: ECONNREFUSED (Connection refused)") to "ConnectException: ECONNREFUSED (Connection refused)",
            SocketException("recvfrom failed: ECONNRESET (Connection reset by peer)") to "SocketException: ECONNRESET (Connection reset by peer)",
            SocketException("Software caused connection abort") to "SocketException: connection abort",
            IOException("unexpected end of stream on https://example.org/...") to "IOException: unexpected end of stream",
            untrusted to "SSLHandshakeException: Trust anchor for certification path not found",
            expired to "SSLHandshakeException: CertificateExpiredException",
            SSLPeerUnverifiedException("Hostname example.org not verified: subjectAltNames: [example.org]") to "SSLPeerUnverifiedException",
            object : IOException("mystery at example.org") {} to "IOException",
        )) {
            assertEquals(RequestTrouble.Connection(detail), failure.toTrouble())
        }
    }

    @Test fun retry_after_is_read_as_seconds_or_as_a_date() {
        val answeredAt = "Date" to "Thu, 24 Dec 2026 12:00:00 GMT"
        val cases = listOf(
            emptyMap<String, String>() to null,
            mapOf("Retry-After" to "120") to 120L,
            mapOf("Retry-After" to "Thu, 24 Dec 2026 12:01:30 GMT", answeredAt) to 90L,
            mapOf("Retry-After" to "Thu, 24 Dec 2026 11:59:00 GMT", answeredAt) to 0L,
            mapOf("Retry-After" to "-5") to null,
            mapOf("Retry-After" to "soon") to null,
        )
        for ((headers, seconds) in cases) {
            assertEquals("$headers", RequestTrouble.Http(503, seconds), response(503, headers).toTrouble())
        }
    }

    @Test fun only_trouble_that_can_pass_is_transient() {
        for (trouble in listOf(
            RequestTrouble.Offline, RequestTrouble.Timeout, RequestTrouble.Connection("Connection reset"),
            RequestTrouble.Http(408), RequestTrouble.Http(429), RequestTrouble.Http(500), RequestTrouble.Http(503),
        )) assertTrue("$trouble", trouble.isTransient)
        for (code in listOf(400, 401, 403, 404, 410)) {
            assertTrue("HTTP $code", !RequestTrouble.Http(code).isTransient)
        }
    }

    @Test fun only_the_phones_own_address_is_removed() {
        val without = "failed to connect to example.org/203.0.113.7 (port 443) after 15000ms"
        for (local in listOf("10.0.0.5", "2001:db8:85a3::8a2e:370:7334", "fe80::a00:27ff:fe4e:66a1%wlan0")) {
            val text = "failed to connect to example.org/203.0.113.7 (port 443) from /$local (port 41234) after 15000ms"
            assertEquals(without, withoutLocalAddress(text))
        }
        for (text in listOf("PLK110_16.0.7.206(CN01)", "CPH2747_17.0.0.100(EX01) from /downloads", without)) {
            assertEquals(text, withoutLocalAddress(text))
        }
    }

    /** The way OkHttp reports a failed connection on Android: its own summary, with Android's exception as the cause. */
    private fun connectFailure(reason: String): ConnectException =
        ConnectException("Failed to connect to example.org/203.0.113.7:443").apply {
            initCause(ConnectException("failed to connect to example.org/203.0.113.7 (port 443) from /10.0.0.5 (port 41234) after 15000ms: $reason"))
        }

    private fun response(code: Int, headers: Map<String, String>): Response {
        val builder = Response.Builder().request(Request.Builder().url("https://example.org/").build())
            .protocol(Protocol.HTTP_1_1).code(code).message("").body("".toResponseBody())
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }
}

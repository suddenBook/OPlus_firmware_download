package com.desmond.ofd.http

import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Date

/** What kept a request from producing an answer. */
sealed interface RequestTrouble {

    /** The host name could not be looked up, or no network leads to the host. */
    data object Offline : RequestTrouble

    data object Timeout : RequestTrouble

    /**
     * The connection was refused or broke, or TLS failed. [detail] is a short technical text
     * without any address.
     */
    data class Connection(val detail: String) : RequestTrouble

    /** The server answered with an error status. [retryAfterSeconds] is the wait it asked for, if any. */
    data class Http(val code: Int, val retryAfterSeconds: Long? = null) : RequestTrouble
}

/** Whether the same request may succeed after a short wait. */
val RequestTrouble.isTransient: Boolean
    get() = when (this) {
        RequestTrouble.Offline, RequestTrouble.Timeout, is RequestTrouble.Connection -> true
        is RequestTrouble.Http -> code == 408 || code == 429 || code in 500..599
    }

fun IOException.toTrouble(): RequestTrouble {
    val causes = generateSequence<Throwable>(this) { it.cause }.take(MAX_CAUSES).toList()
    return when {
        // OkHttp tries the addresses of a host side by side. It throws what failed first and attaches the rest to it.
        causes.any { cause -> cause.suppressed.any { it is SocketTimeoutException } } -> RequestTrouble.Timeout
        causes.any { it is UnknownHostException || it is NoRouteToHostException || NO_ROUTE in it.message.orEmpty() } ->
            RequestTrouble.Offline
        // OkHttp ends a call that ran out of time with a plain InterruptedIOException("timeout").
        causes.any { it is SocketTimeoutException || (it is InterruptedIOException && it.message == "timeout") } ->
            RequestTrouble.Timeout
        else -> RequestTrouble.Connection(connectionDetail(causes))
    }
}

/**
 * What broke the connection, for example "ConnectException: ECONNREFUSED (Connection refused)".
 * Whole messages are not passed on, because they are long, and Android's can contain the phone's
 * address.
 */
private fun connectionDetail(causes: List<Throwable>): String {
    val name = platformName(causes.first())
    val reason = causes.firstNotNullOfOrNull { CONNECTION_REASON.find(it.message.orEmpty())?.value }
        ?: platformName(causes.last()).takeIf { it != name }
    return if (reason == null) name else "$name: $reason"
}

/** The nearest Java or Android class of [error], whose name says more to a reader than a library's own. */
private fun platformName(error: Throwable): String =
    generateSequence<Class<*>>(error.javaClass) { it.superclass }
        .first { it.name.startsWith("java") || it.name.startsWith("android.") }
        .simpleName

fun Response.toTrouble(): RequestTrouble.Http = RequestTrouble.Http(code, retryAfterSeconds())

/** `Retry-After`, which is either a number of seconds or the date at which to try again. */
private fun Response.retryAfterSeconds(): Long? {
    val value = header("Retry-After")?.trim() ?: return null
    value.toLongOrNull()?.let { seconds -> return seconds.takeIf { it >= 0 } }
    val retryAt = headers.getDate("Retry-After") ?: return null
    // The date is on the server's clock, and the phone's may be wrong.
    val now = headers.getDate("Date") ?: Date()
    return (retryAt.time - now.time).coerceAtLeast(0) / 1000
}

/**
 * Android ends connection errors with the phone's own address: "failed to connect to
 * example.org/203.0.113.7 (port 443) from /10.0.0.5 (port 41234) after 15000ms". An IPv6
 * address there is usually unique worldwide, so it must not end up on the screen or in a report
 * that users paste in public. Nothing else goes, because firmware versions such as 17.0.0.100
 * look like addresses too.
 */
fun withoutLocalAddress(text: String): String = LOCAL_ADDRESS.replace(text, "")

private val LOCAL_ADDRESS = Regex(""" from /[^\s/]+ \(port \d+\)""")
private val NO_ROUTE = Regex("ENETUNREACH|EHOSTUNREACH|Network is unreachable")

/** Texts that say what broke a connection and contain no address. */
private val CONNECTION_REASON = Regex(
    """\bE[A-Z]{3,} \([\w ]+\)|[Cc]onnection (?:reset|refused|abort|closed)(?: by peer)?|[Bb]roken pipe|""" +
        """unexpected end of stream|stream was reset: \w+|Trust anchor for certification path not found""",
)

/** Guards against exceptions that are each other's cause. */
private const val MAX_CAUSES = 10

/** A short English text for the diagnostics report. */
internal fun RequestTrouble.technicalDetail(): String = when (this) {
    RequestTrouble.Offline -> "no network connection, or unknown host"
    RequestTrouble.Timeout -> "timeout"
    is RequestTrouble.Connection -> detail
    is RequestTrouble.Http -> "HTTP $code" + (retryAfterSeconds?.let { " (retry after $it s)" } ?: "")
}

package com.desmond.ofd.firmware

import com.desmond.ofd.http.FIRMWARE_ID_HEADER
import com.desmond.ofd.http.FIRMWARE_ID_VALUE
import com.desmond.ofd.http.FIRMWARE_USER_AGENT
import com.desmond.ofd.http.RequestTrouble
import com.desmond.ofd.http.await
import com.desmond.ofd.http.parseContentRange
import com.desmond.ofd.http.toTrouble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal class FirmwareUrlProbe(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val pause: suspend (Duration) -> Unit = { delay(it) },
    private val nanoTime: () -> Long = System::nanoTime,
) {
    /**
     * Follows a gate link to the CDN and checks that the CDN serves the whole package. A problem
     * that may pass is checked up to twice more, unless a server did not answer in time, the next
     * attempt would start after [RETRY_LIMIT], or [retryTransient] is false because the caller has a
     * retry policy of its own.
     *
     * Safe to call on the main thread. Everything runs on [Dispatchers.IO], also closing the
     * responses, because OkHttp first reads what is left of a body, and Android forbids that on
     * the main thread.
     */
    suspend fun probe(
        url: String,
        expectedSize: Long = -1L,
        expectedMd5: String? = null,
        retryTransient: Boolean = true,
    ): FirmwareUrlProbeResult = withContext(Dispatchers.IO) {
        val startedAt = nanoTime()
        var result = probeOnce(url, expectedSize, expectedMd5)
        if (retryTransient) {
            for (usual in RETRY_PAUSES) {
                val wait = (result as? FirmwareUrlProbeResult.Failure)?.problem?.waitBeforeRetry(usual) ?: break
                // Someone is waiting for this check. Slow answers must not add up to minutes.
                if ((nanoTime() - startedAt).nanoseconds + wait > RETRY_LIMIT) break
                pause(wait)
                result = probeOnce(url, expectedSize, expectedMd5)
            }
        }
        result
    }

    /**
     * The wait before checking again, or null when that would not help soon: the problem will not
     * pass by itself, the server has used up the time for an answer, or it asks for a longer wait
     * than a check may take.
     */
    private fun LinkProblem.waitBeforeRetry(usual: Duration): Duration? {
        val trouble = (this as? LinkProblem.Request)?.trouble
        if (!isTransient || trouble == RequestTrouble.Timeout) return null
        val asked = (trouble as? RequestTrouble.Http)?.retryAfterSeconds?.seconds
        return maxOf(usual, asked ?: usual).takeIf { it <= MAX_RETRY_AFTER }
    }

    /** One pass from the gate to the CDN. A gate link that the CDN refuses is replaced once. */
    private suspend fun probeOnce(url: String, expectedSize: Long, expectedMd5: String?): FirmwareUrlProbeResult {
        val link = when (val gate = FirmwareDownloadGate.resolve(url, httpClient)) {
            is FirmwareDownloadGateResult.Success -> gate.resolvedUrl
            is FirmwareDownloadGateResult.Failure -> return FirmwareUrlProbeResult.Failure(gate.problem)
        }
        val result = probeLink(link, expectedSize, expectedMd5)
        if (!FirmwareDownloadGate.isOplusDownloadGate(url) || !result.isLinkRefused) return result

        val freshLink = when (val gate = FirmwareDownloadGate.resolve(url, httpClient)) {
            is FirmwareDownloadGateResult.Success -> gate.resolvedUrl
            is FirmwareDownloadGateResult.Failure -> return FirmwareUrlProbeResult.Failure(gate.problem)
        }
        // The gate hands out the same link for some minutes. The CDN has already refused that one.
        return if (freshLink == link) result else probeLink(freshLink, expectedSize, expectedMd5)
    }

    private val FirmwareUrlProbeResult.isLinkRefused: Boolean
        get() {
            val problem = (this as? FirmwareUrlProbeResult.Failure)?.problem
            val status = ((problem as? LinkProblem.Request)?.trouble as? RequestTrouble.Http)?.code
            return problem == LinkProblem.PackageGone || status == 403 || status == 410
        }

    private suspend fun probeLink(
        link: String,
        expectedSize: Long,
        expectedMd5: String?,
    ): FirmwareUrlProbeResult = try {
        val (result, cdnUrl) = probeCdn(link, expectedSize, expectedMd5)
        // Some CN full packages have left the manual bucket but still exist on the
        // automatic CDN. Keep the exact object path and signature, and verify that response
        // too. A second 404 ends the attempt; it must never become a successful size probe.
        val fallback = if (result.isPackageGone) automaticCdnFallback(cdnUrl) else null
        if (fallback == null) result else probeCdn(fallback.toString(), expectedSize, expectedMd5).first
    } catch (e: IOException) {
        FirmwareUrlProbeResult.Failure(LinkProblem.Request(e.toTrouble()))
    } catch (_: IllegalArgumentException) {
        FirmwareUrlProbeResult.Failure(LinkProblem.Malformed("not an http or https address"))
    }

    private val FirmwareUrlProbeResult.isPackageGone: Boolean
        get() = this is FirmwareUrlProbeResult.Failure && problem == LinkProblem.PackageGone

    private suspend fun probeCdn(
        url: String,
        expectedSize: Long,
        expectedMd5: String?,
    ): Pair<FirmwareUrlProbeResult, HttpUrl> {
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-0")
            .header("Accept-Encoding", "identity")
            .header(FIRMWARE_ID_HEADER, FIRMWARE_ID_VALUE)
            .header("User-Agent", FIRMWARE_USER_AGENT)
            .header("Accept", "*/*")
            .build()
        return httpClient.newCall(request).await().use { response ->
            parseResponse(response, expectedSize, expectedMd5) to response.request.url
        }
    }

    private fun automaticCdnFallback(url: HttpUrl): HttpUrl? {
        if (url.scheme != "https" || url.port != 443 ||
            url.host != "gauss-compota-c-cn.allawnfs.com" ||
            "component-ota" !in url.pathSegments || !url.encodedPath.endsWith(".zip")
        ) return null
        return url.newBuilder().host("gauss-compotaauto-c-cn.allawnfs.com").build()
    }

    private fun parseResponse(resp: Response, expectedSize: Long, expectedMd5: String?): FirmwareUrlProbeResult {
        val totalSize = when {
            resp.code == 206 -> {
                val header = resp.header("Content-Range")
                val range = parseContentRange(header)
                if (range == null || range.start != 0L || range.end != 0L) {
                    return failure(LinkProblem.Malformed("Content-Range for bytes=0-0: ${header ?: "missing"}"))
                }
                range.totalSize
            }
            resp.isSuccessful -> {
                val length = resp.header("Content-Length")?.toLongOrNull()
                    ?: resp.body.contentLength().takeIf { it >= 0 }
                    ?: return failure(LinkProblem.Malformed("Content-Length missing"))
                // A gate this check does not recognise by its address answers with its short JSON.
                if (length in 1..FirmwareDownloadGate.MAX_REJECTION_BODY_BYTES) {
                    FirmwareDownloadGate.rejection(resp)?.let { return failure(it) }
                }
                length
            }
            resp.code == 404 -> return failure(LinkProblem.PackageGone)
            else -> return failure(LinkProblem.Request(resp.toTrouble()))
        }
        firmwareSizeProblem(totalSize, expectedSize)?.let { return failure(it) }

        // OPPO's CDN in China names the checksum the first way, its CDNs for other regions the second.
        val md5 = md5OrNull(resp.header("x-amz-meta-filemd5") ?: resp.header("x-oss-meta-filemd5"))
        val expected = md5OrNull(expectedMd5)
        if (expected != null && md5 != null && md5 != expected) return failure(LinkProblem.ChecksumMismatch)
        return FirmwareUrlProbeResult.Success(
            totalSize = totalSize,
            acceptsRanges = resp.code == 206,
            md5 = md5,
            resolvedUrl = resp.request.url.toString(),
            // OPPO's CDNs set the date anew for each answer, also when the file comes from a cache.
            serverTime = resp.headers.getDate("Date")?.time?.div(1000),
        )
    }

    private fun failure(problem: LinkProblem) = FirmwareUrlProbeResult.Failure(problem)

    private companion object {
        val RETRY_PAUSES = listOf(1.seconds, 2.seconds)
        val MAX_RETRY_AFTER = 10.seconds

        /** Leaves room for both retries after the longest wait a server may ask for. */
        val RETRY_LIMIT = 25.seconds

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

internal sealed interface FirmwareUrlProbeResult {
    data class Success(
        val totalSize: Long,
        val acceptsRanges: Boolean,
        val md5: String?,
        val resolvedUrl: String,
        /** The time of the answer by the server's clock, in seconds since 1970. */
        val serverTime: Long? = null,
    ) : FirmwareUrlProbeResult

    data class Failure(val problem: LinkProblem) : FirmwareUrlProbeResult
}

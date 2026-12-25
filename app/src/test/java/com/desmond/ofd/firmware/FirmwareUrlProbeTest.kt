package com.desmond.ofd.firmware

import com.desmond.ofd.http.FIRMWARE_USER_AGENT
import com.desmond.ofd.http.RequestTrouble
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class FirmwareUrlProbeTest {

    /** What the probes of [probeWith] waited for. */
    private val waits = mutableListOf<Duration>()

    @Test fun recovers_daniel_gate_404_on_the_official_automatic_cdn() = runBlocking {
        val seen = mutableListOf<String>()
        val client = clientReturning { request ->
            seen += request.url.toString()
            when (request.url.host) {
                "component-ota-cn.allawntech.com" -> response(
                    request, 302, headers = mapOf("Location" to MANUAL_URL),
                )
                "gauss-compota-c-cn.allawnfs.com" -> response(request, 404, message = "Not Found")
                "gauss-compotaauto-c-cn.allawnfs.com" -> response(
                    request, 206, headers = mapOf(
                        "Content-Range" to "bytes 0-0/$PLK110_SIZE",
                        "x-amz-meta-filemd5" to PLK110_MD5,
                    ),
                )
                else -> error("Unexpected request")
            }
        }

        val result = FirmwareUrlProbe(client).probe(
            "https://component-ota-cn.allawntech.com/downloadCheck?id=plk110",
            expectedSize = PLK110_SIZE,
        )

        assertTrue("The catalog gate must yield a downloadable file: $result", result is FirmwareUrlProbeResult.Success)
        result as FirmwareUrlProbeResult.Success
        assertEquals(AUTOMATIC_URL, result.resolvedUrl)
        assertEquals(PLK110_MD5, result.md5)
        assertEquals(listOf(MANUAL_URL, AUTOMATIC_URL), seen.drop(1))
    }

    @Test fun recovers_a_direct_cdn_link_without_changing_its_path_or_signature() = runBlocking {
        val seen = mutableListOf<String>()
        val client = clientReturning { request ->
            seen += request.url.toString()
            if (request.url.toString() == MANUAL_URL) {
                response(request, 404, message = "Not Found")
            } else {
                response(request, 206, headers = mapOf("Content-Range" to "bytes 0-0/$PLK110_SIZE"))
            }
        }
        val result = FirmwareUrlProbe(client).probe(MANUAL_URL, PLK110_SIZE)
        assertTrue(result is FirmwareUrlProbeResult.Success)
        assertEquals(listOf(MANUAL_URL, AUTOMATIC_URL), seen)
    }

    @Test fun a_working_primary_cdn_does_not_request_the_backup() = runBlocking {
        var requests = 0
        val client = clientReturning { request ->
            requests++
            response(request, 206, headers = mapOf("Content-Range" to "bytes 0-0/$PLK110_SIZE"))
        }
        val result = FirmwareUrlProbe(client).probe(MANUAL_URL, PLK110_SIZE)
        assertEquals(MANUAL_URL, (result as FirmwareUrlProbeResult.Success).resolvedUrl)
        assertEquals(1, requests)
    }

    @Test fun backup_must_match_the_catalog_size() = runBlocking {
        var requests = 0
        val client = clientReturning { request ->
            requests++
            if (requests == 1) response(request, 404) else response(
                request, 206, headers = mapOf("Content-Range" to "bytes 0-0/${PLK110_SIZE + 1}"),
            )
        }
        val result = FirmwareUrlProbe(client).probe(MANUAL_URL, PLK110_SIZE)
        assertEquals(2, requests)
        assertEquals(LinkProblem.WrongSize(PLK110_SIZE + 1, PLK110_SIZE), result.problem())
    }

    @Test fun a_404_on_both_cdn_hosts_means_the_package_is_gone() = runBlocking {
        var requests = 0
        val client = clientReturning { request -> requests++; response(request, 404, message = "Not Found") }
        val result = FirmwareUrlProbe(client).probe(MANUAL_URL, PLK110_SIZE)
        assertEquals(2, requests)
        assertEquals(LinkProblem.PackageGone, result.problem())
    }

    @Test fun does_not_rewrite_other_hosts_or_an_authentication_failure() = runBlocking {
        for ((url, status, problem) in listOf(
            Triple(MANUAL_URL.replace("allawnfs.com", "allawnfs.com.example.org"), 404, LinkProblem.PackageGone),
            Triple(MANUAL_URL.replace(".zip?", ".html?"), 404, LinkProblem.PackageGone),
            Triple(MANUAL_URL, 403, LinkProblem.Request(RequestTrouble.Http(403))),
        )) {
            var requests = 0
            val client = clientReturning { request -> requests++; response(request, status) }
            assertEquals(url, problem, FirmwareUrlProbe(client).probe(url).problem())
            assertEquals(url, 1, requests)
        }
    }

    @Test fun rejects_a_content_range_for_the_wrong_requested_byte() = runBlocking {
        val client = clientReturning { request ->
            response(request, 206, headers = mapOf("Content-Range" to "bytes 1-1/$TWO_GIB"))
        }
        assertTrue(FirmwareUrlProbe(client).probe("https://example.com/file.zip").problem() is LinkProblem.Malformed)
    }

    @Test fun succeeds_from_content_range() = runBlocking {
        var userAgent: String? = null
        val client = clientReturning { request ->
            userAgent = request.header("User-Agent")
            response(
                request = request,
                code = 206,
                headers = mapOf(
                    "Content-Range" to "bytes 0-0/$TWO_GIB",
                    "x-amz-meta-filemd5" to PLK110_MD5,
                ),
            )
        }

        val result = FirmwareUrlProbe(client).probe("https://example.com/firmware.zip")

        assertTrue(result is FirmwareUrlProbeResult.Success)
        result as FirmwareUrlProbeResult.Success
        assertEquals(TWO_GIB, result.totalSize)
        assertEquals(PLK110_MD5, result.md5)
        assertEquals(FIRMWARE_USER_AGENT, userAgent)
    }

    @Test fun tells_what_time_it_is_for_the_server() = runBlocking {
        for ((date, time) in listOf("Thu, 24 Dec 2026 10:11:50 GMT" to 1798107110L, "soon" to null)) {
            val client = clientReturning {
                response(it, 206, headers = mapOf("Content-Range" to "bytes 0-0/$TWO_GIB", "Date" to date, "Age" to "1320865"))
            }
            val result = FirmwareUrlProbe(client).probe("https://example.com/firmware.zip")
            assertEquals(time, (result as FirmwareUrlProbeResult.Success).serverTime)
        }
    }

    @Test fun reads_the_checksum_header_of_every_region_and_only_a_real_checksum() = runBlocking {
        suspend fun probe(header: String, value: String, expectedMd5: String? = null) = FirmwareUrlProbe(
            clientReturning { response(it, 206, headers = mapOf("Content-Range" to "bytes 0-0/$TWO_GIB", header to value)) },
        ).probe("https://example.com/firmware.zip", expectedMd5 = expectedMd5)

        for (header in listOf("x-amz-meta-filemd5", "x-oss-meta-filemd5")) {
            assertEquals(PLK110_MD5, (probe(header, " ${PLK110_MD5.uppercase()} ") as FirmwareUrlProbeResult.Success).md5)
            assertEquals(LinkProblem.ChecksumMismatch, probe(header, "0".repeat(32), PLK110_MD5).problem())
            // Neither side has to be a checksum just because it stands where one belongs.
            assertNull((probe(header, "unknown", PLK110_MD5) as FirmwareUrlProbeResult.Success).md5)
            assertEquals(PLK110_MD5, (probe(header, PLK110_MD5, "unknown") as FirmwareUrlProbeResult.Success).md5)
        }
    }

    @Test fun rejects_a_content_range_too_small_for_a_full_package() = runBlocking {
        val client = clientReturning { request ->
            response(
                request = request,
                code = 206,
                headers = mapOf("Content-Range" to "bytes 0-0/49"),
            )
        }

        val result = FirmwareUrlProbe(client).probe("https://example.com/firmware.zip")

        assertEquals(LinkProblem.WrongSize(49L, expected = null), result.problem())
    }

    @Test fun rejects_a_content_length_too_small_for_a_full_package() = runBlocking {
        val client = clientReturning { request ->
            response(
                request = request,
                code = 200,
                headers = mapOf("Content-Length" to "49"),
            )
        }

        val result = FirmwareUrlProbe(client).probe("https://example.com/firmware.zip")

        assertEquals(LinkProblem.WrongSize(49L, expected = null), result.problem())
    }

    @Test fun parses_antileech_response_code_from_small_body() = runBlocking {
        val rejection = """{"body":null,"errMsg":"2306","responseCode":2306}"""
        val client = clientReturning { request ->
            response(
                request = request,
                code = 200,
                headers = mapOf("Content-Length" to rejection.length.toString()),
                body = rejection,
                bodyMediaType = "application/json",
            )
        }

        val result = FirmwareUrlProbe(client).probe("https://example.com/firmware.zip")

        assertEquals(LinkProblem.AntiLeech("2306"), result.problem())
    }

    @Test fun resolves_download_check_gate_before_range_probe() = runBlocking {
        val finalUrl = "https://gauss-compotaauto-cn.allawnfs.com/component-ota/file.zip"
        val seen = mutableListOf<Pair<String, String?>>()
        val client = clientReturning { request ->
            seen += request.url.encodedPath to request.header("Range")
            when (request.url.encodedPath) {
                "/downloadCheck" -> response(
                    request = request,
                    code = 302,
                    message = "Found",
                    headers = mapOf("Location" to finalUrl),
                    body = "",
                )
                "/component-ota/file.zip" -> response(
                    request = request,
                    code = 206,
                    headers = mapOf("Content-Range" to "bytes 0-0/$TWO_GIB"),
                )
                else -> error("Unexpected URL ${request.url}")
            }
        }

        val result = FirmwareUrlProbe(client).probe(
            "https://component-ota-cn.allawntech.com/downloadCheck?id=abc",
        )

        assertTrue(result is FirmwareUrlProbeResult.Success)
        result as FirmwareUrlProbeResult.Success
        assertEquals(finalUrl, result.resolvedUrl)
        assertEquals(TWO_GIB, result.totalSize)
        assertEquals(listOf("/downloadCheck" to null, "/component-ota/file.zip" to "bytes=0-0"), seen)
    }

    @Test fun reports_download_check_antileech_without_range_probe() = runBlocking {
        val rejection = """{"errMsg":"2306","responseCode":2306}"""
        var rangeHeader: String? = "not-called"
        val client = clientReturning { request ->
            rangeHeader = request.header("Range")
            response(
                request = request,
                code = 200,
                headers = mapOf("Content-Length" to rejection.length.toString()),
                body = rejection,
                bodyMediaType = "application/json",
            )
        }

        val result = FirmwareUrlProbe(client).probe(
            "https://component-ota-cn.allawntech.com/downloadCheck?id=abc",
        )

        assertEquals(null, rangeHeader)
        assertEquals(LinkProblem.AntiLeech("2306"), result.problem())
    }

    @Test fun classifies_every_code_the_gate_refuses_with() = runBlocking {
        for ((code, problem) in listOf(
            "2306" to LinkProblem.AntiLeech("2306"),
            "2309" to LinkProblem.AntiLeech("2309"),
            "2404" to LinkProblem.PackageGone,
            "500" to LinkProblem.GateError("500"),
            "1234" to LinkProblem.GateError("1234"),
        )) {
            val client = clientReturning { request ->
                response(request, 200, body = """{"body":null,"errMsg":"$code","responseCode":$code}""")
            }
            assertEquals(problem, probeWith(client).probe(GATE_URL, PLK110_SIZE).problem())
        }
    }

    @Test fun a_passing_failure_is_checked_up_to_twice_more() = runBlocking {
        var requests = 0
        val client = clientReturning { request ->
            when (++requests) {
                1 -> response(request, 503)
                2 -> throw IOException("Connection reset")
                else -> response(request, 206, headers = mapOf("Content-Range" to "bytes 0-0/$PLK110_SIZE"))
            }
        }
        val result = probeWith(client).probe(MANUAL_URL, PLK110_SIZE)
        assertTrue("$result", result is FirmwareUrlProbeResult.Success)
        assertEquals(listOf(1.seconds, 2.seconds), waits)
    }

    @Test fun trouble_that_stays_is_reported_after_two_retries() = runBlocking {
        var requests = 0
        val client = clientReturning { request -> requests++; response(request, 503) }
        val result = probeWith(client).probe(MANUAL_URL, PLK110_SIZE)
        assertEquals(LinkProblem.Request(RequestTrouble.Http(503)), result.problem())
        assertEquals(3, requests)
    }

    @Test fun a_caller_with_retries_of_its_own_gets_the_first_failure() = runBlocking {
        var requests = 0
        val client = clientReturning { request -> requests++; response(request, 503) }
        val result = probeWith(client).probe(MANUAL_URL, PLK110_SIZE, retryTransient = false)
        assertEquals(LinkProblem.Request(RequestTrouble.Http(503)), result.problem())
        assertEquals(1, requests)
        assertEquals(emptyList<Duration>(), waits)
    }

    @Test fun waits_as_long_as_the_server_asks_but_not_longer_than_ten_seconds() = runBlocking {
        for ((retryAfter, expectedWaits) in listOf(
            0L to listOf(1.seconds, 2.seconds),
            10L to listOf(10.seconds, 10.seconds),
            11L to emptyList(),
        )) {
            waits.clear()
            val client = clientReturning { request ->
                response(request, 429, headers = mapOf("Retry-After" to "$retryAfter"))
            }
            val result = probeWith(client).probe(MANUAL_URL, PLK110_SIZE)
            assertEquals(LinkProblem.Request(RequestTrouble.Http(429, retryAfter)), result.problem())
            assertEquals("Retry-After $retryAfter", expectedWaits, waits)
        }
    }

    @Test fun a_server_that_did_not_answer_in_time_is_not_asked_again() = runBlocking {
        var requests = 0
        val client = clientReturning { requests++; throw SocketTimeoutException("timeout") }
        for (url in listOf(GATE_URL, MANUAL_URL)) {
            requests = 0
            assertEquals(LinkProblem.Request(RequestTrouble.Timeout), probeWith(client).probe(url, PLK110_SIZE).problem())
            assertEquals(url, 1, requests)
        }
        assertEquals(emptyList<Duration>(), waits)
    }

    @Test fun slow_failures_do_not_add_up_to_minutes() = runBlocking {
        for ((slowness, expectedRequests) in listOf(5.seconds to 3, 14.seconds to 2, 30.seconds to 1)) {
            var clock = 0L
            var requests = 0
            val client = clientReturning { request ->
                requests++
                clock += slowness.inWholeNanoseconds
                response(request, 503)
            }
            val probe = FirmwareUrlProbe(client, pause = { clock += it.inWholeNanoseconds }, nanoTime = { clock })
            assertEquals(LinkProblem.Request(RequestTrouble.Http(503)), probe.probe(MANUAL_URL, PLK110_SIZE).problem())
            assertEquals("answers after $slowness", expectedRequests, requests)
        }
    }

    @Test fun trouble_on_the_automatic_cdn_starts_over_from_the_gate() = runBlocking {
        val seen = mutableListOf<String>()
        val client = clientReturning { request ->
            seen += request.url.toString()
            when {
                request.url.encodedPath == "/downloadCheck" ->
                    response(request, 302, headers = mapOf("Location" to MANUAL_URL))
                request.url.toString() == MANUAL_URL -> response(request, 404)
                seen.count { it == AUTOMATIC_URL } == 1 -> response(request, 503)
                else -> response(request, 206, headers = mapOf("Content-Range" to "bytes 0-0/$PLK110_SIZE"))
            }
        }
        val result = probeWith(client).probe(GATE_URL, PLK110_SIZE)
        assertTrue("$result", result is FirmwareUrlProbeResult.Success)
        val oneAttempt = listOf(GATE_URL, MANUAL_URL, AUTOMATIC_URL)
        assertEquals(oneAttempt + oneAttempt, seen)
    }

    @Test fun cancelling_a_check_ends_its_retries() = runBlocking {
        var requests = 0
        val client = clientReturning { request -> requests++; response(request, 503) }
        val pausing = CompletableDeferred<Unit>()
        val probe = FirmwareUrlProbe(client, pause = { pausing.complete(Unit); awaitCancellation() })
        val check = launch { probe.probe(MANUAL_URL, PLK110_SIZE) }
        withTimeout(10.seconds) { pausing.await() }
        check.cancelAndJoin()
        assertEquals(1, requests)
    }

    @Test fun a_passing_server_error_of_the_gate_does_not_fail_the_check() = runBlocking {
        var gateRequests = 0
        val client = clientReturning { request ->
            when {
                request.url.encodedPath != "/downloadCheck" ->
                    response(request, 206, headers = mapOf("Content-Range" to "bytes 0-0/$PLK110_SIZE"))
                ++gateRequests == 1 -> response(request, 200, body = """{"errMsg":"error","responseCode":500}""")
                else -> response(request, 302, headers = mapOf("Location" to MANUAL_URL))
            }
        }
        val result = probeWith(client).probe(GATE_URL, PLK110_SIZE)
        assertTrue("$result", result is FirmwareUrlProbeResult.Success)
        assertEquals(listOf(1.seconds), waits)
    }

    @Test fun a_gate_link_that_the_cdn_refuses_is_replaced_by_a_fresh_one() = runBlocking {
        val freshUrl = MANUAL_URL.replace("Expires=1999999999", "Expires=2000000000")
        for (status in listOf(403, 404, 410)) {
            var gateRequests = 0
            val client = clientReturning { request ->
                when {
                    request.url.encodedPath == "/downloadCheck" -> response(
                        request, 302, headers = mapOf("Location" to if (++gateRequests == 1) MANUAL_URL else freshUrl),
                    )
                    request.url.toString() == freshUrl ->
                        response(request, 206, headers = mapOf("Content-Range" to "bytes 0-0/$PLK110_SIZE"))
                    else -> response(request, status)
                }
            }
            val result = probeWith(client).probe(GATE_URL, PLK110_SIZE)
            assertEquals("HTTP $status: $result", freshUrl, (result as? FirmwareUrlProbeResult.Success)?.resolvedUrl)
            assertEquals("HTTP $status", 2, gateRequests)
        }
        assertEquals(emptyList<Duration>(), waits)
    }

    @Test fun a_refused_link_is_not_checked_twice_when_the_gate_has_no_other() = runBlocking {
        for ((status, problem, expected) in listOf(
            Triple(403, LinkProblem.Request(RequestTrouble.Http(403)), listOf(GATE_URL, MANUAL_URL, GATE_URL)),
            Triple(404, LinkProblem.PackageGone, listOf(GATE_URL, MANUAL_URL, AUTOMATIC_URL, GATE_URL)),
        )) {
            val seen = mutableListOf<String>()
            val client = clientReturning { request ->
                seen += request.url.toString()
                if (request.url.encodedPath != "/downloadCheck") response(request, status)
                else response(request, 302, headers = mapOf("Location" to MANUAL_URL))
            }
            assertEquals(problem, probeWith(client).probe(GATE_URL, PLK110_SIZE).problem())
            assertEquals(expected, seen)
        }
    }

    @Test fun rejects_invalid_content_range() = runBlocking {
        val client = clientReturning { request ->
            response(
                request = request,
                code = 206,
                headers = mapOf("Content-Range" to "bytes */49"),
            )
        }

        val result = FirmwareUrlProbe(client).probe("https://example.com/firmware.zip")

        assertEquals(LinkProblem.Malformed("Content-Range for bytes=0-0: bytes */49"), result.problem())
    }

    @Test fun reports_the_status_of_a_refused_link() = runBlocking {
        val client = clientReturning { request ->
            response(request = request, code = 403, message = "Forbidden")
        }

        val result = FirmwareUrlProbe(client).probe("https://example.com/firmware.zip")

        assertEquals(LinkProblem.Request(RequestTrouble.Http(403)), result.problem())
    }

    @Test fun a_missing_file_means_the_package_is_gone() = runBlocking {
        val client = clientReturning { request ->
            response(request = request, code = 404, message = "Not Found")
        }

        val result = FirmwareUrlProbe(client).probe("https://example.com/firmware.zip")

        assertEquals(LinkProblem.PackageGone, result.problem())
    }

    @Test fun rejects_expected_size_mismatch() = runBlocking {
        val client = clientReturning { request ->
            response(
                request = request,
                code = 206,
                headers = mapOf("Content-Range" to "bytes 0-0/$TWO_GIB"),
            )
        }

        val result = FirmwareUrlProbe(client).probe(
            url = "https://example.com/firmware.zip",
            expectedSize = TWO_GIB + 1,
        )

        assertEquals(LinkProblem.WrongSize(TWO_GIB, TWO_GIB + 1), result.problem())
    }

    @Test fun never_reads_or_closes_a_response_on_the_calling_thread() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { caller ->
            val callingThread = runBlocking(caller) { Thread.currentThread() }
            val client = clientReturning { request ->
                when {
                    request.url.queryParameter("id") == "gone" -> response(
                        request, 200, body = GuardedBody("""{"responseCode":2404}""", callingThread),
                    )
                    request.url.encodedPath == "/downloadCheck" -> response(
                        request, 302, headers = mapOf("Location" to MANUAL_URL), body = GuardedBody("", callingThread),
                    )
                    else -> response(
                        request, 206, headers = mapOf("Content-Range" to "bytes 0-0/$PLK110_SIZE"),
                        body = GuardedBody("x", callingThread),
                    )
                }
            }

            val found = runBlocking(caller) { FirmwareUrlProbe(client).probe("$GATE_URL?id=plk110", PLK110_SIZE) }
            val gone = runBlocking(caller) { FirmwareUrlProbe(client).probe("$GATE_URL?id=gone", PLK110_SIZE) }

            assertTrue("$found", found is FirmwareUrlProbeResult.Success)
            assertEquals(LinkProblem.PackageGone, gone.problem())
        }
    }

    @Test fun rejects_invalid_url_without_retry() = runBlocking {
        val result = FirmwareUrlProbe(OkHttpClient()).probe("not a url")

        val problem = result.problem()
        assertTrue("$problem", problem is LinkProblem.Malformed)
        assertTrue("$problem", !(problem as LinkProblem.Malformed).detail.contains("not a url"))
    }

    private fun FirmwareUrlProbeResult.problem(): LinkProblem {
        assertTrue("$this", this is FirmwareUrlProbeResult.Failure)
        return (this as FirmwareUrlProbeResult.Failure).problem
    }

    /** A probe whose waits take no time and are recorded in [waits]. */
    private fun probeWith(client: OkHttpClient) = FirmwareUrlProbe(client, pause = { waits += it })

    private fun clientReturning(block: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> block(chain.request()) })
            .build()

    private fun response(
        request: Request,
        code: Int,
        message: String = "OK",
        headers: Map<String, String> = emptyMap(),
        body: String = "x",
        bodyMediaType: String = "text/plain",
    ): Response = response(request, code, message, headers, body.toResponseBody(bodyMediaType.toMediaType()))

    private fun response(
        request: Request,
        code: Int,
        message: String = "OK",
        headers: Map<String, String> = emptyMap(),
        body: ResponseBody,
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(message)
            .body(body)
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    /**
     * Fails when it is read or closed on [forbidden], as Android fails when the main thread
     * touches the network. Closing counts too: OkHttp reads what is left of a body first.
     */
    private class GuardedBody(private val text: String, private val forbidden: Thread) : ResponseBody() {
        private val source = object : Source {
            private val content = Buffer().writeUtf8(text)

            override fun read(sink: Buffer, byteCount: Long): Long {
                refuseForbiddenThread()
                return content.read(sink, byteCount)
            }

            override fun timeout() = Timeout.NONE
            override fun close() = refuseForbiddenThread()

            private fun refuseForbiddenThread() =
                check(Thread.currentThread() !== forbidden) { "Network access on the calling thread" }
        }.buffer()

        override fun contentType() = null
        override fun contentLength() = text.length.toLong()
        override fun source() = source
    }

    private companion object {
        private const val GATE_URL = "https://component-ota-cn.allawntech.com/downloadCheck"
        private const val TWO_GIB = 2L * 1024L * 1024L * 1024L
        private const val PLK110_SIZE = 9146672362L
        private const val PLK110_MD5 = "2cbe1af4dece932fff62c81f5e6dbb68"
        // Sanitized version of the link behind danielspringer's gate for PLK110 16.0.10.500.
        private const val MANUAL_URL = "https://gauss-compota-c-cn.allawnfs.com/remove-catalog/g-group/" +
            "component-ota/26/07/31/3995f394e49c49f687b1bfdad15a1e71.zip?Expires=1999999999&Signature=a%2Bb%2Fc%3D"
        private val AUTOMATIC_URL = MANUAL_URL.replace("gauss-compota-c-cn.", "gauss-compotaauto-c-cn.")
    }
}

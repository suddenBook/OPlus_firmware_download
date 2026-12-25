package com.desmond.ofd.backend.danielspringer

import com.desmond.ofd.backend.VersionResolver
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.http.RequestTrouble
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DanielspringerApiTest {

    private val plk110Json = resource("api_ota_plk110.json")

    @Test fun parses_a_real_release() = runBlocking {
        val result = apiReturning { json(it, plk110Json) }.latest("PLK110", SaleRegion.CHINA)
        assertTrue(result is DanielspringerApiResult.Found)
        result as DanielspringerApiResult.Found
        assertEquals("PLK110_16.0.9.400(CN01)", result.release.version)
        assertEquals("PLK110_11.A.68_0680_202606250030", result.release.otaVersion)
        assertEquals("2026-07-01", result.release.securityPatch)
        assertTrue(result.release.sourceUrl.contains("/downloadCheck"))
    }

    @Test fun version_field_is_comparable_by_VersionResolver() {
        // The whole precedence mechanism runs through VersionResolver, so an API version string
        // it cannot parse would sort below everything and this backend would never win.
        assertNotNull(VersionResolver.parse("PLK110_16.0.9.400(CN01)"))
        assertTrue(
            VersionResolver.compare("PLK110_16.0.9.400(CN01)", "PLK110_16.0.9.399(CN01)") > 0,
        )
    }

    @Test fun asks_for_every_build_of_the_model() = runBlocking {
        var seen: String? = null
        apiReturning { req ->
            seen = req.url.toString()
            json(req, plk110Json)
        }.latest("PLK110", SaleRegion.CHINA)
        assertEquals("https://roms.danielspringer.at/api/ota.php?model=PLK110", seen)
    }

    @Test fun finds_a_model_whose_builds_are_all_marked_as_not_the_latest() = runBlocking {
        val everyBuild = resource("api_ota_pkj110.json")
        assertTrue("\"is_latest\": true" !in everyBuild)
        // Asked for the latest only, the site leaves this model out: a sibling holds the mark.
        val site = apiReturning { json(it, if (it.url.queryParameter("latest") == "1") answer() else everyBuild) }

        val release = found(site.latest("PKJ110", SaleRegion.CHINA))
        assertEquals("PKJ110_17.0.2.300(CN01)", release.version)
        assertEquals("PKJ110_11.F.31_2310_202612080031", release.otaVersion)
    }

    @Test fun a_find_x9_gets_the_build_of_its_own_region() = runBlocking {
        val site = apiReturning { json(it, resource("api_ota_cph2797.json")) }
        // Every region has a package of its own under this version name, and three already have a newer build.
        for ((region, md5) in listOf("TW" to "35dc31e216ad8b5087e5d60cac18149d", "EU" to "9d3a6e1fb2753dda399ae165d06824ab")) {
            val release = found(site.latest("CPH2797", SaleRegion(region)))
            assertEquals(region, release.region)
            assertEquals("CPH2797_17.0.0.100(EX01)", release.version)
            assertEquals(md5, release.md5)
        }

        val listed = listOf("EU", "ID", "IN", "MY", "SG", "TH", "TW", "VN").map(::SaleRegion)
        assertFailed(DanielspringerLookup.OtherRegionsOnly(listed), site.latest("CPH2797", SaleRegion("PH")))
    }

    @Test fun a_build_labelled_apc_is_for_no_single_country() = runBlocking {
        val site = apiReturning { json(it, answer(entry(region = "APC"))) }
        for (country in listOf("SG", "TW", "PH", "JP")) {
            assertFailed(
                DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("APC"))),
                site.latest("CPH2841", SaleRegion(country)),
            )
        }
    }

    @Test fun the_highest_version_wins_and_the_build_time_decides_between_equal_ones() = runBlocking {
        val newest = entry(version = "CPH2841_17.0.2.300(EX01)", built = "2026-12-06T00:38:00", ota = "newest")
        val others = listOf(
            entry(version = "CPH2841_17.0.2.300(EX01)", built = "2026-11-25T05:53:00", ota = "same version, built earlier"),
            entry(version = "CPH2841_17.0.2.300(EX01)", built = null, ota = "same version, build time unknown"),
            entry(version = "CPH2841_16.0.10.500(EX01)", built = "2026-12-20T00:00:00", ota = "older version, built later"),
        )
        for (entries in listOf(others + newest, listOf(newest) + others)) {
            val site = apiReturning { json(it, answer(*entries.toTypedArray())) }
            assertEquals("newest", found(site.latest("CPH2841", SaleRegion("EU"))).otaVersion)
        }
    }

    @Test fun among_names_without_a_version_the_number_in_the_ota_version_decides() = runBlocking {
        val newest = entry(version = "CPH2841_11_C.03", built = "2026-03-08T00:38:00", ota = "CPH2841_11.C.03_1030_202603080038")
        val olderButBuiltLater =
            entry(version = "CPH2841_11_A.18", built = "2026-05-06T19:59:00", ota = "CPH2841_11.A.18_0180_202605061959")
        for (entries in listOf(listOf(newest, olderButBuiltLater), listOf(olderButBuiltLater, newest))) {
            val site = apiReturning { json(it, answer(*entries.toTypedArray())) }
            assertEquals("CPH2841_11_C.03", found(site.latest("CPH2841", SaleRegion("EU"))).version)
        }
    }

    @Test fun prefers_the_release_matching_our_region() = runBlocking {
        val body = multiRegionJson()
        val result = apiReturning { json(it, body) }.latest("CPH2747", SaleRegion("EU"))
        result as DanielspringerApiResult.Found
        assertEquals("EU", result.release.region)
    }

    @Test fun another_regions_build_never_stands_in_for_ours() = runBlocking {
        val result = apiReturning { json(it, multiRegionJson()) }.latest("CPH2747", SaleRegion("TW"))
        assertFailed(DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("EU"), SaleRegion("GLO"))), result)
    }

    @Test fun a_model_the_catalog_does_not_have_is_not_listed() = runBlocking {
        val result = apiReturning { json(it, """{"count":0,"releases":[]}""") }
            .latest("ZZZ999", SaleRegion("GLO"))
        assertFailed(DanielspringerLookup.ModelNotListed, result)
    }

    @Test fun an_answer_in_another_form_is_unreadable() = runBlocking {
        for (body in listOf("not json at all", "", "[]", "{}", """{"error":"maintenance"}""", """{"releases":{}}""")) {
            val result = apiReturning { json(it, body) }.latest("PLK110", SaleRegion.CHINA)
            val reason = (result as? DanielspringerApiResult.Failed)?.reason
            assertTrue("'$body' gave $result", reason is DanielspringerLookup.UnreadableAnswer)
        }
    }

    @Test fun one_entry_that_cannot_be_read_does_not_spoil_the_others_but_is_not_passed_over_silently() = runBlocking {
        val needed = """"model":"CPH2841","region":"EU","version":"CPH2841_17.0.9.900(EX01)","source_url":"https://example.org/a.zip""""
        for (broken in listOf(
            "null", "42", "[]", "{}",
            "{${needed.replace("\"CPH2841_17.0.9.900(EX01)\"", "null")}}",
            "{${needed.replace("\"CPH2841_17.0.9.900(EX01)\"", "\" \"")}}",
            "{${needed.replace("\"https://example.org/a.zip\"", "{}")}}",
            "{${needed.replace("\"https://example.org/a.zip\"", "\"\"")}}",
            "{${needed.replace("\"EU\"", "null")}}",
            "{${needed.replace("\"EU\"", "\"\"")}}",
            "{${needed.replace("\"CPH2841\"", "null")}}",
        )) {
            for (body in listOf(answer(broken, entry()), answer(entry(), broken))) {
                val result = apiReturning { json(it, body) }.latest("CPH2841", SaleRegion("EU"))
                assertEquals(body, "CPH2841_17.0.0.101(EX01)", found(result).version)
                assertTrue("It could be a newer build: $body", (result as DanielspringerApiResult.Found).isIncomplete)
            }
        }
        // Such an entry does not matter if it says itself that it is for another region or no newer.
        for (irrelevant in listOf(
            needed.replace("https://example.org/a.zip", "").replace("\"EU\"", "\"TW\""),
            needed.replace("https://example.org/a.zip", "").replace("17.0.9.900", "17.0.0.101"),
            needed.replace("https://example.org/a.zip", "").replace("17.0.9.900", "16.0.9.900"),
        )) {
            val body = answer(entry(), "{$irrelevant}")
            val result = apiReturning { json(it, body) }.latest("CPH2841", SaleRegion("EU"))
            assertEquals(body, "CPH2841_17.0.0.101(EX01)", found(result).version)
            assertFalse(body, (result as DanielspringerApiResult.Found).isIncomplete)
        }
    }

    @Test fun an_optional_fact_that_cannot_be_read_counts_as_missing() = runBlocking {
        val needed = """"model":"CPH2841","region":"EU","version":"CPH2841_17.0.9.900(EX01)","source_url":"https://example.org/a.zip""""
        val bare = DanielspringerRelease("EU", "CPH2841", "CPH2841_17.0.9.900(EX01)", sourceUrl = "https://example.org/a.zip")
        for (fact in listOf("ota_version", "build_timestamp", "security_patch", "size", "md5")) {
            for (unreadable in listOf("{}", "[]", "null", "\"\"")) {
                val body = answer(entry(), "{$needed,\"$fact\":$unreadable}")
                val result = apiReturning { json(it, body) }.latest("CPH2841", SaleRegion("EU"))
                assertEquals(body, DanielspringerApiResult.Found(bare), result)
            }
        }
        val body = answer(entry(), """{$needed,"size":"9.4 GB","md5":"9d3a6e1fb2753dda399ae165d06824ab"}""")
        val result = apiReturning { json(it, body) }.latest("CPH2841", SaleRegion("EU"))
        assertEquals(DanielspringerApiResult.Found(bare.copy(md5 = "9d3a6e1fb2753dda399ae165d06824ab")), result)
    }

    @Test fun a_build_without_its_optional_facts_is_still_offered() = runBlocking {
        val facts = listOf("ota_version", "build_timestamp", "security_patch", "size", "md5")
        val bare = """{"model":"CPH2841","region":"EU","version":"CPH2841_17.0.9.900(EX01)","source_url":"https://example.org/a.zip"}"""
        val empty = bare.replace("}", facts.joinToString("") { ""","$it":null""" } + "}")
        for (newest in listOf(bare, empty)) {
            val release = found(apiReturning { json(it, answer(entry(), newest)) }.latest("CPH2841", SaleRegion("EU")))
            assertEquals("CPH2841_17.0.9.900(EX01)", release.version)
        }
    }

    @Test fun a_region_is_not_called_missing_when_an_entry_could_not_be_read() = runBlocking {
        val unnamed = """{"model":"CPH2841","region":"TW","version":null,"source_url":"https://example.org/a.zip"}"""
        for (unreadable in listOf(unnamed, unnamed.replace("null", "\" \""))) {
            for (body in listOf(answer(unreadable), answer(entry(region = "EU"), unreadable))) {
                val result = apiReturning { json(it, body) }.latest("CPH2841", SaleRegion("TW"))
                val reason = (result as? DanielspringerApiResult.Failed)?.reason
                assertTrue("$body gave $result", reason is DanielspringerLookup.UnreadableAnswer)
            }
        }
    }

    @Test fun never_reads_an_answer_on_the_calling_thread() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { caller ->
            val callingThread = runBlocking(caller) { Thread.currentThread() }
            val site = apiReturning { req ->
                val answer = object : ForwardingSource(Buffer().writeUtf8(plk110Json)) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        check(Thread.currentThread() !== callingThread) { "Network access on the calling thread" }
                        return super.read(sink, byteCount)
                    }
                }
                json(req, "").newBuilder().body(answer.buffer().asResponseBody()).build()
            }
            found(runBlocking(caller) { site.latest("PLK110", SaleRegion.CHINA) })
        }
    }

    @Test fun never_selects_a_release_for_a_different_model() = runBlocking {
        val result = apiReturning { json(it, plk110Json) }.latest("CPH2747", SaleRegion.CHINA)
        assertFailed(DanielspringerLookup.ModelNotListed, result)
    }

    @Test fun a_site_that_cannot_be_reached_is_reported_as_what_went_wrong() = runBlocking {
        for ((failure, trouble) in listOf(
            IOException("Connection refused") to RequestTrouble.Connection("IOException: Connection refused"),
            SocketTimeoutException("timeout") to RequestTrouble.Timeout,
            UnknownHostException("roms.danielspringer.at") to RequestTrouble.Offline,
        )) {
            val result = apiReturning { throw failure }.latest("PLK110", SaleRegion.CHINA)
            assertFailed(DanielspringerLookup.RequestFailed(trouble), result)
        }
    }

    @Test fun trouble_that_may_pass_is_retried_once_after_a_short_pause() = runBlocking {
        val passing = listOf<(Request) -> Response>(
            { throw IOException("Connection reset") },
            { throw UnknownHostException("roms.danielspringer.at") },
        ) + listOf(408, 500, 502, 503).map { code -> { req: Request -> json(req, "", code) } }
        for (failure in passing) {
            var requests = 0
            pauses.clear()
            val site = apiReturning { req -> if (++requests == 1) failure(req) else json(req, plk110Json) }
            assertEquals("PLK110_16.0.9.400(CN01)", found(site.latest("PLK110", SaleRegion.CHINA)).version)
            assertEquals(2, requests)
            assertEquals(listOf(2.seconds), pauses)
        }
    }

    @Test fun a_site_that_did_not_answer_in_time_is_not_asked_again() = runBlocking {
        var requests = 0
        val site = apiReturning { requests++; throw SocketTimeoutException("timeout") }
        assertFailed(DanielspringerLookup.RequestFailed(RequestTrouble.Timeout), site.latest("PLK110", SaleRegion.CHINA))
        assertEquals(1, requests)
        assertEquals(emptyList<Duration>(), pauses)
    }

    @Test fun a_second_failure_in_a_row_is_final() = runBlocking {
        var requests = 0
        val result = apiReturning { json(it, "", code = 500 + requests++) }.latest("PLK110", SaleRegion.CHINA)
        assertFailed(DanielspringerLookup.RequestFailed(RequestTrouble.Http(501)), result)
        assertEquals(2, requests)
    }

    @Test fun a_request_that_okhttp_repeats_by_itself_is_not_repeated_again() = runBlocking {
        for (codes in listOf(listOf(408, 408), listOf(503, 503), listOf(408, 500), listOf(503, 502))) {
            val requests = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/api/ota.php") { exchange ->
                val code = codes[requests.getAndIncrement() % codes.size]
                if (code == 503) exchange.responseHeaders.add("Retry-After", "0")
                exchange.sendResponseHeaders(code, -1)
                exchange.close()
            }
            server.start()
            try {
                val site = DanielspringerApi(baseUrl = "http://127.0.0.1:${server.address.port}", pause = { pauses += it })
                val reason = (site.latest("PLK110", SaleRegion.CHINA) as DanielspringerApiResult.Failed).reason
                val trouble = (reason as DanielspringerLookup.RequestFailed).trouble
                assertEquals(codes.last(), (trouble as RequestTrouble.Http).code)
                assertEquals("requests answered with $codes", 2, requests.get())
            } finally {
                server.stop(0)
            }
        }
    }

    @Test fun a_refusal_is_never_followed_by_another_request() = runBlocking {
        for (code in listOf(401, 403, 404, 429)) {
            var requests = 0
            val site = apiReturning { requests++; json(it, "", code, "Retry-After" to "1") }
            assertFailed(DanielspringerLookup.RequestFailed(RequestTrouble.Http(code, 1)), site.latest("PLK110", SaleRegion.CHINA))
            assertEquals("requests after HTTP $code", 1, requests)
            assertEquals(emptyList<Duration>(), pauses)
        }
    }

    @Test fun after_a_refusal_the_site_is_left_alone_for_as_long_as_it_asks() = runBlocking {
        for ((code, retryAfter, silence) in listOf(
            Triple(429, 600L, 10.minutes),
            Triple(429, null, 5.minutes),
            Triple(403, 30L, 30.seconds),
            Triple(403, null, 5.minutes),
            Triple(429, 86_400L, 1.hours),
        )) {
            var requests = 0
            val headers = listOfNotNull(retryAfter?.let { "Retry-After" to "$it" }).toTypedArray()
            val site = apiReturning { requests++; json(it, "", code, *headers) }
            val refusal = site.latest("PLK110", SaleRegion.CHINA)
            assertFailed(DanielspringerLookup.RequestFailed(RequestTrouble.Http(code, retryAfter)), refusal)

            clock += silence - 1.seconds
            // It is repeated with the time that is left, and holds for every model.
            val rest = DanielspringerLookup.RequestFailed(RequestTrouble.Http(code, retryAfterSeconds = 1))
            assertFailed(rest, site.latest("PLK110", SaleRegion.CHINA))
            assertFailed(rest, site.latest("CPH2797", SaleRegion("TW")))
            assertEquals("requests within $silence of HTTP $code", 1, requests)

            clock += 1.seconds
            site.latest("PLK110", SaleRegion.CHINA)
            assertEquals("requests once $silence have passed", 2, requests)
        }
    }

    @Test fun a_clock_that_was_set_back_does_not_lock_the_app_out() = runBlocking {
        var requests = 0
        val site = apiReturning { if (++requests == 1) json(it, "", 429) else json(it, plk110Json) }
        assertTrue(site.latest("PLK110", SaleRegion.CHINA) is DanielspringerApiResult.Failed)
        clock -= 1.hours
        found(site.latest("PLK110", SaleRegion.CHINA))
        // The clock reaches the time of the refusal once more. By then the site has answered again.
        clock += 1.hours
        found(site.latest("PLK110", SaleRegion.CHINA))
        assertEquals(3, requests)
    }

    @Test fun only_a_refusal_keeps_later_checks_from_asking() = runBlocking {
        for (code in listOf(401, 404, 503)) {
            var requests = 0
            val site = apiReturning { requests++; json(it, "", code, "Retry-After" to "120") }
            repeat(2) { site.latest("PLK110", SaleRegion.CHINA) }
            assertEquals("requests answered with HTTP $code", 2, requests)
        }
    }

    @Test fun the_pause_is_as_long_as_the_site_asks_unless_that_is_too_long_for_a_check() = runBlocking {
        for ((asked, pause) in listOf("0" to 2.seconds, "7" to 7.seconds, "120" to null)) {
            pauses.clear()
            apiReturning { json(it, "", code = 503, "Retry-After" to asked) }.latest("PLK110", SaleRegion.CHINA)
            assertEquals("Retry-After: $asked", listOfNotNull(pause), pauses)
        }
    }

    @Test fun a_304_is_served_from_cache_not_treated_as_a_parse_failure() = runBlocking {
        var calls = 0
        val api = apiReturning { req ->
            calls += 1
            if (calls == 1) json(req, plk110Json, 200, "ETag" to "\"v1\"") else json(req, "", code = 304)
        }
        assertTrue(api.latest("PLK110", SaleRegion.CHINA) is DanielspringerApiResult.Found)
        val second = api.latest("PLK110", SaleRegion.CHINA)
        assertTrue("second call should reuse the cached body", second is DanielspringerApiResult.Found)
        second as DanielspringerApiResult.Found
        assertEquals("PLK110_16.0.9.400(CN01)", second.release.version)
    }

    @Test fun sends_if_none_match_once_an_etag_is_known() = runBlocking {
        val seen = mutableListOf<String?>()
        val api = apiReturning { req ->
            seen += req.header("If-None-Match")
            json(req, plk110Json, 200, "ETag" to "\"v1\"")
        }
        api.latest("PLK110", SaleRegion.CHINA)
        api.latest("PLK110", SaleRegion.CHINA)
        assertEquals(listOf(null, "\"v1\""), seen)
    }

    @Test fun repeated_checks_send_nothing_while_the_answer_may_be_reused() = runBlocking {
        var requests = 0
        val site = apiReturning { requests++; json(it, resource("api_ota_cph2797.json"), 200, FIVE_MINUTES) }
        found(site.latest("CPH2797", SaleRegion("TW")))
        clock += 299.seconds
        found(site.latest("CPH2797", SaleRegion("TW")))
        assertEquals("EU", found(site.latest("CPH2797", SaleRegion("EU"))).region)
        assertEquals(1, requests)

        clock += 1.seconds
        found(site.latest("CPH2797", SaleRegion("TW")))
        assertEquals("the lifetime is over", 2, requests)
    }

    @Test fun an_answer_the_site_confirms_may_be_reused_again() = runBlocking {
        // The site marks the tag of a compressed answer as weak, but recognises only the tag without the mark.
        val tags = mutableListOf<String?>()
        val site = apiReturning { req ->
            tags += req.header("If-None-Match")
            if (tags.last() == "\"ota-1\"") json(req, "", 304, "ETag" to "\"ota-1\"", FIVE_MINUTES)
            else json(req, plk110Json, 200, "ETag" to "W/\"ota-1\"", FIVE_MINUTES)
        }
        for (wait in listOf(0, 300, 299, 1)) {
            clock += wait.seconds
            assertEquals("PLK110_16.0.9.400(CN01)", found(site.latest("PLK110", SaleRegion.CHINA)).version)
        }
        assertEquals(listOf(null, "\"ota-1\"", "\"ota-1\""), tags)
    }

    @Test fun an_answer_that_could_not_be_read_is_not_kept() = runBlocking {
        val tags = mutableListOf<String?>()
        val site = apiReturning { req ->
            tags += req.header("If-None-Match")
            json(req, if (tags.size == 1) "maintenance" else plk110Json, 200, "ETag" to "\"v1\"", FIVE_MINUTES)
        }
        assertTrue(site.latest("PLK110", SaleRegion.CHINA) is DanielspringerApiResult.Failed)
        found(site.latest("PLK110", SaleRegion.CHINA))
        assertEquals(listOf<String?>(null, null), tags)
    }

    @Test fun a_clock_that_was_set_back_does_not_keep_an_answer_alive() = runBlocking {
        var requests = 0
        val site = apiReturning { requests++; json(it, plk110Json, 200, FIVE_MINUTES) }
        found(site.latest("PLK110", SaleRegion.CHINA))
        clock -= 3600.seconds
        found(site.latest("PLK110", SaleRegion.CHINA))
        assertEquals(2, requests)
    }

    @Test fun each_model_has_its_own_saved_answer() = runBlocking {
        val asked = mutableListOf<String?>()
        val site = apiReturning { req ->
            asked += req.url.queryParameter("model")
            json(req, resource("api_ota_${asked.last()!!.lowercase()}.json"), 200, FIVE_MINUTES)
        }
        repeat(2) {
            assertEquals("PKJ110", found(site.latest("PKJ110", SaleRegion.CHINA)).model)
            assertEquals("CPH2797", found(site.latest("CPH2797", SaleRegion("TW"))).model)
        }
        assertEquals(listOf<String?>("PKJ110", "CPH2797"), asked)
    }

    @Test fun a_blank_model_is_not_listed_and_costs_no_request() = runBlocking {
        var called = false
        for (blank in listOf("", " ")) {
            val result = apiReturning { called = true; json(it, plk110Json) }.latest(blank, SaleRegion.CHINA)
            assertFailed(DanielspringerLookup.ModelNotListed, result)
        }
        assertTrue("must not query the site with an empty model", !called)
    }

    // ---- helpers ----

    private val pauses = mutableListOf<Duration>()
    private var clock = 1_800_000_000.seconds

    private fun resource(name: String): String =
        DanielspringerApiTest::class.java.getResource("/danielspringer/$name")!!.readText(Charsets.UTF_8)

    private fun answer(vararg entries: String): String =
        """{"count":${entries.size},"releases":[${entries.joinToString()}]}"""

    private fun entry(
        region: String = "EU",
        version: String = "CPH2841_17.0.0.101(EX01)",
        built: String? = "2026-10-18T11:48:00",
        ota: String = "CPH2841_11.A.10_1100_202610181148",
    ): String = """{"model":"CPH2841","region":"$region","version":"$version","ota_version":"$ota",
        ${built?.let { """"build_timestamp":"$it",""" }.orEmpty()}
        "source_url":"https://component-ota-eu.allawnos.com/downloadCheck?id=test","is_latest":false}"""

    private fun found(result: DanielspringerApiResult): DanielspringerRelease {
        assertTrue("$result", result is DanielspringerApiResult.Found)
        return (result as DanielspringerApiResult.Found).release
    }

    private fun assertFailed(reason: DanielspringerLookup.Failed, result: DanielspringerApiResult) =
        assertEquals(DanielspringerApiResult.Failed(reason), result)

    private fun apiReturning(block: (Request) -> Response): DanielspringerApi =
        DanielspringerApi(
            httpClient = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain -> block(chain.request()) })
                .build(),
            pause = { pauses += it },
            now = { clock.inWholeMilliseconds },
        )

    private fun json(
        request: Request,
        body: String,
        code: Int = 200,
        vararg headers: Pair<String, String>,
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "ERR")
            .body(body.toResponseBody("application/json".toMediaType()))
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    private fun multiRegionJson(): String = """
        {"count":3,"releases":[
          {"model":"CPH2747","region":"EU","version":"CPH2747_16.0.8.301(EX01)",
           "ota_version":"CPH2747_11.C.39_0390_202605302244",
           "source_url":"https://component-ota-eu.allawnos.com/downloadCheck?a=0"},
          {"model":"CPH2747","region":"EU","version":"CPH2747_16.0.9.400(EX01)",
           "ota_version":"CPH2747_11.C.40_0400_202606250030",
           "source_url":"https://component-ota-eu.allawnos.com/downloadCheck?a=1"},
          {"model":"CPH2747","region":"GLO","version":"CPH2747_16.0.9.401(EX01)",
           "ota_version":"CPH2747_11.C.41_0410_202606250030",
           "source_url":"https://component-ota-sg.allawnos.com/downloadCheck?a=2"}
        ]}
    """.trimIndent()

    private companion object {
        /** The header with which the site sends its answers. */
        val FIVE_MINUTES = "Cache-Control" to "public, max-age=300"
    }
}

package com.desmond.ofd.update

import com.desmond.ofd.http.RequestTrouble
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException

class UpdateCheckerTest {

    @Test fun a_release_is_offered_only_if_it_is_newer_than_the_app() {
        for ((installed, released, isNewer) in listOf(
            Triple("1.6.9", "1.6.10", true),
            Triple("1.6.10", "1.6.9", false),
            Triple("1.6.2", "1.7.0", true),
            Triple("1.7.0", "1.7.0", false),
            Triple("1.7", "1.7.0", false),
            // A release comes after its own previews, and before those of the next version.
            Triple("1.7.0-rc1", "1.7.0", true),
            Triple("1.7.0", "1.7.0-rc1", false),
            Triple("1.7.0-rc1", "1.7.0-rc2", true),
            Triple("1.8.0-rc1", "1.7.0", false),
        )) {
            val result = check(installed) { it.body("""{"tag_name":"v$released","html_url":"$PAGE","body":"notes"}""".toResponseBody()) }
            val expected = if (isNewer) UpdateChecker.Result.Newer(released, PAGE, "notes") else UpdateChecker.Result.UpToDate(installed)
            assertEquals("$installed, then $released", expected, result)
        }
    }

    @Test fun a_used_up_allowance_is_told_apart_from_a_refusal() {
        for (code in listOf(403, 429)) {
            val limited = check { it.code(code).header("X-RateLimit-Remaining", "0").header("X-RateLimit-Reset", "1798111800") }
            assertEquals(UpdateChecker.Result.RateLimited(resetAt = 1798111800L), limited)
        }
        // GitHub's other limit, on questions that come too fast, names a wait instead.
        val tooFast = check { it.code(403).header("X-RateLimit-Remaining", "12").header("Retry-After", "60") }
        val now = System.currentTimeMillis() / 1000
        assertTrue("$tooFast", (tooFast as UpdateChecker.Result.RateLimited).resetAt!! in now..now + 60)

        assertEquals(UpdateChecker.Result.RateLimited(resetAt = null), check { it.code(429) })
        assertEquals(
            UpdateChecker.Result.Failed(RequestTrouble.Http(403)),
            check { it.code(403).header("X-RateLimit-Remaining", "12") },
        )
    }

    @Test fun trouble_is_reported_by_its_kind_and_not_in_the_words_of_a_library() {
        assertEquals(UpdateChecker.Result.Failed(RequestTrouble.Offline), check { throw UnknownHostException("api.github.com") })
        assertEquals(UpdateChecker.Result.Failed(RequestTrouble.Http(503)), check { it.code(503) })
        assertEquals(UpdateChecker.Result.Failed(null), check { it.body("<html>".toResponseBody()) })
    }

    private fun check(installed: String = "1.6.2", answer: (Response.Builder) -> Unit) = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body("".toResponseBody()).also(answer).build()
        }.build()
        UpdateChecker(client).check(installed)
    }

    private companion object {
        const val PAGE = "https://github.com/suddenBook/OPlus_firmware_download/releases/tag/v1.7.0"
    }
}

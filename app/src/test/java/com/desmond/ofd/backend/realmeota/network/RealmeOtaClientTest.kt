package com.desmond.ofd.backend.realmeota.network

import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.backend.realmeota.data.OtaRequestParams
import com.desmond.ofd.backend.realmeota.data.Region
import com.desmond.ofd.http.RequestTrouble
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Only answers without a build can be played here: the key to encrypt one is wrapped with OPPO's
 * public key. [RealmeOtaDecoderTest] covers the others.
 */
class RealmeOtaClientTest {

    private var requests = 0

    @Test fun oppo_having_no_package_is_not_an_http_error() {
        val noPackage = """{"responseCode":2004,"errMsg":"[traceId=74b98cb2009589be3e7c20ca5daf1ebc] artifactV1Result is empty"}"""

        assertEquals(RealmeOtaProblem.NoPackage, problemWith(200, noPackage))
        assertEquals(RealmeOtaProblem.Request(RequestTrouble.Http(404)), problemWith(404, noPackage))
    }

    @Test fun other_codes_of_oppo_keep_their_text() {
        assertEquals(
            RealmeOtaProblem.Refused(500, "未知异常，请联系管理员"),
            problemWith(200, """{"responseCode":500,"errMsg":"[traceId=639021882b34c381936eba2d45198349] 未知异常，请联系管理员"}"""),
        )
        assertEquals(RealmeOtaProblem.Refused(308, null), problemWith(200, """{"responseCode":308}"""))
    }

    @Test fun a_question_is_sent_once_whatever_the_answer() {
        assertEquals(
            RealmeOtaProblem.Request(RequestTrouble.Http(429, retryAfterSeconds = 30)),
            problemWith(429, """{"status":429,"error":"Too Many Requests"}""", "Retry-After" to "30"),
        )
        assertEquals(1, requests)

        problemWith(200, """{"responseCode":2004,"errMsg":"artifactV1Result is empty"}""")
        assertEquals(2, requests)
    }

    /** OkHttp repeats an ordinary POST by itself after these answers, out of sight of an interceptor. */
    @Test fun a_busy_server_does_not_get_the_question_again() {
        var received = 0
        var status = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            received++
            exchange.responseHeaders.add("Retry-After", "0")
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.start()
        try {
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url("http://127.0.0.1:${server.address.port}/").build())
            }.build()
            for (busy in listOf(408, 503)) {
                received = 0
                status = busy
                assertEquals(
                    OtaResult.Failure(RealmeOtaProblem.Request(RequestTrouble.Http(busy, retryAfterSeconds = 0))),
                    runBlocking { RealmeOtaClient(http).query(QUESTION) },
                )
                assertEquals("HTTP $busy", 1, received)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun a_failed_connection_says_what_kind_of_trouble_it_is() {
        assertEquals(
            RealmeOtaProblem.Request(RequestTrouble.Offline),
            problemWith { throw UnknownHostException("Unable to resolve host") },
        )
        assertEquals(
            RealmeOtaProblem.Request(RequestTrouble.Timeout),
            problemWith { throw SocketTimeoutException("timeout") },
        )
    }

    @Test fun a_connection_that_breaks_in_the_middle_of_the_answer_is_a_connection_problem() {
        val problem = problemWith { it.code(200).body(BrokenBody) }
        assertEquals(
            RealmeOtaProblem.Request(RequestTrouble.Connection("IOException: unexpected end of stream")),
            problem,
        )
    }

    @Test fun an_answer_that_cannot_be_read_is_not_a_connection_problem() {
        for (answer in listOf("", "<html>Sign in to this network</html>", "[]", "{}", """{"responseCode":200,"body":"nonsense"}""")) {
            val problem = problemWith(200, answer)
            assertTrue("$answer: $problem", problem is RealmeOtaProblem.UnexpectedAnswer)
        }
    }

    private fun problemWith(code: Int, body: String, vararg headers: Pair<String, String>): RealmeOtaProblem? =
        problemWith {
            it.code(code).body(body.toResponseBody()).apply { headers.forEach { (name, value) -> header(name, value) } }
        }

    /** What the client makes of the answer that [respond] gives. */
    private fun problemWith(respond: (Response.Builder) -> Response.Builder): RealmeOtaProblem? {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            respond(Response.Builder().request(chain.request()).protocol(Protocol.HTTP_2).message("")).build()
        }.build()
        return (runBlocking { RealmeOtaClient(http).query(QUESTION) } as? OtaResult.Failure)?.problem
    }

    private object BrokenBody : ResponseBody() {
        override fun contentType() = null
        override fun contentLength() = -1L
        override fun source() = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long = throw IOException("unexpected end of stream")
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
    }

    private companion object {
        val QUESTION = OtaRequestParams(
            model = "PLK110",
            otaVersion = "PLK110_11.C.86_1860_202611250553",
            ruiVersion = 8,
            nvIdentifier = "10010111",
            region = Region.CN,
        )
    }
}

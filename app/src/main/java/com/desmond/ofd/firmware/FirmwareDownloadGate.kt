package com.desmond.ofd.firmware

import com.desmond.ofd.http.await
import com.desmond.ofd.http.FIRMWARE_ID_HEADER
import com.desmond.ofd.http.FIRMWARE_ID_VALUE
import com.desmond.ofd.http.FIRMWARE_USER_AGENT
import com.desmond.ofd.http.toTrouble
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

internal object FirmwareDownloadGate {
    fun isOplusDownloadGate(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.encodedPath == "/downloadCheck" ||
            parsed.encodedPath.endsWith("/downloadCheck")
    }

    suspend fun resolve(
        url: String,
        httpClient: OkHttpClient,
        tag: Any? = null,
    ): FirmwareDownloadGateResult {
        if (!isOplusDownloadGate(url)) {
            return FirmwareDownloadGateResult.Success(url)
        }

        val builder = Request.Builder()
            .url(url)
            .header(FIRMWARE_ID_HEADER, FIRMWARE_ID_VALUE) // defeats the 2306 anti-leech gate
            .header("User-Agent", FIRMWARE_USER_AGENT)
            .header("Accept", "*/*")
        if (tag != null) builder.tag(tag)

        val noRedirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        return try {
            noRedirectClient.newCall(builder.build()).await().use(::parseGateResponse)
        } catch (e: IOException) {
            FirmwareDownloadGateResult.Failure(LinkProblem.Request(e.toTrouble()))
        }
    }

    private fun parseGateResponse(resp: Response): FirmwareDownloadGateResult {
        if (resp.code in 300..399) {
            val target = resp.header("Location")?.let(resp.request.url::resolve)
                ?: return FirmwareDownloadGateResult.Failure(
                    LinkProblem.Malformed("download gate redirect without a usable Location"),
                )
            return FirmwareDownloadGateResult.Success(target.toString())
        }
        if (!resp.isSuccessful) return FirmwareDownloadGateResult.Failure(LinkProblem.Request(resp.toTrouble()))
        return FirmwareDownloadGateResult.Failure(
            rejection(resp) ?: LinkProblem.Malformed("download gate answered without a redirect"),
        )
    }

    /**
     * What the gate has to say when it answers with a short JSON such as
     * `{"errMsg":"2306","responseCode":2306}` instead of a redirect. It does so with HTTP 200, so
     * the status alone would pass for a file. Null when [resp] holds no such code.
     */
    fun rejection(resp: Response): LinkProblem? {
        val code = REJECTION_CODE_RE.find(resp.peekBody(MAX_REJECTION_BODY_BYTES).string())
            ?.groupValues?.get(1) ?: return null
        return when (code) {
            "2306", "2309" -> LinkProblem.AntiLeech(code)
            "2404" -> LinkProblem.PackageGone
            else -> LinkProblem.GateError(code)
        }
    }

    const val MAX_REJECTION_BODY_BYTES = 2048L
    private val REJECTION_CODE_RE = Regex(""""responseCode"\s*:\s*"?(\d+)"?""")
}

internal sealed interface FirmwareDownloadGateResult {
    data class Success(val resolvedUrl: String) : FirmwareDownloadGateResult
    data class Failure(val problem: LinkProblem) : FirmwareDownloadGateResult
}

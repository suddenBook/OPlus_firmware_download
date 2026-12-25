package com.desmond.ofd.backend.realmeota.network

import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.backend.realmeota.data.OtaRequestParams
import com.desmond.ofd.backend.realmeota.data.OtaResponseDto
import com.desmond.ofd.http.await
import com.desmond.ofd.http.toTrouble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Sends one OPPO OTA query, exactly once: builds, encrypts, POSTs and decrypts. */
class RealmeOtaClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {

    suspend fun query(params: OtaRequestParams): OtaResult = withContext(Dispatchers.IO) {
        val req = RealmeOtaRequest.build(params)
        val httpReq = Request.Builder()
            .url(req.url)
            .post(oneShot(req.bodyJson.toRequestBody(JSON_MEDIA)))
            .also { b -> req.headers.forEach { (k, v) -> b.header(k, v) } }
            .build()

        try {
            httpClient.newCall(httpReq).await().use { response ->
                if (response.isSuccessful) {
                    RealmeOtaDecoder(params.ruiVersion, params.reqVersion, req.storedAesKeyB64)
                        .read(response.body.string())
                } else {
                    OtaResult.Failure(RealmeOtaProblem.Request(response.toTrouble()))
                }
            }
        } catch (e: IOException) {
            // The connection can also break in the middle of the answer.
            OtaResult.Failure(RealmeOtaProblem.Request(e.toTrouble()))
        }
    }

    /** Keeps OkHttp from repeating the POST by itself, as it otherwise does after HTTP 408 and some 503. */
    private fun oneShot(body: RequestBody) = object : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        override fun isOneShot() = true
    }

    private companion object {
        val JSON_MEDIA = "application/json".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

/** What came of one query. */
sealed interface OtaResult {
    data class Success(val response: OtaResponseDto) : OtaResult
    data class Failure(val problem: RealmeOtaProblem) : OtaResult
}

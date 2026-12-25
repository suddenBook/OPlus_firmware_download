package com.desmond.ofd.backend.realmeota.network

import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.backend.realmeota.crypto.Aes
import com.desmond.ofd.backend.realmeota.data.OtaResponseDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Reads the envelope `{responseCode, errMsg, body|resps}` that OPPO answers with, and decrypts the
 * build in it.
 */
class RealmeOtaDecoder(
    private val ruiVersion: Int,
    private val reqVersion: Int,
    private val storedAesKeyB64: String?,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun read(responseBody: String): OtaResult = try {
        val envelope = json.parseToJsonElement(responseBody).jsonObject
        when (val code = envelope["responseCode"]?.jsonPrimitive?.intOrNull ?: CODE_OK) {
            CODE_OK -> {
                val response = decrypt(envelope)
                if (response.checkFailReason.isNullOrBlank()) OtaResult.Success(response)
                else OtaResult.Failure(RealmeOtaProblem.Refused(code = null, text = response.checkFailReason))
            }
            CODE_NO_PACKAGE -> OtaResult.Failure(RealmeOtaProblem.NoPackage)
            else -> OtaResult.Failure(RealmeOtaProblem.Refused(code, errorText(envelope)))
        }
    } catch (e: Exception) {
        // The first line says what is wrong and where; the next ones quote the answer. The links in
        // it are signed and must not end up in a report.
        val detail = e.message?.lineSequence()?.first() ?: e.javaClass.simpleName
        OtaResult.Failure(RealmeOtaProblem.UnexpectedAnswer(detail.replace(LINK, "<link>")))
    }

    /** OPPO's words without the id of the request in front of them, or null when it gave none. */
    private fun errorText(envelope: JsonObject): String? =
        envelope["errMsg"]?.jsonPrimitive?.contentOrNull?.replace(TRACE_ID, "")?.takeIf { it.isNotBlank() }

    /** Decrypts and parses the build. Throws when the answer does not have the expected form. */
    private fun decrypt(envelope: JsonObject): OtaResponseDto {
        val respKey = if (ruiVersion == 1) "resps" else "body"
        val payload = envelope[respKey]?.jsonPrimitive?.contentOrNull
            ?: error("Response missing '$respKey' field or value is null")

        val plain = when {
            reqVersion == 2 -> {
                val payloadObj = json.parseToJsonElement(payload).jsonObject
                val cipher = payloadObj["cipher"]?.jsonPrimitive?.content
                    ?: error("Response payload missing cipher field")
                val iv = payloadObj["iv"]?.jsonPrimitive?.content
                    ?: error("Response payload missing iv field")
                val key = storedAesKeyB64
                    ?: error("storedAesKeyB64 required for reqVersion=2 decode")
                Aes.decryptCtrV2(cipher, key, iv)
            }
            ruiVersion == 1 -> Aes.decryptEcb(payload)
            else -> Aes.decryptCtrV1(payload)
        }

        return json.decodeFromString(OtaResponseDto.serializer(), plain)
    }

    private companion object {
        const val CODE_OK = 200

        /** OPPO's code for "artifactV1Result is empty". */
        const val CODE_NO_PACKAGE = 2004

        val TRACE_ID = Regex("""^\[traceId=\w*\]\s*""")
        val LINK = Regex("""https?://\S+""")
    }
}

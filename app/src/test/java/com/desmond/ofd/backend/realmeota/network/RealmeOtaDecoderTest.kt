package com.desmond.ofd.backend.realmeota.network

import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.backend.realmeota.crypto.Aes
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RealmeOtaDecoderTest {

    @Test fun a_coloros_17_answer_yields_its_full_package() {
        for ((fixture, nvId, version, size, md5) in listOf(
            Answer("coloros17_cn_plk110", "10010111", "PLK110_17.0.2.301(CN01)", 9572928050L, "83b191b86d4e395ebbba8e01fa0a8d86"),
            Answer("coloros17_eu_cph2747", "01000100", "CPH2747_17.0.2.301(EX01)", 8949830242L, "ffb9ad1c98ba20dbdcd5ffc89470cf60"),
        )) {
            val result = read(javaClass.getResource("/realmeota/$fixture.json")!!.readText())
            assertTrue("$fixture: $result", result is OtaResult.Success)
            val selected = RealmeOtaDownloadSelector.select((result as OtaResult.Success).response, nvId)

            assertTrue("$fixture: $selected", selected is RealmeOtaDownloadSelection.Success)
            selected as RealmeOtaDownloadSelection.Success
            assertEquals(version, selected.versionName)
            assertEquals(size, selected.sizeBytes)
            assertEquals(md5, selected.md5)
        }
    }

    @Test fun a_reason_inside_the_answer_is_a_refusal() {
        assertEquals(
            OtaResult.Failure(RealmeOtaProblem.Refused(code = null, text = "device not allowed")),
            read("""{"versionName":"PLK110_17.0.2.301(CN01)","checkFailReason":"device not allowed"}"""),
        )
        assertTrue(read("""{"versionName":"PLK110_17.0.2.301(CN01)","checkFailReason":""}""") is OtaResult.Success)
    }

    @Test fun a_package_without_a_link_can_still_be_read() {
        for (url in listOf("", "\"url\":null,")) {
            val result = read(
                """{"nvId16":"NV97","components":[{"componentName":"my_manifest",
                  "componentPackets":{$url"md5":"83b191b86d4e395ebbba8e01fa0a8d86","size":"9572928050"}}]}""",
            )
            assertTrue("$result", result is OtaResult.Success)
            assertEquals(
                RealmeOtaDownloadSelection.Failure(RealmeOtaProblem.NoLink),
                RealmeOtaDownloadSelector.select((result as OtaResult.Success).response, "10010111"),
            )
        }
    }

    @Test fun says_what_is_wrong_with_an_answer_without_quoting_its_signed_links() {
        val link = "https://component-ota-cn.allawntech.com/downloadCheck?s=0123456789abcdef"
        for ((field, build) in listOf(
            "md5" to """{"components":[{"componentName":"my_manifest","componentPackets":{"url":"$link","md5":{},"size":"1"}}]}""",
            "isRecruit" to """{"isRecruit":"$link"}""",
        )) {
            val problem = (read(build) as? OtaResult.Failure)?.problem
            val detail = (problem as? RealmeOtaProblem.UnexpectedAnswer)?.detail.orEmpty()
            assertTrue(detail, field in detail)
            assertFalse(detail, "0123456789abcdef" in detail)
        }
    }

    /** Encrypts [build] the way OPPO does and reads it back. */
    private fun read(build: String): OtaResult {
        val encrypted = Aes.encryptCtrV2(build)
        val payload = buildJsonObject {
            put("cipher", encrypted.cipherB64)
            put("iv", encrypted.ivB64)
        }.toString()
        val answer = buildJsonObject {
            put("responseCode", 200)
            put("body", payload)
        }.toString()
        return RealmeOtaDecoder(ruiVersion = 8, reqVersion = 2, encrypted.keyB64).read(answer)
    }

    private data class Answer(
        val fixture: String,
        val nvId: String,
        val version: String,
        val size: Long,
        val md5: String,
    )
}

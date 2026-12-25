package com.desmond.ofd.backend.realmeota.network

import com.desmond.ofd.backend.realmeota.crypto.Aes
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RealmeOtaDecoderTest {

    @Test fun a_coloros_17_answer_yields_its_full_package() {
        for ((fixture, version, size, md5) in listOf(
            Answer("coloros17_cn_plk110", "PLK110_17.0.2.301(CN01)", 9572928050L, "83b191b86d4e395ebbba8e01fa0a8d86"),
            Answer("coloros17_eu_cph2747", "CPH2747_17.0.2.301(EX01)", 8949830242L, "ffb9ad1c98ba20dbdcd5ffc89470cf60"),
        )) {
            val plain = javaClass.getResource("/realmeota/$fixture.json")!!.readText()
            val encrypted = Aes.encryptCtrV2(plain)
            val payload = buildJsonObject {
                put("cipher", encrypted.cipherB64)
                put("iv", encrypted.ivB64)
            }.toString()
            val answer = buildJsonObject {
                put("responseCode", 200)
                put("body", payload)
            }.toString()

            val response = RealmeOtaDecoder(ruiVersion = 8, reqVersion = 2, encrypted.keyB64).decode(answer)
            val selected = RealmeOtaDownloadSelector.select(response)

            assertTrue(fixture, selected is RealmeOtaDownloadSelection.Success)
            selected as RealmeOtaDownloadSelection.Success
            assertEquals(version, selected.versionName)
            assertEquals(size, selected.sizeBytes)
            assertEquals(md5, selected.md5)
        }
    }

    private data class Answer(val fixture: String, val version: String, val size: Long, val md5: String)
}

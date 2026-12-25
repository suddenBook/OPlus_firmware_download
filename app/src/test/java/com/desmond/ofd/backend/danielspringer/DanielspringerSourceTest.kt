package com.desmond.ofd.backend.danielspringer

import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.LinkProblem
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DanielspringerSourceTest {
    @Test fun retains_the_catalog_md5_when_the_cdn_omits_it() = runBlocking {
        val result = source(cdnSize = SIZE, cdnMd5 = null).latest("PLK110", SaleRegion.CHINA)
        assertTrue(result is DanielspringerLookup.Found)
        assertEquals(MD5, (result as DanielspringerLookup.Found).md5)
    }

    @Test fun names_the_region_the_ota_version_and_the_security_patch_of_the_build() = runBlocking {
        val result = source(cdnSize = SIZE, cdnMd5 = MD5).latest("PLK110", SaleRegion.CHINA)
        assertTrue("$result", result is DanielspringerLookup.Found)
        result as DanielspringerLookup.Found
        assertEquals(SaleRegion.CHINA, result.region)
        assertEquals("PLK110_11.A.72_0720_202607301131", result.realOtaVersion)
        assertEquals("2026-08-01", result.securityPatch)
    }

    @Test fun verifies_the_cdn_size_against_the_catalog() = runBlocking {
        val result = source(cdnSize = SIZE + 1, cdnMd5 = MD5).latest("PLK110", SaleRegion.CHINA)
        assertEquals(DanielspringerLookup.LinkUnverified(LinkProblem.WrongSize(SIZE + 1, SIZE), BUILD), result)
    }

    @Test fun rejects_a_cdn_checksum_that_disagrees_with_the_catalog() = runBlocking {
        val result = source(cdnSize = SIZE, cdnMd5 = "00000000000000000000000000000000")
            .latest("PLK110", SaleRegion.CHINA)
        assertEquals(DanielspringerLookup.LinkUnverified(LinkProblem.ChecksumMismatch, BUILD), result)
    }

    @Test fun an_entry_without_size_and_md5_is_offered_with_the_facts_the_cdn_gives() = runBlocking {
        // The catalog knows neither about North American builds, which are on Google's server.
        val url = "https://android.googleapis.com/packages/ota-api/package/cc05bc54d53631f2c946a9c6e02a3c6b6cb24c6b.zip"
        val entry = """{"id":"7b110a92426321373f7f0c12","device":"OP 13","region":"NA","model":"CPH2655",
            "version":"CPH2655_15.0.0.832(EX01)","ota_version":"CPH2655_11.C.65_1651_202507071509",
            "build_timestamp":"2025-07-07T15:09:00","security_patch":"2025-07-01","source_url":"$url",
            "changelog_url":"","is_latest":true}"""
        for (cdnMd5 in listOf(null, MD5)) {
            val result = source(cdnSize = SIZE, cdnMd5, entry).latest("CPH2655", SaleRegion("NA"))
            assertTrue("$result", result is DanielspringerLookup.Found)
            result as DanielspringerLookup.Found
            assertEquals("CPH2655_15.0.0.832(EX01)", result.versionName)
            assertEquals(SIZE, result.sizeBytes)
            assertEquals(cdnMd5, result.md5)
            assertEquals(FirmwareSource.Direct(url), result.source)
        }
    }

    @Test fun keeps_the_gate_so_that_a_download_can_ask_it_for_a_fresh_link() = runBlocking {
        val gate = "https://component-ota-cn.allawntech.com/downloadCheck?id=6b062dbb350d39017fff54c8"
        val entry = """{"region":"CN","model":"PLK110","version":"PLK110_17.0.2.301(CN01)","source_url":"$gate"}"""
        val result = source(cdnSize = SIZE, cdnMd5 = MD5, entry).latest("PLK110", SaleRegion.CHINA)
        assertTrue("$result", result is DanielspringerLookup.Found)
        result as DanielspringerLookup.Found
        assertEquals(FirmwareSource.Gate(gate), result.source)
        assertEquals(SIGNED_LINK, result.displayUrl)
        assertEquals(1999999999L, result.expiresAtEpochSeconds)
    }

    @Test fun a_model_listed_only_for_other_regions_fails_after_the_one_api_request() = runBlocking {
        val result = source(cdnSize = SIZE, cdnMd5 = MD5).latest("PLK110", SaleRegion("EU"))
        assertEquals(DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion.CHINA)), result)
        assertEquals(listOf("/api/ota.php"), requestedPaths)
    }

    @Test fun nothing_is_sent_when_the_phone_does_not_name_its_region() = runBlocking {
        val result = source(cdnSize = SIZE, cdnMd5 = MD5).latest("PLK110", region = null)
        assertEquals(DanielspringerLookup.RegionUnreadable, result)
        assertEquals(emptyList<String>(), requestedPaths)
    }

    private val requestedPaths = mutableListOf<String>()

    private fun source(cdnSize: Long, cdnMd5: String?, entry: String = PLK110): DanielspringerSource {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requestedPaths += request.url.encodedPath
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
            when (request.url.encodedPath) {
                "/api/ota.php" -> response.code(200).body("""{"releases":[$entry]}""".toResponseBody())
                "/downloadCheck" -> response.code(302).header("Location", SIGNED_LINK).body("".toResponseBody())
                else -> {
                    response.code(206).header("Content-Range", "bytes 0-0/$cdnSize").body("x".toResponseBody())
                    if (cdnMd5 != null) response.header("x-amz-meta-filemd5", cdnMd5)
                }
            }
            response.build()
        }.build()
        return DanielspringerSource(api = DanielspringerApi(httpClient = client), probe = FirmwareUrlProbe(client))
    }

    private companion object {
        const val SIZE = 9146672362L
        val BUILD = BuildVersion("PLK110_16.0.10.500(CN01)", "PLK110_11.A.72_0720_202607301131")
        const val MD5 = "2cbe1af4dece932fff62c81f5e6dbb68"
        const val SIGNED_LINK = "https://gauss-compota-c-cn.allawnfs.com/component-ota/file.zip?Expires=1999999999"
        val PLK110 = """{"model":"PLK110","region":"CN","version":"${BUILD.name}",
            "ota_version":"${BUILD.otaVersion}","security_patch":"2026-08-01",
            "source_url":"https://example.org/file.zip","size":$SIZE,"md5":"$MD5"}"""
    }
}

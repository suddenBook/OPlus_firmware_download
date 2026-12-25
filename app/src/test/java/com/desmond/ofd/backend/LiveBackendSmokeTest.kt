package com.desmond.ofd.backend

import com.desmond.ofd.backend.danielspringer.DanielspringerApi
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.danielspringer.DanielspringerSource
import com.desmond.ofd.backend.mirror.MirrorClient
import com.desmond.ofd.backend.mirror.MirrorLookup
import com.desmond.ofd.backend.mirror.MirrorResolution
import com.desmond.ofd.backend.realmeota.RealmeOtaLookup
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.backend.realmeota.network.RealmeOtaClient
import com.desmond.ofd.device.Brand
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.FirmwareUrlProbeResult
import com.desmond.ofd.http.FIRMWARE_ID_HEADER
import com.desmond.ofd.http.FIRMWARE_ID_VALUE
import com.desmond.ofd.http.FIRMWARE_USER_AGENT
import com.desmond.ofd.http.await
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Spaces requests to danielspringer.at, also between tests, because the site answers persistence by
 * blocking the address. After a refusal, or when the tests ask for more than they should need, it
 * sends nothing.
 */
private object DanielspringerRequests : Interceptor {
    val statuses = mutableListOf<Int>()
    private var sent = 0
    private var earliestNext = System.nanoTime()

    val client: OkHttpClient = OkHttpClient.Builder().addInterceptor(this).build()

    @Synchronized
    override fun intercept(chain: Interceptor.Chain): Response {
        if (statuses.any { it == 403 || it == 429 }) throw IOException("the site refused an earlier request")
        if (sent == MAX_REQUESTS) throw IOException("$MAX_REQUESTS requests are enough")
        TimeUnit.NANOSECONDS.sleep(earliestNext - System.nanoTime())
        sent++
        return try {
            chain.proceed(chain.request()).also { statuses += it.code }
        } finally {
            earliestNext = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        }
    }

    private const val MAX_REQUESTS = 4
}

/** Explicitly opt in; normal unit tests and release builds never depend on upstream uptime. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LiveBackendSmokeTest {
    @Test fun danielspringer_plk110_gate_and_download_ranges() = runBlocking {
        assumeTrue(System.getenv("OFD_LIVE_SMOKE") == "1")
        val result = DanielspringerSource(DanielspringerApi(DanielspringerRequests.client)).latest("PLK110", SaleRegion.CHINA)
        assertTrue("danielspringer lookup failed: $result", result is DanielspringerLookup.Found)
        result as DanielspringerLookup.Found
        assertTrue(result.source is FirmwareSource.Gate)
        verifyRanges((result.source as FirmwareSource.Gate).gateUrl, result.sizeBytes, result.md5)
        println("danielspringer: ${result.versionName}; ${result.sizeBytes} bytes; md5=${result.md5}; ranges OK")
    }

    @Test fun danielspringer_find_x9_by_region_from_one_answer_that_the_site_confirms() = runBlocking {
        assumeTrue(System.getenv("OFD_LIVE_SMOKE") == "1")
        var clock = 0L
        val source = DanielspringerSource(DanielspringerApi(DanielspringerRequests.client, now = { clock }))
        val before = DanielspringerRequests.statuses.size
        for (region in listOf(SaleRegion("TW"), SaleRegion("EU"))) {
            val result = source.latest("CPH2797", region)
            assertTrue("$region: $result", result is DanielspringerLookup.Found)
            result as DanielspringerLookup.Found
            assertEquals(region, result.region)
            println("danielspringer ${region.code}: ${result.versionName}; ${result.realOtaVersion}; md5=${result.md5}")
        }
        val elsewhere = source.latest("CPH2797", SaleRegion("ZZ"))
        assertTrue("$elsewhere", elsewhere is DanielspringerLookup.OtherRegionsOnly)
        println("danielspringer lists the Find X9 for ${(elsewhere as DanielspringerLookup.OtherRegionsOnly).regions.joinToString { it.code }}")
        assertEquals(listOf(200), DanielspringerRequests.statuses.drop(before))

        clock += TimeUnit.HOURS.toMillis(1)
        assertTrue(source.latest("CPH2797", SaleRegion("TW")) is DanielspringerLookup.Found)
        assertEquals("an unchanged answer is only confirmed", listOf(200, 304), DanielspringerRequests.statuses.drop(before))
    }

    @Test fun mirror_plk110_token_proxy_and_download_ranges() = runBlocking {
        assumeTrue(System.getenv("OFD_LIVE_SMOKE") == "1")
        val mirror = MirrorClient(RuntimeEnvironment.getApplication())
        assertTrue("Supply mirror configuration for this opt-in smoke test", mirror.enabled)
        val metadata = mirror.resolveLatest("PLK110")
        assertTrue("Mirror metadata lookup failed", metadata is MirrorLookup.Found)
        val version = (metadata as MirrorLookup.Found).version
        val resolved = mirror.resolveDownloadUrl(version.deviceName, version.otaVersion)
        assertTrue("Mirror token/proxy resolution failed", resolved is MirrorResolution.Resolved)
        verifyRanges((resolved as MirrorResolution.Resolved).url, version.sizeBytes, version.md5)
        println("Mirror: ${version.versionName}; ${version.sizeBytes} bytes; md5=${version.md5}; ranges OK")
    }

    @Test fun realme_ota_china_server() =
        realmeOtaOffersColorOs17("PLK110", "PLK110_11.C.86_1860_202611250553", nvId = "10010111", regionMark = "CN")

    @Test fun realme_ota_eu_server() =
        realmeOtaOffersColorOs17("CPH2747EEA", "CPH2747_11.C.00_0001_100000000000", nvId = "01000100", regionMark = "EUEX")

    @Test fun realme_ota_india_server() =
        realmeOtaOffersColorOs17("CPH2745IN", "CPH2745_11.C.00_0001_100000000000", nvId = "00011011", regionMark = "IN")

    @Test fun realme_ota_global_server() =
        realmeOtaOffersColorOs17("CPH2747", "CPH2747_11.C.00_0001_100000000000", nvId = "10100111", regionMark = "ROW")

    /** A phone on ColorOS 16. OPPO keeps the upgrade to itself unless the user started the check. */
    @Test fun realme_ota_upgrade_for_manual_checks_only() = realmeOtaOffersColorOs17(
        "RMX5200", "RMX5200_11.A.73_0730_202608081346", nvId = "10010111", regionMark = "CN", oplusRom = "V16.1.0",
    )

    private fun realmeOtaOffersColorOs17(
        productName: String,
        otaVersion: String,
        nvId: String,
        regionMark: String,
        oplusRom: String = "V17.0.0",
    ) = runBlocking {
        assumeTrue(System.getenv("OFD_LIVE_SMOKE") == "1")
        val phone = DeviceSnapshot(
            productName = productName, brand = Brand.Other, model = otaVersion.substringBefore('_'),
            manufacturer = "", androidRelease = "17", sdkInt = 37, otaVersion = otaVersion,
            nvId = nvId, oplusRom = oplusRom, regionMark = regionMark,
        )
        val lookup = RealmeOtaSource(RealmeOtaClient(oppoHttp)::query, FirmwareUrlProbe(oppoHttp)).latest(phone)
        assertTrue("$productName: $lookup", lookup is RealmeOtaLookup.Found)
        lookup as RealmeOtaLookup.Found
        assertTrue(lookup.versionName, lookup.versionName.startsWith("${phone.modelCode}_"))
        assertTrue(lookup.versionName, VersionResolver.compare(lookup.versionName, "${phone.modelCode}_17.0") > 0)
        println("realme-ota: $productName; ${lookup.versionName}; ${lookup.sizeBytes} bytes; md5=${lookup.md5}; link OK")
    }

    private suspend fun verifyRanges(raw: String, size: Long, md5: String?) {
        val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        val result = FirmwareUrlProbe(http).probe(raw, size, expectedMd5 = md5)
        assertTrue("CDN probe failed", result is FirmwareUrlProbeResult.Success)
        result as FirmwareUrlProbeResult.Success
        assertEquals(size, result.totalSize)
        for (start in listOf(0L, size / 2, size - SAMPLE_BYTES)) {
            val end = start + SAMPLE_BYTES - 1
            val request = Request.Builder().url(result.resolvedUrl)
                .header("Range", "bytes=$start-$end").header("Accept-Encoding", "identity")
                .header(FIRMWARE_ID_HEADER, FIRMWARE_ID_VALUE).header("User-Agent", FIRMWARE_USER_AGENT)
                .build()
            http.newCall(request).await().use { response ->
                assertEquals("range request", 206, response.code)
                assertEquals("bytes $start-$end/$size", response.header("Content-Range"))
                val bytes = response.body.bytes()
                assertEquals(SAMPLE_BYTES, bytes.size.toLong())
                if (start == 0L) assertTrue("ZIP signature", bytes.take(4) == listOf<Byte>(0x50, 0x4b, 0x03, 0x04))
            }
        }
    }

    /** Waits between two requests, because OPPO's global server answers a few quick ones with HTTP 429. */
    private class Pace : Interceptor {
        private var nextAt = 0L

        @Synchronized override fun intercept(chain: Interceptor.Chain): Response {
            Thread.sleep((nextAt - System.currentTimeMillis()).coerceAtLeast(0))
            try {
                return chain.proceed(chain.request())
            } finally {
                nextAt = System.currentTimeMillis() + PAUSE_MILLIS
            }
        }

        private companion object {
            const val PAUSE_MILLIS = 3000L
        }
    }

    private companion object {
        const val SAMPLE_BYTES = 64 * 1024L

        /** Shared by all realme-ota tests, so that a run keeps one pace. */
        val oppoHttp: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
                .addNetworkInterceptor(Pace()).build()
        }
    }
}

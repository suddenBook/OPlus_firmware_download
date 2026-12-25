package com.desmond.ofd.ui.screens

import android.os.Looper
import com.desmond.ofd.R
import com.desmond.ofd.backend.danielspringer.BreakerStore
import com.desmond.ofd.backend.danielspringer.DanielspringerApi
import com.desmond.ofd.backend.danielspringer.DanielspringerClient
import com.desmond.ofd.backend.danielspringer.DanielspringerSource
import com.desmond.ofd.backend.danielspringer.ScrapeBreaker
import com.desmond.ofd.backend.mirror.MirrorClient
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.backend.realmeota.data.Component
import com.desmond.ofd.backend.realmeota.data.ComponentPacket
import com.desmond.ofd.backend.realmeota.data.OtaResponseDto
import com.desmond.ofd.backend.realmeota.network.OtaResult
import com.desmond.ofd.backend.realmeota.network.RealmeOtaClient
import com.desmond.ofd.device.Brand
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeViewModelCheckTest {

    private val realmeOtaRequests = CopyOnWriteArrayList<Request>()
    private val danielspringerRequests = CopyOnWriteArrayList<Request>()
    private val mirrorRequests = CopyOnWriteArrayList<Request>()

    /** Has no package for anybody. */
    private var realmeOta = RealmeOtaSource(
        RealmeOtaClient(client(realmeOtaRequests) { """{"responseCode":2004,"errMsg":"artifactV1Result is empty"}""" })::query,
    )

    @Test fun oppo_is_asked_by_product_name_and_danielspringer_by_model_code() {
        check(FIND_X9_EU)

        assertEquals(setOf("CPH2797EEA"), realmeOtaRequests.map { it.header("model") }.toSet())
        assertEquals(setOf("component-otapc-eu.allawnos.com"), realmeOtaRequests.map { it.url.host }.toSet())
        assertEquals(setOf("CPH2797"), danielspringerRequests.map { it.url.queryParameter("model") }.toSet())
    }

    @Test fun a_build_from_oppo_keeps_all_that_its_download_is_checked_against() {
        val link = "https://cdn.test/component-ota/firmware.zip?Expires=1798110000"
        val packet = ComponentPacket(url = link, md5 = "ffb9ad1c98ba20dbdcd5ffc89470cf60", size = "8949830242")
        val offer = OtaResponseDto(
            versionName = "CPH2797_17.0.1.200(EX01)", realOtaVersion = "CPH2797_11.C.40_1400_202611051704",
            securityPatch = "2026-11-01", nvId16 = "NV44",
            components = listOf(Component(componentName = "my_manifest", componentPackets = packet)),
        )
        val cdn = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(206).message("")
                .header("Content-Range", "bytes 0-0/8949830242").body("x".toResponseBody()).build()
        }.build()

        realmeOta = RealmeOtaSource({ OtaResult.Success(offer) }, FirmwareUrlProbe(cdn))
        val state = check(FIND_X9_EU)

        val expected = BackendOutcome.Success(
            versionName = "CPH2797_17.0.1.200(EX01)", source = FirmwareSource.Direct(link), displayUrl = link,
            sizeBytes = 8949830242L, md5 = "ffb9ad1c98ba20dbdcd5ffc89470cf60", securityPatch = "2026-11-01",
            expiresAtEpochSeconds = 1798110000L, realOtaVersion = "CPH2797_11.C.40_1400_202611051704",
        )
        assertEquals(expected, (state as? HomeUiState.Result)?.realmeOta)
    }

    @Test fun a_phone_that_oppo_has_no_package_for_is_not_shown_an_http_error() {
        val state = check(FIND_X9_EU)

        assertEquals(
            BackendOutcome.Failure(BackendMessage.Resource(R.string.backend_error_no_download_packet)),
            (state as? HomeUiState.Result)?.realmeOta,
        )
        assertEquals(2, realmeOtaRequests.size)
    }

    @Test fun the_mirror_is_asked_by_model_code() {
        val state = check(ONEPLUS_9RT_CN)

        assertEquals(setOf("MT2110_CH"), realmeOtaRequests.map { it.header("model") }.toSet())
        assertTrue("$state", (state as? HomeUiState.Result)?.mirror is BackendOutcome.Success)
    }

    @Test fun nothing_is_asked_or_offered_when_the_region_is_unreadable() {
        val state = check(FIND_X9_EU.copy(regionMark = null, nvId = null))

        val message = RuntimeEnvironment.getApplication().getString(R.string.error_read_device_properties)
        assertEquals(HomeUiState.Error(message), state)
        assertEquals(0, realmeOtaRequests.size + danielspringerRequests.size + mirrorRequests.size)
    }

    /** Runs a whole check against fake servers and returns the state it ends in. */
    private fun check(snapshot: DeviceSnapshot): HomeUiState {
        val application = RuntimeEnvironment.getApplication()
        val viewModel = HomeViewModel(
            application,
            realmeOtaSource = realmeOta,
            danielspringerSource = DanielspringerSource(
                api = DanielspringerApi(client(danielspringerRequests) { """{"count":0,"releases":[]}""" }),
                scraper = DanielspringerClient(OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()),
                breaker = ScrapeBreaker(EMPTY_STORE),
            ),
            mirrorClient = MirrorClient(
                application, baseUrl = "https://mirror.test", key = "fixture-key", userAgent = "fixture-agent",
                downloadEmail = "", httpClient = client(mirrorRequests) {
                    // The first request reads the device list, the second the newest version.
                    if (mirrorRequests.size == 1) """[{"device_name":"OnePlus 9RT","device_model":"MT2110"}]"""
                    else """{"rom_version":"MT2110_13.1.0.100(CN01)","ota_version":"MT2110_11.F.10_2100_202306010000","size_bytes":"5000000000"}"""
                },
            ),
            getSnapshot = { snapshot },
        )
        viewModel.checkAuto()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            val state = viewModel.state.value
            if (state != HomeUiState.Idle && state != HomeUiState.Loading) return state
            check(System.nanoTime() < deadline) { "The check did not end" }
            Thread.sleep(5)
        }
    }

    private fun client(seen: MutableList<Request>, answer: () -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            seen += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(answer().toResponseBody()).build()
        }.build()

    private companion object {
        val FIND_X9_EU = DeviceSnapshot(
            productName = "CPH2797EEA", brand = Brand.OPPO, model = "CPH2797", manufacturer = "OPPO",
            androidRelease = "17", sdkInt = 37, otaVersion = "CPH2797_11.C.34_1340_202610011200",
            nvId = "01000100", oplusRom = "V17.0.0", displayId = "CPH2797_17.0.0.100(EX01)", regionMark = "EUEX",
        )

        val ONEPLUS_9RT_CN = DeviceSnapshot(
            productName = "MT2110_CH", brand = Brand.OnePlus, model = "MT2110", manufacturer = "OnePlus",
            androidRelease = "13", sdkInt = 33, otaVersion = "MT2110_11.A.10_0100_202112132205",
            nvId = "10010111", oplusRom = "V13.0.0", displayId = "MT2110_11_A.10", regionMark = "CN",
        )

        val EMPTY_STORE = object : BreakerStore {
            override fun getLong(key: String, fallback: Long) = fallback
            override fun getInt(key: String, fallback: Int) = fallback
            override fun putLong(key: String, value: Long) = Unit
            override fun putInt(key: String, value: Int) = Unit
            override fun remove(keys: List<String>) = Unit
        }
    }
}

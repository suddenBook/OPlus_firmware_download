package com.desmond.ofd.ui.screens

import com.desmond.ofd.backend.danielspringer.DanielspringerApi
import com.desmond.ofd.backend.danielspringer.DanielspringerSource
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.backend.realmeota.data.Component
import com.desmond.ofd.backend.realmeota.data.ComponentPacket
import com.desmond.ofd.backend.realmeota.data.OtaResponseDto
import com.desmond.ofd.backend.realmeota.network.OtaResult
import com.desmond.ofd.device.Brand
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.firmware.FirmwareUrlProbe
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.UnknownHostException

/** A Find X9 that was sold in the EU and runs ColorOS 17. */
internal val FIND_X9_EU = DeviceSnapshot(
    productName = "CPH2797EEA", brand = Brand.OPPO, model = "CPH2797", manufacturer = "OPPO",
    androidRelease = "17", sdkInt = 37, otaVersion = "CPH2797_11.C.40_1400_202611051704",
    nvId = "01000100", oplusRom = "V17.0.0", displayId = "CPH2797_17.0.1.200(EX01)", regionMark = "EUEX",
)

/** OPPO's server and CDN with the build [versionName] for [FIND_X9_EU]. */
internal fun oppoWith(versionName: String, size: Long = OFFERED_SIZE): RealmeOtaSource {
    val packet = ComponentPacket(url = OFFERED_LINK, md5 = OFFERED_MD5, size = "$size")
    val offer = OtaResponseDto(
        versionName = versionName, nvId16 = "NV44",
        components = listOf(Component(componentName = "my_manifest", componentPackets = packet)),
    )
    val cdn = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(206).message("")
            .header("Content-Range", "bytes 0-0/$OFFERED_SIZE").body("x".toResponseBody()).build()
    }.build()
    return RealmeOtaSource({ OtaResult.Success(offer) }, FirmwareUrlProbe(cdn))
}

internal const val OFFERED_LINK = "https://cdn.test/component-ota/firmware.zip?Expires=1798110000"
internal const val OFFERED_MD5 = "ffb9ad1c98ba20dbdcd5ffc89470cf60"
internal const val OFFERED_SIZE = 8949830242L

/** Answers, but does not have the phone. */
internal fun emptyDanielspringer() = DanielspringerSource(
    DanielspringerApi(OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
            .body("""{"count":0,"releases":[]}""".toResponseBody()).build()
    }.build()),
)

internal fun unreachableDanielspringer() = DanielspringerSource(DanielspringerApi(offline(), pause = {}))

internal fun unreachableLinks() = FirmwareUrlProbe(offline(), pause = {})

/** Its requests fail before they reach the network. */
private fun offline() = OkHttpClient.Builder().addInterceptor { throw UnknownHostException() }.build()

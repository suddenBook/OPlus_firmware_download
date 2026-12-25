package com.desmond.ofd.backend.realmeota.network

import com.desmond.ofd.backend.realmeota.data.OtaRequestParams
import com.desmond.ofd.backend.realmeota.data.Region
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class RealmeOtaRequestTest {

    @Test fun asks_as_coloros_17_and_as_generations_that_do_not_exist_yet() {
        for ((ruiVersion, android, colorOs) in listOf(
            Triple(7, "Android16.0", "ColorOS16"),
            Triple(8, "Android17.0", "ColorOS17"),
            Triple(9, "Android18.0", "ColorOS18"),
        )) {
            val request = RealmeOtaRequest.build(
                OtaRequestParams(
                    model = "PLK110",
                    otaVersion = "PLK110_11.C.86_1860_202611250553",
                    ruiVersion = ruiVersion,
                    nvIdentifier = "10010111",
                    region = Region.CN,
                ),
            )

            val body = Json.parseToJsonElement(request.plainBodyJson).jsonObject
            assertEquals(android, body["androidVersion"]?.jsonPrimitive?.content)
            assertEquals(colorOs, body["colorOSVersion"]?.jsonPrimitive?.content)
            assertEquals(android, request.headers["androidVersion"])
            assertEquals(colorOs, request.headers["colorOSVersion"])
            assertEquals("https://component-otapc-cn.allawntech.com/update/v3", request.url)
        }
    }

    @Test fun asks_like_a_user_who_pressed_the_check_button() {
        val request = RealmeOtaRequest.build(
            OtaRequestParams(
                model = "RMX5200",
                otaVersion = "RMX5200_11.A.73_0730_202608081346",
                ruiVersion = 7,
                nvIdentifier = "10010111",
                region = Region.CN,
            ),
        )

        assertEquals("manual", request.headers["mode"])
        // "1" would ask for test builds.
        assertEquals("0", Json.parseToJsonElement(request.plainBodyJson).jsonObject["mode"]?.jsonPrimitive?.content)
    }

    @Test fun asks_for_the_variant_with_the_given_nv_id() {
        val request = RealmeOtaRequest.build(
            OtaRequestParams(
                model = "CPH2747",
                otaVersion = "CPH2747_11.C.86_1860_202611250543",
                ruiVersion = 8,
                nvIdentifier = "10100111",
                region = Region.GL,
            ),
        )

        assertEquals("10100111", request.headers["nvCarrier"])
    }
}

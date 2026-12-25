package com.desmond.ofd.backend.realmeota

import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.backend.realmeota.data.Component
import com.desmond.ofd.backend.realmeota.data.ComponentPacket
import com.desmond.ofd.backend.realmeota.data.OtaRequestParams
import com.desmond.ofd.backend.realmeota.data.OtaResponseDto
import com.desmond.ofd.backend.realmeota.data.Region
import com.desmond.ofd.backend.realmeota.network.OtaResult
import com.desmond.ofd.device.Brand
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.http.RequestTrouble
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class RealmeOtaSourceTest {

    /** What OPPO was asked, in order. */
    private val questions = mutableListOf<OtaRequestParams>()

    /** Links of offered packages that were looked at. */
    private val checkedLinks = CopyOnWriteArrayList<String>()

    @Test fun offers_what_oppo_has_for_the_installed_build() {
        val lookup = lookup(PLK110, package17())

        assertEquals(
            RealmeOtaLookup.Found(
                versionName = "PLK110_17.0.0.105(CN01)",
                source = FirmwareSource.Gate(MANUAL_LINK),
                displayUrl = "https://cdn.test/manual.zip?Expires=1798110000",
                sizeBytes = SIZE,
                md5 = MD5,
                securityPatch = "2026-09-01",
                realOtaVersion = "PLK110_11.C.76_1760_202610051308",
                expiresAtEpochSeconds = 1798110000L,
            ),
            lookup,
        )
        assertEquals(
            listOf(
                OtaRequestParams(
                    model = "PLK110",
                    otaVersion = "PLK110_11.A.75_0750_202609100021",
                    ruiVersion = 7,
                    nvIdentifier = "10010111",
                    region = Region.CN,
                ),
            ),
            questions,
        )
    }

    @Test fun without_a_package_oppo_is_asked_once_more_as_the_lowest_version_of_the_same_branch() {
        for ((phone, versions) in listOf(
            PLK110 to listOf("PLK110_11.A.75_0750_202609100021", "PLK110_11.A.00_0001_100000000000"),
            ONEPLUS_15_EU to listOf("CPH2747_11.C.86_1860_202611250543", "CPH2747_11.C.00_0001_100000000000"),
        )) {
            questions.clear()
            assertEquals(RealmeOtaLookup.Failed(RealmeOtaProblem.NoPackage), lookup(phone, NO_PACKAGE, NO_PACKAGE))
            assertEquals(versions, questions.map { it.otaVersion })
            assertEquals("only the version changes", 1, questions.map { it.copy(otaVersion = "") }.toSet().size)
        }
    }

    /** Comparing it with the installed build is up to the caller. */
    @Test fun a_build_that_is_not_newer_than_the_installed_one_counts_as_found() {
        for (offered in listOf(package16(), offer("PLK110_16.0.7.206(CN01)", "PLK110_11.A.63_0630_202605061316"))) {
            val version = (offered as OtaResult.Success).response.versionName
            assertEquals(version, (lookup(PLK110, NO_PACKAGE, offered) as? RealmeOtaLookup.Found)?.versionName)
        }
    }

    @Test fun any_other_answer_is_final() {
        for (problem in listOf(
            RealmeOtaProblem.Request(RequestTrouble.Http(429, retryAfterSeconds = 60)),
            RealmeOtaProblem.Request(RequestTrouble.Http(503)),
            RealmeOtaProblem.Request(RequestTrouble.Timeout),
            RealmeOtaProblem.Refused(500, "未知异常，请联系管理员"),
            RealmeOtaProblem.UnexpectedAnswer("Response missing 'body' field or value is null"),
        )) {
            questions.clear()
            assertEquals(RealmeOtaLookup.Failed(problem), lookup(PLK110, OtaResult.Failure(problem), package16()))
            assertEquals("$problem", 1, questions.size)
        }
    }

    @Test fun trouble_with_the_second_question_is_not_passed_off_as_no_package() {
        val timeout = RealmeOtaProblem.Request(RequestTrouble.Timeout)
        assertEquals(RealmeOtaLookup.Failed(timeout), lookup(PLK110, NO_PACKAGE, OtaResult.Failure(timeout)))
    }

    @Test fun after_too_many_requests_oppo_is_left_alone_for_as_long_as_it_asks() {
        for ((retryAfter, silence) in listOf(600L to 10.minutes, 30L to 30.seconds, null to 5.minutes, 86_400L to 1.hours)) {
            val refusal = RealmeOtaProblem.Request(RequestTrouble.Http(429, retryAfter))
            // It holds just as well if the first question was still answered.
            for (answers in listOf(listOf(OtaResult.Failure(refusal)), listOf(NO_PACKAGE, OtaResult.Failure(refusal)))) {
                var requests = 0
                var clock = 1_800_000_000.seconds
                val source = RealmeOtaSource(
                    query = { answers.getOrElse(requests++) { OtaResult.Failure(RealmeOtaProblem.Refused(500, null)) } },
                    now = { clock.inWholeMilliseconds },
                )
                fun ask() = runBlocking { source.latest(PLK110) }
                assertEquals(RealmeOtaLookup.Failed(refusal), ask())
                clock += silence - 1.seconds
                val rest = RealmeOtaProblem.Request(RequestTrouble.Http(429, retryAfterSeconds = 1))
                assertEquals("the refusal is repeated with the time that is left", RealmeOtaLookup.Failed(rest), ask())
                assertEquals("requests within $silence", answers.size, requests)
                clock += 1.seconds
                assertEquals(RealmeOtaLookup.Failed(RealmeOtaProblem.Refused(500, null)), ask())
                assertEquals("requests once $silence have passed", answers.size + 1, requests)
            }
        }
    }

    @Test fun no_other_answer_keeps_later_checks_from_asking() {
        for (trouble in listOf(RequestTrouble.Http(403), RequestTrouble.Http(503, 120), RequestTrouble.Timeout, RequestTrouble.Offline)) {
            var requests = 0
            val source = RealmeOtaSource({ requests++; OtaResult.Failure(RealmeOtaProblem.Request(trouble)) })
            repeat(2) { runBlocking { source.latest(PLK110) } }
            assertEquals("$trouble", 2, requests)
        }
    }

    @Test fun does_not_ask_the_same_twice() {
        val baseline = PLK110.copy(otaVersion = "PLK110_11.A.00_0001_100000000000")
        assertEquals(RealmeOtaLookup.Failed(RealmeOtaProblem.NoPackage), lookup(baseline, NO_PACKAGE, package16()))
        assertEquals(1, questions.size)
    }

    @Test fun guesses_no_branch_for_a_version_that_names_none() {
        val odd = PLK110.copy(otaVersion = "nonsense")
        assertEquals(RealmeOtaLookup.Failed(RealmeOtaProblem.NoPackage), lookup(odd, NO_PACKAGE, package16()))
        assertEquals(listOf("nonsense"), questions.map { it.otaVersion })
    }

    @Test fun spaces_around_a_property_do_not_matter() {
        lookup(PLK110.copy(otaVersion = " PLK110_11.A.75_0750_202609100021\n", nvId = " 10010111\n"), package17())

        assertEquals(
            listOf("PLK110_11.A.75_0750_202609100021" to "10010111"),
            questions.map { it.otaVersion to it.nvIdentifier },
        )
    }

    /** The last one, from a modified ROM, does not fit into an HTTP header. */
    @Test fun sends_nothing_when_the_ota_version_is_unreadable() {
        for (unreadable in listOf(null, "", "  ", "PLK110_11.A.75_0750_测试")) {
            assertEquals(
                RealmeOtaLookup.Failed(RealmeOtaProblem.OtaVersionUnreadable),
                lookup(PLK110.copy(otaVersion = unreadable), package16()),
            )
        }
        assertEquals(emptyList<OtaRequestParams>(), questions)
    }

    @Test fun a_link_to_another_file_than_oppo_describes_fails() {
        assertEquals(
            RealmeOtaLookup.Failed(
                RealmeOtaProblem.Link(LinkProblem.WrongSize(observed = SIZE - 1, expected = SIZE)),
                BUILD_17,
            ),
            lookup(PLK110, package17(), served = File(size = SIZE - 1)),
        )
        assertEquals(
            RealmeOtaLookup.Failed(RealmeOtaProblem.Link(LinkProblem.ChecksumMismatch), BUILD_17),
            lookup(PLK110, package17(), served = File(md5 = "00000000000000000000000000000000")),
        )
    }

    @Test fun takes_the_checksum_from_the_cdn_when_oppo_gives_none() {
        val lookup = lookup(PLK110, package17 { withPacket { copy(md5 = " ") } }, served = File(md5 = MD5))

        assertEquals(MD5, (lookup as? RealmeOtaLookup.Found)?.md5)
    }

    @Test fun a_build_whose_link_fails_is_reported_and_not_replaced_by_an_older_one() {
        val lookup = lookup(PLK110, package17(), package16(), brokenLinks = mapOf(MANUAL_LINK to 2404, AUTO_LINK to 2404))

        assertEquals(
            RealmeOtaLookup.Failed(RealmeOtaProblem.Link(LinkProblem.PackageGone), BUILD_17),
            lookup,
        )
        assertEquals(1, questions.size)
    }

    @Test fun a_build_that_needs_attestation_is_reported_and_not_replaced_by_an_older_one() {
        assertEquals(
            RealmeOtaLookup.Failed(RealmeOtaProblem.AttestationRequired, BUILD_17),
            lookup(PLK110, package17 { copy(gkaReq = 1) }, package16()),
        )
        assertEquals(1, questions.size)
    }

    @Test fun an_announced_build_without_a_package_is_reported_and_not_replaced_by_an_older_one() {
        assertEquals(
            RealmeOtaLookup.Failed(RealmeOtaProblem.NoPackage, BUILD_17),
            lookup(PLK110, package17 { copy(components = emptyList()) }, package16()),
        )
        assertEquals(1, questions.size)
    }

    @Test fun uses_the_second_link_when_the_first_fails() {
        val lookup = lookup(PLK110, package17(), brokenLinks = mapOf(MANUAL_LINK to 2404))

        assertEquals(FirmwareSource.Gate(AUTO_LINK), (lookup as? RealmeOtaLookup.Found)?.source)
    }

    @Test fun a_package_is_called_gone_only_if_both_links_say_so() {
        for ((manual, auto, problem) in listOf(
            Triple(503, 2404, LinkProblem.GateError("503")),
            Triple(2404, 503, LinkProblem.GateError("503")),
            Triple(2306, 2404, LinkProblem.AntiLeech("2306")),
            Triple(2404, 2306, LinkProblem.AntiLeech("2306")),
            Triple(2306, 503, LinkProblem.GateError("503")),
            Triple(2404, 2404, LinkProblem.PackageGone),
        )) {
            assertEquals(
                "$manual, $auto",
                RealmeOtaLookup.Failed(RealmeOtaProblem.Link(problem), BUILD_17),
                lookup(PLK110, package17(), brokenLinks = mapOf(MANUAL_LINK to manual, AUTO_LINK to auto)),
            )
        }
    }

    @Test fun a_build_without_a_display_name_is_reported_by_its_internal_one() {
        for (missing in listOf(null, "")) {
            assertEquals(
                RealmeOtaLookup.Failed(RealmeOtaProblem.AttestationRequired, BUILD_17.copy(name = "PLK110_11.C.76_1760_202610051308")),
                lookup(PLK110, package17 { copy(versionName = missing, gkaReq = 1) }),
            )
        }
    }

    @Test fun a_build_for_another_region_is_not_offered() {
        // Europe and the rest of the world get different packages under this one name.
        val global = package17 { copy(versionName = "CPH2747_17.0.2.301(EX01)", nvId16 = "NVA7") }

        assertEquals(
            RealmeOtaLookup.Failed(RealmeOtaProblem.OtherRegion("NVA7"), BUILD_17.copy(name = "CPH2747_17.0.2.301(EX01)")),
            lookup(ONEPLUS_15_EU, global, package16()),
        )
        assertEquals(1, questions.size)
        assertEquals("its link is of no interest", emptyList<String>(), checkedLinks)
    }

    @Test fun a_build_that_names_no_region_is_not_offered() {
        for (unclear in listOf(null, "", "NV", "EUEX")) {
            assertEquals(
                "$unclear",
                RealmeOtaLookup.Failed(RealmeOtaProblem.RegionUnconfirmed, BUILD_17),
                lookup(PLK110, package17 { copy(nvId16 = unclear) }),
            )
        }
        assertEquals(emptyList<String>(), checkedLinks)
    }

    @Test fun a_missing_nv_id_is_filled_in_where_the_server_is_for_a_single_region() {
        for ((mark, server, nvId, nvId16) in listOf(
            listOf("CN", "CN", "10010111", "NV97"),
            listOf("IN", "IN", "00011011", "NV1B"),
            listOf("EUEX", "EU", "01000100", "NV44"),
        )) {
            for (missing in listOf(null, "", "0")) {
                questions.clear()
                val lookup = lookup(PLK110.copy(regionMark = mark, nvId = missing), package17 { copy(nvId16 = nvId16) })
                assertEquals(mark, "PLK110_17.0.0.105(CN01)", (lookup as? RealmeOtaLookup.Found)?.versionName)
                assertEquals(listOf(server to nvId), questions.map { it.region.label to it.nvIdentifier })
            }
        }
    }

    @Test fun sends_nothing_when_the_region_is_unreadable() {
        for (phone in listOf(
            PLK110.copy(regionMark = "ROW", nvId = null),
            PLK110.copy(regionMark = "TW", nvId = "0"),
            PLK110.copy(regionMark = "US", nvId = ""),
            PLK110.copy(regionMark = null, nvId = null),
            // It may stand for a variant that the usual NV id of the region is wrong for.
            PLK110.copy(regionMark = "CN", nvId = "NV97"),
        )) {
            assertEquals(RealmeOtaLookup.Failed(RealmeOtaProblem.RegionUnreadable), lookup(phone, package17()))
        }
        assertEquals(emptyList<OtaRequestParams>(), questions)
    }

    @Test fun an_answer_with_several_packages_is_not_offered() {
        val lookup = lookup(PLK110, package17 { copy(components = components + components) })

        assertEquals(
            RealmeOtaLookup.Failed(
                RealmeOtaProblem.UnexpectedAnswer("2 components instead of one"),
                BUILD_17,
            ),
            lookup,
        )
        assertEquals(emptyList<String>(), checkedLinks)
    }

    /** What the CDN has under the links of a package. */
    private class File(val size: Long = SIZE, val md5: String? = null)

    /**
     * Looks up [phone] at a server that gives [answers] in turn. The gate refuses [brokenLinks] with
     * the code given for each; all other links lead to the [served] file.
     */
    private fun lookup(
        phone: DeviceSnapshot,
        vararg answers: OtaResult,
        brokenLinks: Map<String, Int> = emptyMap(),
        served: File = File(),
    ): RealmeOtaLookup {
        val asked = questions.size
        val firmwareHosts = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val response = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("OK")
            if (url.host == "cdn.test") {
                response.code(206).header("Content-Range", "bytes 0-0/${served.size}").body("x".toResponseBody())
                served.md5?.let { response.header("x-amz-meta-filemd5", it) }
            } else {
                checkedLinks += url.toString()
                val refusal = brokenLinks[url.toString()]
                if (refusal != null) {
                    response.code(200).body("""{"errMsg":"$refusal","responseCode":$refusal}""".toResponseBody())
                } else {
                    val file = "${url.queryParameter("tr")}.zip"
                    response.code(302).header("Location", "https://cdn.test/$file?Expires=1798110000").body("".toResponseBody())
                }
            }
            response.build()
        }.build()
        val source = RealmeOtaSource(
            query = { question ->
                questions += question
                answers[questions.size - asked - 1]
            },
            probe = FirmwareUrlProbe(firmwareHosts, pause = {}),
        )
        return runBlocking { source.latest(phone) }
    }

    private fun package16() = offer("PLK110_16.0.10.502(CN01)", "PLK110_11.A.75_0750_202609100021")

    private fun package17(change: OtaResponseDto.() -> OtaResponseDto = { this }) =
        offer(BUILD_17.name, BUILD_17.otaVersion!!, change)

    private fun offer(
        versionName: String,
        otaVersion: String,
        change: OtaResponseDto.() -> OtaResponseDto = { this },
    ): OtaResult = OtaResult.Success(
        OtaResponseDto(
            versionName = versionName,
            realOtaVersion = otaVersion,
            securityPatch = "2026-09-01",
            gkaReq = 0,
            nvId16 = "NV97",
            components = listOf(
                Component(
                    componentName = "my_manifest",
                    componentPackets = ComponentPacket(
                        url = AUTO_LINK, manualUrl = MANUAL_LINK, md5 = MD5, size = SIZE.toString(),
                    ),
                ),
            ),
        ).change(),
    )

    private fun OtaResponseDto.withPacket(change: ComponentPacket.() -> ComponentPacket) =
        copy(components = components.map { it.copy(componentPackets = it.componentPackets.change()) })

    private companion object {
        const val SIZE = 9554505428L
        const val MD5 = "23541cc2dacaa0af4020c8aff60b3d96"
        const val MANUAL_LINK = "https://component-ota-cn.allawntech.com/downloadCheck?tr=manual"
        const val AUTO_LINK = "https://component-ota-cn.allawntech.com/downloadCheck?tr=auto"
        val NO_PACKAGE = OtaResult.Failure(RealmeOtaProblem.NoPackage)
        val BUILD_17 = BuildVersion("PLK110_17.0.0.105(CN01)", "PLK110_11.C.76_1760_202610051308")

        val PLK110 = DeviceSnapshot(
            productName = "PLK110", brand = Brand.OnePlus, model = "PLK110", manufacturer = "OnePlus",
            androidRelease = "16", sdkInt = 36, otaVersion = "PLK110_11.A.75_0750_202609100021",
            nvId = "10010111", oplusRom = "V16.1.0", displayId = "PLK110_16.0.10.502(CN01)", regionMark = "CN",
        )

        val ONEPLUS_15_EU = DeviceSnapshot(
            productName = "CPH2747EEA", brand = Brand.OnePlus, model = "CPH2747", manufacturer = "OnePlus",
            androidRelease = "17", sdkInt = 37, otaVersion = "CPH2747_11.C.86_1860_202611250543",
            nvId = "01000100", oplusRom = "V17.0.0", displayId = "CPH2747_17.0.2.301(EX01)", regionMark = "EUEX",
        )
    }
}

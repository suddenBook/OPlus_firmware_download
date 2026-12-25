package com.desmond.ofd.ui.screens

import com.desmond.ofd.R
import com.desmond.ofd.backend.BackendId
import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.backend.VersionRelation
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.device.Brand
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.http.RequestTrouble
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CheckResultTest {

    @Test fun a_build_for_another_model_does_not_count_however_new_it_is() {
        // The Find X8 Ultra comes as PKJ110 and as PKU110, and the site lists both under one name.
        val phone = phone("PKJ110_16.0.8.300(CN01)")
        for (foreign in listOf("PKU110_17.0.2.300(CN01)", "PKJ1100_17.0.2.300(CN01)", "17.0.2.300(CN01)", "(unknown)")) {
            val alone = result(phone, realmeOta = NOTHING, danielspringer = build(foreign))
            assertEquals(BackendOutcome.Failure(FailureReason.OtherModel(foreign)), alone.danielspringer)
            assertNull(foreign, alone.winner)
            assertNull(foreign, alone.offer)

            val own = build("PKJ110_16.0.9.400(CN01)")
            val beside = result(phone, realmeOta = own, danielspringer = build(foreign))
            assertEquals(foreign, BackendId.REALME_OTA, beside.winner)
            assertEquals(foreign, own, beside.offer)
        }
    }

    @Test fun only_a_build_that_is_not_older_than_the_installed_one_is_offered() {
        val phone = phone("CPH2797_17.0.1.200(EX01)")
        for ((offered, relation, isOffered) in listOf(
            Triple("CPH2797_17.0.2.300(EX01)", VersionRelation.NEWER, true),
            Triple("CPH2797_17.0.1.200(EX01)", VersionRelation.SAME, true),
            Triple("CPH2797_17.0.0.100(EX01)", VersionRelation.OLDER, false),
            Triple("CPH2797_11.C.40_1400_202611051704", VersionRelation.UNKNOWN, true),
        )) {
            val result = result(phone, realmeOta = NOTHING, danielspringer = build(offered))
            assertEquals(offered, BackendId.DANIELSPRINGER, result.winner)
            assertEquals(offered, relation, result.relation)
            assertEquals(offered, if (isOffered) build(offered) else null, result.offer)
        }
    }

    @Test fun a_name_without_a_version_is_compared_by_the_number_in_the_ota_version() {
        val android13 = phone("RMX3363_11_F.12", otaVersion = "RMX3363_11.F.12_2120_202311081530")
        val android14 = phone("RMX3363_14.0.0.600(EX01)", otaVersion = "RMX3363_11.H.20_3200_202404081530")
        val older = build("RMX3363_11_F.08", otaVersion = "RMX3363_11.F.08_2080_202306151212")
        val newer = build("RMX3363_14.0.0.600(EX01)", otaVersion = "RMX3363_11.H.20_3200_202404081530")
        // OPPO's answer can lack the display version. Then the build goes by its OTA version.
        val nameless = build("RMX3363_11.F.12_2120_202311081530", otaVersion = "RMX3363_11.F.12_2120_202311081530")
        for ((phone, offered, relation) in listOf(
            Triple(android13, older, VersionRelation.OLDER), Triple(android14, older, VersionRelation.OLDER),
            Triple(android13, newer, VersionRelation.NEWER), Triple(android13, nameless, VersionRelation.SAME),
            Triple(android13, older.copy(realOtaVersion = null), VersionRelation.UNKNOWN),
        )) {
            val result = result(phone, realmeOta = offered, danielspringer = NOTHING)
            assertEquals("$offered on ${phone.displayId}", relation, result.relation)
            assertEquals("$offered on ${phone.displayId}", offered.takeIf { relation != VersionRelation.OLDER }, result.offer)
            if (relation == VersionRelation.OLDER) {
                assertEquals(R.string.backend_older_than_installed, result.rowLabel(BackendId.REALME_OTA))
            }
        }
    }

    @Test fun a_newer_build_without_a_display_version_is_not_hidden_by_an_older_one_that_has_one() {
        val newer = build("CPH2797_11.C.43_1430_202612060058", otaVersion = "CPH2797_11.C.43_1430_202612060058")
        val older = build("CPH2797_17.0.0.100(EX01)", otaVersion = "CPH2797_11.A.34_1340_202610181151")
        val result = result(FIND_X9_EU, realmeOta = newer, danielspringer = older)
        assertEquals(newer, result.offer)
        assertEquals(VersionRelation.NEWER, result.relation)
        assertEquals(R.string.backend_newest, result.rowLabel(BackendId.REALME_OTA))
        assertEquals(R.string.backend_older, result.rowLabel(BackendId.DANIELSPRINGER))
    }

    @Test fun a_build_that_is_newer_than_the_installed_one_wins_also_if_it_cannot_be_compared_with_the_other() {
        val nameless = "CPH2797_11.C.43_1430_202612060058"
        val older = build("CPH2797_17.0.0.100(EX01)", otaVersion = null)
        val delivered = result(FIND_X9_EU, build(nameless, otaVersion = nameless), older)
        assertEquals(nameless, delivered.offer?.versionName)

        val gone = FailureReason.RealmeOta(RealmeOtaProblem.Link(LinkProblem.PackageGone))
        val listed = DanielspringerLookup.LinkUnverified(LinkProblem.PackageGone, older.version)
        val outOfReach = result(
            FIND_X9_EU, BackendOutcome.Failure(gone, BuildVersion(nameless, nameless)),
            BackendOutcome.Failure(FailureReason.Danielspringer(listed), older.version),
        )
        assertEquals(nameless, outOfReach.outOfReach)
    }

    @Test fun of_two_names_for_one_build_the_readable_one_is_shown() {
        val otaVersion = "CPH2797_11.C.43_1430_202612060058"
        val named = build("CPH2797_17.0.2.300(EX01)", otaVersion = otaVersion)
        val result = result(FIND_X9_EU, realmeOta = build(otaVersion, otaVersion = otaVersion), danielspringer = named)
        assertEquals(named, result.offer)
        assertEquals(R.string.backend_same_version, result.rowLabel(BackendId.REALME_OTA))
    }

    @Test fun an_installed_build_without_a_comparable_name_or_ota_version_is_recognised_only_if_it_is_offered_itself() {
        val phone = phone("NE2213_11_C.26")
        assertEquals(VersionRelation.SAME, result(phone, build("NE2213_11_C.26"), NOTHING).relation)
        assertEquals(VersionRelation.UNKNOWN, result(phone, build("NE2213_11_C.28"), NOTHING).relation)
        assertEquals(VersionRelation.UNKNOWN, result(phone, build("NE2213_16.0.5.703(EX01)"), NOTHING).relation)
        assertEquals(VersionRelation.UNKNOWN, result(phone.copy(displayId = null), build("NE2213_11_C.26"), NOTHING).relation)
    }

    @Test fun a_source_that_did_not_win_is_called_older_only_if_its_build_is_older() {
        val phone = phone("CPH2747_16.0.10.500(EX01)")
        val winner = build("CPH2747_17.0.2.301(EX01)", md5 = "ffb9ad1c98ba20dbdcd5ffc89470cf60")
        for ((other, label) in listOf(
            winner to R.string.backend_same_version,
            winner.copy(md5 = null) to R.string.backend_same_version,
            winner.copy(md5 = " FFB9AD1C98BA20DBDCD5FFC89470CF60") to R.string.backend_same_version,
            winner.copy(md5 = "8f49e93c98ba20dbdcd5ffc89470cf60") to R.string.backend_same_version_other_file,
            winner.copy(md5 = null, sizeBytes = winner.sizeBytes - 1) to R.string.backend_same_version_other_file,
            build("CPH2747_17.0.0.105(EX01)") to R.string.backend_older,
        )) {
            val result = result(phone, realmeOta = winner, danielspringer = other)
            assertEquals(BackendId.REALME_OTA, result.winner)
            assertEquals("$other", R.string.backend_newest, result.rowLabel(BackendId.REALME_OTA))
            assertEquals("$other", label, result.rowLabel(BackendId.DANIELSPRINGER))
        }
    }

    @Test fun nothing_is_called_the_newest_when_the_builds_cannot_be_ranked() {
        val phone = phone("NE2213_11_C.24")
        for (other in listOf("NE2213_11_C.28", "NE2213_16.0.5.703(EX01)")) {
            val result = result(phone, build("NE2213_11_C.26"), build(other))
            for (id in BackendId.entries) assertEquals(other, R.string.backend_not_comparable, result.rowLabel(id))
        }
    }

    @Test fun a_newer_build_that_a_source_names_but_cannot_deliver_is_not_passed_over() {
        val phone = phone("CPH2797_17.0.1.200(EX01)")
        val gone = RealmeOtaProblem.Link(LinkProblem.PackageGone)
        for ((winner, named, problem, isMissed) in listOf(
            Case("CPH2797_17.0.0.100(EX01)", "CPH2797_17.0.2.300(EX01)", gone, true),
            Case("CPH2797_17.0.1.200(EX01)", "CPH2797_17.0.2.300(EX01)", RealmeOtaProblem.AttestationRequired, true),
            Case("CPH2797_17.0.2.300(EX01)", "CPH2797_17.0.2.301(EX01)", gone, true),
            // Nothing is missed that is no newer than what can be had, or than what is there already.
            Case("CPH2797_17.0.2.300(EX01)", "CPH2797_17.0.2.300(EX01)", gone, false),
            Case("CPH2797_17.0.0.100(EX01)", "CPH2797_17.0.1.200(EX01)", gone, false),
            Case("CPH2797_16.0.9.400(EX01)", "CPH2797_17.0.0.100(EX01)", gone, false),
            // Nor a build that is not for this device.
            Case("CPH2797_17.0.0.100(EX01)", "CPH2747_17.0.2.301(EX01)", gone, false),
            Case("CPH2797_17.0.0.100(EX01)", "CPH2797_17.0.2.300(EX01)", RealmeOtaProblem.OtherRegion("NVA7"), false),
            Case("CPH2797_17.0.0.100(EX01)", "CPH2797_17.0.2.300(EX01)", RealmeOtaProblem.RegionUnconfirmed, false),
            Case("CPH2797_17.0.0.100(EX01)", "CPH2797_17.0.2.300(EX01)", RealmeOtaProblem.NoPackage, false),
        )) {
            val failure = BackendOutcome.Failure(FailureReason.RealmeOta(problem), BuildVersion(named))
            val result = result(phone, realmeOta = failure, danielspringer = build(winner))
            assertEquals("$winner, but $named: $problem", named.takeIf { isMissed }, result.outOfReach)
        }
    }

    @Test fun a_build_out_of_reach_is_compared_by_its_ota_version_if_the_names_do_not_help() {
        val phone = phone("RMX3363_11_F.12", otaVersion = "RMX3363_11.F.12_2120_202311081530")
        val gone = FailureReason.RealmeOta(RealmeOtaProblem.Link(LinkProblem.PackageGone))
        for ((named, outOfReach) in listOf(
            BuildVersion("RMX3363_14.0.0.600(EX01)", "RMX3363_11.H.20_3200_202404081530") to "RMX3363_14.0.0.600(EX01)",
            BuildVersion("RMX3363_11_F.08", "RMX3363_11.F.08_2080_202306151212") to null,
        )) {
            assertEquals("$named", outOfReach, result(phone, BackendOutcome.Failure(gone, named), NOTHING).outOfReach)
        }
    }

    @Test fun without_any_offer_the_newest_build_that_a_source_names_counts_if_it_is_newer_than_the_installed_one() {
        val phone = phone("CPH2797_17.0.1.200(EX01)")
        fun failing(named: String?) = BackendOutcome.Failure(
            FailureReason.Danielspringer(DanielspringerLookup.LinkUnverified(LinkProblem.PackageGone, BuildVersion(named.orEmpty()))),
            named?.let { BuildVersion(it) },
        )
        for ((first, second, outOfReach) in listOf(
            Triple("CPH2797_17.0.2.300(EX01)", null, "CPH2797_17.0.2.300(EX01)"),
            Triple("CPH2797_17.0.2.300(EX01)", "CPH2797_17.0.2.301(EX01)", "CPH2797_17.0.2.301(EX01)"),
            Triple("CPH2797_17.0.2.301(EX01)", "CPH2797_17.0.2.300(EX01)", "CPH2797_17.0.2.301(EX01)"),
            Triple("CPH2797_17.0.1.200(EX01)", "CPH2797_17.0.0.100(EX01)", null),
        )) {
            assertEquals("$first, $second", outOfReach, result(phone, failing(first), failing(second)).outOfReach)
        }
    }

    @Test fun the_question_is_open_as_long_as_no_source_has_really_looked() {
        val request = LinkProblem.Request(RequestTrouble.Http(403))
        val open = listOf(
            RealmeOtaProblem.OtaVersionUnreadable, RealmeOtaProblem.RegionUnreadable,
            RealmeOtaProblem.Request(RequestTrouble.Timeout), RealmeOtaProblem.Refused(500, null),
            RealmeOtaProblem.UnexpectedAnswer(""), RealmeOtaProblem.Link(request),
            // OPPO's download gate is only having trouble.
            RealmeOtaProblem.Link(LinkProblem.GateError("503")),
        ).map { FailureReason.RealmeOta(it) } + listOf(
            DanielspringerLookup.RegionUnreadable, DanielspringerLookup.RequestFailed(RequestTrouble.Http(429)),
            DanielspringerLookup.UnreadableAnswer(""), DanielspringerLookup.LinkUnverified(request, BuildVersion("")),
        ).map { FailureReason.Danielspringer(it) } +
            listOf(FailureReason.ModelUnreadable, FailureReason.TookTooLong, FailureReason.Unexpected(""))
        val settled = listOf(
            RealmeOtaProblem.NoPackage, RealmeOtaProblem.OtherRegion("NVA7"), RealmeOtaProblem.RegionUnconfirmed,
            RealmeOtaProblem.AttestationRequired, RealmeOtaProblem.NoLink, RealmeOtaProblem.Link(LinkProblem.PackageGone),
            RealmeOtaProblem.Link(LinkProblem.GateError("401")),
        ).map { FailureReason.RealmeOta(it) } + listOf(
            DanielspringerLookup.ModelNotListed, DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("TW"))),
            DanielspringerLookup.LinkUnverified(LinkProblem.ChecksumMismatch, BuildVersion("")),
        ).map { FailureReason.Danielspringer(it) } + FailureReason.OtherModel("")

        val phone = phone("CPH2797_17.0.1.200(EX01)")
        for ((reasons, isOpen) in listOf(open to true, settled to false)) for (reason in reasons) {
            val failure = BackendOutcome.Failure(reason)
            assertEquals("$reason", isOpen, result(phone, failure, failure).isInconclusive)
            assertFalse("$reason", result(phone, failure, NOTHING).isInconclusive)
        }
    }

    private data class Case(val winner: String, val named: String, val problem: RealmeOtaProblem, val isMissed: Boolean)

    @Test fun when_nothing_newer_is_found_the_rows_refer_to_the_installed_build() {
        val result = result(
            phone("RMX5200_17.0.1.201(CN01)"),
            realmeOta = build("RMX5200_17.0.0.106(CN01)"), danielspringer = build("RMX5200_11_C.26"),
        )
        assertEquals(R.string.backend_older_than_installed, result.rowLabel(BackendId.REALME_OTA))
        assertEquals(R.string.backend_not_comparable, result.rowLabel(BackendId.DANIELSPRINGER))
    }

    @Test fun the_date_of_a_build_is_the_day_it_was_made_and_not_the_day_it_was_uploaded() {
        val uploaded = "https://cdn.test/component-ota/25/04/29/abc.zip"
        for ((otaVersion, link, date) in listOf(
            Triple("RMX5051_11.C.42_0420_202504281914", uploaded, "2025-04-28"),
            Triple(null, uploaded, "2025-04-29"),
            Triple("RMX5051_11.C.42", uploaded, "2025-04-29"),
            Triple(null, "https://example.org/a.zip", null),
        )) {
            val build = build("RMX5051_15.0.0.832(EX01)").copy(realOtaVersion = otaVersion, displayUrl = link)
            assertEquals("$otaVersion, $link", date, buildDateOf(build))
        }
    }

    @Test fun a_source_without_a_build_has_no_label() {
        val result = result(phone("CPH2747_16.0.10.500(EX01)"), build("CPH2747_17.0.2.301(EX01)"), NOTHING)
        assertNull(result.rowLabel(BackendId.DANIELSPRINGER))
    }

    private fun result(phone: DeviceSnapshot, realmeOta: BackendOutcome, danielspringer: BackendOutcome) =
        checkResult(phone, checkedAt = 0, realmeOta, danielspringer)

    private fun build(versionName: String, md5: String? = null, otaVersion: String? = null) = BackendOutcome.Success(
        versionName, FirmwareSource.Direct("https://example.org/a.zip"), "https://example.org/a.zip", 8949830242L, md5,
        realOtaVersion = otaVersion,
    )

    private fun phone(displayId: String, otaVersion: String? = null) = DeviceSnapshot(
        productName = "${displayId.substringBefore('_')}EEA", brand = Brand.OPPO,
        model = displayId.substringBefore('_'), manufacturer = "OPPO",
        androidRelease = "17", sdkInt = 37, otaVersion = otaVersion, displayId = displayId,
    )

    private companion object {
        val NOTHING = BackendOutcome.Failure(FailureReason.Danielspringer(DanielspringerLookup.ModelNotListed))
    }
}

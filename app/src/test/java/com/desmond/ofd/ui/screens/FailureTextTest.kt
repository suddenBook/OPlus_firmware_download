package com.desmond.ofd.ui.screens

import android.content.res.Configuration
import android.content.res.Resources
import com.desmond.ofd.R
import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.diag.DeviceDiagnostics
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.http.RequestTrouble
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FailureTextTest {

    @Test fun every_reason_has_a_sentence_of_its_own_in_every_language() {
        val sentences = LANGUAGES.map { language -> REASONS.map { text(it, language) } }
        for (inOneLanguage in sentences) {
            assertEquals(REASONS.size, inOneLanguage.toSet().size)
            for (sentence in inOneLanguage) {
                assertFalse("$sentence shows technical text", DETAIL in sentence)
                assertFalse("$sentence has a gap", '%' in sentence || "null" in sentence)
            }
        }
        for (inAllLanguages in REASONS.indices.map { i -> sentences.map { it[i] } }) {
            assertEquals("$inAllLanguages", LANGUAGES.size, inAllLanguages.toSet().size)
        }
    }

    @Test fun every_reason_has_the_sentence_that_was_written_for_it() {
        val english = resources("en")
        fun link(problem: LinkProblem) = FailureReason.RealmeOta(RealmeOtaProblem.Link(problem))
        fun request(trouble: RequestTrouble) = FailureReason.Danielspringer(DanielspringerLookup.RequestFailed(trouble))
        for ((reason, sentence) in listOf(
            request(RequestTrouble.Offline) to english.getString(R.string.backend_error_offline),
            request(RequestTrouble.Timeout) to english.getString(R.string.backend_error_timeout),
            request(RequestTrouble.Connection(DETAIL)) to english.getString(R.string.backend_error_connection),
            request(RequestTrouble.Http(503)) to english.getString(R.string.backend_error_server, 503),
            request(RequestTrouble.Http(404)) to english.getString(R.string.backend_error_http, 404),
            link(LinkProblem.Request(RequestTrouble.Timeout)) to english.getString(
                R.string.backend_error_download_link_unverified, english.getString(R.string.backend_error_timeout),
            ),
            link(LinkProblem.AntiLeech("2306")) to english.getString(R.string.backend_error_antileech_rejected, "2306"),
            link(LinkProblem.PackageGone) to english.getString(R.string.backend_error_package_gone),
            link(LinkProblem.GateError("401")) to english.getString(R.string.download_error_gate, "401"),
            link(LinkProblem.GateError("503")) to english.getString(R.string.backend_error_gate_trouble, "503"),
            link(LinkProblem.WrongSize(49, null)) to english.getString(R.string.backend_error_wrong_size),
            link(LinkProblem.ChecksumMismatch) to english.getString(R.string.backend_error_wrong_checksum),
            link(LinkProblem.Malformed(DETAIL)) to english.getString(R.string.backend_error_bad_link),
            FailureReason.RealmeOta(RealmeOtaProblem.OtaVersionUnreadable) to english.getString(R.string.backend_error_version_unreadable),
            FailureReason.RealmeOta(RealmeOtaProblem.RegionUnreadable) to english.getString(R.string.backend_error_region_code_unreadable),
            FailureReason.RealmeOta(RealmeOtaProblem.NoPackage) to english.getString(R.string.backend_error_no_package),
            FailureReason.RealmeOta(RealmeOtaProblem.OtherRegion("NVA7")) to english.getString(R.string.backend_error_other_region),
            FailureReason.RealmeOta(RealmeOtaProblem.RegionUnconfirmed) to english.getString(R.string.backend_error_region_unconfirmed),
            FailureReason.RealmeOta(RealmeOtaProblem.AttestationRequired) to english.getString(R.string.backend_error_gka_required),
            FailureReason.RealmeOta(RealmeOtaProblem.NoLink) to english.getString(R.string.backend_error_no_link),
            FailureReason.RealmeOta(RealmeOtaProblem.UnexpectedAnswer(DETAIL)) to english.getString(R.string.backend_error_unreadable_answer),
            FailureReason.Danielspringer(DanielspringerLookup.UnreadableAnswer(DETAIL)) to english.getString(R.string.backend_error_unreadable_answer),
            FailureReason.Danielspringer(DanielspringerLookup.RegionUnreadable) to english.getString(R.string.backend_error_region_unreadable),
            FailureReason.Danielspringer(DanielspringerLookup.ModelNotListed) to english.getString(R.string.backend_error_model_not_in_catalog, "CPH2797"),
            FailureReason.ModelUnreadable to english.getString(R.string.backend_error_model_unreadable),
            FailureReason.TookTooLong to english.getString(R.string.backend_error_took_too_long),
            FailureReason.Unexpected(DETAIL) to english.getString(R.string.backend_error_unexpected),
        )) assertEquals("$reason", sentence, text(reason, "en"))
    }

    @Test fun after_a_refusal_the_user_is_told_how_long_the_app_will_leave_the_server_alone() {
        for ((asked, minutes) in listOf(null to 5, 30L to 5, 601L to 11, 3600L to 60, 86_400L to 60)) {
            for (code in listOf(403, 429)) for (language in LANGUAGES) {
                val refusal = DanielspringerLookup.RequestFailed(RequestTrouble.Http(code, retryAfterSeconds = asked))
                val sentence = text(FailureReason.Danielspringer(refusal), language)
                assertTrue("$asked s: $sentence", Regex("(^|\\D)$minutes(\\D|$)").containsMatchIn(sentence))
            }
        }
    }

    @Test fun a_device_that_oppo_has_nothing_for_is_not_shown_an_error_code() {
        for (language in LANGUAGES) {
            val sentence = text(FailureReason.RealmeOta(RealmeOtaProblem.NoPackage), language)
            for (code in listOf("HTTP", "2004")) assertFalse(sentence, code in sentence)
        }
    }

    @Test fun the_model_its_region_and_the_regions_that_the_catalog_has_are_named() {
        val otherRegions = DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("ID"), SaleRegion("TW")))
        for (language in LANGUAGES) {
            val sentence = text(FailureReason.Danielspringer(otherRegions), language)
            for (fact in listOf("CPH2797 ", "EU", "ID", "TW")) assertTrue("$sentence does not name $fact", fact in sentence)
        }
    }

    @Test fun north_america_has_a_name_instead_of_a_code_that_reads_like_not_available() {
        val elsewhere = FailureReason.Danielspringer(DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("EU"), SaleRegion("NA"))))
        val notHere = FailureReason.Danielspringer(DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("EU"))))
        for ((language, name) in listOf("en" to "North America", "zh-Hans" to "北美", "zh-Hant" to "北美")) {
            for (sentence in listOf(
                text(elsewhere, language),
                resources(language).failureText(BackendOutcome.Failure(notHere), DEVICE.copy(region = "NA")),
            )) {
                assertTrue(sentence, name in sentence)
                assertFalse(sentence, Regex("\\bNA\\b").containsMatchIn(sentence))
            }
        }
    }

    @Test fun a_build_that_cannot_be_delivered_is_named() {
        val gone = FailureReason.RealmeOta(RealmeOtaProblem.Link(LinkProblem.PackageGone))
        for (language in LANGUAGES) {
            val sentence = resources(language)
                .failureText(BackendOutcome.Failure(gone, BuildVersion("CPH2797_17.0.1.200(EX01)")), DEVICE)
            assertTrue(sentence, sentence.startsWith("17.0.1.200(EX01)"))
            assertTrue(sentence, sentence.endsWith(text(gone, language)))
        }
    }

    @Test fun a_us_phone_with_a_carrier_is_not_told_that_north_america_is_another_region() {
        val northAmerica = FailureReason.Danielspringer(DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("NA"))))
        for (language in LANGUAGES) {
            fun textFor(region: String) =
                resources(language).failureText(BackendOutcome.Failure(northAmerica), DEVICE.copy(region = region))
            assertFalse(textFor("US"), "US" in textFor("US"))
            assertTrue(textFor("EU"), "EU" in textFor("EU"))
        }
    }

    @Test fun a_refusal_is_shown_with_the_code_or_the_words_that_oppo_gave() {
        for ((problem, shown) in listOf(
            RealmeOtaProblem.Refused(500, "未知异常，请联系管理员") to "error 500",
            RealmeOtaProblem.Refused(308, null) to "error 308",
            RealmeOtaProblem.Refused(null, "device not allowed") to "device not allowed",
        )) {
            val sentence = text(FailureReason.RealmeOta(problem), "en")
            assertTrue(sentence, shown in sentence)
            // OPPO's codes are its own.
            assertFalse(sentence, "HTTP" in sentence)
        }
    }

    @Test fun a_request_that_came_too_late_is_a_timeout_to_the_user() {
        fun trouble(trouble: RequestTrouble) = text(FailureReason.RealmeOta(RealmeOtaProblem.Request(trouble)), "en")
        assertEquals(trouble(RequestTrouble.Timeout), trouble(RequestTrouble.Http(408)))
    }

    private fun text(reason: FailureReason, language: String): String =
        resources(language).failureText(BackendOutcome.Failure(reason), DEVICE)

    private fun resources(language: String): Resources {
        val configuration = Configuration().apply { setLocale(Locale.forLanguageTag(language)) }
        return RuntimeEnvironment.getApplication().createConfigurationContext(configuration).resources
    }

    private companion object {
        val LANGUAGES = listOf("en", "zh-Hans", "zh-Hant")
        val DEVICE = DeviceDiagnostics(model = "CPH2797EEA", modelCode = "CPH2797", region = "EU")
        const val DETAIL = "ECONNRESET"

        val TROUBLES = listOf(
            RequestTrouble.Offline, RequestTrouble.Timeout, RequestTrouble.Connection(DETAIL),
            RequestTrouble.Http(429, retryAfterSeconds = 60), RequestTrouble.Http(503), RequestTrouble.Http(403),
            RequestTrouble.Http(404),
        )

        /** Every reason that must not be mistaken for another one. */
        val REASONS: List<FailureReason> = TROUBLES.map { FailureReason.Danielspringer(DanielspringerLookup.RequestFailed(it)) } +
            (TROUBLES.map { LinkProblem.Request(it) } + listOf(
                LinkProblem.AntiLeech("2306"), LinkProblem.PackageGone, LinkProblem.GateError("401"),
                LinkProblem.WrongSize(49, expected = null), LinkProblem.ChecksumMismatch, LinkProblem.Malformed(DETAIL),
            )).map { FailureReason.RealmeOta(RealmeOtaProblem.Link(it)) } +
            listOf(
                RealmeOtaProblem.OtaVersionUnreadable, RealmeOtaProblem.RegionUnreadable, RealmeOtaProblem.NoPackage,
                RealmeOtaProblem.Refused(500, DETAIL), RealmeOtaProblem.Refused(null, "device not allowed"),
                RealmeOtaProblem.UnexpectedAnswer(DETAIL),
                RealmeOtaProblem.OtherRegion("NVA7"), RealmeOtaProblem.RegionUnconfirmed,
                RealmeOtaProblem.AttestationRequired, RealmeOtaProblem.NoLink,
            ).map { FailureReason.RealmeOta(it) } +
            listOf(
                DanielspringerLookup.RegionUnreadable, DanielspringerLookup.ModelNotListed,
                DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("TW"))),
            ).map { FailureReason.Danielspringer(it) } +
            listOf(
                FailureReason.ModelUnreadable, FailureReason.OtherModel("PKU110_17.0.2.300(CN01)"),
                FailureReason.TookTooLong, FailureReason.Unexpected(DETAIL),
            )
    }
}

package com.desmond.ofd.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {

    private val device = DeviceDiagnostics(
        model = "PLK110",
        marketName = "OnePlus 15",
        regionMark = "CN",
        regionType = "CN_all",
        firmwareVersion = "PLK110_16.0.9.400(CN01)",
        otaBuild = "PLK110_11.A.68_0680_202606250030",
        colorOsVersion = "V16.1.0",
        ruiVersion = 7,
        androidRelease = "16",
        sdkInt = 36,
        region = "CN",
        nvId = "10010111",
    )

    private val check = CheckDiagnostics(
        appVersion = "1.6.0",
        appVersionCode = 11,
        checkedAt = 1798129915123L,
        device = device,
        backends = listOf(
            BackendDiagnostics("realme-ota", BackendDiagnostics.Status.FAIL, "HTTP 2004: Result is empty"),
            BackendDiagnostics("danielspringer.at", BackendDiagnostics.Status.OK, "PLK110_16.0.9.400(CN01)"),
        ),
        winner = "danielspringer.at",
    )

    // ---- content ----

    @Test fun download_report_carries_model_and_every_backend() {
        val report = downloadDiagnostics().render("I/O after retries: Chunk 17 HTTP 403")
        assertTrue(report.contains("PLK110"))
        assertTrue(report.contains("OnePlus 15"))
        assertTrue(report.contains("PLK110_11.A.68_0680_202606250030"))
        assertTrue(report.contains("realme-ota"))
        assertTrue(report.contains("danielspringer.at"))
        assertTrue(report.contains("HTTP 2004: Result is empty"))
        assertTrue(report.contains("winner: danielspringer.at"))
        assertTrue(report.contains("Chunk 17 HTTP 403"))
        assertTrue(report.contains("1.6.0 (11)"))
    }

    @Test fun check_report_stands_alone_without_a_download() {
        val report = check.render()
        assertTrue(report.contains("PLK110"))
        assertTrue(report.contains("winner: danielspringer.at"))
        assertTrue("no download section when nothing was downloaded", !report.contains("Target"))
    }

    @Test fun a_check_with_no_winner_says_so() {
        assertTrue(check.copy(winner = null).render().contains("winner: none"))
    }

    @Test fun a_report_names_everything_that_decided_what_the_sources_were_asked_for() {
        val europe = device.copy(
            model = "CPH2797EEA", modelCode = "CPH2797", firmwareVersion = "CPH2797_17.0.0.100(EX01)",
            region = "EU", regionMark = "EUEX", regionType = "EUEX_all", nvId = "01000100",
        )
        for (report in listOf(
            check.copy(device = europe).render(),
            downloadDiagnostics().copy(check = check.copy(device = europe)).render("HTTP 403"),
        )) {
            for (fact in listOf(
                "2026-12-24T16:31:55Z", "CPH2797EEA", "Model code   CPH2797\n", "CPH2797_17.0.0.100(EX01)",
                "EU ", "mark EUEX,", "type EUEX_all", "01000100",
            )) assertTrue("$fact is missing in\n$report", fact in report)
        }
    }

    @Test fun a_region_that_cannot_be_read_is_visible_in_the_report() {
        val unreadable = device.copy(region = "-", regionMark = null, regionType = null, nvId = null)
        val report = check.copy(device = unreadable).render()
        assertTrue(report, "Region       -  (mark -, type -)" in report)
        assertTrue(report, "NV id        -" in report)
    }

    // ---- redaction ----

    @Test fun signed_links_are_cut_down_to_their_host() {
        val signed = "https://gauss-compota-c-cn.allawnfs.com/component-ota/26/11/25/a.zip?Expires=1&Signature=c2VjcmV0"
        for (report in listOf(
            downloadDiagnostics().render("unexpected end of stream on $signed"),
            check.copy(backends = listOf(BackendDiagnostics("realme-ota", BackendDiagnostics.Status.FAIL, "see $signed)"))).render(),
        )) {
            assertTrue(report, "https://gauss-compota-c-cn.allawnfs.com/" in report)
            for (secret in listOf("component-ota/26", "Expires", "Signature", "c2VjcmV0")) assertTrue(report, secret !in report)
        }
    }

    @Test fun the_phones_own_address_never_appears_in_a_report() {
        val timeout = "SocketTimeoutException: failed to connect to component-ota-eu.allawnos.com/203.0.113.7 (port 443) " +
            "from /2001:db8:85a3::8a2e:370:7334 (port 41234) after 15000ms"
        val report = downloadDiagnostics().render(timeout)

        assertTrue(report, !report.contains("2001:db8:85a3::8a2e:370:7334"))
        assertTrue(report, report.contains("component-ota-eu.allawnos.com/203.0.113.7 (port 443) after 15000ms"))
    }

    // ---- SAF paths ----

    @Test fun saf_uri_keeps_the_provider_and_file_but_drops_the_folders() {
        val redacted = redactSafUri(
            "content://com.android.externalstorage.documents/document/primary%3ADownload%2FROMs%2FPLK110.zip",
        )
        assertTrue(redacted.contains("com.android.externalstorage.documents"))
        assertTrue(redacted.contains("PLK110.zip"))
        assertTrue("the user's folder names have no diagnostic value", !redacted.contains("ROMs"))
    }

    @Test fun saf_uri_handles_odd_input() {
        assertEquals("(none)", redactSafUri(""))
        assertTrue(redactSafUri("not a uri").isNotEmpty())
    }

    @Test fun host_extraction_ignores_the_signature() {
        assertEquals(
            "gauss-compota-c-cn.allawnfs.com",
            hostOf("https://gauss-compota-c-cn.allawnfs.com/a/b.zip?Signature=secret"),
        )
        assertEquals(null, hostOf("not a url"))
    }

    // ---- helpers ----

    private fun downloadDiagnostics() = DownloadDiagnostics(
        check = check,
        sourceLabel = "danielspringer.at / gauss-compota-c-cn.allawnfs.com",
        expectedSize = 9112442382L,
        expectedMd5 = "8fdbfd42136ac85e4a763129491a2b7f",
        targetLabel = "com.android.externalstorage.documents/…/PLK110.zip",
    )
}

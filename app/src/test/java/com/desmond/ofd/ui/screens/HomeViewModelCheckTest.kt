package com.desmond.ofd.ui.screens

import android.net.Uri
import android.os.Build
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import com.desmond.ofd.backend.BackendId
import com.desmond.ofd.backend.BuildVersion
import com.desmond.ofd.backend.VersionRelation
import com.desmond.ofd.backend.danielspringer.DanielspringerApi
import com.desmond.ofd.backend.danielspringer.DanielspringerLookup
import com.desmond.ofd.backend.danielspringer.DanielspringerSource
import com.desmond.ofd.backend.realmeota.RealmeOtaProblem
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.backend.realmeota.data.Component
import com.desmond.ofd.backend.realmeota.data.ComponentPacket
import com.desmond.ofd.backend.realmeota.data.OtaResponseDto
import com.desmond.ofd.backend.realmeota.network.OtaResult
import com.desmond.ofd.backend.realmeota.network.RealmeOtaClient
import com.desmond.ofd.device.Brand
import com.desmond.ofd.device.DeviceSnapshot
import com.desmond.ofd.device.SaleRegion
import com.desmond.ofd.diag.render
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.DownloadParams
import com.desmond.ofd.download.DownloadState
import com.desmond.ofd.download.PauseReason
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.LinkProblem
import com.desmond.ofd.http.RequestTrouble
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeViewModelCheckTest {

    private val realmeOtaRequests = CopyOnWriteArrayList<Request>()
    private val danielspringerRequests = CopyOnWriteArrayList<Request>()
    private val appIsVisible = MutableStateFlow(true)
    private val downloads = MutableStateFlow(emptyMap<String, DownloadCoordinator.DownloadJob>())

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

    @Test fun an_older_build_that_oppo_names_by_an_old_style_name_is_not_offered() {
        val phone = FIND_X9_EU.copy(
            productName = "RMX3363", brand = Brand.Realme, model = "RMX3363", nvId = "00011011", regionMark = "IN",
            oplusRom = "V13.0.0", otaVersion = "RMX3363_11.F.12_2120_202311081530", displayId = "RMX3363_11_F.12",
        )
        val older = oppoAnswer("RMX3363_11_F.08", "RMX3363_11.F.08_2080_202306151212", nvId16 = "NV1B")
        // The phone has the newest build. Asked again as the lowest version of the branch, OPPO offers an older one.
        realmeOta = RealmeOtaSource({ if (it.otaVersion == phone.otaVersion) NO_PACKAGE else older }, FirmwareUrlProbe(cdn()))
        val state = check(phone) as HomeUiState.Result

        assertEquals("RMX3363_11_F.08", state.winnerOutcome?.versionName)
        assertEquals(VersionRelation.OLDER, state.relation)
        assertEquals(null, state.offer)
    }

    @Test fun a_newer_build_that_oppo_gives_no_name_is_not_hidden_by_an_older_one_of_the_catalog() {
        val newer = oppoAnswer(versionName = null, "CPH2797_11.C.43_1430_202612060058", nvId16 = "NV44")
        realmeOta = RealmeOtaSource({ newer }, FirmwareUrlProbe(cdn()))
        val state = check(FIND_X9_EU, """{"count":1,"releases":[$FIND_X9_BUILD]}""") as HomeUiState.Result

        assertEquals("CPH2797_11.C.43_1430_202612060058", state.offer?.versionName)
    }

    @Test fun a_phone_that_oppo_has_no_package_for_is_not_shown_an_http_error() {
        val state = check(FIND_X9_EU)

        assertEquals(
            BackendOutcome.Failure(FailureReason.RealmeOta(RealmeOtaProblem.NoPackage)),
            (state as? HomeUiState.Result)?.realmeOta,
        )
        assertEquals(2, realmeOtaRequests.size)
    }

    @Test fun without_a_region_or_a_model_nobody_is_asked_and_each_source_says_why() {
        val noRegion = check(FIND_X9_EU.copy(regionMark = null, nvId = null)) as HomeUiState.Result
        assertEquals(BackendOutcome.Failure(FailureReason.RealmeOta(RealmeOtaProblem.RegionUnreadable)), noRegion.realmeOta)
        assertEquals(BackendOutcome.Failure(FailureReason.Danielspringer(DanielspringerLookup.RegionUnreadable)), noRegion.danielspringer)

        val noModel = check(FIND_X9_EU.copy(otaVersion = null, displayId = null, model = Build.UNKNOWN)) as HomeUiState.Result
        assertEquals(BackendOutcome.Failure(FailureReason.RealmeOta(RealmeOtaProblem.OtaVersionUnreadable)), noModel.realmeOta)
        assertEquals(BackendOutcome.Failure(FailureReason.ModelUnreadable), noModel.danielspringer)

        for (state in listOf(noRegion, noModel)) {
            assertEquals(null, state.winner)
            assertTrue("Nobody has looked for firmware", state.isInconclusive)
        }
        assertEquals(0, realmeOtaRequests.size + danielspringerRequests.size)
    }

    @Test fun a_source_that_does_not_answer_cannot_hold_back_the_other() {
        val never = CountDownLatch(1)
        for ((kind, silence) in listOf<Pair<String, suspend () -> Nothing>>(
            "waits" to { awaitCancellation() },
            // For example a server that sends the beginning of an answer and then nothing more.
            "blocks its thread" to { withContext(Dispatchers.IO) { never.await(); error("too late") } },
        )) {
            realmeOta = RealmeOtaSource({ silence() })
            val state = check(FIND_X9_EU, """{"count":1,"releases":[$FIND_X9_BUILD]}""", timeLimit = 500.milliseconds) as HomeUiState.Result
            assertEquals(kind, BackendOutcome.Failure(FailureReason.TookTooLong), state.realmeOta)
            assertEquals(kind, BackendId.DANIELSPRINGER, state.winner)
        }
        never.countDown()
    }

    @Test fun a_newer_build_is_not_forgotten_when_its_download_server_stays_silent() {
        val never = CountDownLatch(1)
        val silent = FirmwareUrlProbe(OkHttpClient.Builder().addInterceptor { never.await(); error("too late") }.build())
        val newer = BuildVersion("CPH2797_17.0.2.300(EX01)", "CPH2797_11.C.43_1430_202612060058")
        val listed = FIND_X9_BUILD.replace("CPH2797_17.0.0.100(EX01)", newer.name)
            .replace("CPH2797_11.A.34_1340_202610181151", newer.otaVersion!!)
        val tookTooLong = BackendOutcome.Failure(FailureReason.TookTooLong, newer)

        realmeOta = RealmeOtaSource({ oppoAnswer(newer.name, newer.otaVersion, nvId16 = "NV44") }, silent)
        val fromOppo = check(FIND_X9_EU, timeLimit = 500.milliseconds) as HomeUiState.Result
        assertEquals(tookTooLong, fromOppo.realmeOta)

        realmeOta = RealmeOtaSource({ NO_PACKAGE })
        val fromTheCatalog = check(
            FIND_X9_EU, """{"count":1,"releases":[$listed]}""", timeLimit = 500.milliseconds, danielspringerLinks = silent,
        ) as HomeUiState.Result
        assertEquals(tookTooLong, fromTheCatalog.danielspringer)

        // The same goes for a fault of the app itself.
        val faulty = FirmwareUrlProbe(OkHttpClient(), nanoTime = { error("no clock") })
        realmeOta = RealmeOtaSource({ oppoAnswer(newer.name, newer.otaVersion, nvId16 = "NV44") }, faulty)
        assertEquals(newer, ((check(FIND_X9_EU) as HomeUiState.Result).realmeOta as BackendOutcome.Failure).offered)

        for (state in listOf(fromOppo, fromTheCatalog)) {
            assertEquals(newer.name, state.outOfReach)
            val report = HomeViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle()).checkDiagnostics(state).render()
            assertTrue(report, "TookTooLong, offered CPH2797_17.0.2.300(EX01), CPH2797_11.C.43_1430_202612060058\n" in report)
        }
        never.countDown()
    }

    @Test fun without_further_ado_the_wait_for_a_silent_source_is_shorter_than_a_minute() {
        realmeOta = RealmeOtaSource({ awaitCancellation() })
        val viewModel = HomeViewModel(
            RuntimeEnvironment.getApplication(), SavedStateHandle(), realmeOta, emptyDanielspringer(), { FIND_X9_EU },
            appIsVisible = appIsVisible, downloads = { downloads },
        )
        viewModel.checkAuto()
        waitUntil("the device is read") { viewModel.state.value == HomeUiState.Loading }
        repeat(59) {
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            Thread.sleep(5)
        }
        assertEquals(
            BackendOutcome.Failure(FailureReason.TookTooLong), (viewModel.state.value as? HomeUiState.Result)?.realmeOta,
        )
    }

    @Test fun a_fault_in_one_source_becomes_its_reason_and_leaves_the_other_alone() {
        for (fault in listOf<suspend () -> Nothing>(
            { throw IllegalStateException("no such key") },
            // Looks like a cancelled check, but is not one.
            { withTimeout(1) { awaitCancellation() } },
        )) {
            realmeOta = RealmeOtaSource({ fault() })
            val state = check(FIND_X9_EU, """{"count":1,"releases":[$FIND_X9_BUILD]}""") as HomeUiState.Result
            assertTrue("${state.realmeOta}", (state.realmeOta as BackendOutcome.Failure).reason is FailureReason.Unexpected)
            assertEquals(BackendId.DANIELSPRINGER, state.winner)
        }
    }

    @Test fun a_cancelled_check_stops_asking_and_shows_nothing() {
        val asked = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        realmeOta = RealmeOtaSource({
            asked.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        })
        val viewModel = viewModel(FIND_X9_EU)
        viewModel.checkAuto()
        waitUntil("OPPO is asked") { asked.isCompleted }
        assertEquals(HomeUiState.Loading, viewModel.state.value)

        viewModel.reset()
        waitUntil("the question to OPPO is given up") { stopped.isCompleted }
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MINUTES)
        assertEquals(HomeUiState.Idle, viewModel.state.value)
    }

    @Test fun leaving_the_app_stops_a_check_and_returning_runs_it_again() {
        var questions = 0
        val stopped = CompletableDeferred<Unit>()
        realmeOta = RealmeOtaSource({
            if (questions++ > 0) OtaResult.Failure(RealmeOtaProblem.NoPackage)
            else try { awaitCancellation() } finally { stopped.complete(Unit) }
        })
        val viewModel = viewModel(FIND_X9_EU)
        viewModel.checkAuto()
        waitUntil("OPPO is asked") { questions == 1 }

        appIsVisible.value = false
        waitUntil("the question to OPPO is given up") { stopped.isCompleted }
        // Without a network every source would only report that there is none.
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MINUTES)
        assertEquals(HomeUiState.Loading, viewModel.state.value)
        assertEquals(1, questions)

        appIsVisible.value = true
        waitUntil("the check ends") { viewModel.state.value is HomeUiState.Result }
        assertEquals(
            BackendOutcome.Failure(FailureReason.RealmeOta(RealmeOtaProblem.NoPackage)),
            (viewModel.state.value as HomeUiState.Result).realmeOta,
        )
    }

    @Test fun connections_that_break_while_the_app_leaves_the_screen_are_no_result() {
        var questions = 0
        realmeOta = RealmeOtaSource({
            // Battery saver cuts the connections at once. The app learns only later that it is not visible any more.
            if (questions++ == 0) OtaResult.Failure(RealmeOtaProblem.Request(RequestTrouble.Connection("abort")))
            else OtaResult.Failure(RealmeOtaProblem.NoPackage)
        })
        val viewModel = viewModel(FIND_X9_EU)
        viewModel.checkAuto()
        waitUntil("the site is asked") { danielspringerRequests.size == 1 }
        shadowOf(Looper.getMainLooper()).idleFor(700, TimeUnit.MILLISECONDS)
        appIsVisible.value = false
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MINUTES)
        assertEquals(HomeUiState.Loading, viewModel.state.value)

        appIsVisible.value = true
        waitUntil("the check ends") { viewModel.state.value is HomeUiState.Result }
        assertEquals(
            BackendOutcome.Failure(FailureReason.RealmeOta(RealmeOtaProblem.NoPackage)),
            (viewModel.state.value as HomeUiState.Result).realmeOta,
        )
    }

    @Test fun a_check_that_was_cancelled_does_not_come_back_with_the_app() {
        val viewModel = viewModel(FIND_X9_EU)
        appIsVisible.value = false
        viewModel.checkAuto()
        viewModel.reset()
        appIsVisible.value = true
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MINUTES)
        assertEquals(HomeUiState.Idle, viewModel.state.value)
        assertEquals(0, realmeOtaRequests.size + danielspringerRequests.size)
    }

    @Test fun a_check_goes_on_in_the_background_for_as_long_as_a_download_keeps_the_network() {
        val answer = CompletableDeferred<Unit>()
        var questions = 0
        var givenUp = 0
        realmeOta = RealmeOtaSource({
            questions++
            try { answer.await() } catch (e: CancellationException) { givenUp++; throw e }
            OtaResult.Failure(RealmeOtaProblem.AttestationRequired)
        })
        val params = DownloadParams("", Uri.EMPTY, "firmware.zip", 4L shl 30, null)
        fun job(state: DownloadState) = mapOf("id" to DownloadCoordinator.DownloadJob("id", state))
        downloads.value = job(DownloadState.Active(params, 1, 4, 1))
        val viewModel = viewModel(FIND_X9_EU)
        viewModel.checkAuto()
        waitUntil("OPPO is asked") { questions == 1 }

        appIsVisible.value = false
        for (bytes in 2L..4L) {
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            downloads.value = job(DownloadState.Active(params, bytes, 4, 1))
        }
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        // It still runs, and will go on by itself.
        downloads.value = job(DownloadState.Paused(params, 4, 4, PauseReason.NO_NETWORK))
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertEquals("Neither the background nor the progress of the download ends the question", 0, givenUp)
        // Such a download waits for the user, so nothing keeps the network any more.
        downloads.value = job(DownloadState.Paused(params, 1, 4, PauseReason.TIME_LIMIT))
        waitUntil("the question is given up") { givenUp == 1 }

        appIsVisible.value = true
        waitUntil("OPPO is asked again") { questions == 2 }
        answer.complete(Unit)
        waitUntil("the check ends") { viewModel.state.value is HomeUiState.Result }
    }

    @Test fun a_screen_that_is_opened_again_still_knows_which_server_wants_to_be_left_alone() {
        // A download can keep the app running after the user has closed the screen. The sources remember the refusals.
        fun open(): HomeViewModel {
            val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
            return ViewModelProvider(activity, HomeViewModel.Factory)[HomeViewModel::class.java]
        }
        val before = open()
        val after = open()
        assertSame(before.realmeOtaSource, after.realmeOtaSource)
        assertSame(before.danielspringerSource, after.danielspringerSource)
    }

    @Test fun nobody_is_asked_about_a_phone_of_another_maker() {
        val pixel = DeviceSnapshot(
            productName = "mustang", brand = Brand.Other, model = "Pixel 10 Pro XL", manufacturer = "Google",
            androidRelease = "17", sdkInt = 37, displayId = "CP2A.260705.006",
        )
        assertEquals(HomeUiState.UnsupportedDevice, check(pixel))
        assertEquals(0, realmeOtaRequests.size + danielspringerRequests.size)

        // What counts is the firmware, not a brand name that the app does not know.
        assertTrue(check(FIND_X9_EU.copy(brand = Brand.Other)) is HomeUiState.Result)
    }

    @Test fun a_build_for_another_region_is_not_offered() {
        val catalog = """{"count":2,"releases":[
            {"model":"CPH2797","region":"ID","version":"CPH2797_17.0.2.300(EX01)","source_url":"https://example.org/id.zip"},
            {"model":"CPH2797","region":"TW","version":"CPH2797_17.0.0.100(EX01)","source_url":"https://example.org/tw.zip"}]}"""
        val state = check(FIND_X9_EU, catalog) as HomeUiState.Result

        assertEquals(null, state.winner)
        val others = DanielspringerLookup.OtherRegionsOnly(listOf(SaleRegion("ID"), SaleRegion("TW")))
        assertEquals(BackendOutcome.Failure(FailureReason.Danielspringer(others)), state.danielspringer)
    }

    @Test fun a_danielspringer_build_reaches_the_screen_with_the_facts_a_download_needs() {
        val state = check(FIND_X9_EU, """{"count":1,"releases":[$FIND_X9_BUILD]}""") as HomeUiState.Result

        val build = state.danielspringer as BackendOutcome.Success
        assertEquals("CPH2797_17.0.0.100(EX01)", build.versionName)
        assertEquals("CPH2797_11.A.34_1340_202610181151", build.realOtaVersion)
        assertEquals(FirmwareSource.Direct("https://example.org/eu.zip"), build.source)
        assertEquals(FIND_X9_SIZE, build.sizeBytes)
        assertEquals("9d3a6e1fb2753dda399ae165d06824ab", build.md5)
        assertEquals("2026-10-01", build.securityPatch)
    }

    @Test fun a_catalog_with_an_entry_that_cannot_be_read_gives_an_incomplete_result() {
        val unreadable = """{"model":"CPH2797","region":"EU","version":"CPH2797_17.0.2.300(EX01)","source_url":null}"""
        for ((catalog, isIncomplete) in listOf("$FIND_X9_BUILD,$unreadable" to true, FIND_X9_BUILD to false)) {
            val state = check(FIND_X9_EU, """{"releases":[$catalog]}""") as HomeUiState.Result
            assertEquals("CPH2797_17.0.0.100(EX01)", state.winnerOutcome?.versionName)
            assertEquals(catalog, isIncomplete, state.isIncomplete)
            val report = HomeViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle()).checkDiagnostics(state).render()
            assertEquals(report, isIncomplete, "9d3a6e1fb2753dda399ae165d06824ab, other entries unreadable\n" in report)
        }
        // The link of the build that can be read leads to a file of another size.
        val broken = FIND_X9_BUILD.replace("$FIND_X9_SIZE", "1")
        for ((catalog, isIncomplete) in listOf("$broken,$unreadable" to true, broken to false)) {
            val state = check(FIND_X9_EU, """{"releases":[$catalog]}""") as HomeUiState.Result
            assertEquals("CPH2797_17.0.0.100(EX01)", (state.danielspringer as BackendOutcome.Failure).offered?.name)
            assertEquals(catalog, isIncomplete, state.isIncomplete)
        }
    }

    @Test fun each_danielspringer_failure_reaches_the_screen_with_its_reason() {
        val refusal = RequestTrouble.Http(403)
        val wrongSize = LinkProblem.WrongSize(observed = FIND_X9_SIZE, expected = 1)
        val listed = BuildVersion("CPH2797_17.0.0.100(EX01)", "CPH2797_11.A.34_1340_202610181151")
        for ((catalog, reason, build) in listOf(
            Triple("""{"count":0,"releases":[]}""", DanielspringerLookup.ModelNotListed, null),
            Triple("<html>maintenance</html>", DanielspringerLookup.UnreadableAnswer("not the documented JSON"), null),
            Triple(null, DanielspringerLookup.RequestFailed(refusal), null),
            Triple(
                """{"count":1,"releases":[${FIND_X9_BUILD.replace("$FIND_X9_SIZE", "1")}]}""",
                DanielspringerLookup.LinkUnverified(wrongSize, listed), listed,
            ),
        )) {
            val state = check(FIND_X9_EU, catalog) as HomeUiState.Result
            assertEquals(BackendOutcome.Failure(FailureReason.Danielspringer(reason), build), state.danielspringer)
        }
    }

    @Test fun the_report_gives_the_reason_of_a_failed_source_and_the_facts_of_the_other() {
        val state = check(FIND_X9_EU, """{"count":1,"releases":[$FIND_X9_BUILD]}""") as HomeUiState.Result
        val report = HomeViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle()).checkDiagnostics(state).render()
        for (line in listOf(
            "realme-ota         FAIL NoPackage\n",
            "danielspringer.at  OK   CPH2797_17.0.0.100(EX01), CPH2797_11.A.34_1340_202610181151, " +
                "$FIND_X9_SIZE bytes, md5 9d3a6e1fb2753dda399ae165d06824ab\n",
            "winner: danielspringer.at, compared with the installed build: OLDER\n",
        )) assertTrue("$line is missing in\n$report", line in report)
        assertFalse(report, "example.org" in report)
        val time = Instant.ofEpochMilli(state.checkedAt).truncatedTo(ChronoUnit.SECONDS)
        assertTrue(report, "Checked at $time" in report)
        assertTrue("$time", java.time.Duration.between(time, Instant.now()).abs() < java.time.Duration.ofMinutes(5))
    }

    @Test fun the_report_names_the_build_that_oppo_offered_in_vain() {
        val offer = oppoWith("CPH2797_17.0.2.300(EX01)", size = 1)
        realmeOta = offer
        val state = check(FIND_X9_EU) as HomeUiState.Result
        val report = HomeViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle()).checkDiagnostics(state).render()
        assertTrue(report, "UnexpectedAnswer(detail=package size 1), offered CPH2797_17.0.2.300(EX01)\n" in report)
    }

    @Test fun the_report_names_the_build_that_a_source_could_not_deliver() {
        val state = check(FIND_X9_EU, """{"count":1,"releases":[${FIND_X9_BUILD.replace("$FIND_X9_SIZE", "1")}]}""")
        val report = HomeViewModel(RuntimeEnvironment.getApplication(), SavedStateHandle()).checkDiagnostics(state as HomeUiState.Result).render()
        for (fact in listOf("LinkUnverified(problem=WrongSize(observed=$FIND_X9_SIZE, expected=1)", "CPH2797_17.0.0.100(EX01)")) {
            assertTrue("$fact is missing in\n$report", fact in report)
        }
        assertTrue(report, "winner: none\n" in report)
    }

    private fun oppoAnswer(versionName: String?, otaVersion: String, nvId16: String) = OtaResult.Success(
        OtaResponseDto(
            versionName = versionName, realOtaVersion = otaVersion, nvId16 = nvId16,
            components = listOf(
                Component(
                    componentName = "my_manifest",
                    componentPackets = ComponentPacket(url = "https://cdn.test/firmware.zip", md5 = "", size = "$FIND_X9_SIZE"),
                ),
            ),
        ),
    )

    /** Serves every package. */
    private fun cdn() = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(206).message("")
            .header("Content-Range", "bytes 0-0/$FIND_X9_SIZE").body("x".toResponseBody()).build()
    }.build()

    /** Runs a whole check against fake servers and returns the state it ends in. A null [catalog] is a refusal. */
    private fun check(
        snapshot: DeviceSnapshot,
        catalog: String? = EMPTY_CATALOG,
        timeLimit: Duration = 30.seconds,
        danielspringerLinks: FirmwareUrlProbe = FirmwareUrlProbe(cdn()),
    ): HomeUiState {
        val viewModel = viewModel(snapshot, catalog, timeLimit, danielspringerLinks)
        viewModel.checkAuto()
        waitUntil("the check ends") { viewModel.state.value !in listOf(HomeUiState.Idle, HomeUiState.Loading) }
        return viewModel.state.value
    }

    private fun viewModel(
        snapshot: DeviceSnapshot,
        catalog: String? = EMPTY_CATALOG,
        timeLimit: Duration = 30.seconds,
        danielspringerLinks: FirmwareUrlProbe = FirmwareUrlProbe(cdn()),
    ) = HomeViewModel(
        RuntimeEnvironment.getApplication(),
        SavedStateHandle(),
        realmeOtaSource = realmeOta,
        danielspringerSource = DanielspringerSource(
            api = DanielspringerApi(client(danielspringerRequests, code = if (catalog == null) 403 else 200) { catalog.orEmpty() }),
            probe = danielspringerLinks,
        ),
        getSnapshot = { snapshot },
        sourceTimeLimit = timeLimit,
        appIsVisible = appIsVisible,
        downloads = { downloads },
    )

    private fun waitUntil(what: String, isSo: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            // Moves the clock of the main thread along with the real one, for the pauses of a check.
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.MILLISECONDS)
            if (isSo()) return
            check(System.nanoTime() < deadline) { "Waited in vain until $what" }
            Thread.sleep(5)
        }
    }

    private fun client(seen: MutableList<Request>, code: Int = 200, answer: () -> String): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            seen += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(answer().toResponseBody()).build()
        }.build()

    private companion object {
        val NO_PACKAGE = OtaResult.Failure(RealmeOtaProblem.NoPackage)
        const val EMPTY_CATALOG = """{"count":0,"releases":[]}"""
        const val FIND_X9_SIZE = 9156563614L
        const val FIND_X9_BUILD = """{"model":"CPH2797","region":"EU","version":"CPH2797_17.0.0.100(EX01)",
            "ota_version":"CPH2797_11.A.34_1340_202610181151","security_patch":"2026-10-01",
            "source_url":"https://example.org/eu.zip","size":$FIND_X9_SIZE,"md5":"9d3a6e1fb2753dda399ae165d06824ab"}"""
    }
}

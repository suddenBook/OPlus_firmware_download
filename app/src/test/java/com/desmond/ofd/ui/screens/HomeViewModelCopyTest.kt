package com.desmond.ofd.ui.screens

import android.app.Application
import android.content.ClipboardManager
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.firmware.FirmwareSource
import com.desmond.ofd.firmware.FirmwareUrlProbe
import com.desmond.ofd.firmware.LinkProblem
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeViewModelCopyTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val clipboard = app.getSystemService(ClipboardManager::class.java)
    private val appIsVisible = MutableStateFlow(true)
    private val requests = AtomicInteger()
    private var redirectTo: String? = null

    /** What the CDN has to say, or an exception. */
    private var serve: (Response.Builder) -> Unit = {
        it.code(206).header("Content-Range", "bytes 0-0/$OFFERED_SIZE").header("Date", "Thu, 24 Dec 2026 10:11:50 GMT")
    }

    @Test fun a_copied_link_has_as_much_time_left_as_the_server_says_whatever_the_phone_thinks_it_is() {
        // Signed until 10:18:50. The clock of the test environment is years off.
        val viewModel = copy("https://cdn.test/firmware.zip?Expires=1798107530")

        assertEquals("https://cdn.test/firmware.zip?Expires=1798107530", clipboard.primaryClip?.getItemAt(0)?.text)
        val left = (viewModel.linkCopy.value as LinkCopy.Copied).expiresAt!! - SystemClock.elapsedRealtime()
        assertTrue("$left ms left", left in 400_000L..420_000L)
    }

    @Test fun a_link_that_does_not_expire_has_no_countdown() {
        assertEquals(LinkCopy.Copied(expiresAt = null), copy("https://cdn.test/firmware.zip").linkCopy.value)
    }

    @Test fun a_direct_link_is_shared_as_it_is_because_a_redirect_can_contain_the_address_of_the_phone() {
        val listed = "https://android.googleapis.com/packages/ota-api/package/76cc8d51.zip"
        redirectTo = "https://rr6---sn-uhvcpaxoa-bg9e.gvt1.com/packages/data/76cc8d51.zip?mip=203.0.113.7&expire=1798107530"
        assertEquals(LinkCopy.Copied(expiresAt = null), copy(listed).linkCopy.value)
        assertEquals(listed, clipboard.primaryClip?.getItemAt(0)?.text)
    }

    @Test fun a_direct_link_that_only_works_on_the_backup_cdn_is_shared_from_there() {
        val path = "component-ota/26/11/25/a00d0fc3.zip?Expires=1798107530"
        serve = {
            if (requests.get() == 1) it.code(404)
            else it.code(206).header("Content-Range", "bytes 0-0/$OFFERED_SIZE").header("Date", "Thu, 24 Dec 2026 10:11:50 GMT")
        }
        val viewModel = copy("https://gauss-compota-c-cn.allawnfs.com/$path")
        assertEquals("https://gauss-compotaauto-c-cn.allawnfs.com/$path", clipboard.primaryClip?.getItemAt(0)?.text)
        assertTrue((viewModel.linkCopy.value as LinkCopy.Copied).expiresAt != null)
    }

    @Test fun behind_a_gate_the_link_is_copied_that_the_gate_hands_out_now() {
        val fresh = "https://cdn.test/component-ota/firmware.zip?Expires=1798107530"
        serve = {
            if (requests.get() == 1) it.code(302).header("Location", fresh)
            else it.code(206).header("Content-Range", "bytes 0-0/$OFFERED_SIZE").header("Date", "Thu, 24 Dec 2026 10:11:50 GMT")
        }
        // Outside of the app the gate gives nothing, and the link of the check may have expired since.
        val gate = FirmwareSource.Gate("https://component-ota-eu.allawnos.com/downloadCheck?id=6b062dbb350d39017fff54c8")
        val viewModel = copy(build(gate, checkedLink = "https://cdn.test/component-ota/firmware.zip?Expires=1798100000"))
        assertEquals(fresh, clipboard.primaryClip?.getItemAt(0)?.text)
        assertTrue((viewModel.linkCopy.value as LinkCopy.Copied).expiresAt != null)
    }

    @Test fun a_link_that_cannot_be_copied_gives_its_reason() {
        serve = { it.code(404) }
        assertEquals(LinkCopy.Failed(LinkProblem.PackageGone), copy("https://cdn.test/firmware.zip").linkCopy.value)
        serve = { it.code(206).header("Content-Range", "bytes 0-0/49") }
        assertEquals(LinkCopy.Failed(LinkProblem.WrongSize(49, OFFERED_SIZE)), copy("https://cdn.test/firmware.zip").linkCopy.value)
        serve = { it.code(206).header("Content-Range", "bytes 0-0/$OFFERED_SIZE").header("x-amz-meta-filemd5", "0".repeat(32)) }
        assertEquals(LinkCopy.Failed(LinkProblem.ChecksumMismatch), copy("https://cdn.test/firmware.zip").linkCopy.value)
        assertNull(clipboard.primaryClip)
    }

    @Test fun leaving_the_app_does_not_turn_into_a_failure() {
        val gone = CountDownLatch(1)
        serve = {
            if (requests.get() == 1) {
                gone.await()
                throw UnknownHostException()
            }
            it.code(206).header("Content-Range", "bytes 0-0/$OFFERED_SIZE")
        }
        val viewModel = viewModel()
        viewModel.copyLink(build("https://cdn.test/firmware.zip"))
        waitUntil { requests.get() == 1 }
        appIsVisible.value = false
        shadowOf(Looper.getMainLooper()).idle()
        gone.countDown()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertEquals(LinkCopy.Working, viewModel.linkCopy.value)

        appIsVisible.value = true
        waitUntil { viewModel.linkCopy.value != LinkCopy.Working }
        assertEquals(LinkCopy.Copied(expiresAt = null), viewModel.linkCopy.value)
    }

    @Test fun a_new_check_forgets_the_copied_link_and_one_that_is_still_on_its_way() {
        val copied = copy("https://cdn.test/firmware.zip")
        copied.checkAuto()
        assertEquals(LinkCopy.None, copied.linkCopy.value)

        clipboard.clearPrimaryClip()
        requests.set(0)
        val answer = CountDownLatch(1)
        serve = { answer.await(); it.code(206).header("Content-Range", "bytes 0-0/$OFFERED_SIZE") }
        val copying = viewModel()
        copying.copyLink(build("https://cdn.test/firmware.zip"))
        waitUntil { requests.get() == 1 }
        copying.checkAuto()
        answer.countDown()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(LinkCopy.None, copying.linkCopy.value)
        assertNull(clipboard.primaryClip)
    }

    private fun copy(link: String): HomeViewModel = copy(build(link))

    private fun copy(build: BackendOutcome.Success): HomeViewModel {
        val viewModel = viewModel()
        viewModel.copyLink(build)
        waitUntil { viewModel.linkCopy.value !in listOf(LinkCopy.None, LinkCopy.Working) }
        return viewModel
    }

    private fun viewModel() = HomeViewModel(
        app,
        SavedStateHandle(),
        realmeOtaSource = RealmeOtaSource({ awaitCancellation() }),
        danielspringerSource = emptyDanielspringer(),
        getSnapshot = { FIND_X9_EU },
        appIsVisible = appIsVisible,
        downloads = { MutableStateFlow(emptyMap()) },
        linkProbe = FirmwareUrlProbe(OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            val answered = redirectTo?.let { chain.request().newBuilder().url(it).build() } ?: chain.request()
            Response.Builder().request(answered).protocol(Protocol.HTTP_1_1).message("").body("x".toResponseBody())
                .also { serve(it) }.build()
        }.build()),
    )

    private fun build(link: String) = build(FirmwareSource.Direct(link), checkedLink = link)

    private fun build(source: FirmwareSource, checkedLink: String) =
        BackendOutcome.Success("CPH2797_17.0.2.300(EX01)", source, checkedLink, OFFERED_SIZE, OFFERED_MD5)

    private fun waitUntil(isSo: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000
        while (!isSo()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            check(System.nanoTime() < deadline) { "Waited in vain" }
            Thread.sleep(5)
        }
    }
}

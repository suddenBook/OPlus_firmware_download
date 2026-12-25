package com.desmond.ofd.ui.screens

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import com.desmond.ofd.R
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.device.Brand
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemProperties
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1000dp")
class HomeScreenTest {
    @get:Rule val compose = createComposeRule()
    private val app: Application = RuntimeEnvironment.getApplication()

    @Test fun a_running_check_can_be_cancelled_and_started_again() {
        val vm = HomeViewModel(
            app,
            SavedStateHandle(),
            realmeOtaSource = RealmeOtaSource({ awaitCancellation() }),
            danielspringerSource = emptyDanielspringer(),
            getSnapshot = { FIND_X9_EU },
            appIsVisible = flowOf(true),
        )
        compose.setContent { MaterialTheme { HomeScreen(vm = vm) } }
        compose.onAllNodesWithText(text(R.string.cancel)).assertCountEquals(0)

        repeat(2) {
            compose.onNodeWithText(text(R.string.check_for_firmware)).performClick()
            compose.onNodeWithText(text(R.string.checking)).assertIsNotEnabled()
            compose.onNodeWithText(text(R.string.cancel)).performClick()
            compose.onNodeWithText(text(R.string.check_for_firmware)).assertIsEnabled()
            compose.onAllNodesWithText(text(R.string.cancel)).assertCountEquals(0)
        }
    }

    @Test fun a_screen_reader_is_told_how_a_check_and_a_copy_ended() {
        val spoken = speech()
        val vm = HomeViewModel(
            app,
            SavedStateHandle(),
            realmeOtaSource = oppoWith("CPH2797_17.0.1.200(EX01)"),
            danielspringerSource = emptyDanielspringer(),
            getSnapshot = { FIND_X9_EU },
            appIsVisible = flowOf(true),
            linkProbe = unreachableLinks(),
        )
        compose.setContent { MaterialTheme { HomeScreen(vm = vm) } }
        compose.onNodeWithText(text(R.string.check_for_firmware)).performClick()
        val ending = "Latest firmware 17.0.1.200(EX01) ${text(R.string.already_installed)}"
        waitUntil { ending in spoken() }

        compose.onNodeWithText(text(R.string.copy_url)).performScrollTo().performClick()
        waitUntil { spoken().any { text(R.string.backend_error_offline) in it } }
    }

    @Test fun a_screen_reader_is_told_that_a_check_failed() {
        val spoken = speech()
        var phone = FIND_X9_EU.copy(regionMark = null, nvId = null)
        val vm = HomeViewModel(app, SavedStateHandle(), getSnapshot = { phone }, appIsVisible = flowOf(true))
        compose.setContent { MaterialTheme { HomeScreen(vm = vm) } }
        compose.onNodeWithText(text(R.string.check_for_firmware)).performClick()
        waitUntil { text(R.string.couldnt_check) in spoken() }

        phone = FIND_X9_EU.copy(brand = Brand.Other, otaVersion = null)
        compose.onNodeWithText(text(R.string.check_for_firmware)).performClick()
        waitUntil { spoken().any { text(R.string.unsupported_device) in it } }
    }

    @Test fun the_device_card_says_what_cannot_be_read() {
        ShadowSystemProperties.override("ro.build.display.id", "")
        val vm = HomeViewModel(app, SavedStateHandle())
        compose.setContent { MaterialTheme { HomeScreen(vm = vm) } }
        compose.onNodeWithText("Installed: unknown").assertExists()
        compose.onNodeWithText("Region: unknown").assertExists()
    }

    @Test fun the_device_card_names_the_installed_version_and_the_region() {
        ShadowSystemProperties.override("ro.build.display.id", "CPH2797_17.0.1.200(EX01)")
        ShadowSystemProperties.override("ro.vendor.oplus.regionmark", "EUEX")
        val vm = HomeViewModel(app, SavedStateHandle())
        compose.setContent { MaterialTheme { HomeScreen(vm = vm) } }
        compose.onNodeWithText("Installed: 17.0.1.200(EX01)").assertExists()
        compose.onNodeWithText("Region: EU").assertExists()
    }

    @Test fun north_america_is_not_shown_as_not_available() {
        ShadowSystemProperties.override("ro.vendor.oplus.regionmark", "US")
        ShadowSystemProperties.override("ro.build.oplus_nv_id", "10100001")
        val vm = HomeViewModel(app, SavedStateHandle())
        compose.setContent { MaterialTheme { HomeScreen(vm = vm) } }
        compose.onNodeWithText("Region: North America").assertExists()
    }

    /** Turns a screen reader on. Returns what it has been given to say about cards that appeared. */
    private fun speech(): () -> List<String> {
        val manager = shadowOf(app.getSystemService(AccessibilityManager::class.java))
        manager.setEnabled(true)
        manager.setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        return {
            manager.sentAccessibilityEvents
                .filter { it.contentChangeTypes == AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED }
                .map { it.text.joinToString(" ") }
        }
    }

    /** Announcements are made after a pause, for which the clock of the main thread has to move. */
    private fun waitUntil(isSo: () -> Boolean) = compose.waitUntil(10_000) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        isSo()
    }

    private fun text(id: Int, vararg args: Any) = app.getString(id, *args)
}

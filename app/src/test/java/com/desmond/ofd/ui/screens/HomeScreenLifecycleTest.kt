package com.desmond.ofd.ui.screens

import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.startup.InitializationProvider
import androidx.test.core.app.ActivityScenario
import com.desmond.ofd.backend.realmeota.RealmeOtaSource
import com.desmond.ofd.device.toDiagnostics
import com.desmond.ofd.diag.CheckDiagnostics
import com.desmond.ofd.firmware.FirmwareSource
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** The home screen in an activity that Android stops, starts and recreates. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeScreenLifecycleTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private var questions = 0

    @Test fun a_rotation_leaves_a_check_alone_and_leaving_the_app_does_not() {
        // On a phone this runs at the start of the app. It lets the app notice when it leaves the screen.
        Robolectric.setupContentProvider(InitializationProvider::class.java)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { viewModel(it).checkAuto() }
            settle()
            assertEquals(1, questions)

            scenario.recreate()
            settle()
            assertEquals("after a rotation", 1, questions)

            // For example behind a dialog of the system, or next to another app.
            scenario.moveToState(Lifecycle.State.STARTED)
            settle()
            scenario.moveToState(Lifecycle.State.RESUMED)
            settle()
            assertEquals("after losing the focus", 1, questions)

            scenario.moveToState(Lifecycle.State.CREATED)
            settle()
            scenario.moveToState(Lifecycle.State.RESUMED)
            settle()
            assertEquals("after the return to the app", 2, questions)
        }
    }

    @Test fun the_app_saves_the_chosen_build_with_the_activity() {
        val choice = PendingDownload(
            BackendOutcome.Success("CPH2797_17.0.2.300(EX01)", FirmwareSource.Gate(OFFERED_LINK), OFFERED_LINK, OFFERED_SIZE, OFFERED_MD5),
            "firmware.zip",
            CheckDiagnostics(device = FIND_X9_EU.toDiagnostics(), backends = emptyList(), winner = "realme-ota"),
        )
        val before = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        assertTrue(ViewModelProvider(before.get(), HomeViewModel.Factory)[HomeViewModel::class.java].beginPicking(choice))
        val saved = Bundle()
        before.pause().stop().saveInstanceState(saved).destroy()

        val after = Robolectric.buildActivity(ComponentActivity::class.java).create(saved).get()
        assertEquals(choice, ViewModelProvider(after, HomeViewModel.Factory)[HomeViewModel::class.java].endPicking())
    }

    private fun viewModel(activity: ComponentActivity): HomeViewModel = ViewModelProvider(
        activity,
        viewModelFactory {
            initializer {
                HomeViewModel(
                    app,
                    createSavedStateHandle(),
                    realmeOtaSource = RealmeOtaSource({ questions++; awaitCancellation() }),
                    danielspringerSource = emptyDanielspringer(),
                    getSnapshot = { FIND_X9_EU },
                )
            }
        },
    )[HomeViewModel::class.java]

    private fun settle() = repeat(200) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        Thread.sleep(1)
    }
}

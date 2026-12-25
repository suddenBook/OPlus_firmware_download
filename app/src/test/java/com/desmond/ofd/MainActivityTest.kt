package com.desmond.ofd

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.desmond.ofd.download.DownloadCoordinator
import com.desmond.ofd.download.DownloadNotifications
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w400dp-h1000dp")
class MainActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @After fun tearDown() = DownloadCoordinator.replaceWith(null)

    @Test fun a_tap_on_the_notification_leads_to_the_downloads_once() {
        val app = RuntimeEnvironment.getApplication()
        val tap = shadowOf(DownloadNotifications.build(app, emptyList()).contentIntent).savedIntent
        val activity = Robolectric.buildActivity(MainActivity::class.java, tap).setup()
        val downloads = compose.onNodeWithText(app.getString(R.string.no_active_downloads))
        val home = compose.onNodeWithText(app.getString(R.string.check_for_firmware))
        downloads.assertIsDisplayed()

        // The activity still has that intent when it is created anew, but the user has gone elsewhere.
        compose.onNodeWithText(app.getString(R.string.nav_home)).performClick()
        home.assertIsDisplayed()
        activity.recreate()
        home.assertIsDisplayed()

        activity.newIntent(tap)
        downloads.assertIsDisplayed()
        activity.close()
    }

    @Test fun a_tap_reaches_an_activity_that_was_removed_from_memory() {
        val app = RuntimeEnvironment.getApplication()
        val before = Robolectric.buildActivity(MainActivity::class.java).setup()
        compose.onNodeWithText(app.getString(R.string.check_for_firmware)).assertIsDisplayed()
        val saved = Bundle()
        before.pause().stop().saveInstanceState(saved).destroy()

        // Android hands over the new intent before the screen has been drawn for the first time.
        val tap = shadowOf(DownloadNotifications.build(app, emptyList()).contentIntent).savedIntent
        val after = Robolectric.buildActivity(MainActivity::class.java)
            .create(saved).start().restoreInstanceState(saved).newIntent(tap).resume().visible()
        compose.onNodeWithText(app.getString(R.string.no_active_downloads)).assertIsDisplayed()
        after.close()
    }

    @Test fun the_notification_uses_the_window_that_is_there_or_the_one_that_the_launcher_will_use() {
        val app = RuntimeEnvironment.getApplication()
        val tap = shadowOf(DownloadNotifications.build(app, emptyList()).contentIntent).savedIntent
        // Android compares the intents, and opens another window for one that differs.
        assertTrue(tap.filterEquals(app.packageManager.getLaunchIntentForPackage(app.packageName)))
        val handedOver = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        assertEquals("an open window gets the intent", handedOver, tap.flags and handedOver)
    }

    @Test fun a_start_from_the_launcher_leads_home() {
        val app = RuntimeEnvironment.getApplication()
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        compose.onNodeWithText(app.getString(R.string.check_for_firmware)).assertIsDisplayed()
        activity.close()
    }

    @Test fun deletes_what_older_versions_stored_and_nothing_reads_any_more() {
        val app = RuntimeEnvironment.getApplication()
        val stored = listOf("ofd_mirror", "ofd_danielspringer").map { name ->
            assertTrue(app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().putString("id", "4f8a1c92").commit())
            File(app.dataDir, "shared_prefs/$name.xml").also { assertTrue(it.exists()) }
        }

        Robolectric.buildActivity(MainActivity::class.java).create()

        for (file in stored) assertFalse(file.name, file.exists())
    }
}

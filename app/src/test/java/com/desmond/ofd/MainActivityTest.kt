package com.desmond.ofd

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MainActivityTest {

    @Test fun deletes_the_random_id_that_older_versions_stored() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(app.getSharedPreferences("ofd_mirror", Context.MODE_PRIVATE).edit().putString("id", "4f8a1c92").commit())
        val stored = File(app.dataDir, "shared_prefs/ofd_mirror.xml")
        assertTrue(stored.exists())

        Robolectric.buildActivity(MainActivity::class.java).create()

        assertFalse(stored.exists())
    }
}

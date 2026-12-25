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

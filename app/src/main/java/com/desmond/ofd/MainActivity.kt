package com.desmond.ofd

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.desmond.ofd.download.DownloadNotifications
import com.desmond.ofd.ui.AppRoot
import com.desmond.ofd.ui.theme.OPlusTheme

class MainActivity : ComponentActivity() {
    /** The user has tapped the notification of the downloads, and has not got there yet. */
    private var showDownloads by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // An activity that is created anew still has the intent of its first start.
        if (savedInstanceState == null) showDownloads = DownloadNotifications.isTap(intent)
        // An update can leave these behind, and nothing reads them.
        for (name in listOf("ofd_mirror", "ofd_danielspringer")) deleteSharedPreferences(name)
        setContent {
            OPlusTheme {
                AppRoot(showDownloads, onDownloadsShown = { showDownloads = false })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (DownloadNotifications.isTap(intent)) showDownloads = true
    }
}

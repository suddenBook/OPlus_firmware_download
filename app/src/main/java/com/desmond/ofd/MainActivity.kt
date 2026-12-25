package com.desmond.ofd

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.desmond.ofd.ui.AppRoot
import com.desmond.ofd.ui.theme.OPlusTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Holds a random id that nothing uses. An update or a restored backup can bring it along.
        deleteSharedPreferences("ofd_mirror")
        setContent {
            OPlusTheme {
                AppRoot()
            }
        }
    }
}

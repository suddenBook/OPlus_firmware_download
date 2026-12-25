package com.desmond.ofd.ui

import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Keeps texts and buttons from stretching across the window of a tablet. For the content of a
 * scrolling area and not for the area itself, so that it can be scrolled from everywhere.
 */
fun Modifier.readableWidth(): Modifier = wrapContentWidth().widthIn(max = 640.dp)

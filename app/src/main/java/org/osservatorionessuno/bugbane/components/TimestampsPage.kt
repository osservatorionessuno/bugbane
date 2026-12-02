package org.osservatorionessuno.bugbane.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.bugbane.timestamp.TimestampPrefs

/**
 * Analyst onboarding: which proof kinds to collect per acquisition. Every kind is proposed on
 * a real device and nothing on an emulator; Continue saves the switches as shown.
 */
@Composable
fun TimestampsPage(onContinue: () -> Unit) {
    val context = LocalContext.current
    val chosen = remember { mutableStateMapOf<String, Boolean>().apply { TIMESTAMP_KINDS.forEach { put(it, TimestampPrefs.suggestedForAnalyst(it)) } } }
    SlideshowPageContent(
        page = SlideshowPageData(
            title = stringResource(R.string.slideshow_timestamps_title),
            description = stringResource(R.string.slideshow_timestamps_description),
            icon = Icons.Filled.Schedule,
            buttonText = stringResource(R.string.slideshow_button_continue),
        ),
        onClickContinue = {
            TIMESTAMP_KINDS.forEach { TimestampPrefs.setWanted(context, it, chosen[it] == true) }
            onContinue()
        },
        middle = {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                TIMESTAMP_KINDS.forEach { kind -> TimestampKindRow(kind, chosen[kind] == true) { chosen[kind] = it } }
            }
        },
    )
}

package org.osservatorionessuno.bugbane.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.bugbane.timestamp.AcquisitionTimestamper

/** One proof kind with its title, a line on what it is, and a switch. */
@Composable
fun TimestampKindRow(kind: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val (title, desc) = when (kind) {
        "webpki" -> R.string.settings_timestamps_webpki to R.string.settings_timestamps_webpki_desc
        "eidas" -> R.string.settings_timestamps_eidas to R.string.settings_timestamps_eidas_desc
        else -> R.string.settings_timestamps_ots to R.string.settings_timestamps_ots_desc
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = stringResource(title), style = MaterialTheme.typography.bodyLarge)
            Text(
                text = stringResource(desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** The kinds in display order, for callers building a list of rows. */
val TIMESTAMP_KINDS: List<String> get() = AcquisitionTimestamper.KINDS

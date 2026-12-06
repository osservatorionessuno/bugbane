package org.osservatorionessuno.bugbane.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.bugbane.timestamp.AcquisitionTimestamper
import org.osservatorionessuno.bugbane.timestamp.EvidencePrefs
import org.osservatorionessuno.bugbane.timestamp.KeyAttestation

/** One proof kind: title, one line on what it proves and whether it goes online, a switch; tapping the text unfolds the details. */
@Composable
fun EvidenceKindRow(kind: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val (title, proves, details) = when (kind) {
        "webpki" -> Triple(R.string.settings_seal_webpki, R.string.settings_seal_webpki_proves, R.string.settings_seal_webpki_details)
        "eidas" -> Triple(R.string.settings_seal_eidas, R.string.settings_seal_eidas_proves, R.string.settings_seal_eidas_details)
        KeyAttestation.KIND -> Triple(R.string.settings_seal_attestation, R.string.settings_seal_attestation_proves, R.string.settings_seal_attestation_details)
        else -> Triple(R.string.settings_seal_ots, R.string.settings_seal_ots_proves, R.string.settings_seal_ots_details)
    }
    var expanded by remember { mutableStateOf(false) }
    val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    // Top-aligned so the switch stays by the title when the details unfold.
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(modifier = Modifier.weight(1f).padding(end = 16.dp).clickable { expanded = !expanded }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = stringResource(title), style = MaterialTheme.typography.bodyLarge)
                Icon(if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = dim, modifier = Modifier.size(20.dp))
            }
            Text(text = stringResource(proves), style = MaterialTheme.typography.bodySmall, color = dim)
            if (expanded) Text(text = stringResource(details), style = MaterialTheme.typography.bodySmall, color = dim, modifier = Modifier.padding(top = 4.dp))
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** Under the rows: what the online kinds disclose, and the link to the documentation. */
@Composable
fun EvidenceSealFooter() {
    val uriHandler = LocalUriHandler.current
    val url = stringResource(R.string.settings_seal_docs_url)
    Text(
        text = stringResource(R.string.settings_seal_online_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        modifier = Modifier.padding(top = 8.dp),
    )
    Text(
        text = stringResource(R.string.settings_seal_docs_link),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp).clickable { uriHandler.openUri(url) },
    )
}

/**
 * Under the attestation switch: what this phone's attestation says about it (the key is
 * generated on first use), and for analysts a warning when that state weakens both the
 * protection of the data on the phone and the credibility of its evidence.
 */
@Composable
fun AttestationState(analyst: Boolean) {
    val context = LocalContext.current
    var state by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    LaunchedEffect(Unit) {
        // Emulators have no attestation; the probe is skipped so CI stays deterministic.
        val info = if (EvidencePrefs.emulator) null else withContext(Dispatchers.IO) { KeyAttestation.deviceState() }
        val identity = if (analyst && info != null) withContext(Dispatchers.IO) { KeyAttestation.identityFingerprint() } else null
        state = if (info == null) context.getString(R.string.acquisition_seal_attestation_unavailable) to listOf(context.getString(R.string.settings_seal_warning_unavailable)) else {
            val level = context.getString(when (info.securityLevel) { 2 -> R.string.acquisition_seal_strongbox; 1 -> R.string.acquisition_seal_tee; else -> R.string.acquisition_seal_software })
            val boot = context.getString(when (info.bootState) { 0 -> R.string.acquisition_seal_boot_verified; 1 -> R.string.acquisition_seal_boot_selfsigned; 2 -> R.string.acquisition_seal_boot_unverified; 3 -> R.string.acquisition_seal_boot_failed; else -> R.string.acquisition_seal_boot_unknown })
            val lock = context.getString(if (info.locked == true) R.string.acquisition_seal_locked else R.string.acquisition_seal_unlocked)
            val patch = info.osPatchLevel?.let { "%d-%02d".format(it / 100, it % 100) } ?: "?"
            val parts = listOfNotNull(level, context.getString(R.string.acquisition_seal_boot, boot), context.getString(R.string.acquisition_seal_bootloader, lock),
                context.getString(R.string.acquisition_seal_patch, patch), identity?.let { context.getString(R.string.acquisition_seal_key, it.take(16)) })
            context.getString(R.string.settings_seal_attestation_state, parts.joinToString(", ")) to listOfNotNull(
                context.getString(R.string.settings_seal_warning_software).takeIf { info.securityLevel == 0 },
                context.getString(R.string.settings_seal_warning_unlocked).takeIf { info.locked != true },
                context.getString(R.string.settings_seal_warning_boot, boot).takeIf { info.bootState != 0 },
            )
        }
    }
    val (summary, reasons) = state ?: return
    Text(
        text = summary,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        modifier = Modifier.padding(start = 16.dp, bottom = 8.dp),
    )
    if (analyst && reasons.isNotEmpty()) Text(
        text = stringResource(R.string.settings_seal_warning, reasons.joinToString(", ")),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(bottom = 8.dp),
    )
}

/** The kinds in display order, for callers building a list of rows. */
val EVIDENCE_KINDS: List<String> get() = AcquisitionTimestamper.KINDS

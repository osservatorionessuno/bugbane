package org.osservatorionessuno.bugbane.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.bugbane.utils.AcquisitionProgressTracker
import org.osservatorionessuno.qf.crypto.AcquisitionIdentityVault
import java.io.File

/**
 * Shown while the acquisition identity is the legacy X25519 one (see
 * [AcquisitionIdentityVault.migrateToPostQuantum]). Creates the new identity and
 * re-wraps every acquisition to it. A passphrase tier is asked the acquisition
 * password; a biometric tier prompts through the system dialog.
 */
@Composable
fun PostQuantumMigrationDialog(onDone: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val needsPassword = remember { AcquisitionIdentityVault.pendingMigrationTier(context)?.usesPassphrase == true }
    var password by remember { mutableStateOf("") }
    var wrongPassword by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    // A running acquisition encrypts to the legacy key until it finishes.
    val acquiring by AcquisitionProgressTracker.running.collectAsStateWithLifecycle()

    fun start() {
        running = true
        failed = false
        scope.launch {
            try {
                val acquisitions = File(context.filesDir, "acquisitions")
                val ok = if (needsPassword) {
                    AcquisitionIdentityVault.withPasswordBytes(password) {
                        AcquisitionIdentityVault.migrateToPostQuantum(context, it, acquisitions)
                    }
                } else {
                    AcquisitionIdentityVault.migrateToPostQuantum(context, null, acquisitions)
                }
                if (ok) onDone() else wrongPassword = true
            } catch (_: AcquisitionIdentityVault.UserAuthenticationException) {
                // The system prompt was dismissed; the dialog stays up.
            } catch (_: Exception) {
                failed = true
            } finally {
                running = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text(stringResource(R.string.acquisition_pq_migration_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.acquisition_pq_migration_message))
                if (needsPassword) {
                    PasswordField(
                        value = password,
                        onValueChange = { password = it; wrongPassword = false },
                        label = stringResource(R.string.acquisition_password_label),
                        error = if (wrongPassword) stringResource(R.string.acquisition_unlock_password_wrong) else null,
                        enabled = !running,
                    )
                }
                if (running) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.acquisition_pq_migration_running), style = MaterialTheme.typography.bodySmall)
                }
                if (failed) {
                    Text(stringResource(R.string.acquisition_pq_migration_failed), color = MaterialTheme.colorScheme.error)
                }
                if (acquiring) {
                    Text(stringResource(R.string.acquisition_pq_migration_wait_acquisition), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::start, enabled = !running && !acquiring && (!needsPassword || password.isNotEmpty())) {
                Text(stringResource(R.string.acquisition_pq_migration_upgrade))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !running) {
                Text(stringResource(R.string.acquisition_pq_migration_later))
            }
        },
    )
}

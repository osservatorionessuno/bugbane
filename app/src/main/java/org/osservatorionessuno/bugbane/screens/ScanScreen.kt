package org.osservatorionessuno.bugbane.screens

import android.app.Application
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.bugbane.ui.theme.logoRes
import org.osservatorionessuno.bugbane.utils.ConfigurationManager
import org.osservatorionessuno.bugbane.SlideshowActivity
import org.osservatorionessuno.bugbane.AcquisitionActivity
import org.osservatorionessuno.bugbane.RemoteScanActivity
import org.osservatorionessuno.bugbane.components.LayeredProgressIndicator
import org.osservatorionessuno.bugbane.components.AcquisitionIdentityLostDialog
import org.osservatorionessuno.bugbane.components.PostQuantumMigrationDialog
import org.osservatorionessuno.bugbane.utils.AcquisitionRecovery
import org.osservatorionessuno.qf.crypto.AcquisitionIdentityVault
import org.osservatorionessuno.bugbane.INTENT_EXIT_BACKPRESS
import org.osservatorionessuno.cadb.AdbState
import org.osservatorionessuno.bugbane.utils.HotspotManager
import org.osservatorionessuno.qf.DeviceInfo
import org.osservatorionessuno.qf.storage.AcquisitionTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.osservatorionessuno.bugbane.utils.AcquisitionProgressTracker
import org.osservatorionessuno.bugbane.utils.AcquisitionProgressTracker.ModuleScanStatus
import org.osservatorionessuno.bugbane.utils.AppState
import org.osservatorionessuno.bugbane.utils.ViewModelFactory
import org.osservatorionessuno.bugbane.utils.Utils
import java.io.File

internal fun formatModuleDisplayName(name: String): String =
    name.split('_')
        .joinToString(" ") { word ->
            word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }

@Composable
private fun ScanModuleCard(
    name: String,
    status: ModuleScanStatus,
    bytes: Long,
    step: String?,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = formatModuleDisplayName(name),
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                    )
                    if (status != ModuleScanStatus.Waiting && status != ModuleScanStatus.Skipped) {
                        Text(
                            text = " ${Utils.formatBytes(bytes)}",
                            style = MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic),
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                }
                if (status == ModuleScanStatus.Running && step != null) {
                    Text(
                        text = step,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ModuleStatusIcon(status)
        }
    }
}

@Composable
private fun ModuleStatusIcon(status: ModuleScanStatus) {
    when (status) {
        ModuleScanStatus.Completed -> Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(22.dp),
        )
        ModuleScanStatus.Running -> CircularProgressIndicator(
            modifier = Modifier.size(22.dp),
            strokeWidth = 2.dp,
        )
        ModuleScanStatus.Error -> Icon(
            imageVector = Icons.Default.Close,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(22.dp),
        )
        ModuleScanStatus.Skipped -> Icon(
            imageVector = Icons.Default.Remove,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
            modifier = Modifier.size(22.dp),
        )
        ModuleScanStatus.Waiting -> Spacer(modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun ScanModuleList(
    modules: List<AcquisitionProgressTracker.ModuleProgress>,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val runningIndex = modules.indexOfFirst { it.status == ModuleScanStatus.Running }

    // Follow the running module, unless the user is scrolling.
    LaunchedEffect(runningIndex) {
        if (runningIndex >= 0 && !listState.isScrollInProgress) {
            listState.animateScrollToItem(runningIndex)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        items(modules, key = { it.name }) { module ->
            ScanModuleCard(
                name = module.name,
                status = module.status,
                bytes = module.bytes,
                step = module.step,
            )
        }
    }
}

@Composable
fun ScanScreen() {
    val context = LocalContext.current

    val application = LocalContext.current.applicationContext as Application
    val viewModel = remember { ViewModelFactory.get(application) }

    val appState = viewModel.configurationState.collectAsStateWithLifecycle()
    val isAnalyst = viewModel.appManager.appProgress.collectAsStateWithLifecycle().value.isAnalyst
    val adbManager = viewModel.adbManager
    val adbState = adbManager.adbState.collectAsStateWithLifecycle()
    val remoteDevice = adbManager.remoteDevice.collectAsStateWithLifecycle()
    // Analyst with another device connected: confirm it here before acquiring.
    val remoteConnected = isAnalyst && remoteDevice.value != null && adbState.value == AdbState.ConnectedIdle
    val scope = rememberCoroutineScope()

    // Progress lives in an application-scoped tracker so it survives this
    // screen (or the whole activity) being recreated mid-acquisition.
    val modules = AcquisitionProgressTracker.modules.collectAsStateWithLifecycle()
    val completedModules = AcquisitionProgressTracker.completedModules.collectAsStateWithLifecycle()
    val totalModules = AcquisitionProgressTracker.totalModules.collectAsStateWithLifecycle()
    val pendingAcquisition = AcquisitionProgressTracker.pendingAcquisition.collectAsStateWithLifecycle()
    val failedModules = AcquisitionProgressTracker.failedModules.collectAsStateWithLifecycle()
    val skippedForSpace = AcquisitionProgressTracker.skippedForSpace.collectAsStateWithLifecycle()
    val showDisableDialog = AcquisitionProgressTracker.showDisableReminder.collectAsStateWithLifecycle()

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isScanning = adbState.value == AdbState.ConnectedAcquiring || adbState.value == AdbState.Cancelling
    val failed = failedModules.value
    val skipped = skippedForSpace.value
    val showProgressUi = isScanning || failed != null || skipped != null

    // Set when the acquisition key was destroyed by a screen-lock removal: a new
    // acquisition would encrypt to a dead public key and be unreadable, so block it
    // and offer recovery instead.
    var identityLost by remember { mutableStateOf(false) }
    // Per acquisition, never remembered: an analyst decides it for each case.
    var copyAllApks by remember { mutableStateOf(false) }

    fun startAcquisition() {
        if (AcquisitionIdentityVault.isIdentityInvalidatedByLockRemoval(context)) {
            identityLost = true
            return
        }
        if (isAnalyst && !remoteConnected) {
            context.startActivity(Intent(context, RemoteScanActivity::class.java))
        } else {
            AcquisitionProgressTracker.start(context, adbManager, File(context.filesDir, "acquisitions"), copyAllApks)
        }
    }

    if (identityLost) {
        AcquisitionIdentityLostDialog(
            onReset = { AcquisitionRecovery.begin(context) },
            onDismiss = { identityLost = false },
        )
    }

    // A legacy X25519 identity gets the upgrade dialog on every launch until it has run.
    var pqMigration by remember { mutableStateOf(AcquisitionIdentityVault.needsPostQuantumMigration(context)) }
    if (pqMigration) {
        PostQuantumMigrationDialog(onDone = { pqMigration = false }, onDismiss = { pqMigration = false })
    }

    // Navigate to a freshly finished acquisition. This also fires when the
    // screen is recreated (or the app is reopened from the completion
    // notification) while a finished acquisition is still pending.
    // Failed modules never set pendingAcquisition, so this path is skipped.
    LaunchedEffect(pendingAcquisition.value) {
        val pending = pendingAcquisition.value ?: return@LaunchedEffect
        AcquisitionProgressTracker.consumePendingAcquisition(context)
        val intent = Intent(context, AcquisitionActivity::class.java).apply {
            putExtra(AcquisitionActivity.EXTRA_PATH, pending.absolutePath)
        }
        context.startActivity(intent)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(8.dp)
    ) {
        if (showProgressUi) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (isLandscape) {
                    Row(modifier = Modifier.weight(1f)) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.Center
                        ) {
                            LayeredProgressIndicator(
                                totalModules = totalModules.value,
                                completedModules = completedModules.value,
                                size = 128.dp,
                                strokeWidth = 8.dp
                            )
                        }
                        ScanModuleList(
                            modules = modules.value,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .padding(16.dp),
                        )
                    }
                } else {
                    Column(modifier = Modifier.weight(1f)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            LayeredProgressIndicator(
                                totalModules = totalModules.value,
                                completedModules = completedModules.value,
                                size = 96.dp,
                                strokeWidth = 8.dp
                            )
                        }
                        ScanModuleList(
                            modules = modules.value,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp),
                        )
                    }
                }

                if (failed != null) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        ),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.scan_acquisition_failed_message,
                                    failed.joinToString(", ") { formatModuleDisplayName(it) },
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(vertical = 16.dp),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            IconButton(
                                onClick = { AcquisitionProgressTracker.dismissFailedModules() }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = stringResource(R.string.scan_disable_dialog_close_button),
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                    Button(
                        onClick = {
                            AcquisitionProgressTracker.dismissFailedModules()
                            startAcquisition()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.scan_acquisition_failed_rescan),
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        )
                    }
                } else if (skipped != null) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        ),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                    ) {
                        Text(
                            text = stringResource(
                                R.string.scan_acquisition_low_space_message,
                                skipped.joinToString(", ") { formatModuleDisplayName(it) },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Button(
                        onClick = { AcquisitionProgressTracker.dismissSkippedForSpace() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.scan_acquisition_low_space_dismiss),
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        )
                    }
                } else {
                    Button(
                        onClick = {
                            if (adbState.value != AdbState.Cancelling) {
                                adbManager.cancelQuickForensics()
                            }
                        },
                        enabled = adbState.value != AdbState.Cancelling,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error
                        ),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (adbState.value == AdbState.Cancelling) {
                                stringResource(R.string.scan_cancelling_button)
                            } else {
                                stringResource(R.string.scan_cancel_button)
                            },
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier.fillMaxSize()
            ) {
                // Welcome content in the center
                if (remoteConnected) {
                    ConnectedDeviceCard(
                        device = remoteDevice.value!!,
                        transport = adbManager.transport,
                        copyAllApks = copyAllApks,
                        onCopyAllApksChange = { copyAllApks = it },
                        onDisconnect = {
                            scope.launch(Dispatchers.IO) { adbManager.disconnect(); HotspotManager.stop() }
                        },
                        modifier = Modifier.align(Alignment.Center),
                    )
                } else if (isLandscape) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Image(
                            painter = painterResource(id = logoRes()),
                            contentDescription = stringResource(R.string.app_name),
                            modifier = Modifier.size(160.dp),
                            alpha = 0.4f
                        )
                        Spacer(modifier = Modifier.width(24.dp))
                        Column(modifier = Modifier.fillMaxWidth(0.5f)) {
                            Text(
                                text = stringResource(if (isAnalyst) R.string.scan_analyst_welcome_title else R.string.scan_welcome_title),
                                style = MaterialTheme.typography.headlineMedium,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 16.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(if (isAnalyst) R.string.scan_analyst_welcome_description else R.string.scan_welcome_description),
                                style = MaterialTheme.typography.bodyLarge,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                modifier = Modifier.padding(horizontal = 16.dp)
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Image(
                            painter = painterResource(id = logoRes()),
                            contentDescription = stringResource(R.string.app_name),
                            modifier = Modifier.size(160.dp),
                            alpha = 0.4f
                        )
                        Spacer(modifier = Modifier.height(24.dp))
                        Text(
                            text = stringResource(if (isAnalyst) R.string.scan_analyst_welcome_title else R.string.scan_welcome_title),
                            style = MaterialTheme.typography.headlineMedium,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(if (isAnalyst) R.string.scan_analyst_welcome_description else R.string.scan_welcome_description),
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                    }
                }

                // Disable Development Tools Dialog (this device's)
                if (showDisableDialog.value && !isAnalyst) {
                    Card(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(8.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(R.string.scan_disable_dialog_title),
                                modifier = Modifier.weight(1f)
                            )

                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Button(
                                    onClick = {
                                        ConfigurationManager.openDeveloperOptions(context)
                                        AcquisitionProgressTracker.dismissDisableReminder()
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error
                                    )
                                ) {
                                    Text(stringResource(R.string.scan_disable_dialog_button))
                                }

                                IconButton(
                                    onClick = { AcquisitionProgressTracker.dismissDisableReminder() }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.scan_disable_dialog_close_button),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
                
                // Scan Button fixed at the bottom
                Button(
                    onClick = {
                        when (appState.value) {
                            AppState.AdbConnected, AppState.AnalystReady -> {
                                startAcquisition()
                            }
                            AppState.AdbConnecting, AppState.TryAutoConnect -> {
                                // No-op and button is disabled below
                            }
                            else -> {
                                // Restart the slideshow, but leave the option to return to this activity
                                val intent = Intent(context, SlideshowActivity::class.java)
                                intent.putExtra(INTENT_EXIT_BACKPRESS, false)
                                context.startActivity(intent)
                                return@Button
                            }
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                    enabled = (appState.value !in arrayOf(AppState.AdbScanning, AppState.TryAutoConnect, AppState.AdbConnecting)),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = when (appState.value) {
                            AppState.AdbScanning, AppState.AdbConnecting, AppState.TryAutoConnect -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                            AppState.AdbConnected, AppState.AnalystReady -> MaterialTheme.colorScheme.secondary
                            else ->
                                MaterialTheme.colorScheme.error.copy(alpha = 0.9f)
                        }
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = when (appState.value) {
                            AppState.AdbScanning -> stringResource(R.string.home_scanning_button)
                            AppState.AdbConnected -> stringResource(R.string.home_scan_button)
                            AppState.AnalystReady -> stringResource(if (remoteConnected) R.string.home_scan_button else R.string.home_scan_device_button)
                            AppState.TryAutoConnect, AppState.AdbConnecting -> stringResource(R.string.button_working_adb_pairing)
                            else
                                -> stringResource(R.string.home_permissions_button)
                        },
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = FontWeight.Medium
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectedDeviceCard(
    device: DeviceInfo,
    transport: AcquisitionTransport,
    copyAllApks: Boolean,
    onCopyAllApksChange: (Boolean) -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val via = when (transport.type) {
        AcquisitionTransport.USB -> stringResource(R.string.acquisition_transport_usb)
        AcquisitionTransport.WIFI_DIRECT -> stringResource(R.string.acquisition_transport_wifi, transport.hotspotSsid ?: "?")
        AcquisitionTransport.WIFI_HOTSPOT -> stringResource(R.string.acquisition_transport_hotspot, transport.hotspotSsid ?: "?")
        else -> stringResource(R.string.acquisition_transport_local)
    }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(R.string.remote_connected_title), style = MaterialTheme.typography.headlineSmall)
            Text(
                device.label ?: stringResource(R.string.remote_connected_unknown_device),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(stringResource(R.string.acquisition_details_transport, via), style = MaterialTheme.typography.bodyLarge)
            device.androidVersion?.let { Text(stringResource(R.string.remote_connected_android, it), style = MaterialTheme.typography.bodyLarge) }
            device.securityPatch?.let { Text(stringResource(R.string.remote_connected_patch, it), style = MaterialTheme.typography.bodyLarge) }
            device.serial?.let { Text(stringResource(R.string.remote_connected_serial, it), style = MaterialTheme.typography.bodyLarge) }
            device.imei.takeIf { it.isNotEmpty() }?.let {
                Text(stringResource(R.string.remote_connected_imei, it.joinToString(", ")), style = MaterialTheme.typography.bodyLarge)
            }
            device.androidId?.let { Text(stringResource(R.string.remote_connected_android_id, it), style = MaterialTheme.typography.bodyLarge) }
            var advanced by remember { mutableStateOf(copyAllApks) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { advanced = !advanced }
                    .padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.scan_advanced_options), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Icon(if (advanced) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, contentDescription = null)
            }
            if (advanced) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.scan_copy_all_apks), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.scan_copy_all_apks_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                    Switch(checked = copyAllApks, onCheckedChange = onCopyAllApksChange)
                }
            }
            Text(
                stringResource(R.string.remote_connected_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                modifier = Modifier.padding(top = 8.dp),
            )
            TextButton(onClick = onDisconnect, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.remote_disconnect_button))
            }
        }
    }
}

package org.osservatorionessuno.bugbane.utils

import android.app.Activity
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
import android.content.Intent.FLAG_ACTIVITY_NEW_TASK
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.osservatorionessuno.bugbane.MainActivity
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.bugbane.security.AdbExposureNotifier
import org.osservatorionessuno.bugbane.security.DeviceVulnerabilityChecker
import org.osservatorionessuno.bugbane.workers.DeveloperOptionsWorker
import org.osservatorionessuno.cadb.AdbManager
import org.osservatorionessuno.cadb.AdbPairingService
import org.osservatorionessuno.cadb.AdbState
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

private const val TAG = "ConfigurationViewModel"

/** ViewModel that holds and emits AppState and manages transitions between states.
 * States are not inherently ordered or aware of their position; ordering is managed
 * via ConfigurationViewModel::getState() and ConfigurationViewModel::onChangeStateRequest()
 * defines transition ("next") behaviour for each state.
 *
 * State-checking is done by manager classes and should happen async (coroutine) when possible.
 * These managers implement listeners and must be registered and de-registered on cleanup.
 *
 * A single ConfigurationViewModel instance is used and is scoped to the application's
 * lifecycle (all Context references are to Application Context).
 */
@OptIn(ExperimentalAtomicApi::class)
class ConfigurationViewModel private constructor(
    val appContext: Context,
    val adbManager: AdbManager,
    val appManager: SlideshowManager = SlideshowManager,
    val wifiConnectivityMonitor: WifiConnectivityMonitor = WifiConnectivityMonitor,
    val configurationManager: ConfigurationManager = ConfigurationManager,
) : ViewModel() {

    // There Can Be Only One (see factory below)
    companion object {
        fun create(application: Application): ConfigurationViewModel {
            val appContext = application.applicationContext
            ConfigurationManager.initialize(appContext)
            SlideshowManager.initialize(appContext)
            WifiConnectivityMonitor.initialize(appContext)
            HotspotManager.initialize(appContext)
            return ConfigurationViewModel(
                appContext,
                AdbManager(appContext)
            )
        }
    }

    // UI listeners collect AppState
    private val _configurationState = MutableStateFlow<AppState>(AppState.NeedWelcomeScreen)
    val configurationState: StateFlow<AppState> = _configurationState.asStateFlow()
    
    private val autoConnectAttempts = AtomicInt(0)
    private val _MAX_AUTOCONNECT_ATTEMPTS = 2

    private val isBetaBuild = appContext.packageName.contains("beta", ignoreCase = true)

    init {
        observeCombinedState()
        observeAppState()
    }

    // Kotlin complained about combining Flow<Boolean> with Flow<Any?>,
    // so use a wrapper class for all the boolean values, and then combine
    // SettingsState, AppPogress, AdbState
    data class SettingsState(
        val notificationsEnabled: Boolean,
        val developerOptionsEnabled: Boolean,
        val wirelessDebuggingEnabled: Boolean,
        val wifiConnected: Boolean,
        val debuggingRestricted: Boolean,
    )

    /**
     * Merge all the stateflow objects and recalculate using checkState()
     * when one of our components posts an update, then (synchronously)
     * emit new AppState.
     */
    private fun observeCombinedState() {
        viewModelScope.launch {
            val settingsFlow = combine(configurationManager.notificationsEnabled,
                configurationManager.developerOptionsEnabled,
                configurationManager.wirelessDebuggingEnabled,
                wifiConnectivityMonitor.wifiState,
                configurationManager.debuggingRestricted,
            ) { notifications, devOpts, wirelessDebug, wifiConnected, restricted ->
                SettingsState(notifications, devOpts, wirelessDebug, wifiConnected, restricted) }

            combine(settingsFlow, adbManager.adbState, appManager.appProgress) { settings, adbState, appProgress ->
                if (adbState == AdbState.RequisitesMissing) {
                    // AdbPairingRequiredException, there's no point in autoconnecting til we fix it
                    autoConnectAttempts.store(_MAX_AUTOCONNECT_ATTEMPTS)
                }

                // Surface (or clear) the "wireless debugging is on and this device
                // is unpatched" warning as the relevant state changes.
                AdbExposureNotifier.update(
                    appContext,
                    vulnerable = DeviceVulnerabilityChecker.isAtRisk(appContext),
                    wirelessDebuggingOn = settings.wirelessDebuggingEnabled,
                    acquiring = adbState == AdbState.ConnectedAcquiring || adbState == AdbState.Cancelling,
                    onboardingComplete = appProgress.hasCompletedOnboarding,
                )

                checkState(
                    settings.notificationsEnabled,
                    settings.developerOptionsEnabled,
                    settings.wirelessDebuggingEnabled,
                    settings.wifiConnected,
                    settings.debuggingRestricted,
                    adbState,
                    appProgress)
            }.distinctUntilChanged()
                .collect { newState ->
                    Log.d(TAG, "New appState $newState")
                    _configurationState.value = newState
                }
        }
    }

    /**
     * Determine the AppState - all requisites/state logic enforced here.
     *
     * If a user has completed the welcome screen, is connected to wifi and has an
     * active adb wireless debugging connection, skip the other checks.
     * If a user has previously connected to ADB, try to reconnect (autoconnect)
     * as long as the pre-requisites are met. Otherwise, they will need pairing flow again.
     *
     * Check only: don't introduce side-effects here.
     */
    private fun checkState(
        notificationsEnabled: Boolean,
        developerOptionsEnabled: Boolean,
        wirelessDebuggingEnabled: Boolean,
        isConnectedToWifi: Boolean,
        debuggingRestricted: Boolean,
        adbState: AdbState,
        appProgress: SlideshowManager.AppProgress,
    ): AppState {
        // TODO: This can be defined in the manifest if it's just about API level
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return AppState.DeviceUnsupported
        // The restriction can leave DEVELOPMENT_SETTINGS_ENABLED at 1, so check it first.
        if (debuggingRestricted) return AppState.DebuggingRestricted
        if (!appProgress.hasSeenWelcomeScreen) return AppState.NeedWelcomeScreen
        // The order of these checks defines the onboarding order.
        if (appProgress.role == null) return AppState.NeedRole
        if (appProgress.isAnalyst && !appProgress.hasChosenEvidenceSeal) return AppState.NeedEvidenceSeal
        // Beta builds gate onboarding on a "use at your own risk" warning, once.
        if (isBetaBuild && !appProgress.hasAckedBetaWarning) return AppState.NeedBetaWarning
        // Warn devices still exposed to the wireless-ADB bypass (CVE-2026-0073),
        // once, until acknowledged. Not for analysts: this device's adbd stays off.
        if (!appProgress.isAnalyst && DeviceVulnerabilityChecker.isAtRisk(appContext) && !appProgress.hasAckedAdbWarning) {
            return AppState.NeedAdbVulnerabilityWarning
        }
        // Notifications carry this device's pairing code; analysts don't pair it.
        if (!notificationsEnabled && !appProgress.isAnalyst) return AppState.NeedNotificationPermission
        // On devices that use the fingerprint gate, lock the acquisition key to the
        // device now (one prompt). Devices without it defer the password to after
        // the first acquisition, so this passes for them. Analysts need both factors.
        if (!appProgress.hasAcquisitionProtection) return AppState.NeedAcquisitionProtection
        // Analysts connect to other devices from RemoteScanActivity.
        if (appProgress.isAnalyst) {
            return if (appProgress.hasCompletedOnboarding) AppState.AnalystReady else AppState.AdbConnectedFinishOnboarding
        }

        // We require adb_wifi_enabled (Wireless Debugging), not Settings.Global.ADB_ENABLED
        // (USB Debugging). Those are independent settings; wireless ADB does not depend on
        // USB Debugging being on, including on Android 15+. An earlier check on ADB_ENABLED
        // for API 35+ was removed for that reason.
        if (wirelessDebuggingEnabled) {
            if (adbState == AdbState.ConnectedIdle && !appProgress.hasCompletedOnboarding) return AppState.AdbConnectedFinishOnboarding
            if (adbState == AdbState.ConnectedIdle) return AppState.AdbConnected
            if (adbState == AdbState.ConnectedAcquiring) return AppState.AdbScanning
            if (adbState == AdbState.Connecting) return AppState.AdbConnecting

            if (appProgress.hasCompletedOnboarding && autoConnectAttempts.load() < _MAX_AUTOCONNECT_ATTEMPTS) return AppState.TryAutoConnect
            // Wireless debugging is on, but our preconditions weren't met.
            // Maybe we failed autoconnect, or maybe we're connecting for the first time and need to pair first.
            Log.i(TAG, "checkState: wirelessDebug true, adbState $adbState, hasTriedAutoconnect=${autoConnectAttempts.load()}")
        }

        // We need to go through some part of the pairing flow
        if (!isConnectedToWifi) return AppState.NeedWifi
        if (!developerOptionsEnabled) return AppState.NeedDeveloperOptions
        if (!wirelessDebuggingEnabled && !appProgress.hasCompletedOnboarding) return AppState.NeedWirelessDebuggingAndPair

        if (!wirelessDebuggingEnabled) {
            // Wireless adb is off, but we've connected before. Enable wireless adb. Then autoconnect will be attempted.
            Log.d(TAG, "Wireless adb is disabled, but we have previously connected successfully.")
            return AppState.NeedWirelessDebugging
        }

        // We don't have a past connection, but nothing else is wrong. We can try autoconnect.
        if (autoConnectAttempts.load() < _MAX_AUTOCONNECT_ATTEMPTS && adbState != AdbState.RequisitesMissing) return AppState.TryAutoConnect

        // We did not want to get here. That means no other conditions were met and autoconnect failed once.
        Log.w(TAG, "checkState: default to re-pairing and debug connection logic.")
        Log.d(TAG, "adbState=$adbState, notifications=$notificationsEnabled, wifi=$isConnectedToWifi, devOpts=$developerOptionsEnabled, has past adb connection=${appProgress.hasCompletedOnboarding}, tried autoconnect=${autoConnectAttempts.load()}")
        return AppState.NeedWirelessDebuggingAndPair
    }

    /**
     * Observe AppState and manage automatic state transitions here.
     */
    private fun observeAppState() {
        viewModelScope.launch {
            configurationState.collect { appState ->

                if (appState == AppState.TryAutoConnect && autoConnectAttempts.fetchAndAdd(1) < _MAX_AUTOCONNECT_ATTEMPTS) {
                    Log.d(TAG, "Auto-connect to ADB (attempt ${autoConnectAttempts.load()} / $_MAX_AUTOCONNECT_ATTEMPTS)")
                    adbManager.autoConnect()
                } else if (appState !in arrayOf(
                        AppState.AdbConnecting,
                        AppState.TryAutoConnect,
                        AppState.NeedWirelessDebugging,
                    )
                ) {
                    Log.d(TAG, "State $appState, reset autoconnection attempts to 0")
                    autoConnectAttempts.store(0)
                }
            }
        }
    }

    fun onChangeStateRequest(currentState: AppState, activity: Context) {
        Log.d(TAG, "onChangeRequest from $currentState")
        when (currentState) {
            AppState.DeviceUnsupported -> {
                (appContext as? Activity)?.finishAffinity()
            }

            AppState.DebuggingRestricted -> {
                // System dialog naming the admin that set the restriction.
                appContext.getSystemService(DevicePolicyManager::class.java)
                    ?.createAdminSupportIntent(UserManager.DISALLOW_DEBUGGING_FEATURES)
                    ?.let {
                        it.addFlags(FLAG_ACTIVITY_NEW_TASK)
                        runCatching { appContext.startActivity(it) }
                            .onFailure { e -> Log.w(TAG, "No activity for admin support intent", e) }
                    }
            }

            AppState.NeedWelcomeScreen -> {
                appManager.setHasSeenWelcomeScreen()
            }

            AppState.NeedRole -> {
                // RolePage records the choice itself.
            }

            AppState.NeedEvidenceSeal -> {
                // EvidenceSealPage saved the switches; this only marks the slide as answered.
                appManager.setChosenEvidenceSeal()
            }

            AppState.NeedAdbVulnerabilityWarning -> {
                // The warning page renders in the slideshow; "Continue" acknowledges it.
                appManager.setAckedAdbWarning()
            }

            AppState.NeedBetaWarning -> {
                appManager.setAckedBetaWarning()
            }

            AppState.NeedAcquisitionProtection -> {
                // Setup happens inside AcquisitionProtectionPage (it needs an
                // Activity for the biometric prompt) and refreshes progress itself.
            }

            AppState.NeedWifi,
            AppState.NeedNotificationPermission,
            AppState.NeedDeveloperOptions -> {
                if (currentState == AppState.NeedDeveloperOptions) {
                    AdbPairingService.notifyGuidance(
                        appContext,
                        appContext.getString(R.string.notification_guide_developer_title),
                        appContext.getString(R.string.notification_guide_developer_text),
                    )
                    // Turns the card into "done" while the user is still in Settings. It
                    // reads the setting, which Android 17+ redacts to 0, so it can never
                    // fire there; the manual confirmation on the slide covers that case.
                    if (Build.VERSION.SDK_INT < 37) DeveloperOptionsWorker.enqueue(appContext)
                }
                getIntentForAppState(currentState)?.let { startSettings(it, activity) }
            }

            AppState.NeedWirelessDebuggingAndPair -> {

                getIntentForAppState(currentState)?.let { startSettings(it, activity) }
                adbManager.startAdbPairingService()
            }
            AppState.NeedWirelessDebugging -> {

                // Just open settings, don't launch a new pairing service.
                // Once wireless debugging is re-enabled the state will be updated and autoconnect will be attempted
                getIntentForAppState(currentState)?.let { startSettings(it, activity) }
            }
            AppState.AdbConnectedFinishOnboarding -> {
                appManager.markHomepageAsSeen()
            }

            else -> {
                Log.w(TAG, "$currentState not handled by onChangeStateRequest")
            }
        }
    }


    /** Inside the wizard's task, so Back and the background returns land on the wizard. */
    private fun startSettings(intent: Intent, activity: Context) {
        runCatching { activity.startActivity(intent.addFlags(FLAG_ACTIVITY_CLEAR_TOP)) }
            .onFailure { e -> Log.w(TAG, "No activity for onboarding settings intent", e) }
    }

    private fun getIntentForAppState(state: AppState): Intent? {
        return when (state) {
            AppState.NeedWifi -> Intent(Settings.ACTION_WIFI_SETTINGS)

            AppState.NeedNotificationPermission -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
            }

            AppState.NeedDeveloperOptions -> developerOptionsIntent()

            AppState.NeedWirelessDebuggingAndPair, AppState.NeedWirelessDebugging -> wirelessDebuggingIntent()

            AppState.AdbConnectedFinishOnboarding -> Intent(appContext, MainActivity::class.java).apply {
                addFlags(FLAG_ACTIVITY_CLEAR_TOP)
            }

            else -> null
        }
    }

    private fun wirelessDebuggingIntent(): Intent {
        val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
        val EXTRA_SHOW_FRAGMENT_ARGUMENTS = ":settings:show_fragment_args"

        return Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(EXTRA_FRAGMENT_ARG_KEY, "toggle_adb_wireless")
            putExtra(EXTRA_SHOW_FRAGMENT_ARGUMENTS, Bundle().apply {
                putString(EXTRA_FRAGMENT_ARG_KEY, "toggle_adb_wireless")
            })
        }
    }

    /**
     * Opens the screen with the row that enables Developer options and highlights it. Stock
     * Android shows Build number on About phone; One UI nests it under Software information,
     * and HyperOS counts taps on its OS version card instead (keys from the OEM Settings apks).
     */
    private fun developerOptionsIntent(): Intent {
        val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
        val EXTRA_SHOW_FRAGMENT_ARGUMENTS = ":settings:show_fragment_args"

        val samsungSoftwareInfo = Intent().setClassName("com.android.settings", "com.android.settings.Settings\$FirmwareVersionActivity")
        val (intent, row) = when {
            Build.MANUFACTURER.equals("samsung", ignoreCase = true) &&
                samsungSoftwareInfo.resolveActivity(appContext.packageManager) != null -> samsungSoftwareInfo to "os_build_number"
            Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS) to "version_name_card_view"
            else -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS) to "build_number"
        }
        return intent.apply {
            putExtra(EXTRA_FRAGMENT_ARG_KEY, row)
            putExtra(EXTRA_SHOW_FRAGMENT_ARGUMENTS, Bundle().apply { putString(EXTRA_FRAGMENT_ARG_KEY, row) })
        }
    }

    fun refreshState() {
        viewModelScope.launch {
            adbManager.checkState()
            appManager.checkState()
            wifiConnectivityMonitor.checkCurrentWifiConnected()
            configurationManager.checkAll()
        }
    }



    override fun onCleared() {
        super.onCleared()
        wifiConnectivityMonitor.cleanup()
        adbManager.cleanup()
        configurationManager.cleanup()
        appManager.cleanup()
    }
}


// Enforce singleton pattern with viewModel:
// - We genuinely want to sync AppState across varying activities
// - We don't want multiple instances of adbManager
// - We hold applicationContext and avoid holding ui references that could cause memory leaks
object ViewModelFactory {

    @Volatile
    private var instance: ConfigurationViewModel? = null

    fun get(application: Application): ConfigurationViewModel {
        return instance ?: synchronized(this) {
            instance ?: ConfigurationViewModel.create(application).also { instance = it }
        }
    }
}

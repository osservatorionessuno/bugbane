package org.osservatorionessuno.bugbane.ios

import android.content.Context
import android.hardware.usb.UsbDevice
import androidx.annotation.WorkerThread
import org.osservatorionessuno.libidevice.lockdown.LockdownClient
import org.osservatorionessuno.libidevice.lockdown.LockdownException
import org.osservatorionessuno.libidevice.plist.Plist
import org.osservatorionessuno.libidevice.services.Afc
import org.osservatorionessuno.libidevice.usbmux.UsbMux
import org.osservatorionessuno.qf.DeviceInfo
import java.io.Closeable
import java.util.UUID

/** An iPhone paired over USB: the lockdown session the acquisition starts its services from. */
class IosDevice private constructor(
    private val mux: UsbMux,
    /** The session the acquisition's services start from. */
    val lockdown: LockdownClient,
    /** Everything lockdownd reports about the device (what `ideviceinfo` prints). */
    val values: Map<String, Any?>,
) : Closeable {
    val info = DeviceInfo(
        manufacturer = "Apple",
        model = values["ProductType"] as? String,
        serial = values["SerialNumber"] as? String,
        imei = listOfNotNull(values["InternationalMobileEquipmentIdentity"] as? String),
        iosVersion = values["ProductVersion"] as? String ?: "unknown",
    )

    val udid: String? = values["UniqueDeviceID"] as? String

    val connected: Boolean get() = !mux.dead

    /** Whether the owner set a backup password (encrypted backups). */
    fun willEncrypt(): Boolean =
        runCatching { lockdown.getValue("com.apple.mobile.backup", "WillEncrypt") as? Boolean }.getOrNull() ?: false

    fun valuesPlist(): ByteArray = Plist.toXml(values)

    /** The crash reports directory, where a sysdiagnose lands. */
    fun crashReports(): Afc = Afc.crashReports(lockdown)

    override fun close() {
        runCatching { lockdown.close() }
        mux.close()
    }

    companion object {
        // Time for the owner to unlock the iPhone, tap Trust and enter the passcode.
        private const val TRUST_TIMEOUT_MS = 120_000L
        private const val TRUST_POLL_MS = 1_000L
        private val TRUST_PENDING = setOf("PairingDialogResponsePending", "PasswordProtected")

        /**
         * Pairs with a fresh host identity (the iPhone shows its Trust dialog; [onTrustPending] is called while
         * it waits for the owner) and starts a session. The record is not kept: each connection pairs anew.
         */
        @WorkerThread
        fun connect(context: Context, device: UsbDevice, onTrustPending: () -> Unit): IosDevice {
            val mux = IosUsb.open(context, device)
            try {
                val lockdown = LockdownClient(mux, "Bugbane")
                var record = lockdown.newPairRecord(UUID.randomUUID().toString().uppercase())
                val deadline = System.currentTimeMillis() + TRUST_TIMEOUT_MS
                while (true) {
                    try {
                        record = lockdown.pair(record)
                        break
                    } catch (e: LockdownException) {
                        // Locked, or the dialog is up: same record again until the owner answers.
                        if (e.error !in TRUST_PENDING || System.currentTimeMillis() > deadline) throw e
                        onTrustPending()
                        Thread.sleep(TRUST_POLL_MS)
                    }
                }
                lockdown.startSession(record)
                @Suppress("UNCHECKED_CAST")
                val values = lockdown.getValue() as? Map<String, Any?> ?: emptyMap()
                return IosDevice(mux, lockdown, values)
            } catch (t: Throwable) {
                mux.close()
                throw t
            }
        }
    }
}

package org.osservatorionessuno.qf.modules

import android.content.Context
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.bugbane.ios.IosDevice
import org.osservatorionessuno.cadb.AdbConnectionManager
import org.osservatorionessuno.libidevice.plist.Plist
import org.osservatorionessuno.libidevice.services.DirectoryBackupStore
import org.osservatorionessuno.libidevice.services.MobileBackup2
import org.osservatorionessuno.libidevice.services.MobileBackup2Exception
import org.osservatorionessuno.libidevice.services.SyncLock
import org.osservatorionessuno.qf.AcquisitionLog
import org.osservatorionessuno.qf.AcquisitionLog.Companion.describe
import org.osservatorionessuno.qf.Module
import org.osservatorionessuno.qf.storage.ACQUISITION_FREE_SPACE_RESERVE_BYTES
import org.osservatorionessuno.qf.storage.ArtifactSink
import org.osservatorionessuno.qf.storage.availableAcquisitionBytes
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.Date

/**
 * iPhone: an iTunes backup into backup/<udid>/, what `mvt-ios check-backup` reads. The device drives the
 * protocol against a scratch directory (it reads back, moves and removes files), which is then streamed into
 * the acquisition. Encrypted backups hold more (Safari history, health, keychain), so when the owner has no
 * backup password one is generated for the run, confirmed by the passcode on the iPhone, and removed again
 * after; it is kept in backup/password.txt. An owner's own password stays theirs: the analyst must ask for it.
 */
class Backup(private val device: IosDevice) : Module {
    override val name: String = "backup"

    override fun run(
        context: Context,
        manager: AdbConnectionManager,
        writer: ArtifactSink,
        progress: ((Long) -> Unit)?,
        log: AcquisitionLog,
    ) {
        val udid = device.udid ?: throw IllegalStateException("The iPhone did not report its UDID")
        val scratch = File(context.cacheDir, "ios-backup").apply { deleteRecursively(); mkdirs() }
        try {
            // The tree is written twice while the archive is built: offer the device half the room.
            val store = object : DirectoryBackupStore(scratch) {
                override fun freeSpace() = ((availableAcquisitionBytes(scratch) - ACQUISITION_FREE_SPACE_RESERVE_BYTES) / 2).coerceAtLeast(0)
            }
            store.write("$udid/Info.plist").use { it.write(Plist.toXml(infoPlist(udid))) }
            var password: String? = null
            SyncLock.acquire(device.lockdown).use {
                MobileBackup2(device.lockdown, store).use { mb ->
                    if (device.willEncrypt()) {
                        log.info("Backup encryption is on with the owner's password; the backup needs it to be read")
                    } else {
                        password = ByteArray(24).also(SecureRandom()::nextBytes).let(Base64.getUrlEncoder().withoutPadding()::encodeToString)
                        log.step(R.string.step_backup_enable_encryption)
                        try {
                            mb.changePassword(udid, null, password)
                            log.info("Backup encryption enabled for this acquisition")
                        } catch (e: MobileBackup2Exception) {
                            log.warning("Could not enable backup encryption, backing up unencrypted: ${e.describe()}")
                            password = null
                        }
                    }
                    log.step(R.string.step_backup_running)
                    try {
                        mb.backup(udid) { percent ->
                            progress?.invoke(0L)   // a cancel probe
                            log.show(R.string.step_backup_progress, percent.toInt())
                        }
                    } finally {
                        password?.let { pw ->
                            log.step(R.string.step_backup_disable_encryption)
                            try {
                                mb.changePassword(udid, pw, null)
                                log.info("Backup encryption turned off again")
                            } catch (e: Exception) {
                                log.error("Backup encryption is still on with the password in backup/password.txt: ${e.describe()}")
                            }
                        }
                    }
                }
            }
            password?.let { pw -> writer.useArtifact("backup/password.txt") { it.write("$pw\n".toByteArray()) } }
            val root = File(scratch, udid)
            for (file in root.walkTopDown().filter { it.isFile }) {
                val relative = file.relativeTo(scratch).path
                log.show(R.string.step_copying_file, relative)
                writer.useArtifact("backup/$relative", file.lastModified()) { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
                progress?.invoke(file.length())
                file.delete()
            }
        } finally {
            scratch.deleteRecursively()
        }
    }

    /** The Info.plist iTunes writes next to a backup, from what lockdownd reports; readers treat it as optional. */
    private fun infoPlist(udid: String): Map<String, Any?> {
        val v = device.values
        return linkedMapOf<String, Any?>(
            "Build Version" to v["BuildVersion"], "Device Name" to v["DeviceName"], "Display Name" to v["DeviceName"],
            "GUID" to udid, "ICCID" to v["IntegratedCircuitCardIdentity"], "IMEI" to v["InternationalMobileEquipmentIdentity"],
            "Last Backup Date" to Date(), "Product Type" to v["ProductType"], "Product Version" to v["ProductVersion"],
            "Serial Number" to v["SerialNumber"], "Target Identifier" to udid, "Target Type" to "Device",
            "Unique Identifier" to udid.uppercase(), "iTunes Version" to "10.0.1",
        ).filterValues { it != null }
    }
}

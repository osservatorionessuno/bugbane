package org.osservatorionessuno.qf.modules

import android.content.Context
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.bugbane.ios.IosDevice
import org.osservatorionessuno.cadb.AdbConnectionManager
import org.osservatorionessuno.libidevice.services.Afc
import org.osservatorionessuno.libidevice.services.AfcException
import org.osservatorionessuno.qf.AcquisitionLog
import org.osservatorionessuno.qf.Module
import org.osservatorionessuno.qf.storage.ArtifactSink
import java.io.IOException

/**
 * iPhone: copies the sysdiagnose archives already on the device into sysdiagnose/, then asks the owner to
 * trigger a new one (the button chord) and copies it once the device has finished writing it. Nothing is
 * removed from the device. What `mvt-ios check-sysdiagnose` reads.
 */
class Sysdiagnose(private val device: IosDevice) : Module {
    override val name: String = "sysdiagnose"

    override fun run(
        context: Context,
        manager: AdbConnectionManager,
        writer: ArtifactSink,
        progress: ((Long) -> Unit)?,
        log: AcquisitionLog,
    ) {
        device.crashReports().use { afc ->
            val before = archives(afc)
            log.info("Sysdiagnose archives already on the device: ${before.ifEmpty { listOf("none") }.joinToString()}")
            for (name in before) copy(afc, name, writer, progress, log)

            log.step(R.string.step_sysdiagnose_trigger)
            val deadline = System.currentTimeMillis() + WAIT_MS
            var generating = false
            var fresh: String? = null
            while (fresh == null) {
                // A cancel probe: the callback throws when the user gave up.
                progress?.invoke(0L)
                if (System.currentTimeMillis() > deadline) throw IOException("No new sysdiagnose appeared within ${WAIT_MS / 60_000} minutes")
                Thread.sleep(POLL_MS)
                val entries = afc.list(Afc.SYSDIAGNOSE_DIR)
                if (!generating && entries.any { it.startsWith(IN_PROGRESS) }) {
                    generating = true
                    log.step(R.string.step_sysdiagnose_generating)
                }
                fresh = entries.filter(ARCHIVE::matches).firstOrNull { it !in before }
            }
            log.info("New sysdiagnose: $fresh")
            // The archive gets its final name once written; still, let its size settle before copying.
            var size = afc.info("${Afc.SYSDIAGNOSE_DIR}/$fresh")["st_size"]
            while (true) {
                Thread.sleep(POLL_MS)
                val now = afc.info("${Afc.SYSDIAGNOSE_DIR}/$fresh")["st_size"]
                if (now == size) break
                size = now
            }
            copy(afc, fresh, writer, progress, log)
        }
    }

    private fun archives(afc: Afc): List<String> = try {
        afc.list(Afc.SYSDIAGNOSE_DIR).filter(ARCHIVE::matches)
    } catch (e: AfcException) {
        // The directory only exists once a sysdiagnose was ever taken.
        if (e.code == AFC_NOT_FOUND) emptyList() else throw e
    }

    private fun copy(afc: Afc, name: String, writer: ArtifactSink, progress: ((Long) -> Unit)?, log: AcquisitionLog) {
        val path = "${Afc.SYSDIAGNOSE_DIR}/$name"
        log.step(R.string.step_copying_file, name)
        val modified = afc.info(path)["st_mtime"]?.toLongOrNull()?.div(1_000_000)
        writer.useArtifact("sysdiagnose/$name", modified) { out ->
            afc.read(path, out) { progress?.invoke(it.toLong()) }
        }
    }

    companion object {
        private val ARCHIVE = Regex("""sysdiagnose_.*\.tar\.gz""")
        private const val IN_PROGRESS = "IN_PROGRESS_"
        private const val AFC_NOT_FOUND = 8L
        private const val POLL_MS = 5_000L
        // Older iPhones take ten minutes; leave room for the owner to find the buttons.
        private const val WAIT_MS = 20 * 60_000L
    }
}

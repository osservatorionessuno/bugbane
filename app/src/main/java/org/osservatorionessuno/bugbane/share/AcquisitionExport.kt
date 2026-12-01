package org.osservatorionessuno.bugbane.share

import org.osservatorionessuno.qf.crypto.AgeExporter
import org.osservatorionessuno.qf.crypto.AppendedEntry
import org.osservatorionessuno.qf.storage.ARCHIVE_FILE
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import org.osservatorionessuno.qf.crypto.age.AgeIdentity
import org.osservatorionessuno.qf.crypto.age.ScryptRecipient
import java.io.File
import java.io.OutputStream

/**
 * File name presented for an exported/shared acquisition: `acquisition-<id>.zip.age`,
 * where `<id>` is the first block of the acquisition UUID, so exports of different
 * acquisitions don't overwrite each other. The `.zip.age` suffix reflects the
 * payload: an age file whose plaintext is a ZIP (`age -d … | unzip`).
 */
fun exportFileName(acquisitionDir: File): String =
    "acquisition-${acquisitionDir.name.substringBefore('-')}.zip.age"

/**
 * Passphrase re-wrap of an at-rest acquisition archive, with the timestamp proofs
 * from [TIMESTAMPS_DIR] appended as `timestamps/<file>` entries: rewrites the
 * ~200-byte age header to a scrypt recipient, copies the encrypted payload
 * verbatim up to the ZIP's central directory and re-encrypts only that tail with
 * the proofs added. Shared by the file export ([writeTo] into the SAF
 * destination) and the share provider (streams [writeTo], answers a SIZE query
 * with [size]); both must use the same [proofs] snapshot.
 *
 * Callers supply the unlocked acquisition [AgeIdentity] — obtaining it is what
 * triggers the biometric/passphrase gate (see [AcquisitionIdentityVault]).
 */
object AcquisitionExport {
    // 2^15 scrypt
    private const val SCRYPT_LOG_N = 15

    private fun recipient(passphrase: String) =
        ScryptRecipient(passphrase.toByteArray(), logN = SCRYPT_LOG_N)

    /** The proof files next to the archive right now, in name order. */
    fun proofs(acquisitionDir: File): List<AppendedEntry> =
        File(acquisitionDir, TIMESTAMPS_DIR).listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
            .map { AppendedEntry("$TIMESTAMPS_DIR/${it.name}", it.readBytes(), it.lastModified()) }

    /** Stream the archive in [acquisitionDir] re-wrapped to [passphrase], with [proofs] appended, into [out]. */
    fun writeTo(acquisitionDir: File, identity: AgeIdentity, passphrase: String, out: OutputStream, proofs: List<AppendedEntry> = proofs(acquisitionDir)) {
        AgeExporter.exportAppending(File(acquisitionDir, ARCHIVE_FILE), listOf(identity), recipient(passphrase), proofs, out)
    }

    /** Exact byte length [writeTo] would produce, without copying the payload. */
    fun size(acquisitionDir: File, identity: AgeIdentity, passphrase: String, proofs: List<AppendedEntry>): Long =
        AgeExporter.appendedSize(File(acquisitionDir, ARCHIVE_FILE), listOf(identity), recipient(passphrase), proofs)
}

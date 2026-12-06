package org.osservatorionessuno.bugbane.share

import org.osservatorionessuno.qf.crypto.AgeExporter
import org.osservatorionessuno.qf.crypto.AppendedEntry
import android.util.Log
import org.bouncycastle.util.encoders.Hex
import org.osservatorionessuno.qf.crypto.SeekableArchive
import org.osservatorionessuno.qf.evidence.DigestData
import org.osservatorionessuno.qf.evidence.Evidence
import org.osservatorionessuno.qf.storage.ARCHIVE_FILE
import org.osservatorionessuno.qf.storage.ArtifactHashes
import org.osservatorionessuno.qf.storage.HASHES_FILE
import org.osservatorionessuno.qf.storage.METADATA_FILE
import java.security.MessageDigest
import org.osservatorionessuno.bugbane.timestamp.KeyAttestation
import org.osservatorionessuno.qf.storage.EVIDENCE_DIR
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
 * Export of an at-rest acquisition archive to a passphrase. Without proofs it is the verbatim
 * re-wrap: a new age header for the scrypt recipient, the encrypted payload copied as is. With
 * proofs it is a new age file under a fresh key and nonce whose ZIP holds the archive's entries
 * plus `META-INF/` (see [proofs]). Shared by the file export ([writeTo] into the SAF destination)
 * and the share provider (streams [writeTo], answers a SIZE query with [size]); both must use the
 * same [proofs] snapshot.
 *
 * Callers supply the unlocked acquisition [AgeIdentity] — obtaining it is what triggers the
 * biometric/passphrase gate (see [AcquisitionIdentityVault]).
 */
object AcquisitionExport {
    private const val TAG = "AcquisitionExport"
    // 2^15 scrypt
    private const val SCRYPT_LOG_N = 15

    private fun recipient(passphrase: String) =
        ScryptRecipient(passphrase.toByteArray(), logN = SCRYPT_LOG_N)

    /**
     * What an export carries beyond the archive, ETSI ASiC-E style under `META-INF/`: the sidecar
     * proof files as they are, plus, for every RFC 3161 token, an RFC 4998 evidence record over the
     * archive's data objects and the ASiC manifest naming them. The data objects are read back from
     * the archive, so this needs the unlocked [identity]; a token whose imprint is not this
     * archive's root (an acquisition from before the hash tree) keeps its raw file only.
     */
    fun proofs(acquisitionDir: File, identity: AgeIdentity): List<AppendedEntry> {
        val sidecar = File(acquisitionDir, EVIDENCE_DIR).listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
        if (sidecar.isEmpty()) return emptyList()
        val entries = sidecar.map { AppendedEntry("META-INF/$EVIDENCE_DIR/${it.name}", it.readBytes(), it.lastModified()) }.toMutableList()
        val objects = runCatching { dataObjects(acquisitionDir, identity) }
            .getOrElse { Log.w(TAG, "Archive unreadable, exporting raw proofs only", it); return entries }
        var n = 0
        for (token in sidecar.filter { it.name.endsWith(".tsr") }) {
            val record = runCatching { Evidence.record(objects, token.readBytes()) }
                .getOrElse { Log.w(TAG, "No evidence record for ${token.name}: ${it.message}"); continue }
            n++
            val uri = "META-INF/evidencerecord%03d.ers".format(n)
            entries += AppendedEntry(uri, record, token.lastModified())
            entries += AppendedEntry("META-INF/ASiCEvidenceRecordManifest%03d.xml".format(n), Evidence.manifest(objects, uri), token.lastModified())
        }
        return entries
    }

    /** The commitment's data objects: every manifest entry by its listed digest, the manifest and the index hashed now, and the attestation files when present. */
    private fun dataObjects(acquisitionDir: File, identity: AgeIdentity): List<DigestData> = SeekableArchive(File(acquisitionDir, ARCHIVE_FILE), listOf(identity)).use { z ->
        val manifest = z.open(HASHES_FILE).use { it.readBytes() }
        val objects = ArtifactHashes.parse(String(manifest, Charsets.UTF_8)).map { (path, hex) -> DigestData(path, Hex.decode(hex)) }.toMutableList()
        objects += DigestData(HASHES_FILE, MessageDigest.getInstance("SHA-256").digest(manifest))
        objects += DigestData(METADATA_FILE, z.open(METADATA_FILE).use { MessageDigest.getInstance("SHA-256").digest(it.readBytes()) })
        objects + KeyAttestation.dataObjects(File(acquisitionDir, EVIDENCE_DIR))
    }

    /** Stream the archive in [acquisitionDir] re-wrapped to [passphrase], with [proofs] appended, into [out]. */
    fun writeTo(acquisitionDir: File, identity: AgeIdentity, passphrase: String, out: OutputStream, proofs: List<AppendedEntry> = proofs(acquisitionDir, identity)) {
        AgeExporter.exportAppending(File(acquisitionDir, ARCHIVE_FILE), listOf(identity), recipient(passphrase), proofs, out)
    }

    /** Exact byte length [writeTo] would produce, without copying the payload. */
    fun size(acquisitionDir: File, identity: AgeIdentity, passphrase: String, proofs: List<AppendedEntry>): Long =
        AgeExporter.appendedSize(File(acquisitionDir, ARCHIVE_FILE), listOf(identity), recipient(passphrase), proofs)
}

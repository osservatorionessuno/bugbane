package org.osservatorionessuno.bugbane.share

import org.bouncycastle.tsp.TimeStampResponse
import org.bouncycastle.util.encoders.Hex
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.osservatorionessuno.qf.crypto.AgeZipArchiveWriter
import org.osservatorionessuno.qf.crypto.age.ScryptIdentity
import org.osservatorionessuno.qf.crypto.age.X25519Identity
import org.osservatorionessuno.qf.crypto.SeekableArchive
import org.osservatorionessuno.qf.evidence.DigestData
import org.osservatorionessuno.qf.evidence.Evidence
import org.osservatorionessuno.qf.evidence.FakeCa
import org.osservatorionessuno.qf.evidence.FakeTsa
import java.util.Date
import org.osservatorionessuno.qf.storage.ARCHIVE_FILE
import org.osservatorionessuno.qf.storage.ArtifactHashes
import org.osservatorionessuno.qf.storage.COMMITMENT_FILE
import org.osservatorionessuno.qf.storage.HASHES_FILE
import org.osservatorionessuno.qf.storage.METADATA_FILE
import org.osservatorionessuno.qf.storage.MIMETYPE_FILE
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

class AcquisitionExportTest {
    @TempDir lateinit var dir: File

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)

    /** An at-rest archive laid out like the writer's: mimetype first, artifacts, manifest, index last. */
    private fun archive(id: X25519Identity): List<DigestData> {
        val artifacts = linkedMapOf("getprop.txt" to "ro.product.model=Pixel 7\n".toByteArray(), "dumpsys/a.txt" to ByteArray(70_000) { (it * 7).toByte() })
        val manifest = artifacts.entries.joinToString("") { ArtifactHashes.formatLine(it.key, Hex.toHexString(sha(it.value))) }.toByteArray()
        val index = """{"uuid":"test","status":"complete"}""".toByteArray()
        AgeZipArchiveWriter(FileOutputStream(File(dir, ARCHIVE_FILE)), listOf(id.recipient())).use { w ->
            w.putStoredEntry(MIMETYPE_FILE, Evidence.MIMETYPE.toByteArray())
            artifacts.forEach { (n, b) -> w.putEntry(n).use { it.write(b) } }
            w.putEntry(HASHES_FILE).use { it.write(manifest) }
            w.putEntry(METADATA_FILE).use { it.write(index) }
        }
        return artifacts.map { DigestData(it.key, sha(it.value)) } + DigestData(HASHES_FILE, sha(manifest)) + DigestData(METADATA_FILE, sha(index))
    }

    @Test
    fun `an export carries the raw proofs, an evidence record per token and its ASiC manifest, after the mimetype`() {
        val id = X25519Identity.generate()
        val objects = archive(id)
        val root = Evidence.root(objects)
        val ca = FakeCa()
        val tsa = FakeTsa(ca)
        val sidecar = File(dir, TIMESTAMPS_DIR).apply { mkdirs() }
        File(sidecar, COMMITMENT_FILE).writeText(Hex.toHexString(root))
        val at = Date(System.currentTimeMillis() - 3_600_000L)
        val token = tsa.stamp(root, at)
        File(sidecar, "fake.webpki.tsr").writeBytes(token)
        // Revocation data for the signer, dated after the token: a clean CRL and a good OCSP response.
        File(sidecar, "fake.webpki.L0.crl").writeBytes(ca.crl(Date(at.time + 60_000)))
        File(sidecar, "fake.webpki.L0.ocsp").writeBytes(ca.ocsp(tsa.serial, Date(at.time + 60_000)))
        // A minimal pending OTS proof: header, version, sha256 op, the root, then one pending attestation naming a calendar.
        val uri = "https://alice.btc.calendar.opentimestamps.org".toByteArray()
        val pending = byteArrayOf(0) + "\u0083\u00df\u00e3\u000d\u002e\u00f9\u000c\u008e".toByteArray(Charsets.ISO_8859_1) + byteArrayOf((uri.size + 1).toByte(), uri.size.toByte()) + uri
        File(sidecar, "opentimestamps.ots").writeBytes("\u0000OpenTimestamps\u0000\u0000Proof\u0000\u00bf\u0089\u00e2\u00e8\u0084\u00e8\u0092\u0094\u0001\u0008".toByteArray(Charsets.ISO_8859_1) + root + pending)

        val proofs = AcquisitionExport.proofs(dir, id)
        assertEquals(
            listOf("META-INF/timestamps/$COMMITMENT_FILE", "META-INF/timestamps/fake.webpki.L0.crl", "META-INF/timestamps/fake.webpki.L0.ocsp", "META-INF/timestamps/fake.webpki.tsr", "META-INF/timestamps/opentimestamps.ots", "META-INF/evidencerecord001.ers", "META-INF/ASiCEvidenceRecordManifest001.xml"),
            proofs.map { it.name },
        )
        val record = proofs.first { it.name.endsWith(".ers") }.bytes
        objects.forEach { Evidence.validatePresent(record, it, TimeStampResponse(token).timeStampToken.timeStampInfo.genTime) }
        val manifest = String(proofs.first { it.name.endsWith(".xml") }.bytes)
        objects.forEach { assertTrue(manifest.contains("URI=\"${it.name}\""), it.name) }

        // The whole export decrypts with the passphrase; the container starts with mimetype and ends with the proofs.
        val pass = "pw"
        val exported = ByteArrayOutputStream().also { AcquisitionExport.writeTo(dir, id, pass, it, proofs) }.toByteArray()
        val f = File(dir, "export.zip.age").apply { writeBytes(exported) }
        assertEquals(exported.size.toLong(), AcquisitionExport.size(dir, id, pass, proofs))
        SeekableArchive(f, listOf(ScryptIdentity(pass.toByteArray()))).use { z ->
            val names = z.names().toList()
            assertEquals(MIMETYPE_FILE, names.first())
            assertTrue(names.containsAll(proofs.map { it.name }))
            assertArrayEquals(token, z.open("META-INF/timestamps/fake.webpki.tsr").use { it.readBytes() })
        }
        // For the Python verifier's smoke test.
        File("/tmp/bugbane-export-test.zip.age").writeBytes(exported)
        File("/tmp/bugbane-export-test-ca.pem").writeText(pem(ca.certificate.encoded))
    }

    private fun pem(der: ByteArray) = "-----BEGIN CERTIFICATE-----\n" + java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END CERTIFICATE-----\n"

    @Test
    fun `an export whose signer was revoked before the token still carries everything, for the verifier to judge`() {
        val id = X25519Identity.generate()
        val root = Evidence.root(archive(id))
        val ca = FakeCa()
        val tsa = FakeTsa(ca)
        val sidecar = File(dir, TIMESTAMPS_DIR).apply { mkdirs() }
        File(sidecar, COMMITMENT_FILE).writeText(Hex.toHexString(root))
        val at = Date(System.currentTimeMillis() - 3_600_000L)
        File(sidecar, "fake.webpki.tsr").writeBytes(tsa.stamp(root, at))
        File(sidecar, "fake.webpki.L0.crl").writeBytes(ca.crl(Date(at.time + 60_000), mapOf(tsa.serial to Date(at.time - 60_000))))
        File(sidecar, "fake.webpki.revoked").writeText("marker")
        val exported = ByteArrayOutputStream().also { AcquisitionExport.writeTo(dir, id, "pw", it) }.toByteArray()
        File("/tmp/bugbane-export-test-revoked.zip.age").writeBytes(exported)
        File("/tmp/bugbane-export-test-revoked-ca.pem").writeText(pem(ca.certificate.encoded))
        SeekableArchive(File(dir, "r.age").apply { writeBytes(exported) }, listOf(ScryptIdentity("pw".toByteArray()))).use { z ->
            assertTrue(z.names().containsAll(listOf("META-INF/timestamps/fake.webpki.tsr", "META-INF/timestamps/fake.webpki.L0.crl", "META-INF/timestamps/fake.webpki.revoked", "META-INF/evidencerecord001.ers")))
        }
    }

    @Test
    fun `a token over something other than the root keeps its raw file but gets no record`() {
        val id = X25519Identity.generate()
        archive(id)
        val sidecar = File(dir, TIMESTAMPS_DIR).apply { mkdirs() }
        File(sidecar, COMMITMENT_FILE).writeText(Hex.toHexString(sha("old-style digest".toByteArray())))
        File(sidecar, "fake.webpki.tsr").writeBytes(FakeTsa().stamp(sha("old-style digest".toByteArray())))
        val names = AcquisitionExport.proofs(dir, id).map { it.name }
        assertEquals(listOf("META-INF/timestamps/$COMMITMENT_FILE", "META-INF/timestamps/fake.webpki.tsr"), names)
    }
}

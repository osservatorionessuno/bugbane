package org.osservatorionessuno.qf.crypto

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.osservatorionessuno.qf.crypto.age.AgeFormat
import org.osservatorionessuno.qf.crypto.age.ScryptIdentity
import org.osservatorionessuno.qf.crypto.age.ScryptRecipient
import org.osservatorionessuno.qf.crypto.age.X25519Identity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

class AppendedExportTest {
    private val pass = "correct horse battery staple".toByteArray()
    private val recipient = ScryptRecipient(pass, logN = 10)
    private val extras = listOf(
        AppendedEntry("META-INF/evidence/hashes.csv.sha256", "6af4bb1a".toByteArray(), 1_700_000_000_000L),
        AppendedEntry("META-INF/evidence/digicert.webpki.tsr", ByteArray(6000) { (it * 7).toByte() }, 1_700_000_000_000L),
        AppendedEntry("META-INF/evidence/opentimestamps.ots", ByteArray(300) { it.toByte() }, 1_700_000_000_000L),
    )

    private fun archive(id: X25519Identity, entries: List<Pair<String, ByteArray>>): File = tempAgeFile(
        ByteArrayOutputStream().also { out ->
            AgeZipArchiveWriter(out, listOf(id.recipient())).use { w ->
                entries.forEach { (name, bytes) -> w.putEntry(name).use { it.write(bytes) } }
            }
        }.toByteArray(),
    )

    private fun export(atRest: File, id: X25519Identity, extras: List<AppendedEntry>): ByteArray =
        ByteArrayOutputStream().also { AgeExporter.exportAppending(atRest, listOf(id), recipient, extras, it) }.toByteArray()

    private fun plaintext(exported: ByteArray): ByteArray = readAgeFile(tempAgeFile(exported), listOf(ScryptIdentity(pass)))

    // Through the central directory (what the append rewrites) ...
    private fun viaDirectory(zip: ByteArray): Map<String, ByteArray> {
        val f = File.createTempFile("bugbane-test-", ".zip").also { it.writeBytes(zip); it.deleteOnExit() }
        return ZipFile(f).use { z -> z.entries().asSequence().associate { e -> e.name to z.getInputStream(e).readBytes() } }
    }

    // ... and sequentially through the local headers.
    private fun viaStream(zip: ByteArray): Map<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            var e = z.nextEntry
            while (e != null) { map[e.name] = z.readBytes(); z.closeEntry(); e = z.nextEntry }
        }
        return map
    }

    @Test
    fun `appended entries land in the export, every original byte survives, and the size is exact`() {
        // Different big-entry sizes put the central directory in the first, a middle, or the last chunk,
        // on and off the 64 KiB boundary.
        for (bigSize in listOf(10, 65_536 - 150, 65_536 - 100, 65_536 * 3 + 17, 200_000, 65_536 * 4 - 120)) {
            val id = X25519Identity.generate()
            val originals = listOf(
                "getprop.txt" to "ro.product.model=Pixel 7\n".repeat(100).toByteArray(),
                "dumpsys/big.bin" to ByteArray(bigSize) { ((it * 31) % 251).toByte() },
                "hashes.csv" to "getprop.txt,abc\n".toByteArray(),
            )
            val atRest = archive(id, originals)
            val exported = export(atRest, id, extras)
            assertEquals(exported.size.toLong(), AgeExporter.appendedSize(atRest, listOf(id), recipient, extras), "size for big=$bigSize")
            val zip = plaintext(exported)
            val byDirectory = viaDirectory(zip)
            val sequential = viaStream(zip)
            assertEquals(byDirectory.keys, sequential.keys, "big=$bigSize")
            val expected = originals + extras.map { it.name to it.bytes }
            assertEquals(expected.map { it.first }, sequential.keys.toList(), "order for big=$bigSize")
            expected.forEach { (name, bytes) ->
                assertArrayEquals(bytes, byDirectory[name], "$name via directory, big=$bigSize")
                assertArrayEquals(bytes, sequential[name], "$name sequentially, big=$bigSize")
            }
        }
    }

    @Test
    fun `an export with extras shares no ciphertext with the at-rest file`() {
        val id = X25519Identity.generate()
        val atRest = archive(id, listOf("a" to ByteArray(300_000) { it.toByte() }))
        val atRestBytes = atRest.readBytes()
        val exported = export(atRest, id, extras)
        fun payload(bytes: ByteArray) = bytes.copyOfRange(AgeFormat.parse(ByteArrayInputStream(bytes)).headerBytes.toInt(), bytes.size)
        val a = payload(atRestBytes)
        val b = payload(exported)
        // Fresh nonce, fresh key: not even the first chunk matches.
        assertFalse(a.copyOfRange(0, 16).contentEquals(b.copyOfRange(0, 16)), "payload nonce reused")
        assertFalse(a.copyOfRange(16, 2000).contentEquals(b.copyOfRange(16, 2000)), "first chunk ciphertext reused")
    }

    @Test
    fun `without extras the export is the verbatim re-wrap`() {
        val id = X25519Identity.generate()
        val atRest = archive(id, listOf("a" to ByteArray(100_000) { it.toByte() }))
        val plain = ByteArrayOutputStream().also { atRest.inputStream().use { src -> AgeExporter.export(src, listOf(id), recipient, it) } }.toByteArray()
        val appended = export(atRest, id, emptyList())
        assertArrayEquals(plaintext(plain), plaintext(appended))
        assertEquals(appended.size.toLong(), AgeExporter.appendedSize(atRest, listOf(id), recipient, emptyList()))
    }

    @Test
    fun `a local header beyond 4 GiB gets a ZIP64 extra in its central record`() {
        val e = AppendedEntry("META-INF/evidence/x.tsr", byteArrayOf(1, 2, 3), 1_700_000_000_000L)
        val far = 5L * 1024 * 1024 * 1024
        val rec = ZipTail.centrals(listOf(e), longArrayOf(far))
        fun le32(p: Int) = (0 until 4).sumOf { (rec[p + it].toLong() and 0xFF) shl (8 * it) }
        assertEquals(0xFFFFFFFFL, le32(42), "offset field is the ZIP64 marker")
        assertEquals(12, rec[30].toInt(), "extra field length")
        val extra = 46 + e.name.length
        assertEquals(1, rec[extra].toInt() or (rec[extra + 1].toInt() shl 8), "ZIP64 extra tag")
        assertEquals(far, (0 until 8).sumOf { (rec[extra + 4 + it].toLong() and 0xFF) shl (8 * it) })
        val near = ZipTail.centrals(listOf(e), longArrayOf(1234))
        assertEquals(46 + e.name.length, near.size, "no extra below 4 GiB")
    }

    @Test
    fun `a ZIP64 archive keeps ZIP64 end records`() {
        val id = X25519Identity.generate()
        // java.util.zip switches to ZIP64 end records above 65535 entries.
        val atRest = archive(id, (0 until 70_000).map { "e$it" to ByteArray(0) } + ("last" to "x".toByteArray()))
        val exported = export(atRest, id, extras.take(1))
        assertEquals(exported.size.toLong(), AgeExporter.appendedSize(atRest, listOf(id), recipient, extras.take(1)))
        val byDirectory = viaDirectory(plaintext(exported))
        assertEquals(70_002, byDirectory.size)
        assertArrayEquals("x".toByteArray(), byDirectory["last"])
        assertArrayEquals(extras[0].bytes, byDirectory[extras[0].name])
    }
}

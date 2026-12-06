package org.osservatorionessuno.qf.crypto

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.osservatorionessuno.qf.crypto.age.AgeFormatException
import org.osservatorionessuno.qf.crypto.age.MlKem768X25519Identity
import org.osservatorionessuno.qf.crypto.age.ScryptIdentity
import org.osservatorionessuno.qf.crypto.age.ScryptRecipient
import org.osservatorionessuno.qf.crypto.age.X25519Identity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.osservatorionessuno.qf.crypto.age.AgeIdentity

class EncryptedArchiveTest {

    private fun entries() = listOf(
        Entry("acquisition.json") {
            ByteArrayInputStream("""{"uuid":"demo","streaming_mode":true}""".toByteArray())
        },
        Entry("getprop.txt") {
            ByteArrayInputStream(("ro.product.model=Pixel 7\n".repeat(500)).toByteArray())
        },
        Entry("dumpsys/large.bin") {
            ByteArrayInputStream(ByteArray(5_000_000) { ((it * 31) % 251).toByte() })
        },
    )

    private fun encrypt(id: X25519Identity, entries: List<Entry>): ByteArray =
        ByteArrayOutputStream().also { out ->
            AgeZipArchiveWriter(out, listOf(id.recipient())).use { writer ->
                for (e in entries) {
                    writer.putEntry(e.name, e.modifiedTime).use { sink ->
                        e.open().use { it.copyTo(sink, 64 * 1024) }
                    }
                }
            }
        }.toByteArray()

    private fun readAll(bytes: ByteArray, id: X25519Identity): Map<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        AgeZipArchiveReader.forEachEntry(tempAgeFile(bytes), listOf(id)) { name, _, open ->
            map[name] = open().use { it.readBytes() }
        }
        return map
    }

    private fun decryptZip(bytes: ByteArray, ids: List<AgeIdentity>): Map<String, ByteArray> =
        unzip(readAgeFile(tempAgeFile(bytes), ids))

    private fun unzip(zipBytes: ByteArray): Map<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { z ->
            var e = z.nextEntry
            while (e != null) { map[e.name] = z.readBytes(); z.closeEntry(); e = z.nextEntry }
        }
        return map
    }

    @Test
    fun `streaming acquire then analyze preserves every entry`() {
        val id = X25519Identity.generate()
        val out = readAll(encrypt(id, entries()), id)
        assertEquals(setOf("acquisition.json", "getprop.txt", "dumpsys/large.bin"), out.keys)
        entries().forEach { e -> assertArrayEquals(e.open().readBytes(), out[e.name], e.name) }
    }

    @Test
    fun `at-rest is an age file whose payload is a standard ZIP, with no plaintext`() {
        val id = X25519Identity.generate()
        val atRest = encrypt(id, entries())

        assertEquals("age-encryption.org/v1", String(atRest, 0, 21, Charsets.US_ASCII))
        assertFalse(indexOf(atRest, "ro.product.model=Pixel 7".toByteArray()) >= 0, "plaintext leaked")

        // decrypted payload is a real ZIP that stock tools can read
        val payload = readAgeFile(tempAgeFile(atRest), listOf(id))
        assertEquals(0x50, payload[0].toInt() and 0xFF) // 'P'
        assertEquals(0x4B, payload[1].toInt() and 0xFF) // 'K'
        assertEquals(setOf("acquisition.json", "getprop.txt", "dumpsys/large.bin"), unzip(payload).keys)
    }

    @Test
    fun `compression shrinks compressible data`() {
        val id = X25519Identity.generate()
        val raw = ("I/ActivityManager: state=1 foo=bar\n".repeat(100_000)).toByteArray()
        val atRest = encrypt(id, listOf(Entry("logcat.txt") { ByteArrayInputStream(raw) }))
        assertTrue(atRest.size < raw.size / 5, "expected >5x, got ${raw.size} -> ${atRest.size}")
    }

    @Test
    fun `an incompressible entry next to a compressible one both round-trip and decompress`() {
        val id = X25519Identity.generate()
        val incompressible = ByteArray(2_000_000).also { java.util.Random(42).nextBytes(it) }
        val compressible = "I/ActivityManager: state=1 foo=bar\n".repeat(60_000).toByteArray()

        val atRest = encrypt(id, listOf(
            Entry("bugreport.zip") { ByteArrayInputStream(incompressible) },
            Entry("logcat.txt") { ByteArrayInputStream(compressible) },
        ))

        // The compressible entry still shrinks; the incompressible one must not balloon.
        assertTrue(
            atRest.size < incompressible.size + compressible.size / 5,
            "logcat.txt was not compressed: total ${atRest.size}",
        )

        // Both entries decompress with a stock ZIP reader (the deflate stream is valid).
        val out = unzip(readAgeFile(tempAgeFile(atRest), listOf(id)))
        assertArrayEquals(incompressible, out["bugreport.zip"])
        assertArrayEquals(compressible, out["logcat.txt"])
    }

    @Test
    fun `production export to a passphrase recipient decrypts with the passphrase`() {
        val id = X25519Identity.generate()
        val atRest = encrypt(id, entries())
        val pass = "correct horse battery staple".toByteArray()

        val exportBytes = ByteArrayOutputStream().also {
            AgeExporter.export(ByteArrayInputStream(atRest), listOf(id), ScryptRecipient(pass, logN = 10), it)
        }.toByteArray()

        assertArrayEquals(bodyOf(atRest), bodyOf(exportBytes), "payload copied verbatim")
        val recovered = decryptZip(exportBytes, listOf(ScryptIdentity(pass)))
        entries().forEach { e -> assertArrayEquals(e.open().readBytes(), recovered[e.name], e.name) }
    }

    @Test
    fun `a stripped payload is rejected, not read as an empty archive`() {
        val id = X25519Identity.generate()
        val atRest = encrypt(id, entries())
        // Keep the header + 16-byte payload nonce only — i.e. zero STREAM chunks.
        val payloadStart = atRest.size - bodyOf(atRest).size
        val truncated = atRest.copyOfRange(0, payloadStart + 16)
        assertThrows(AgeFormatException::class.java) {
            readAgeFile(tempAgeFile(truncated), listOf(id))
        }
    }

    @Test
    fun `exportedSize equals the actual exported byte count`() {
        val id = X25519Identity.generate()
        val atRest = encrypt(id, entries())
        val pass = "correct horse battery staple".toByteArray()

        val predicted = AgeExporter.exportedSize(
            ByteArrayInputStream(atRest), listOf(id), ScryptRecipient(pass, logN = 10), atRest.size.toLong(),
        )
        val actual = ByteArrayOutputStream().also {
            AgeExporter.export(ByteArrayInputStream(atRest), listOf(id), ScryptRecipient(pass, logN = 10), it)
        }.size().toLong()

        // The share provider answers OpenableColumns.SIZE from exportedSize before
        // streaming the export; a mismatch silently truncates/pads the shared file.
        assertEquals(actual, predicted)
    }

    @Test
    fun `verbatim age export copies payload and decrypts under recipient key`() {
        val atRestId = X25519Identity.generate()
        val atRest = encrypt(atRestId, entries())

        val recipientId = X25519Identity.generate()
        val exportBytes = ByteArrayOutputStream().also {
            AgeExporter.export(ByteArrayInputStream(atRest), listOf(atRestId), recipientId.recipient(), it)
        }.toByteArray()

        assertArrayEquals(bodyOf(atRest), bodyOf(exportBytes), "payload copied verbatim")
        val recovered = decryptZip(exportBytes, listOf(recipientId))
        entries().forEach { e -> assertArrayEquals(e.open().readBytes(), recovered[e.name], e.name) }

        System.getProperty("bugbane.dumpExport")?.let { dir ->
            File(dir, "bugbane_export.age").writeBytes(exportBytes)
        }
    }

    @Test
    fun `rewrapInPlace moves an archive to the post-quantum recipient, payload untouched`() {
        val old = X25519Identity.generate()
        val pq = MlKem768X25519Identity.generate()
        val file = tempAgeFile(encrypt(old, entries()))
        val payload = bodyOf(file.readBytes())

        assertTrue(AgeExporter.rewrapInPlace(file, listOf(old), pq.recipient()))
        assertArrayEquals(payload, bodyOf(file.readBytes()), "payload copied verbatim")
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())
        assertThrows(AgeFormatException::class.java) { decryptZip(file.readBytes(), listOf(old)) }
        val recovered = decryptZip(file.readBytes(), listOf(pq))
        entries().forEach { e -> assertArrayEquals(e.open().readBytes(), recovered[e.name], e.name) }

        // Already re-wrapped: the old identity opens nothing and the file is left alone.
        val migrated = file.readBytes()
        assertFalse(AgeExporter.rewrapInPlace(file, listOf(old), pq.recipient()))
        assertArrayEquals(migrated, file.readBytes())
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())
    }

    private fun bodyOf(age: ByteArray): ByteArray {
        var idx = 0
        while (idx < age.size) {
            var j = idx
            while (j < age.size && age[j] != '\n'.code.toByte()) j++
            if (String(age, idx, j - idx, Charsets.US_ASCII).startsWith("---")) return age.copyOfRange(j + 1, age.size)
            idx = j + 1
        }
        error("no age footer found")
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}

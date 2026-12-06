package org.osservatorionessuno.qf.crypto.age

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.osservatorionessuno.qf.crypto.FileRandomAccess
import org.osservatorionessuno.qf.crypto.tempAgeFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.InflaterInputStream

class AgeTest {

    // Cover every chunk-boundary case: empty, partial, exactly one chunk, exact
    // multiple of the chunk size, and chunk+partial.
    private val payloads = listOf(
        ByteArray(0),
        "hello age".toByteArray(),
        ByteArray(65536) { (it % 251).toByte() },
        ByteArray(65536 * 2) { (it % 251).toByte() },
        ByteArray(65536 + 100) { ((it * 7) % 251).toByte() },
        ByteArray(200_000) { ((it * 31) % 251).toByte() },
    )

    private fun encrypt(recipients: List<AgeRecipient>, data: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> Age.encryptingStream(recipients, out).use { it.write(data) } }.toByteArray()

    private fun decrypt(bytes: ByteArray, ids: List<AgeIdentity>): ByteArray {
        val access = FileRandomAccess(tempAgeFile(bytes))
        try {
            return AgePayload.open(access, ids).stream().readBytes()
        } finally {
            access.close()
        }
    }

    @Test
    fun `round-trip at every chunk boundary, plus random access`() {
        val pass = "hunter2".toByteArray()
        for (d in payloads) {
            val ct = encrypt(listOf(ScryptRecipient(pass, logN = 10)), d)
            assertArrayEquals(d, decrypt(ct, listOf(ScryptIdentity(pass))), "size ${d.size}")
            if (d.size >= 1000) {
                val access = FileRandomAccess(tempAgeFile(ct))
                try {
                    val p = AgePayload.open(access, listOf(ScryptIdentity(pass)))
                    assertArrayEquals(d.copyOfRange(d.size - 500, d.size), p.read((d.size - 500).toLong(), 500))
                } finally {
                    access.close()
                }
            }
        }
    }

    @Test
    fun `mlkem768x25519 round-trips, and a second identity does not open it`() {
        val id = MlKem768X25519Identity.generate()
        for (d in payloads) {
            val ct = encrypt(listOf(id.recipient()), d)
            assertArrayEquals(d, decrypt(ct, listOf(id)), "size ${d.size}")
            assertThrows(AgeFormatException::class.java) { decrypt(ct, listOf(MlKem768X25519Identity.generate())) }
        }
    }

    // age-encryption.org/testkit (C2SP/CCTV age/testdata): every x25519, scrypt and
    // hybrid vector; the armored ones are left out (no armor support).
    @Test
    fun `CCTV vectors`() {
        val vectors = File(javaClass.getResource("/cctv-age")!!.toURI()).listFiles()!!.sortedBy { it.name }
        assertEquals(57, vectors.size)
        for (f in vectors) {
            val bytes = f.readBytes()
            val sep = indexOf(bytes, "\n\n".toByteArray())
            val header = String(bytes, 0, sep).lines().map { it.substringBefore(": ") to it.substringAfter(": ") }
            fun value(k: String) = header.first { it.first == k }.second
            var body = bytes.copyOfRange(sep + 2, bytes.size)
            if (header.any { it == ("compressed" to "zlib") }) body = InflaterInputStream(ByteArrayInputStream(body)).readBytes()
            val ids = header.mapNotNull { (k, v) ->
                when {
                    k == "passphrase" -> ScryptIdentity(v.toByteArray())
                    k != "identity" -> null
                    v.startsWith("AGE-SECRET-KEY-PQ-") -> MlKem768X25519Identity(bech32Data(v))
                    else -> X25519Identity(bech32Data(v))
                }
            }
            val result = runCatching { decrypt(body, ids) }
            val error = result.exceptionOrNull()
            when (val expect = value("expect")) {
                "success" -> assertEquals(value("payload"), sha256Hex(result.getOrThrow()), f.name)
                "no match" -> assertEquals("no matching identity for this file", error?.message, f.name)
                "header failure", "HMAC failure" ->
                    assertTrue(error is AgeFormatException && error.message != "no matching identity for this file", "${f.name}: $error")
                else -> error("unhandled expectation $expect")
            }
        }
    }

    @Test
    fun `interop mlkem768x25519 both directions against the age CLI`() {
        val age = listOf("/opt/homebrew/bin/age", "/usr/local/bin/age", "/usr/bin/age").map(::File).firstOrNull { it.canExecute() }
        assumeTrue(age != null, "age CLI not installed")
        val dir = kotlin.io.path.createTempDirectory("bugbane-age-").toFile().also { it.deleteOnExit() }
        val keyFile = File(dir, "key.txt")
        val keygen = ProcessBuilder(File(age!!.parentFile, "age-keygen").path, "-pq", "-o", keyFile.path).start()
        assumeTrue(keygen.waitFor() == 0, "age-keygen has no -pq (age < 1.3)")
        val lines = keyFile.readLines()
        val pub = lines.first { it.startsWith("# public key: ") }.removePrefix("# public key: ")
        val secret = lines.first { it.startsWith("AGE-SECRET-KEY-PQ-") }
        val data = "stock age pq interop OK\n".toByteArray()

        // ours -> age
        val ours = File(dir, "ours.age").also { it.writeBytes(encrypt(listOf(MlKem768X25519Recipient(bech32Data(pub))), data)) }
        assertArrayEquals(data, run(age, "-d", "-i", keyFile.path, ours.path))
        // age -> ours
        val plain = File(dir, "plain.txt").also { it.writeBytes(data) }
        val theirs = File(dir, "theirs.age")
        run(age, "-e", "-r", pub, "-o", theirs.path, plain.path)
        assertArrayEquals(data, decrypt(theirs.readBytes(), listOf(MlKem768X25519Identity(bech32Data(secret)))))
    }

    private fun run(exe: File, vararg args: String): ByteArray {
        val p = ProcessBuilder(exe.path, *args).redirectErrorStream(false).start()
        val out = p.inputStream.readBytes()
        val err = p.errorStream.readBytes()
        assertEquals(0, p.waitFor(), "${exe.name} ${args.joinToString(" ")}: ${String(err)}")
        return out
    }

    /** Bech32 data part (checksum dropped, not verified: test input only). */
    private fun bech32Data(s: String): ByteArray {
        val charset = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
        val lower = s.lowercase()
        val out = ByteArrayOutputStream()
        var acc = 0
        var bits = 0
        for (c in lower.substring(lower.lastIndexOf('1') + 1).dropLast(6)) {
            acc = (acc shl 5) or charset.indexOf(c).also { require(it >= 0) { "bad bech32 char $c" } }
            bits += 5
            if (bits >= 8) { bits -= 8; out.write((acc shr bits) and 0xFF) }
        }
        return out.toByteArray()
    }

    private fun sha256Hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    @Test
    fun `tampered header MAC is rejected`() {
        val pass = "p".toByteArray()
        val ct = encrypt(listOf(ScryptRecipient(pass, logN = 10)), "secret".toByteArray()).copyOf()
        // flip a bit in the base64 MAC region
        val footer = String(ct, 0, minOf(300, ct.size), Charsets.US_ASCII).indexOf("--- ")
        ct[footer + 5] = (ct[footer + 5].toInt() xor 0x01).toByte()
        assertThrows(AgeFormatException::class.java) { decrypt(ct, listOf(ScryptIdentity(pass))) }
    }

    @Test
    fun `malformed input throws AgeFormatException, never a raw panic`() {
        val garbage = ByteArray(100) { 0x41 } // "AAAA..."
        assertThrows(AgeFormatException::class.java) {
            val access = FileRandomAccess(tempAgeFile(garbage))
            try {
                AgePayload.open(access, listOf(ScryptIdentity("x".toByteArray())))
            } finally {
                access.close()
            }
        }
    }

    @Test
    fun `scrypt work factor is capped to prevent a decrypt DoS`() {
        // A hand-built "scrypt bomb" (logN=30 ≈ 1 TiB) must be rejected BEFORE scrypt
        // ever runs — i.e. an AgeFormatException, not an OOM.
        val bomb = AgeStanza("scrypt", listOf(AgeFormat.encodeArg(ByteArray(16)), "30"), ByteArray(32))
        assertThrows(AgeFormatException::class.java) {
            ScryptIdentity("pw".toByteArray()).unwrap(listOf(bomb))
        }
    }

}

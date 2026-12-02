package org.osservatorionessuno.bugbane.timestamp

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.libbhttp.BhttpResponse
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

class OtsCompleterTest {
    @TempDir lateinit var tmp: File

    private val header = "\u0000OpenTimestamps\u0000\u0000Proof\u0000¿\u0089âè\u0084è\u0092\u0094\u0001\u0008".toByteArray(Charsets.ISO_8859_1)
    private val digest = ByteArray(32) { it.toByte() }
    private val nonce = ByteArray(16) { (0x40 + it).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    private fun varbytes(b: ByteArray) = byteArrayOf(b.size.toByte()) + b

    // digest -> append nonce -> sha256 -> pending at alice
    private val uri = "https://alice.btc.calendar.opentimestamps.org".toByteArray()
    private val pendingAttestation = byteArrayOf(0) + "\u0083ßã\u000d.ù\u000c\u008e".toByteArray(Charsets.ISO_8859_1) + varbytes(varbytes(uri))
    private val pending = header + digest + byteArrayOf(0xf0.toByte()) + varbytes(nonce) + byteArrayOf(0x08) + pendingAttestation
    private val commitment = sha(digest + nonce)

    // what a calendar returns for that commitment once anchored: prepend, sha256, bitcoin block 978323
    private val continuation = byteArrayOf(0xf1.toByte()) + varbytes(ByteArray(8) { 9 }) + byteArrayOf(0x08) +
        byteArrayOf(0) + "\u0005\u0088\u0096\u000ds×\u0019\u0001".toByteArray(Charsets.ISO_8859_1) + varbytes(byteArrayOf(0x93.toByte(), 0xdb.toByte(), 0x3b))

    private class Calendar(val status: Int, val body: ByteArray) : UpdateTransport {
        var path: String? = null
        override fun <T> getStream(path: String, consume: (Int, InputStream) -> T): T = error("unused")
        override fun post(path: String, contentType: String, body: ByteArray): BhttpResponse = error("unused")
        override fun get(path: String): BhttpResponse { this.path = path; return BhttpResponse(status, emptyList(), body) }
    }

    private fun sidecar() = File(tmp, TIMESTAMPS_DIR).apply { mkdirs(); File(this, AcquisitionTimestamper.OTS_FILE).writeBytes(pending) }

    @Test
    fun `the pending proof names its calendar and commitment`() {
        val p = OtsCompleter.pending(pending)!!
        assertEquals("alice", p.calendar)
        assertArrayEquals(commitment, p.commitment)
        assertEquals(pending.size - pendingAttestation.size, p.attestationAt)
        assertNull(OtsCompleter.bitcoinHeight(pending))
    }

    @Test
    fun `a 404 keeps waiting, a continuation is spliced over the pending attestation and kept next to it`() {
        val dir = sidecar()
        val waiting = Calendar(404, "Pending confirmation in Bitcoin blockchain".toByteArray())
        assertFalse(OtsCompleter.complete(tmp, waiting))
        assertEquals("/v1/ots/alice/" + commitment.joinToString("") { "%02x".format(it) }, waiting.path)
        assertTrue(OtsCompleter.complete(tmp, Calendar(200, continuation)))
        val completed = File(dir, OtsCompleter.COMPLETED_FILE).readBytes()
        assertArrayEquals(pending.copyOfRange(0, pending.size - pendingAttestation.size) + continuation, completed)
        assertEquals(978323L, OtsCompleter.bitcoinHeight(completed))
        assertTrue(File(dir, AcquisitionTimestamper.OTS_FILE).isFile, "the pending proof is kept")
        // Done: no further request.
        val none = Calendar(500, ByteArray(0))
        assertTrue(OtsCompleter.complete(tmp, none))
        assertNull(none.path)
        File("/tmp/bugbane-ots-completed.ots").writeBytes(completed)
    }

    @Test
    fun `a continuation without a Bitcoin attestation is not stored`() {
        val dir = sidecar()
        assertFalse(OtsCompleter.complete(tmp, Calendar(200, byteArrayOf(0x08) + pendingAttestation)))
        assertFalse(File(dir, OtsCompleter.COMPLETED_FILE).exists())
    }
}

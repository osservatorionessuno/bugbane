package org.osservatorionessuno.bugbane.timestamp

import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.net.URI
import java.security.MessageDigest

/**
 * Completes a pending OpenTimestamps proof: replays its operations from the digest to the
 * calendar's commitment, fetches the calendar's continuation through the gateway
 * (`/v1/ots/<calendar>/<commitment>`, 404 while the calendar's batch is not yet in a Bitcoin
 * block), and writes the proof with the pending attestation replaced by that continuation as
 * [COMPLETED_FILE]. The pending file is kept. Linear proofs only, which is what the gateway
 * builds; a fork or an unknown operation leaves the proof as it is.
 */
object OtsCompleter {
    const val COMPLETED_FILE = "opentimestamps.bitcoin.ots"
    private const val HEADER = 31 + 1 + 1 + 32 // magic, version, sha256 op, digest
    private val PENDING = byteArrayOf(0x83.toByte(), 0xdf.toByte(), 0xe3.toByte(), 0x0d, 0x2e, 0xf9.toByte(), 0x0c, 0x8e.toByte())
    private val BITCOIN = byteArrayOf(0x05, 0x88.toByte(), 0x96.toByte(), 0x0d, 0x73, 0xd7.toByte(), 0x19, 0x01)

    class Pending(val calendar: String, val commitment: ByteArray, val attestationAt: Int)

    /** Returns true once [COMPLETED_FILE] exists, fetching it when the calendar has the attestation. */
    fun complete(acquisitionDir: File, transport: UpdateTransport): Boolean {
        val dir = File(acquisitionDir, TIMESTAMPS_DIR)
        val done = File(dir, COMPLETED_FILE)
        if (done.isFile) return true
        val pendingFile = File(dir, AcquisitionTimestamper.OTS_FILE)
        if (!pendingFile.isFile) return true // nothing to complete
        val proof = pendingFile.readBytes()
        val pending = pending(proof) ?: return true // not something this code can complete; leave it to the verifier
        val reply = transport.get("/v1/ots/${pending.calendar}/${pending.commitment.joinToString("") { "%02x".format(it) }}")
        if (reply.statusCode != 200 || reply.body.size > RevocationCollector.MAX_BYTES) return false
        val completed = proof.copyOfRange(0, pending.attestationAt) + reply.body
        if (bitcoinHeight(completed) == null) return false
        done.writeBytes(completed)
        return true
    }

    /** The pending attestation of a linear proof: calendar name, the commitment it holds, where the attestation starts. */
    fun pending(proof: ByteArray): Pending? = walk(proof) { tag, payload, msg, at ->
        if (tag.contentEquals(PENDING)) {
            val uri = String(varbytes(payload, 0).first, Charsets.UTF_8)
            val calendar = URI(uri).host.substringBefore('.')
            if (calendar.matches(AcquisitionTimestamper.NAME)) Pending(calendar, msg, at) else null
        } else null
    }

    /** The Bitcoin block height a (completed) proof is anchored in, or null. */
    fun bitcoinHeight(proof: ByteArray): Long? = walk(proof) { tag, payload, _, _ ->
        if (tag.contentEquals(BITCOIN)) varint(payload, 0).first else null
    }

    /** Replays a linear proof's operations; calls [onAttestation] at each attestation and returns its first non-null result. */
    private fun <T> walk(proof: ByteArray, onAttestation: (tag: ByteArray, payload: ByteArray, msg: ByteArray, at: Int) -> T?): T? = runCatching {
        if (proof.size < HEADER) return null
        var msg = proof.copyOfRange(HEADER - 32, HEADER)
        var p = HEADER
        while (p < proof.size) {
            val at = p
            val op = proof[p++].toInt() and 0xFF
            when (op) {
                0x00 -> {
                    val tag = proof.copyOfRange(p, p + 8); p += 8
                    val (payload, next) = varbytes(proof, p); p = next
                    onAttestation(tag, payload, msg, at)?.let { return it }
                }
                0xf0 -> { val (arg, next) = varbytes(proof, p); p = next; msg += arg }
                0xf1 -> { val (arg, next) = varbytes(proof, p); p = next; msg = arg + msg }
                0xf2 -> msg = msg.reversedArray()
                0xf3 -> msg = msg.joinToString("") { "%02x".format(it) }.toByteArray(Charsets.US_ASCII)
                0x02 -> msg = MessageDigest.getInstance("SHA-1").digest(msg)
                0x03 -> msg = MessageDigest.getInstance("RIPEMD160").digest(msg)
                0x08 -> msg = MessageDigest.getInstance("SHA-256").digest(msg)
                else -> return null // fork or unknown operation
            }
        }
        null
    }.getOrNull()

    private fun varint(b: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L; var shift = 0; var p = start
        while (true) {
            val byte = b[p++].toInt() and 0xFF
            value = value or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return value to p
            shift += 7
        }
    }

    private fun varbytes(b: ByteArray, start: Int): Pair<ByteArray, Int> {
        val (len, p) = varint(b, start)
        return b.copyOfRange(p, p + len.toInt()) to (p + len.toInt())
    }
}

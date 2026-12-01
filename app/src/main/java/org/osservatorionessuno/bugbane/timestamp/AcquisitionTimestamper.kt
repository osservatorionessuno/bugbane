package org.osservatorionessuno.bugbane.timestamp

import org.bouncycastle.tsp.TSPAlgorithms
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.tsp.TimeStampRequestGenerator
import org.bouncycastle.tsp.TimeStampResponse
import org.bouncycastle.util.encoders.Hex
import org.json.JSONArray
import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.qf.storage.HASHES_DIGEST_FILE
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Base64

/**
 * Timestamps for an acquisition, all over the sha256 of hashes.csv (read from [HASHES_DIGEST_FILE]).
 * One TimeStampReq is POSTed over OHTTP to the backend, which forwards it to one public RFC 3161
 * TSA per pool (another of the pool on failure) and submits the same digest to OpenTimestamps,
 * answering `[{"tsa": name, "pool": pool, "tsr": base64 DER}..., {"ots": base64 proof}]`. Each RFC
 * 3161 reply is checked against the request (granted, same imprint, same nonce) and its signature
 * against the signer certificate it carries; the OTS proof only for its header and digest. Each is
 * stored verbatim as `<tsa>.<pool>.tsr` / [OTS_FILE] next to the digest; a file already there is
 * never replaced.
 *
 * Verify offline with `openssl ts -verify -digest $(cat hashes.csv.sha256) -in <tsa>.webpki.tsr -CAfile <system roots>`;
 * a `.eidas.tsr` token is a qualified electronic time stamp whose signer is on an EU trusted list.
 * Once the calendar has anchored it in Bitcoin, `ots upgrade opentimestamps.ots && ots verify opentimestamps.ots`.
 * shortcut: the chain to a public root is the verifier's job (above); on-device checks only
 * guard against the backend returning garbage.
 */
object AcquisitionTimestamper {
    const val PATH = "/v1/timestamp"
    const val OTS_FILE = "opentimestamps.ots"

    /** Pools the backend draws from; one token of each is needed. `webpki` verifies with a browser root store, `eidas` with the EU trusted lists. */
    val POOLS = listOf("webpki", "eidas")

    // Detached proof header: magic, version 1, sha256 op, then the 32-byte digest.
    private val OTS_HEADER = "\u0000OpenTimestamps\u0000\u0000Proof\u0000\u00bf\u0089\u00e2\u00e8\u0084\u00e8\u0092\u0094\u0001\u0008".toByteArray(Charsets.ISO_8859_1)

    /** True once the OTS proof and one RFC 3161 token per pool in [POOLS] are stored. */
    fun complete(acquisitionDir: File): Boolean {
        val dir = File(acquisitionDir, TIMESTAMPS_DIR)
        val names = dir.list().orEmpty()
        return File(dir, OTS_FILE).isFile && POOLS.all { pool -> names.any { it.endsWith(".$pool.tsr") } }
    }

    /** Returns how many new proofs were stored. Throws [IOException] when the backend is unreachable. */
    fun request(acquisitionDir: File, transport: UpdateTransport, nonce: BigInteger? = BigInteger(64, SecureRandom())): Int {
        val dir = File(acquisitionDir, TIMESTAMPS_DIR)
        val imprint = Hex.decode(File(dir, HASHES_DIGEST_FILE).readText().trim())
        val tsq = TimeStampRequestGenerator().apply { setCertReq(true) }.generate(TSPAlgorithms.SHA256, imprint, nonce)
        val reply = transport.post(PATH, "application/timestamp-query", tsq.encoded)
        if (reply.statusCode != 200) throw IOException("$PATH -> HTTP ${reply.statusCode}")

        var stored = 0
        val list = JSONArray(String(reply.body, Charsets.UTF_8))
        for (i in 0 until list.length()) {
            val entry = list.getJSONObject(i)
            val target: File
            val bytes: ByteArray
            if (entry.has("ots")) {
                bytes = Base64.getDecoder().decode(entry.getString("ots"))
                val digestAt = OTS_HEADER.size
                require(
                    bytes.size > digestAt + imprint.size &&
                        bytes.copyOfRange(0, digestAt).contentEquals(OTS_HEADER) &&
                        bytes.copyOfRange(digestAt, digestAt + imprint.size).contentEquals(imprint)
                ) { "bad ots proof" }
                target = File(dir, OTS_FILE)
            } else {
                val name = entry.getString("tsa")
                val pool = entry.getString("pool")
                require(name.matches(Regex("[a-z0-9-]{1,32}")) && pool.matches(Regex("[a-z0-9-]{1,16}"))) { "bad tsa name" }
                bytes = Base64.getDecoder().decode(entry.getString("tsr"))
                val tsr = TimeStampResponse(bytes)
                tsr.validate(tsq)
                val token = tsr.timeStampToken ?: continue
                val signer = token.certificates.getMatches(null).firstOrNull { token.sid.match(it) } ?: continue
                token.validate(JcaSimpleSignerInfoVerifierBuilder().build(signer))
                target = File(dir, "$name.$pool.tsr")
            }
            if (target.exists()) continue
            target.writeBytes(bytes)
            stored++
        }
        return stored
    }
}

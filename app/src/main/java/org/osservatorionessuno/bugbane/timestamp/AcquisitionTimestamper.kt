package org.osservatorionessuno.bugbane.timestamp

import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.tsp.TSPAlgorithms
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertPathBuilder
import java.security.cert.CertStore
import java.security.cert.CertificateFactory
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.tsp.TimeStampRequestGenerator
import android.util.Log
import org.bouncycastle.tsp.TimeStampRequest
import org.bouncycastle.tsp.TimeStampResponse
import org.bouncycastle.util.encoders.Hex
import org.json.JSONObject
import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.qf.storage.COMMITMENT_FILE
import org.osservatorionessuno.qf.storage.EVIDENCE_DIR
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Base64

/**
 * Timestamps for an acquisition, all over its commitment, the RFC 4998 root read from [COMMITMENT_FILE].
 * One TimeStampReq is POSTed over OHTTP to the backend, asking only for the proof kinds still
 * missing (`?want=webpki,eidas,ots`). The backend forwards it to one public RFC 3161 TSA per pool
 * (another of the pool on failure) and submits the same digest to OpenTimestamps, answering one
 * key per wanted kind: `{"webpki": {"tsa", "tsr"} | {"error"}, "eidas": ..., "ots": {"calendar",
 * "ots"} | {"error"}}`. Each RFC 3161 reply is checked against the request (granted, same imprint,
 * same nonce) and its signature against the signer certificate it carries; the OTS proof only for
 * its header and digest. Each is stored verbatim as `<tsa>.<pool>.tsr` / [OTS_FILE] next to the
 * digest; a file already there is never replaced, and a kind that failed is simply asked for again
 * on the next run.
 *
 * Verify offline with `openssl ts -verify -digest $(cat ers-root.sha256) -in <tsa>.webpki.tsr -CAfile <system roots>`;
 * a `.eidas.tsr` token is a qualified electronic time stamp whose signer is on an EU trusted list.
 * Once the calendar has anchored it in Bitcoin, `ots upgrade opentimestamps.ots && ots verify opentimestamps.ots`.
 * shortcut: the chain to a public root is the verifier's job (above); on-device checks only
 * guard against the backend returning garbage.
 */
object AcquisitionTimestamper {
    const val PATH = "/v1/timestamp"
    const val OTS_FILE = "opentimestamps.ots"
    const val OTS = "ots"
    private const val TAG = "AcquisitionTimestamper"

    /** Names the gateway hands out (TSAs, calendars) and that end up in paths and file names. */
    val NAME = Regex("[a-z0-9-]{1,32}")

    /** RFC 3161 pools the backend draws from. `webpki` verifies with a browser root store, `eidas` with the EU trusted lists. */
    val POOLS = listOf("webpki", "eidas")

    /** Every seal kind, in display order: the pools, the OpenTimestamps proof, the device attestation. */
    val KINDS = POOLS + OTS + KeyAttestation.KIND

    // Detached proof header: magic, version 1, sha256 op, then the 32-byte digest.
    private val OTS_HEADER = "\u0000OpenTimestamps\u0000\u0000Proof\u0000\u00bf\u0089\u00e2\u00e8\u0084\u00e8\u0092\u0094\u0001\u0008".toByteArray(Charsets.ISO_8859_1)

    /**
     * Whether [tokenDer]'s signer chains to a root the platform trusts (Android's system store, the
     * JVM's cacerts in tests), at the token's own time and without revocation checks. A label for
     * the user and a sanity check on what the backend returned; the verifier off-device decides.
     */
    fun chainsToPlatformRoot(tokenDer: ByteArray): Boolean = runCatching {
        val token = TimeStampResponse(tokenDer).timeStampToken ?: return false
        val cf = CertificateFactory.getInstance("X.509")
        val certs = token.certificates.getMatches(null).map { cf.generateCertificate(ByteArrayInputStream((it as X509CertificateHolder).encoded)) as X509Certificate }
        val signer = certs.firstOrNull { token.sid.match(X509CertificateHolder(it.encoded)) } ?: return false
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        val anchors = tmf.trustManagers.filterIsInstance<X509TrustManager>().flatMap { it.acceptedIssuers.toList() }.map { TrustAnchor(it, null) }.toSet()
        val params = PKIXBuilderParameters(anchors, X509CertSelector().apply { certificate = signer }).apply {
            isRevocationEnabled = false
            date = token.timeStampInfo.genTime
            addCertStore(CertStore.getInstance("Collection", CollectionCertStoreParameters(certs)))
        }
        CertPathBuilder.getInstance("PKIX").build(params)
        true
    }.getOrDefault(false)

    /** Proof kinds not yet stored for [acquisitionDir]: pools without an unrevoked token, plus [OTS] without the proof. */
    fun missing(acquisitionDir: File): List<String> {
        val dir = File(acquisitionDir, EVIDENCE_DIR)
        val names = dir.list().orEmpty()
        return POOLS.filter { pool -> usableToken(names, pool) == null } + listOfNotNull(OTS.takeUnless { File(dir, OTS_FILE).isFile })
    }

    /** A stored token of [pool] whose signer is not known to be revoked, or null. */
    fun usableToken(names: Array<out String>, pool: String): String? =
        names.filter { it.endsWith(".$pool.tsr") }.sorted().firstOrNull { it.removeSuffix(".tsr") + RevocationCollector.REVOKED_SUFFIX !in names }

    /** True once every kind in [kinds] is stored. */
    fun complete(acquisitionDir: File, kinds: List<String>): Boolean = missing(acquisitionDir).none { it in kinds }

    /**
     * Asks for the kinds in [kinds] that are still missing; returns how many new proofs were
     * stored, without any request when nothing is missing. Throws [IOException] when the backend
     * is unreachable.
     */
    fun request(acquisitionDir: File, transport: UpdateTransport, kinds: List<String>, nonce: BigInteger? = BigInteger(64, SecureRandom())): Int {
        val want = missing(acquisitionDir).filter { it in kinds }
        if (want.isEmpty()) return 0
        val dir = File(acquisitionDir, EVIDENCE_DIR)
        val imprint = Hex.decode(File(dir, COMMITMENT_FILE).readText().trim())
        val tsq = TimeStampRequestGenerator().apply { setCertReq(true) }.generate(TSPAlgorithms.SHA256, imprint, nonce)
        val reply = transport.post("$PATH?want=${want.joinToString(",")}", "application/timestamp-query", tsq.encoded)
        if (reply.statusCode != 200) throw IOException("$PATH -> HTTP ${reply.statusCode}")

        var stored = 0
        val body = JSONObject(String(reply.body, Charsets.UTF_8))
        for (kind in want) {
            val entry = body.optJSONObject(kind) ?: continue
            // One kind failing validation must not cost the others in the same reply.
            runCatching { store(dir, kind, entry, imprint, tsq) }
                .onSuccess { if (it) stored++ }
                .onFailure { Log.w(TAG, "Rejected $kind reply: ${it.message}") }
        }
        return stored
    }

    /** Validates one reply entry and writes it unless the file exists; returns whether a file was written. */
    private fun store(dir: File, kind: String, entry: JSONObject, imprint: ByteArray, tsq: TimeStampRequest): Boolean {
        val target: File
        val bytes: ByteArray
        if (kind == OTS) {
            bytes = Base64.getDecoder().decode(entry.optString(OTS).ifEmpty { return false })
            val digestAt = OTS_HEADER.size
            require(
                bytes.size > digestAt + imprint.size &&
                    bytes.copyOfRange(0, digestAt).contentEquals(OTS_HEADER) &&
                    bytes.copyOfRange(digestAt, digestAt + imprint.size).contentEquals(imprint)
            ) { "bad ots proof" }
            target = File(dir, OTS_FILE)
        } else {
            val der = entry.optString("tsr").ifEmpty { return false }
            val name = entry.getString("tsa")
            require(name.matches(NAME)) { "bad tsa name" }
            bytes = Base64.getDecoder().decode(der)
            val tsr = TimeStampResponse(bytes)
            tsr.validate(tsq)
            val token = tsr.timeStampToken ?: return false
            val signer = token.certificates.getMatches(null).firstOrNull { token.sid.match(it) } ?: return false
            token.validate(JcaSimpleSignerInfoVerifierBuilder().build(signer))
            target = File(dir, "$name.$kind.tsr")
        }
        if (target.exists()) return false
        target.writeBytes(bytes)
        return true
    }
}

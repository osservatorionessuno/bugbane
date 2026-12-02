package org.osservatorionessuno.bugbane.timestamp

import android.util.Log
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.cert.X509CRLHolder
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.ocsp.BasicOCSPResp
import org.bouncycastle.cert.ocsp.CertificateID
import org.bouncycastle.cert.ocsp.OCSPReqBuilder
import org.bouncycastle.cert.ocsp.OCSPResp
import org.bouncycastle.cert.ocsp.RevokedStatus
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.bouncycastle.tsp.TimeStampResponse
import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.time.Instant
import java.util.Date

/**
 * Revocation data for every chain level of every stored RFC 3161 token, relayed by the gateway
 * (`/v1/crl/<tsa>/<level>`, `/v1/ocsp/<tsa>/<level>`; level 0 is the signer, issued by level 1)
 * and stored next to the token as `<tsa>.<pool>.L<level>.crl` / `.ocsp`, replaced only by a
 * later-dated file. A level is settled once it holds data signed by that level's issuer and
 * dated after the token, or the gateway relays nothing for it.
 *
 * The signer's own status is evaluated: a verified CRL listing its serial, or a verified OCSP
 * response saying revoked, writes `<tsa>.<pool>.revoked` holding the revocation time. The token
 * stays; [AcquisitionTimestamper.missing] then counts its pool as missing again, so a token
 * from another authority is fetched.
 */
object RevocationCollector {
    const val REVOKED_SUFFIX = ".revoked"
    private const val TAG = "RevocationCollector"

    /** Real CRLs and OCSP responses for these chains are under 1 KB; anything bigger is not stored. */
    const val MAX_BYTES = 1 shl 20
    private val digests = JcaDigestCalculatorProviderBuilder().build()

    class Outcome(val settled: Boolean, val newlyRevoked: List<String>)

    /** Fetches what is still open and evaluates the signers; see [Outcome]. */
    fun collect(acquisitionDir: File, transport: UpdateTransport): Outcome {
        val dir = File(acquisitionDir, TIMESTAMPS_DIR)
        var settled = true
        val revoked = mutableListOf<String>()
        for (file in dir.listFiles().orEmpty().filter { it.name.endsWith(".tsr") }.sortedBy { it.name }) {
            val token = runCatching { TimeStampResponse(file.readBytes()).timeStampToken }.getOrNull() ?: continue
            val tsa = file.name.substringBefore('.')
            if (!tsa.matches(AcquisitionTimestamper.NAME)) continue
            val base = file.name.removeSuffix(".tsr")
            val genTime = token.timeStampInfo.genTime
            val chain = chain(token.certificates.getMatches(null).map { it as X509CertificateHolder }, token.sid::match)
            if (chain.size < 2) {
                // Nothing to verify revocation data against; the verifier can fetch the issuer by its AIA pointer.
                Log.w(TAG, "${file.name} carries no issuing CA certificate; revocation not collected")
                continue
            }
            for ((level, cert) in chain.withIndex()) {
                val issuer = chain.getOrNull(level + 1) ?: cert
                val crl = File(dir, "$base.L$level.crl")
                val ocsp = File(dir, "$base.L$level.ocsp")
                if (!settledAt(crl, ocsp, issuer, genTime)) {
                    val crlRoute = fetchCrl(transport, tsa, level, crl)
                    val ocspRoute = fetchOcsp(transport, tsa, level, cert, issuer, ocsp)
                    if (!settledAt(crl, ocsp, issuer, genTime) && (crlRoute || ocspRoute)) settled = false
                }
                if (level == 0) {
                    val marker = File(dir, base + REVOKED_SUFFIX)
                    val at = revokedAt(crl, ocsp, cert, issuer)
                    if (at != null && !marker.isFile) {
                        marker.writeText(Instant.ofEpochMilli(at.time).toString())
                        revoked += base
                    }
                }
            }
        }
        return Outcome(settled, revoked)
    }

    /** When [signer] was revoked according to verified data at its level, else null. */
    fun revokedAt(crl: File, ocsp: File, signer: X509CertificateHolder, issuer: X509CertificateHolder): Date? {
        if (crl.isFile) {
            val holder = verifiedCrl(crl.readBytes(), issuer)
            holder?.getRevokedCertificate(signer.serialNumber)?.let { return it.revocationDate }
        }
        if (ocsp.isFile) {
            val basic = verifiedOcsp(ocsp.readBytes(), issuer) ?: return null
            for (single in basic.responses) {
                if (single.certID.serialNumber == signer.serialNumber && single.certID.matchesIssuer(issuer, digests)) {
                    (single.certStatus as? RevokedStatus)?.let { return it.revocationTime }
                }
            }
        }
        return null
    }

    /** The token's certificates from the signer upward, by issuer name; stops at a self-signed root or a gap. */
    private fun chain(certs: List<X509CertificateHolder>, isSigner: (X509CertificateHolder) -> Boolean): List<X509CertificateHolder> {
        val out = mutableListOf(certs.firstOrNull(isSigner) ?: return emptyList())
        while (out.last().subject != out.last().issuer) {
            out += certs.firstOrNull { it.subject == out.last().issuer && it !in out } ?: break
        }
        return out
    }

    private fun settledAt(crl: File, ocsp: File, issuer: X509CertificateHolder, genTime: Date): Boolean =
        (ocsp.isFile && verifiedOcsp(ocsp.readBytes(), issuer)?.producedAt?.after(genTime) == true) ||
            (crl.isFile && verifiedCrl(crl.readBytes(), issuer)?.thisUpdate?.after(genTime) == true)

    /** The CRL if it is [issuer]'s and signed by it. */
    private fun verifiedCrl(bytes: ByteArray, issuer: X509CertificateHolder): X509CRLHolder? = runCatching {
        X509CRLHolder(bytes).takeIf { it.issuer == issuer.subject && it.isSignatureValid(JcaContentVerifierProviderBuilder().build(issuer)) }
    }.getOrNull()

    /** The response if it is successful and signed by [issuer] or by a responder certificate [issuer] issued for OCSP signing. */
    private fun verifiedOcsp(bytes: ByteArray, issuer: X509CertificateHolder): BasicOCSPResp? = runCatching {
        val resp = OCSPResp(bytes)
        if (resp.status != OCSPResp.SUCCESSFUL) return null
        val basic = resp.responseObject as BasicOCSPResp
        val signers = listOf(issuer) + basic.certs.filter { c ->
            c.issuer == issuer.subject && c.isSignatureValid(JcaContentVerifierProviderBuilder().build(issuer)) &&
                ExtendedKeyUsage.fromExtensions(c.extensions)?.hasKeyPurposeId(KeyPurposeId.id_kp_OCSPSigning) == true
        }
        basic.takeIf { b -> signers.any { s -> runCatching { b.isSignatureValid(JcaContentVerifierProviderBuilder().build(s)) }.getOrDefault(false) } }
    }.getOrNull()

    /** Returns whether the gateway relays a CRL for this level at all. */
    private fun fetchCrl(transport: UpdateTransport, tsa: String, level: Int, target: File): Boolean {
        val reply = runCatching { transport.get("/v1/crl/$tsa/$level") }.getOrNull() ?: return true
        if (reply.statusCode == 404) return false
        if (reply.body.size > MAX_BYTES) return true
        val date = runCatching { X509CRLHolder(reply.body).thisUpdate }.getOrNull() ?: return true
        val stored = target.takeIf { it.isFile }?.let { runCatching { X509CRLHolder(it.readBytes()).thisUpdate }.getOrNull() }
        if (stored == null || stored.before(date)) target.writeBytes(reply.body)
        return true
    }

    /** Returns whether the gateway relays an OCSP responder for this level at all. */
    private fun fetchOcsp(transport: UpdateTransport, tsa: String, level: Int, cert: X509CertificateHolder, issuer: X509CertificateHolder, target: File): Boolean {
        val request = runCatching {
            OCSPReqBuilder().addRequest(CertificateID(digests.get(CertificateID.HASH_SHA1), issuer, cert.serialNumber)).build().encoded
        }.getOrNull() ?: return false
        val reply = runCatching { transport.post("/v1/ocsp/$tsa/$level", "application/ocsp-request", request) }.getOrNull() ?: return true
        if (reply.statusCode == 404) return false
        if (reply.body.size > MAX_BYTES) return true
        val date = producedAt(reply.body) ?: return true
        val stored = target.takeIf { it.isFile }?.let { producedAt(it.readBytes()) }
        if (stored == null || stored.before(date)) target.writeBytes(reply.body)
        return true
    }

    private fun producedAt(ocsp: ByteArray): Date? = runCatching {
        val resp = OCSPResp(ocsp)
        if (resp.status != OCSPResp.SUCCESSFUL) null else (resp.responseObject as BasicOCSPResp).producedAt
    }.getOrNull()
}

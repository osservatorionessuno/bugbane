package org.osservatorionessuno.bugbane.timestamp

import org.bouncycastle.cert.X509CRLHolder
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.ocsp.BasicOCSPResp
import org.bouncycastle.cert.ocsp.CertificateID
import org.bouncycastle.cert.ocsp.OCSPReqBuilder
import org.bouncycastle.cert.ocsp.OCSPResp
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.bouncycastle.tsp.TimeStampResponse
import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.util.Date

/**
 * Revocation data for every chain level of every stored RFC 3161 token, relayed by the gateway
 * (`/v1/crl/<tsa>/<level>`, `/v1/ocsp/<tsa>/<level>`; level 0 is the signer, issued by level 1)
 * and stored next to the token as `<tsa>.<pool>.L<level>.crl` / `.ocsp`. Collected, not
 * validated: the verifier decides. A level is settled once it holds an OCSP response produced
 * after the token's time, or a CRL issued after it, or the gateway relays nothing for it. A
 * stored file is replaced only by one dated later.
 */
object RevocationCollector {
    private val digests = JcaDigestCalculatorProviderBuilder().build()

    /** Fetches what is still open; returns true once every level of every token is settled. */
    fun collect(acquisitionDir: File, transport: UpdateTransport): Boolean {
        val dir = File(acquisitionDir, TIMESTAMPS_DIR)
        var settled = true
        for (file in dir.listFiles().orEmpty().filter { it.name.endsWith(".tsr") }.sortedBy { it.name }) {
            val token = runCatching { TimeStampResponse(file.readBytes()).timeStampToken }.getOrNull() ?: continue
            val tsa = file.name.substringBefore('.')
            if (!tsa.matches(Regex("[a-z0-9-]{1,32}"))) continue
            val base = file.name.removeSuffix(".tsr")
            val genTime = token.timeStampInfo.genTime
            val chain = chain(token.certificates.getMatches(null).map { it as X509CertificateHolder }, token.sid::match)
            for ((level, cert) in chain.withIndex()) {
                val issuer = chain.getOrNull(level + 1) ?: cert
                val crl = File(dir, "$base.L$level.crl")
                val ocsp = File(dir, "$base.L$level.ocsp")
                if (settledAt(crl, ocsp, genTime)) continue
                val crlRoute = fetchCrl(transport, tsa, level, crl)
                val ocspRoute = fetchOcsp(transport, tsa, level, cert, issuer, ocsp)
                if (!settledAt(crl, ocsp, genTime) && (crlRoute || ocspRoute)) settled = false
            }
        }
        return settled
    }

    /** The token's certificates from the signer upward, by issuer name; stops at a self-signed root or a gap. */
    private fun chain(certs: List<X509CertificateHolder>, isSigner: (X509CertificateHolder) -> Boolean): List<X509CertificateHolder> {
        val out = mutableListOf(certs.firstOrNull(isSigner) ?: return emptyList())
        while (out.last().subject != out.last().issuer) {
            out += certs.firstOrNull { it.subject == out.last().issuer && it !in out } ?: break
        }
        return out
    }

    private fun settledAt(crl: File, ocsp: File, genTime: Date): Boolean =
        (ocsp.isFile && producedAt(ocsp.readBytes())?.after(genTime) == true) || (crl.isFile && thisUpdate(crl.readBytes())?.after(genTime) == true)

    /** Returns whether the gateway relays a CRL for this level at all. */
    private fun fetchCrl(transport: UpdateTransport, tsa: String, level: Int, target: File): Boolean {
        val reply = runCatching { transport.get("/v1/crl/$tsa/$level") }.getOrNull() ?: return true
        if (reply.statusCode == 404) return false
        val date = thisUpdate(reply.body) ?: return true
        if (!target.isFile || thisUpdate(target.readBytes())?.before(date) == true) target.writeBytes(reply.body)
        return true
    }

    /** Returns whether the gateway relays an OCSP responder for this level at all. */
    private fun fetchOcsp(transport: UpdateTransport, tsa: String, level: Int, cert: X509CertificateHolder, issuer: X509CertificateHolder, target: File): Boolean {
        val request = runCatching {
            OCSPReqBuilder().addRequest(CertificateID(digests.get(CertificateID.HASH_SHA1), issuer, cert.serialNumber)).build().encoded
        }.getOrNull() ?: return false
        val reply = runCatching { transport.post("/v1/ocsp/$tsa/$level", "application/ocsp-request", request) }.getOrNull() ?: return true
        if (reply.statusCode == 404) return false
        val date = producedAt(reply.body) ?: return true
        if (!target.isFile || producedAt(target.readBytes())?.before(date) == true) target.writeBytes(reply.body)
        return true
    }

    private fun thisUpdate(crl: ByteArray): Date? = runCatching { X509CRLHolder(crl).thisUpdate }.getOrNull()

    private fun producedAt(ocsp: ByteArray): Date? = runCatching {
        val resp = OCSPResp(ocsp)
        if (resp.status != OCSPResp.SUCCESSFUL) null else (resp.responseObject as BasicOCSPResp).producedAt
    }.getOrNull()
}

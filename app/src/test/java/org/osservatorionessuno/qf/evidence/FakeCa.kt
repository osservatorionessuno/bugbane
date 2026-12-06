package org.osservatorionessuno.qf.evidence

import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.CRLReason
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.X509v2CRLBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cert.ocsp.BasicOCSPRespBuilder
import org.bouncycastle.cert.ocsp.CertificateID
import org.bouncycastle.cert.ocsp.CertificateStatus
import org.bouncycastle.cert.ocsp.OCSPRespBuilder
import org.bouncycastle.cert.ocsp.RevokedStatus
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.util.Date

/** A test CA with BouncyCastle: issues time-stamping certificates, CRLs and OCSP responses. */
class FakeCa(name: String = "Fake CA") {
    private val keys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val signer = JcaContentSignerBuilder("SHA256withECDSA").build(keys.private)
    private val digests = JcaDigestCalculatorProviderBuilder().build()
    private val now = System.currentTimeMillis()
    val subject = X500Name("CN=$name")
    val certificate: X509Certificate = JcaX509CertificateConverter().getCertificate(
        JcaX509v3CertificateBuilder(subject, BigInteger.ONE, Date(now - 86_400_000L), Date(now + 86_400_000L), subject, keys.public)
            .addExtension(Extension.basicConstraints, true, BasicConstraints(true)).build(signer),
    )
    val holder = X509CertificateHolder(certificate.encoded)

    fun issueTsa(serial: Long, keyPair: KeyPair): X509Certificate = JcaX509CertificateConverter().getCertificate(
        JcaX509v3CertificateBuilder(subject, BigInteger.valueOf(serial), Date(now - 86_400_000L), Date(now + 86_400_000L), X500Name("CN=Fake TSA $serial"), keyPair.public)
            .addExtension(Extension.extendedKeyUsage, true, ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping)).build(signer),
    )

    /** A CRL issued at [at] listing [revoked] serials with their revocation dates. */
    fun crl(at: Date, revoked: Map<Long, Date> = emptyMap()): ByteArray =
        X509v2CRLBuilder(subject, at).apply { revoked.forEach { (s, d) -> addCRLEntry(BigInteger.valueOf(s), d, CRLReason.keyCompromise) } }.build(signer).encoded

    /** An OCSP response produced at [at] for [serial]: good, or revoked at [revokedAt]. */
    fun ocsp(serial: Long, at: Date, revokedAt: Date? = null): ByteArray {
        val id = CertificateID(digests.get(AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)), holder, BigInteger.valueOf(serial))
        val status = revokedAt?.let { RevokedStatus(it, CRLReason.keyCompromise) } ?: CertificateStatus.GOOD
        val basic = BasicOCSPRespBuilder(keys.public.let { org.bouncycastle.asn1.x509.SubjectPublicKeyInfo.getInstance(it.encoded) }, digests.get(CertificateID.HASH_SHA1))
            .addResponse(id, status).build(signer, arrayOf(holder), at)
        return OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, basic).encoded
    }
}

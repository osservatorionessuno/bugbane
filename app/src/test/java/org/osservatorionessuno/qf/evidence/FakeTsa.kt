package org.osservatorionessuno.qf.evidence

import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.bouncycastle.tsp.TSPAlgorithms
import org.bouncycastle.tsp.TimeStampRequestGenerator
import org.bouncycastle.tsp.TimeStampResponseGenerator
import org.bouncycastle.tsp.TimeStampTokenGenerator
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.util.Date

/** A time-stamping authority for tests, self-signed or issued by a [FakeCa]: grants tokens over any imprint. */
class FakeTsa(ca: FakeCa? = null, val serial: Long = 7) {
    private val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    val certificate: X509Certificate = ca?.issueTsa(serial, keys) ?: JcaX509CertificateConverter().getCertificate(
        JcaX509v3CertificateBuilder(
            X500Name("CN=Fake TSA"), BigInteger.ONE, Date(System.currentTimeMillis() - 86_400_000L), Date(System.currentTimeMillis() + 86_400_000L),
            X500Name("CN=Fake TSA"), keys.public,
        ).addExtension(Extension.extendedKeyUsage, true, ExtendedKeyUsage(KeyPurposeId.id_kp_timeStamping))
            .build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private)),
    )
    private val chain = listOfNotNull(certificate, ca?.certificate)

    /** A TimeStampResp (DER) granting a request over [imprint], certificate included. */
    fun stamp(imprint: ByteArray, at: Date = Date()): ByteArray {
        val digests = JcaDigestCalculatorProviderBuilder().build()
        val tokenGen = TimeStampTokenGenerator(
            JcaSignerInfoGeneratorBuilder(digests).build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private), certificate),
            digests.get(AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)),
            ASN1ObjectIdentifier("1.3.6.1.4.1.99999.1"),
        ).apply { addCertificates(JcaCertStore(chain)) }
        val request = TimeStampRequestGenerator().apply { setCertReq(true) }.generate(TSPAlgorithms.SHA256, imprint)
        return TimeStampResponseGenerator(tokenGen, TSPAlgorithms.ALLOWED).generate(request, BigInteger.valueOf(System.nanoTime()), at).encoded
    }
}

package org.osservatorionessuno.bugbane.timestamp

import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1EncodableVector
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date

/** A synthetic attestation chain: root → intermediate carrying the extension → leaf, as a Pixel's secure hardware would issue. */
class KeyAttestationTest {
    private val oid = ASN1ObjectIdentifier("1.3.6.1.4.1.11129.2.1.17")
    private fun keys() = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private fun keys384() = KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp384r1")) }.generateKeyPair()
    private fun rsa3072() = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
    private fun pem(c: X509Certificate) = "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(c.encoded) + "\n-----END CERTIFICATE-----\n"

    private fun cert(subject: String, keys: KeyPair, issuer: String, signer: KeyPair, extension: ByteArray? = null, ca: Boolean = false): X509Certificate {
        val b = JcaX509v3CertificateBuilder(X500Name("CN=$issuer"), BigInteger.valueOf(System.nanoTime()), Date(0), Date(System.currentTimeMillis() + 86_400_000L), X500Name("CN=$subject"), keys.public)
        if (ca) b.addExtension(org.bouncycastle.asn1.x509.Extension.basicConstraints, true, org.bouncycastle.asn1.x509.BasicConstraints(true))
        extension?.let { b.addExtension(oid, false, it) }
        return JcaX509CertificateConverter().getCertificate(b.build(JcaContentSignerBuilder("SHA256withECDSA").build(signer.private)))
    }

    private fun tagged(tag: Int, v: ASN1Encodable) = DERTaggedObject(true, tag, v)
    private fun octets(s: String) = DEROctetString(s.toByteArray())

    /** KeyDescription with the fields the app reads; [challenge] in it. */
    private fun keyDescription(challenge: ByteArray, securityLevel: Int = 2): ByteArray {
        val appId = DERSequence(arrayOf<ASN1Encodable>(
            DERSet(DERSequence(arrayOf<ASN1Encodable>(octets("org.osservatorionessuno.bugbane"), ASN1Integer(10)))),
            DERSet(DEROctetString(ByteArray(32) { 7 })),
        ))
        val software = DERSequence(ASN1EncodableVector().apply { add(tagged(709, DEROctetString(appId.encoded))) })
        val rot = DERSequence(arrayOf<ASN1Encodable>(DEROctetString(ByteArray(32)), ASN1Boolean.TRUE, ASN1Enumerated(0), DEROctetString(ByteArray(32))))
        val hardware = DERSequence(ASN1EncodableVector().apply {
            add(tagged(704, rot)); add(tagged(705, ASN1Integer(150000))); add(tagged(706, ASN1Integer(202611)))
            add(tagged(710, octets("google"))); add(tagged(717, octets("Pixel 4a")))
        })
        return DERSequence(arrayOf<ASN1Encodable>(ASN1Integer(300), ASN1Enumerated(securityLevel), ASN1Integer(300), ASN1Enumerated(securityLevel), DEROctetString(challenge), DEROctetString(ByteArray(0)), software, hardware)).encoded
    }

    @Test
    fun `the extension nearest the root is parsed and the chain is checked against the anchors`() {
        // The acquisition key is P-384 and the identity key RSA-3072, as on a phone whose hardware offers them.
        val root = keys(); val mid = keys(); val leaf = keys384(); val identityKeys = rsa3072()
        val rootCert = cert("Fake Attestation Root", root, "Fake Attestation Root", root, ca = true)
        // The identity chain is minted once, over a random challenge; its fingerprint goes into every statement.
        val identityMid = cert("Attestation Key", mid, "Fake Attestation Root", root, keyDescription(ByteArray(32) { 5 }), ca = true)
        val identityCert = cert("Identity", identityKeys, "Attestation Key", mid)
        val archiveRoot = ByteArray(32) { it.toByte() }.joinToString("") { "%02x".format(it) }
        val statement = """{"archive_root": "$archiveRoot", "acquisition": "test", "identity": "${KeyAttestation.fingerprint(identityCert)}"}""".toByteArray()
        // The acquisition's chain is minted over the statement's hash: the hardware-issued extension sits on the intermediate, the leaf carries a forged one.
        val challenge = KeyAttestation.sha256(statement)
        val midCert = cert("Attestation Key", mid, "Fake Attestation Root", root, keyDescription(challenge), ca = true)
        val leafCert = cert("Acquisition", leaf, "Attestation Key", mid, keyDescription(ByteArray(32) { 9 }, securityLevel = 0))
        val chainPem = pem(leafCert) + pem(midCert) + pem(rootCert)

        val chain = KeyAttestation.chain(chainPem)
        assertEquals(3, chain.size)
        val info = KeyAttestation.info(chain)!!
        assertArrayEquals(challenge, info.challenge, "the forged leaf extension is ignored")
        assertEquals(2, info.securityLevel)
        assertEquals(0, info.bootState); assertEquals(true, info.locked)
        assertEquals(202611, info.osPatchLevel); assertEquals("Pixel 4a", info.model); assertEquals("google", info.brand)
        assertEquals(listOf("org.osservatorionessuno.bugbane" to 10L), info.packages)
        assertEquals(1, info.signerDigests.size)

        assertTrue(KeyAttestation.chainsTo(chain, pem(rootCert)))
        assertFalse(KeyAttestation.chainsTo(chain, pem(cert("Other", keys(), "Other", keys(), ca = true))), "another root")
        assertFalse(KeyAttestation.chainsTo(listOf(leafCert, rootCert), pem(rootCert)), "a gap in the chain")

        // Each key signs the statement; another key's signature, or a changed statement, is rejected.
        val signature = KeyAttestation.sign(statement, leaf.private, leafCert)
        val identitySignature = KeyAttestation.sign(statement, identityKeys.private, identityCert)
        assertTrue(KeyAttestation.signed(statement, signature, leafCert))
        assertTrue(KeyAttestation.signed(statement, identitySignature, identityCert))
        assertFalse(KeyAttestation.signed(statement, identitySignature, leafCert), "the other key's signature")
        assertFalse(KeyAttestation.signed(statement + 0x20, signature, leafCert))
        assertEquals(64, KeyAttestation.fingerprint(leafCert).length)
        assertEquals("SHA384withECDSA", KeyAttestation.signatureAlgorithm(leafCert))
        assertEquals("SHA384withRSA", KeyAttestation.signatureAlgorithm(identityCert))
        assertEquals("SHA256withECDSA", KeyAttestation.signatureAlgorithm(midCert))

        // For the Python verifier's tests.
        File("/tmp/bugbane-attestation-test.pem").writeText(chainPem)
        File("/tmp/bugbane-attestation-test-root.pem").writeText(pem(rootCert))
        File("/tmp/bugbane-attestation-test.json").writeBytes(statement)
        File("/tmp/bugbane-attestation-test.p7s").writeBytes(signature)
        File("/tmp/bugbane-identity-test.pem").writeText(pem(identityCert) + pem(identityMid) + pem(rootCert))
        File("/tmp/bugbane-identity-test.p7s").writeBytes(identitySignature)
    }
}

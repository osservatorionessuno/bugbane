package org.osservatorionessuno.bugbane.timestamp

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1Set
import org.bouncycastle.asn1.ASN1TaggedObject
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.cms.jcajce.JcaSignerInfoGeneratorBuilder
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.json.JSONObject
import org.bouncycastle.util.encoders.Hex
import org.osservatorionessuno.bugbane.BuildConfig
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.qf.evidence.DigestData
import org.osservatorionessuno.qf.storage.AcquisitionIndex
import org.osservatorionessuno.qf.storage.EVIDENCE_DIR
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.AlgorithmParameterSpec
import java.security.spec.ECGenParameterSpec
import java.security.spec.RSAKeyGenParameterSpec
import java.time.Instant
import java.util.Base64

/**
 * Android key attestation of the acquisition. For each acquisition a fresh key is generated in
 * the device's secure hardware with the SHA-256 of the statement as attestation challenge, so
 * its certificate chain ([CHAIN_FILE]) is a snapshot of this phone at that moment: security
 * level, verified-boot state, bootloader lock, patch level, model, and the package, version and
 * signing certificate of this app, chaining to Google's hardware attestation root. The key signs
 * the statement ([STATEMENT_FILE], [SIGNATURE_FILE]) and is deleted. Analysts' phones also hold
 * an identity key, generated once and kept, that signs every statement ([IDENTITY_FILE],
 * [IDENTITY_SIGNATURE_FILE]) so its [fingerprint] links their acquisitions. All files join the
 * data group the timestamps cover. Attestation keys are batch keys: a chain identifies a model
 * and a state, never a unit.
 */
object KeyAttestation {
    const val KIND = "attestation"
    const val STATEMENT_FILE = "attestation.json"
    const val SIGNATURE_FILE = "attestation.p7s"
    const val CHAIN_FILE = "attestation.pem"
    const val IDENTITY_SIGNATURE_FILE = "identity.p7s"
    const val IDENTITY_FILE = "identity.pem"
    private val FILES = listOf(STATEMENT_FILE, SIGNATURE_FILE, CHAIN_FILE, IDENTITY_SIGNATURE_FILE, IDENTITY_FILE)
    private const val ATTEST_ALIAS = "bugbane.attest"
    private const val IDENTITY_ALIAS = "bugbane.identity"
    private const val PROBE_ALIAS = "bugbane.probe"
    private val OID = ASN1ObjectIdentifier("1.3.6.1.4.1.11129.2.1.17")

    /**
     * Writes the statement over [archiveRoot] for [acquisitionDir], its signatures and the chains,
     * and returns them as data objects for the commitment; empty when the device offers no
     * attestation. With [identity] the kept identity key signs too.
     */
    fun attest(acquisitionDir: File, archiveRoot: String, identity: Boolean): List<DigestData> {
        val dir = File(acquisitionDir, EVIDENCE_DIR).apply { mkdirs() }
        val ks = keyStore()
        val identityChain = if (identity) chain(ks, IDENTITY_ALIAS, ByteArray(32).also { SecureRandom().nextBytes(it) }) else null
        val index = AcquisitionIndex.readSidecar(acquisitionDir)
        val statement = JSONObject().apply {
            put("archive_root", archiveRoot)
            put("acquisition", index?.uuid ?: acquisitionDir.name)
            // What the acquired device reported over ADB: a claim of that device, not of this one.
            index?.device?.let { put("target", it.toJsonObject()) }
            put("app", JSONObject().put("version", BuildConfig.VERSION_NAME).put("code", BuildConfig.VERSION_CODE))
            identityChain?.let { put("identity", fingerprint(it.first())) }
            put("time", Instant.now().toString())
        }.toString(2).toByteArray()
        try {
            ks.deleteEntry(ATTEST_ALIAS)
            val chain = chain(ks, ATTEST_ALIAS, sha256(statement)) ?: return emptyList()
            // Everything is computed before anything is written: a statement without its signature would sit in the sidecar unverifiable.
            val signature = sign(statement, ks.getKey(ATTEST_ALIAS, null) as PrivateKey, chain.first())
            val identitySignature = identityChain?.let { sign(statement, ks.getKey(IDENTITY_ALIAS, null) as PrivateKey, it.first()) }
            File(dir, STATEMENT_FILE).writeBytes(statement)
            File(dir, SIGNATURE_FILE).writeBytes(signature)
            File(dir, CHAIN_FILE).writeText(pem(chain))
            if (identityChain != null && identitySignature != null) {
                File(dir, IDENTITY_SIGNATURE_FILE).writeBytes(identitySignature)
                File(dir, IDENTITY_FILE).writeText(pem(identityChain))
            }
        } finally {
            runCatching { ks.deleteEntry(ATTEST_ALIAS) }
        }
        return dataObjects(dir)
    }

    /** What this phone's attestation says about it right now, from a throwaway key; null without attestation. */
    fun deviceState(): Info? = runCatching {
        val ks = keyStore()
        try {
            ks.deleteEntry(PROBE_ALIAS)
            chain(ks, PROBE_ALIAS, ByteArray(32).also { SecureRandom().nextBytes(it) })?.let(::info)
        } finally {
            runCatching { ks.deleteEntry(PROBE_ALIAS) }
        }
    }.getOrNull()

    /** The identity key's fingerprint, generating the key on first use; null without attestation. */
    fun identityFingerprint(): String? =
        runCatching { chain(keyStore(), IDENTITY_ALIAS, ByteArray(32).also { SecureRandom().nextBytes(it) })?.let { fingerprint(it.first()) } }.getOrNull()

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** The chain of [alias], generated with [challenge] when missing: StrongBox first, then the TEE; device properties when the keystore accepts the request. */
    private fun chain(ks: KeyStore, alias: String, challenge: ByteArray): List<X509Certificate>? =
        ks.getCertificateChain(alias)?.map { it as X509Certificate }
            ?: (if (alias == IDENTITY_ALIAS) IDENTITY_KINDS else ACQUISITION_KINDS).firstNotNullOfOrNull { kind ->
                listOf(true to true, true to false, false to true, false to false).firstNotNullOfOrNull { (strongBox, props) -> generate(ks, alias, challenge, kind, strongBox, props) }
            }

    /** A key algorithm the keystore may offer; tried in order, each in StrongBox before the TEE. */
    private class Kind(val algorithm: String, val spec: AlgorithmParameterSpec, val digest: String)
    private val EC_384 = Kind(KeyProperties.KEY_ALGORITHM_EC, ECGenParameterSpec("secp384r1"), KeyProperties.DIGEST_SHA384)
    private val EC_256 = Kind(KeyProperties.KEY_ALGORITHM_EC, ECGenParameterSpec("secp256r1"), KeyProperties.DIGEST_SHA256)
    private val RSA_3072 = Kind(KeyProperties.KEY_ALGORITHM_RSA, RSAKeyGenParameterSpec(3072, RSAKeyGenParameterSpec.F4), KeyProperties.DIGEST_SHA384)
    // P-384 or RSA-3072 where the hardware has them, P-256 otherwise (StrongBox only guarantees P-256 and RSA-2048).
    // The identity key is generated once, so a slow RSA generation is acceptable there and hedges the curve.
    private val ACQUISITION_KINDS = listOf(EC_384, EC_256)
    private val IDENTITY_KINDS = listOf(RSA_3072, EC_384, EC_256)

    /** The attestation files present in [evidenceDir], as the data objects they are in the export. */
    fun dataObjects(evidenceDir: File): List<DigestData> =
        FILES.map { File(evidenceDir, it) }.filter { it.isFile }.map { DigestData("META-INF/$EVIDENCE_DIR/${it.name}", sha256(it.readBytes())) }

    private fun generate(ks: KeyStore, alias: String, challenge: ByteArray, kind: Kind, strongBox: Boolean, props: Boolean): List<X509Certificate>? = runCatching {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(kind.spec)
            .setDigests(kind.digest)
            .setAttestationChallenge(challenge)
            .apply {
                if (kind.algorithm == KeyProperties.KEY_ALGORITHM_RSA) setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                if (strongBox) setIsStrongBoxBacked(true)
                if (props && Build.VERSION.SDK_INT >= 31) setDevicePropertiesAttestationIncluded(true)
            }
            .build()
        KeyPairGenerator.getInstance(kind.algorithm, "AndroidKeyStore").apply { initialize(spec) }.generateKeyPair()
        ks.getCertificateChain(alias).map { it as X509Certificate }
    }.getOrNull()

    /** The JCA signature algorithm matching [leaf]'s key: SHA-384 with RSA or P-384, SHA-256 with P-256. */
    fun signatureAlgorithm(leaf: X509Certificate): String = when (val pub = leaf.publicKey) {
        is RSAPublicKey -> "SHA384withRSA"
        is ECPublicKey -> if (pub.params.curve.field.fieldSize > 256) "SHA384withECDSA" else "SHA256withECDSA"
        else -> "SHA256withECDSA"
    }

    /** Detached CMS SignedData over [statement] by [key], naming [leaf] but not embedding it: the verifier takes the signer from the chain. */
    fun sign(statement: ByteArray, key: PrivateKey, leaf: X509Certificate): ByteArray {
        val signer = JcaContentSignerBuilder(signatureAlgorithm(leaf)).build(key)
        val gen = CMSSignedDataGenerator().apply { addSignerInfoGenerator(JcaSignerInfoGeneratorBuilder(JcaDigestCalculatorProviderBuilder().build()).build(signer, leaf)) }
        return gen.generate(CMSProcessableByteArray(statement), false).encoded
    }

    /** Whether [signature] is the chain leaf's signature over [statement]. */
    fun signed(statement: ByteArray, signature: ByteArray, leaf: X509Certificate): Boolean = runCatching {
        val signers = CMSSignedData(CMSProcessableByteArray(statement), signature).signerInfos.signers
        signers.size == 1 && signers.first().verify(JcaSimpleSignerInfoVerifierBuilder().build(leaf))
    }.getOrDefault(false)

    /** SHA-256 of a certificate's public key, hex; for the identity key, the same on every acquisition this phone attests. */
    fun fingerprint(leaf: X509Certificate): String = Hex.toHexString(sha256(leaf.publicKey.encoded))

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /** What the attestation states. Hardware-enforced values win over software-enforced ones. */
    class Info(
        val securityLevel: Int, // 0 software, 1 TEE, 2 StrongBox
        val challenge: ByteArray,
        val bootState: Int?, // 0 verified, 1 self-signed, 2 unverified, 3 failed
        val locked: Boolean?,
        val osVersion: Int?,
        val osPatchLevel: Int?,
        val brand: String?,
        val model: String?,
        val packages: List<Pair<String, Long>>,
        val signerDigests: List<ByteArray>,
        /** SHA-256 of the leaf's public key, hex: the same on every acquisition this phone attests. */
        val fingerprint: String,
    )

    fun chain(pem: String): List<X509Certificate> {
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificates(ByteArrayInputStream(pem.toByteArray())).map { it as X509Certificate }
    }

    /** The extension nearest the root is the one the secure hardware issued; later ones could be an attacker's. */
    fun info(chain: List<X509Certificate>): Info? =
        chain.asReversed().firstNotNullOfOrNull { c -> c.getExtensionValue(OID.id)?.let { runCatching { parse(ASN1OctetString.getInstance(it).octets, fingerprint(chain.first())) }.getOrNull() } }

    /**
     * Whether every certificate is signed by the next and the last one's key is one of
     * [anchorsPem]. Validity periods are not checked: Google keeps expired factory roots trusted.
     */
    fun chainsTo(chain: List<X509Certificate>, anchorsPem: String): Boolean = runCatching {
        if (chain.isEmpty()) return false
        for (i in 0 until chain.size - 1) chain[i].verify(chain[i + 1].publicKey)
        val root = chain.last()
        root.verify(root.publicKey)
        val anchors = chain(anchorsPem).map { it.publicKey.encoded.toList() }
        root.publicKey.encoded.toList() in anchors
    }.getOrDefault(false)

    fun googleRoots(context: Context): String = context.resources.openRawResource(R.raw.attestation_roots).bufferedReader().readText()

    private fun parse(der: ByteArray, fingerprint: String): Info {
        val kd = ASN1Sequence.getInstance(der)
        val securityLevel = ASN1Enumerated.getInstance(kd.getObjectAt(1)).value.toInt()
        val challenge = ASN1OctetString.getInstance(kd.getObjectAt(4)).octets
        val software = authorizations(ASN1Sequence.getInstance(kd.getObjectAt(6)))
        val hardware = authorizations(ASN1Sequence.getInstance(kd.getObjectAt(7)))
        fun field(tag: Int) = hardware[tag] ?: software[tag]
        val rot = field(704)?.let { ASN1Sequence.getInstance(it) }
        val appId = field(709)?.let { ASN1Sequence.getInstance(ASN1OctetString.getInstance(it).octets) }
        val packages = appId?.let { ASN1Set.getInstance(it.getObjectAt(0)).map { p -> val s = ASN1Sequence.getInstance(p); String(ASN1OctetString.getInstance(s.getObjectAt(0)).octets) to ASN1Integer.getInstance(s.getObjectAt(1)).value.toLong() } }.orEmpty()
        val digests = appId?.let { ASN1Set.getInstance(it.getObjectAt(1)).map { d -> ASN1OctetString.getInstance(d).octets } }.orEmpty()
        return Info(
            securityLevel = securityLevel,
            challenge = challenge,
            bootState = rot?.let { ASN1Enumerated.getInstance(it.getObjectAt(2)).value.toInt() },
            locked = rot?.let { ASN1Boolean.getInstance(it.getObjectAt(1)).isTrue },
            osVersion = field(705)?.let { ASN1Integer.getInstance(it).value.toInt() },
            osPatchLevel = field(706)?.let { ASN1Integer.getInstance(it).value.toInt() },
            brand = field(710)?.let { String(ASN1OctetString.getInstance(it).octets) },
            model = field(717)?.let { String(ASN1OctetString.getInstance(it).octets) },
            packages = packages,
            signerDigests = digests,
            fingerprint = fingerprint,
        )
    }

    private fun authorizations(list: ASN1Sequence): Map<Int, org.bouncycastle.asn1.ASN1Object> =
        list.mapNotNull { it as? ASN1TaggedObject }.associate { it.tagNo to it.explicitBaseObject }

    private fun pem(chain: List<X509Certificate>) = chain.joinToString("") { "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(it.encoded) + "\n-----END CERTIFICATE-----\n" }
}

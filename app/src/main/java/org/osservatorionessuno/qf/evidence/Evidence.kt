package org.osservatorionessuno.qf.evidence

import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.operator.DigestCalculator
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder
import org.bouncycastle.tsp.TimeStampRequestGenerator
import org.bouncycastle.tsp.TimeStampResponse
import org.bouncycastle.tsp.ers.ERSArchiveTimeStampGenerator
import org.bouncycastle.tsp.ers.ERSCachingData
import org.bouncycastle.tsp.ers.ERSDataGroup
import org.bouncycastle.tsp.ers.ERSEvidenceRecord
import org.bouncycastle.tsp.ers.ERSEvidenceRecordGenerator
import org.bouncycastle.util.encoders.Base64
import java.util.Date

/** A data object of the archive known by its sha256 only; the bytes are not needed to build or verify the tree. */
class DigestData(val name: String, val sha256: ByteArray) : ERSCachingData() {
    init { require(sha256.size == 32) { "sha256 expected for $name" } }
    override fun calculateHash(digestCalculator: DigestCalculator, previousChainHash: ByteArray?): ByteArray {
        // shortcut: hash renewal (a new algorithm over the bytes) needs the archive; not supported here.
        require(previousChainHash == null && digestCalculator.algorithmIdentifier.algorithm == NISTObjectIdentifiers.id_sha256) { "renewal needs the artifact bytes" }
        return sha256
    }
}

/**
 * Evidence Record Syntax (RFC 4998) over the archive's data objects: every artifact listed in
 * hashes.csv, hashes.csv itself and acquisition.json, each known by its sha256. They form one
 * ERS data group, so the root (the commitment every proof binds to) is the sha256 of their
 * sorted digests concatenated, and one record covers the whole archive while still proving
 * any single object. An RFC 3161 token over the root becomes the record's archive timestamp.
 */
object Evidence {
    const val MIMETYPE = "application/vnd.etsi.asic-e+zip"
    const val RECORD_MIME = "application/evidencerecord+ers"

    private val provider = JcaDigestCalculatorProviderBuilder().build()
    private fun sha256(id: AlgorithmIdentifier = AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256)): DigestCalculator = provider.get(id)

    /** The RFC 4998 hash-tree root over [objects], the imprint to timestamp. */
    fun root(objects: List<DigestData>): ByteArray {
        val gen = ERSArchiveTimeStampGenerator(sha256()).apply { addData(ERSDataGroup(objects)) }
        return gen.generateTimeStampRequest(TimeStampRequestGenerator()).messageImprintDigest
    }

    /** An evidence record (DER) whose archive timestamp is [tsr], a TimeStampResp over [root] of [objects]. */
    fun record(objects: List<DigestData>, tsr: ByteArray): ByteArray {
        val response = TimeStampResponse(tsr)
        // The generator compares algorithm identifiers byte for byte, and TSAs echo the request's
        // (openssl writes NULL parameters, BouncyCastle omits them), so take the token's own.
        val gen = ERSArchiveTimeStampGenerator(sha256(response.timeStampToken.timeStampInfo.hashAlgorithm)).apply { addData(ERSDataGroup(objects)) }
        val archiveTimeStamp = gen.generateArchiveTimeStamp(response)
        return ERSEvidenceRecordGenerator(provider).generate(archiveTimeStamp).encoded
    }

    /** Throws unless [record] proves [data] existed at [at]. */
    fun validatePresent(record: ByteArray, data: DigestData, at: Date) =
        ERSEvidenceRecord(record, provider).validatePresent(data, at)

    /** ETSI EN 319 162 ASiC evidence-record manifest: the data objects with their digests and the record they belong to. */
    fun manifest(objects: List<DigestData>, recordUri: String): ByteArray {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<asic:ASiCManifest xmlns:asic=\"http://uri.etsi.org/02918/v1.2.1#\" xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\">\n")
        sb.append("  <asic:SigReference MimeType=\"$RECORD_MIME\" URI=\"${xml(recordUri)}\"/>\n")
        for (o in objects) {
            sb.append("  <asic:DataObjectReference URI=\"${xml(o.name)}\">\n")
            sb.append("    <ds:DigestMethod Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha256\"/>\n")
            sb.append("    <ds:DigestValue>${Base64.toBase64String(o.sha256)}</ds:DigestValue>\n")
            sb.append("  </asic:DataObjectReference>\n")
        }
        sb.append("</asic:ASiCManifest>\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
}

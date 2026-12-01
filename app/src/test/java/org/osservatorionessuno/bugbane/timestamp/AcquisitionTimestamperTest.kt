package org.osservatorionessuno.bugbane.timestamp

import org.bouncycastle.tsp.TSPAlgorithms
import org.bouncycastle.tsp.TSPValidationException
import org.bouncycastle.tsp.TimeStampRequest
import org.bouncycastle.util.encoders.Hex
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.libbhttp.BhttpResponse
import org.osservatorionessuno.qf.storage.HASHES_DIGEST_FILE
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Base64

// Real DigiCert and Sectigo replies (captured 2026-10-02, no nonce, certs included) for the
// imprint sha256("bugbane timestamp fixture"); the request is rebuilt here and must match them.
class AcquisitionTimestamperTest {
    @TempDir lateinit var tmp: File

    private val imprint = "6af4bb1a7795438f4174d4e91cd8dcc5cacb8be24549d2e6a8b9012bec821b62"

    private fun fixture(name: String) = javaClass.getResourceAsStream("/timestamp/$name.tsr")!!.readBytes()

    // Detached OTS proof header (magic, version 1, sha256 op) + digest + a stand-in for the calendar attestation.
    private fun ots(digest: String = imprint) =
        "\u0000OpenTimestamps\u0000\u0000Proof\u0000\u00bf\u0089\u00e2\u00e8\u0084\u00e8\u0092\u0094\u0001\u0008".toByteArray(Charsets.ISO_8859_1) +
            Hex.decode(digest) + byteArrayOf(0, 0, 0)

    private fun tsa(name: String, pool: String = "webpki") = JSONObject().put("tsa", name).put("pool", pool).put("tsr", Base64.getEncoder().encodeToString(fixture(name)))
    private fun otsEntry(proof: ByteArray) = JSONObject().put("ots", Base64.getEncoder().encodeToString(proof))

    private class Backend(val status: Int, val entries: List<JSONObject>) : UpdateTransport {
        var posted: ByteArray? = null
        override fun get(path: String): BhttpResponse = error("unused")
        override fun <T> getStream(path: String, consume: (Int, InputStream) -> T): T = error("unused")
        override fun post(path: String, contentType: String, body: ByteArray): BhttpResponse {
            assertEquals(AcquisitionTimestamper.PATH, path)
            assertEquals("application/timestamp-query", contentType)
            posted = body
            return BhttpResponse(status, emptyList(), JSONArray(entries).toString().toByteArray())
        }
    }

    private fun backend(status: Int, vararg entries: JSONObject) = Backend(status, entries.toList())

    private fun acquisition(digest: String = imprint): File {
        File(tmp, TIMESTAMPS_DIR).mkdirs()
        File(tmp, "$TIMESTAMPS_DIR/$HASHES_DIGEST_FILE").writeText(digest)
        return tmp
    }

    private fun stored(name: String) = File(tmp, "$TIMESTAMPS_DIR/$name")

    @Test
    fun `valid replies are verified and stored verbatim`() {
        val t = backend(200, tsa("digicert"), tsa("sectigo", "eidas"), otsEntry(ots()))
        assertFalse(AcquisitionTimestamper.complete(acquisition()))
        assertEquals(3, AcquisitionTimestamper.request(tmp, t, nonce = null))
        assertTrue(stored("digicert.webpki.tsr").readBytes().contentEquals(fixture("digicert")))
        assertTrue(stored("sectigo.eidas.tsr").readBytes().contentEquals(fixture("sectigo")))
        assertTrue(stored(AcquisitionTimestamper.OTS_FILE).readBytes().contentEquals(ots()))
        assertTrue(AcquisitionTimestamper.complete(tmp))
        // Same request openssl ts -query -sha256 -no_nonce -cert would send.
        val tsq = TimeStampRequest(t.posted)
        assertEquals(TSPAlgorithms.SHA256, tsq.messageImprintAlgOID)
        assertEquals(imprint, Hex.toHexString(tsq.messageImprintDigest))
        assertTrue(tsq.certReq)
        assertNull(tsq.nonce)
    }

    @Test
    fun `complete needs a token from every pool, later replies add what is missing and never replace a file`() {
        assertEquals(1, AcquisitionTimestamper.request(acquisition(), backend(200, tsa("digicert")), nonce = null))
        assertFalse(AcquisitionTimestamper.complete(tmp))
        // A second webpki token and the proof: still no eidas token.
        assertEquals(2, AcquisitionTimestamper.request(tmp, backend(200, tsa("sectigo"), otsEntry(ots())), nonce = null))
        assertFalse(AcquisitionTimestamper.complete(tmp))
        assertEquals(1, AcquisitionTimestamper.request(tmp, backend(200, tsa("sectigo", "eidas"), otsEntry(ots())), nonce = null))
        assertTrue(AcquisitionTimestamper.complete(tmp))
        assertEquals(0, AcquisitionTimestamper.request(tmp, backend(200, tsa("sectigo", "eidas"), otsEntry(ots())), nonce = null))
        assertTrue(stored("sectigo.eidas.tsr").readBytes().contentEquals(fixture("sectigo")))
    }

    @Test
    fun `reply over a different imprint is rejected`() {
        val dir = acquisition(imprint.replace('6', '7'))
        assertThrows(TSPValidationException::class.java) { AcquisitionTimestamper.request(dir, backend(200, tsa("digicert")), nonce = null) }
        assertFalse(stored("digicert.webpki.tsr").exists())
        assertThrows(IllegalArgumentException::class.java) { AcquisitionTimestamper.request(dir, backend(200, otsEntry(ots())), nonce = null) }
        assertFalse(stored(AcquisitionTimestamper.OTS_FILE).exists())
    }

    @Test
    fun `reply without the requested nonce is rejected`() {
        assertThrows(TSPValidationException::class.java) { AcquisitionTimestamper.request(acquisition(), backend(200, tsa("digicert"))) }
    }

    @Test
    fun `backend error surfaces as IOException`() {
        assertThrows(IOException::class.java) { AcquisitionTimestamper.request(acquisition(), backend(502), nonce = null) }
    }
}

package org.osservatorionessuno.bugbane.timestamp

import org.bouncycastle.tsp.TSPAlgorithms
import org.bouncycastle.tsp.TimeStampRequest
import org.bouncycastle.util.encoders.Hex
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
import org.osservatorionessuno.qf.storage.COMMITMENT_FILE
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
    private val ALL = AcquisitionTimestamper.KINDS

    private fun fixture(name: String) = javaClass.getResourceAsStream("/timestamp/$name.tsr")!!.readBytes()

    // Detached OTS proof header (magic, version 1, sha256 op) + digest + a stand-in for the calendar attestation.
    private fun ots(digest: String = imprint) =
        "\u0000OpenTimestamps\u0000\u0000Proof\u0000\u00bf\u0089\u00e2\u00e8\u0084\u00e8\u0092\u0094\u0001\u0008".toByteArray(Charsets.ISO_8859_1) +
            Hex.decode(digest) + byteArrayOf(0, 0, 0)

    private fun tsa(name: String) = JSONObject().put("tsa", name).put("tsr", Base64.getEncoder().encodeToString(fixture(name)))
    private fun otsEntry(proof: ByteArray) = JSONObject().put("calendar", "alice").put("ots", Base64.getEncoder().encodeToString(proof))
    private fun error(why: String) = JSONObject().put("error", why)

    private class Backend(val status: Int, val reply: JSONObject) : UpdateTransport {
        var posted: ByteArray? = null
        var path: String? = null
        override fun get(path: String): BhttpResponse = error("unused")
        override fun <T> getStream(path: String, consume: (Int, InputStream) -> T): T = error("unused")
        override fun post(path: String, contentType: String, body: ByteArray): BhttpResponse {
            assertTrue(path.startsWith(AcquisitionTimestamper.PATH + "?want="), path)
            assertEquals("application/timestamp-query", contentType)
            this.path = path
            posted = body
            return BhttpResponse(status, emptyList(), reply.toString().toByteArray())
        }
    }

    private fun backend(status: Int, vararg kinds: Pair<String, JSONObject>) = Backend(status, JSONObject().apply { kinds.forEach { put(it.first, it.second) } })

    private fun acquisition(digest: String = imprint): File {
        File(tmp, TIMESTAMPS_DIR).mkdirs()
        File(tmp, "$TIMESTAMPS_DIR/$COMMITMENT_FILE").writeText(digest)
        return tmp
    }

    private fun stored(name: String) = File(tmp, "$TIMESTAMPS_DIR/$name")

    @Test
    fun `valid replies are verified and stored verbatim`() {
        val t = backend(200, "webpki" to tsa("digicert"), "eidas" to tsa("sectigo"), "ots" to otsEntry(ots()))
        assertEquals(listOf("webpki", "eidas", "ots"), AcquisitionTimestamper.missing(acquisition()))
        assertEquals(3, AcquisitionTimestamper.request(tmp, t, ALL, nonce = null))
        assertEquals("${AcquisitionTimestamper.PATH}?want=webpki,eidas,ots", t.path)
        assertTrue(stored("digicert.webpki.tsr").readBytes().contentEquals(fixture("digicert")))
        assertTrue(stored("sectigo.eidas.tsr").readBytes().contentEquals(fixture("sectigo")))
        assertTrue(stored(AcquisitionTimestamper.OTS_FILE).readBytes().contentEquals(ots()))
        assertTrue(AcquisitionTimestamper.complete(tmp, ALL))
        // Same request openssl ts -query -sha256 -no_nonce -cert would send.
        val tsq = TimeStampRequest(t.posted)
        assertEquals(TSPAlgorithms.SHA256, tsq.messageImprintAlgOID)
        assertEquals(imprint, Hex.toHexString(tsq.messageImprintDigest))
        assertTrue(tsq.certReq)
        assertNull(tsq.nonce)
    }

    @Test
    fun `only the missing kinds are asked for, failures are retried later and files are never replaced`() {
        val first = backend(200, "webpki" to tsa("digicert"), "eidas" to error("belgium: HTTP 502; izenpe: HTTP 503"), "ots" to error("alice: HTTP 504"))
        assertEquals(1, AcquisitionTimestamper.request(acquisition(), first, ALL, nonce = null))
        assertEquals(listOf("eidas", "ots"), AcquisitionTimestamper.missing(tmp))
        val second = backend(200, "eidas" to tsa("sectigo"), "ots" to otsEntry(ots()), "webpki" to tsa("sectigo"))
        assertEquals(2, AcquisitionTimestamper.request(tmp, second, ALL, nonce = null))
        assertEquals("${AcquisitionTimestamper.PATH}?want=eidas,ots", second.path)
        assertFalse(stored("sectigo.webpki.tsr").exists())
        assertTrue(AcquisitionTimestamper.complete(tmp, ALL))
        // Nothing missing: no request at all.
        val third = backend(200)
        assertEquals(0, AcquisitionTimestamper.request(tmp, third, ALL, nonce = null))
        assertNull(third.path)
        assertTrue(stored("sectigo.eidas.tsr").readBytes().contentEquals(fixture("sectigo")))
    }

    @Test
    fun `only the wanted kinds are asked for, and none means no request`() {
        val t = backend(200, "webpki" to tsa("digicert"), "eidas" to tsa("sectigo"), "ots" to otsEntry(ots()))
        assertEquals(1, AcquisitionTimestamper.request(acquisition(), t, listOf("webpki"), nonce = null))
        assertEquals("${AcquisitionTimestamper.PATH}?want=webpki", t.path)
        assertTrue(AcquisitionTimestamper.complete(tmp, listOf("webpki")))
        assertFalse(AcquisitionTimestamper.complete(tmp, ALL))
        assertFalse(stored("sectigo.eidas.tsr").exists())
        val none = backend(200, "eidas" to tsa("sectigo"))
        assertEquals(0, AcquisitionTimestamper.request(tmp, none, emptyList(), nonce = null))
        assertNull(none.path)
    }

    @Test
    fun `fixture tokens chain to a platform root, a self-signed stand-in does not`() {
        assertTrue(AcquisitionTimestamper.chainsToPlatformRoot(fixture("digicert")))
        assertTrue(AcquisitionTimestamper.chainsToPlatformRoot(fixture("sectigo")))
        assertFalse(AcquisitionTimestamper.chainsToPlatformRoot(ots()))
    }

    @Test
    fun `replies over a different imprint are rejected, without costing the valid kinds in the same reply`() {
        val dir = acquisition(imprint.replace('6', '7'))
        assertEquals(0, AcquisitionTimestamper.request(dir, backend(200, "webpki" to tsa("digicert"), "ots" to otsEntry(ots())), ALL, nonce = null))
        assertFalse(stored("digicert.webpki.tsr").exists())
        assertFalse(stored(AcquisitionTimestamper.OTS_FILE).exists())
        // A bad webpki token next to a good OTS proof over the right digest: the proof is still stored.
        val good = acquisition()
        assertEquals(1, AcquisitionTimestamper.request(good, backend(200, "webpki" to tsa("digicert"), "ots" to otsEntry(ots())), ALL))
        assertFalse(stored("digicert.webpki.tsr").exists(), "the fixture has no nonce, the request had one")
        assertTrue(stored(AcquisitionTimestamper.OTS_FILE).isFile)
    }

    @Test
    fun `reply without the requested nonce is rejected`() {
        assertEquals(0, AcquisitionTimestamper.request(acquisition(), backend(200, "webpki" to tsa("digicert")), ALL))
        assertFalse(stored("digicert.webpki.tsr").exists())
    }

    @Test
    fun `backend error surfaces as IOException`() {
        assertThrows(IOException::class.java) { AcquisitionTimestamper.request(acquisition(), backend(502), ALL, nonce = null) }
    }
}

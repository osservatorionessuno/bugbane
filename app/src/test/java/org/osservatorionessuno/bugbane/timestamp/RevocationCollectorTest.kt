package org.osservatorionessuno.bugbane.timestamp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.libbhttp.BhttpResponse
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.io.File
import java.io.InputStream

// digicert.tsr (2026-10-02) carries a three-certificate chain; digicert-L0.crl (2026-11-25) and
// digicert-L0.ocsp (good) are the real revocation data for its signer, captured 2026-12-02.
class RevocationCollectorTest {
    @TempDir lateinit var tmp: File

    private fun fixture(name: String) = javaClass.getResourceAsStream("/timestamp/$name")!!.readBytes()

    private class Gateway(val crl: Map<String, Int>, val ocsp: Map<String, Int>) : UpdateTransport {
        val requests = mutableListOf<String>()
        override fun <T> getStream(path: String, consume: (Int, InputStream) -> T): T = error("unused")
        override fun get(path: String): BhttpResponse {
            requests += "GET $path"
            val status = crl[path] ?: 404
            return BhttpResponse(status, emptyList(), if (status == 200) javaClass.getResourceAsStream("/timestamp/digicert-L0.crl")!!.readBytes() else ByteArray(0))
        }
        override fun post(path: String, contentType: String, body: ByteArray): BhttpResponse {
            requests += "POST $path"
            assertEquals("application/ocsp-request", contentType)
            assertTrue(body.size in 60..200, "an OCSP request")
            val status = ocsp[path] ?: 404
            return BhttpResponse(status, emptyList(), if (status == 200) javaClass.getResourceAsStream("/timestamp/digicert-L0.ocsp")!!.readBytes() else ByteArray(0))
        }
    }

    private fun sidecar(): File = File(tmp, TIMESTAMPS_DIR).apply { mkdirs(); File(this, "digicert.webpki.tsr").writeBytes(fixture("digicert.tsr")) }

    @Test
    fun `every chain level is asked for, data dated after the token settles it, nothing is refetched`() {
        val dir = sidecar()
        val gw = Gateway(crl = mapOf("/v1/crl/digicert/0" to 200, "/v1/crl/digicert/1" to 200), ocsp = mapOf("/v1/ocsp/digicert/0" to 200))
        assertTrue(RevocationCollector.collect(tmp, gw))
        assertEquals(
            listOf("GET /v1/crl/digicert/0", "POST /v1/ocsp/digicert/0", "GET /v1/crl/digicert/1", "POST /v1/ocsp/digicert/1", "GET /v1/crl/digicert/2", "POST /v1/ocsp/digicert/2"),
            gw.requests,
        )
        assertEquals(
            listOf("digicert.webpki.L0.crl", "digicert.webpki.L0.ocsp", "digicert.webpki.L1.crl", "digicert.webpki.tsr"),
            dir.list()!!.sorted(),
        )
        assertTrue(File(dir, "digicert.webpki.L0.ocsp").readBytes().contentEquals(fixture("digicert-L0.ocsp")))
        // Settled levels are not asked again; a level the gateway had nothing for is probed again in case a route appeared.
        gw.requests.clear()
        assertTrue(RevocationCollector.collect(tmp, gw))
        assertEquals(listOf("GET /v1/crl/digicert/2", "POST /v1/ocsp/digicert/2"), gw.requests)
    }

    @Test
    fun `a level the gateway can serve but did not is left open, one it has no route for is not`() {
        sidecar()
        val down = Gateway(crl = mapOf("/v1/crl/digicert/0" to 503), ocsp = emptyMap())
        assertFalse(RevocationCollector.collect(tmp, down), "level 0 has a CRL route that failed")
        val none = Gateway(crl = emptyMap(), ocsp = emptyMap())
        assertTrue(RevocationCollector.collect(tmp, none), "nothing relayed for any level: nothing to wait for")
    }
}

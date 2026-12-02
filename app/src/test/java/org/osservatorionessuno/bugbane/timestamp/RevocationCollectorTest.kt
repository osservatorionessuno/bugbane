package org.osservatorionessuno.bugbane.timestamp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.osservatorionessuno.bugbane.update.UpdateTransport
import org.osservatorionessuno.libbhttp.BhttpResponse
import org.osservatorionessuno.qf.evidence.FakeCa
import org.osservatorionessuno.qf.evidence.FakeTsa
import org.osservatorionessuno.qf.storage.TIMESTAMPS_DIR
import java.util.Date
import java.io.File
import java.io.InputStream

// digicert.tsr (2026-10-02) carries a three-certificate chain; digicert-L0.crl (2026-11-25) and
// digicert-L0.ocsp (good) are the real revocation data for its signer, captured 2026-12-02.
class RevocationCollectorTest {
    @TempDir lateinit var tmp: File

    private fun fixture(name: String) = javaClass.getResourceAsStream("/timestamp/$name")!!.readBytes()

    /** Routes to (status, body); a missing route is 404. */
    private class Gateway(val crl: Map<String, Pair<Int, ByteArray>>, val ocsp: Map<String, Pair<Int, ByteArray>>) : UpdateTransport {
        val requests = mutableListOf<String>()
        override fun <T> getStream(path: String, consume: (Int, InputStream) -> T): T = error("unused")
        override fun get(path: String): BhttpResponse {
            requests += "GET $path"
            val (status, body) = crl[path] ?: (404 to ByteArray(0))
            return BhttpResponse(status, emptyList(), body)
        }
        override fun post(path: String, contentType: String, body: ByteArray): BhttpResponse {
            requests += "POST $path"
            assertEquals("application/ocsp-request", contentType)
            assertTrue(body.size in 60..200, "an OCSP request")
            val (status, reply) = ocsp[path] ?: (404 to ByteArray(0))
            return BhttpResponse(status, emptyList(), reply)
        }
    }

    private fun ok(name: String) = 200 to fixture(name)

    private fun sidecar(): File = File(tmp, TIMESTAMPS_DIR).apply { mkdirs(); File(this, "digicert.webpki.tsr").writeBytes(fixture("digicert.tsr")) }

    @Test
    fun `every chain level is asked for, data dated after the token settles it, nothing is refetched`() {
        val dir = sidecar()
        val gw = Gateway(crl = mapOf("/v1/crl/digicert/0" to ok("digicert-L0.crl"), "/v1/crl/digicert/1" to ok("digicert-L0.crl")), ocsp = mapOf("/v1/ocsp/digicert/0" to ok("digicert-L0.ocsp")))
        val outcome = RevocationCollector.collect(tmp, gw)
        // Level 0 settles on its own CRL and OCSP; level 1 got level 0's CRL, which its issuer did not sign, so it stays open.
        assertFalse(outcome.settled)
        assertEquals(emptyList<String>(), outcome.newlyRevoked)
        assertEquals(
            listOf("GET /v1/crl/digicert/0", "POST /v1/ocsp/digicert/0", "GET /v1/crl/digicert/1", "POST /v1/ocsp/digicert/1", "GET /v1/crl/digicert/2", "POST /v1/ocsp/digicert/2"),
            gw.requests,
        )
        // Level 1's CRL is level 0's, not signed by level 1's issuer: stored, but it settles nothing.
        assertEquals(
            listOf("digicert.webpki.L0.crl", "digicert.webpki.L0.ocsp", "digicert.webpki.L1.crl", "digicert.webpki.tsr"),
            dir.list()!!.sorted(),
        )
        assertTrue(File(dir, "digicert.webpki.L0.ocsp").readBytes().contentEquals(fixture("digicert-L0.ocsp")))
        // Settled levels are not asked again; unsettled or route-less ones are.
        gw.requests.clear()
        assertFalse(RevocationCollector.collect(tmp, gw).settled)
        assertEquals(listOf("GET /v1/crl/digicert/1", "POST /v1/ocsp/digicert/1", "GET /v1/crl/digicert/2", "POST /v1/ocsp/digicert/2"), gw.requests)
    }

    @Test
    fun `a level the gateway can serve but did not is left open, one it has no route for is not`() {
        sidecar()
        val down = Gateway(crl = mapOf("/v1/crl/digicert/0" to (503 to ByteArray(0))), ocsp = emptyMap())
        assertFalse(RevocationCollector.collect(tmp, down).settled, "level 0 has a CRL route that failed")
        val none = Gateway(crl = emptyMap(), ocsp = emptyMap())
        assertTrue(RevocationCollector.collect(tmp, none).settled, "nothing relayed for any level: nothing to wait for")
    }

    // --- signer status, with a BouncyCastle test CA issuing the signer, CRLs and OCSP responses

    private fun stamped(ca: FakeCa, serial: Long): Pair<File, Date> {
        val dir = File(tmp, TIMESTAMPS_DIR).apply { mkdirs() }
        val tsa = FakeTsa(ca, serial)
        val at = Date(System.currentTimeMillis() - 3_600_000L)
        File(dir, "fake.webpki.tsr").writeBytes(tsa.stamp(ByteArray(32) { 1 }, at))
        return dir to at
    }

    @Test
    fun `good CRL and OCSP after the token settle the signer and revoke nothing`() {
        val ca = FakeCa()
        val (dir, at) = stamped(ca, 7)
        val later = Date(at.time + 60_000)
        val gw = Gateway(crl = mapOf("/v1/crl/fake/0" to (200 to ca.crl(later))), ocsp = mapOf("/v1/ocsp/fake/0" to (200 to ca.ocsp(7, later))))
        val outcome = RevocationCollector.collect(tmp, gw)
        assertTrue(outcome.settled, "a single-level chain with verified data after the token")
        assertEquals(emptyList<String>(), outcome.newlyRevoked)
        assertFalse(File(dir, "fake.webpki.revoked").exists())
        assertFalse("webpki" in AcquisitionTimestamper.missing(tmp))
    }

    @Test
    fun `a verified CRL listing the signer writes the marker and the pool counts as missing again`() {
        val ca = FakeCa()
        val (dir, at) = stamped(ca, 7)
        val revokedAt = Date(at.time - 1_000)
        val gw = Gateway(crl = mapOf("/v1/crl/fake/0" to (200 to ca.crl(Date(at.time + 60_000), mapOf(7L to revokedAt)))), ocsp = emptyMap())
        val outcome = RevocationCollector.collect(tmp, gw)
        assertEquals(listOf("fake.webpki"), outcome.newlyRevoked)
        // CRL dates carry whole seconds.
        assertEquals(java.time.Instant.ofEpochMilli(revokedAt.time).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString(), File(dir, "fake.webpki.revoked").readText())
        assertTrue("webpki" in AcquisitionTimestamper.missing(tmp))
        assertTrue(File(dir, "fake.webpki.tsr").isFile, "the token is kept")
        // Not reported twice.
        assertEquals(emptyList<String>(), RevocationCollector.collect(tmp, gw).newlyRevoked)
    }

    @Test
    fun `a verified OCSP revoked status writes the marker too`() {
        val ca = FakeCa()
        val (dir, at) = stamped(ca, 7)
        val gw = Gateway(crl = emptyMap(), ocsp = mapOf("/v1/ocsp/fake/0" to (200 to ca.ocsp(7, Date(at.time + 60_000), revokedAt = Date(at.time + 30_000)))))
        assertEquals(listOf("fake.webpki"), RevocationCollector.collect(tmp, gw).newlyRevoked)
        assertTrue(File(dir, "fake.webpki.revoked").isFile)
    }

    @Test
    fun `a CRL from another key is stored but neither settles nor revokes`() {
        val ca = FakeCa()
        val (dir, at) = stamped(ca, 7)
        val forged = FakeCa("Fake CA").crl(Date(at.time + 60_000), mapOf(7L to at))
        val gw = Gateway(crl = mapOf("/v1/crl/fake/0" to (200 to forged)), ocsp = emptyMap())
        val outcome = RevocationCollector.collect(tmp, gw)
        assertFalse(outcome.settled)
        assertEquals(emptyList<String>(), outcome.newlyRevoked)
        assertTrue(File(dir, "fake.webpki.L0.crl").isFile)
        assertFalse(File(dir, "fake.webpki.revoked").exists())
    }
}

package org.osservatorionessuno.qf.evidence

import org.bouncycastle.tsp.TimeStampResponse
import org.bouncycastle.tsp.ers.ERSException
import org.bouncycastle.util.encoders.Hex
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.MessageDigest

class EvidenceTest {
    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    private fun fixture(name: String) = javaClass.getResourceAsStream("/timestamp/$name.tsr")!!.readBytes()

    // The captured DigiCert token's imprint; see AcquisitionTimestamperTest.
    private val imprint = Hex.decode("6af4bb1a7795438f4174d4e91cd8dcc5cacb8be24549d2e6a8b9012bec821b62")

    @Test
    fun `root of one data object is its digest, root of three matches the reference tree`() {
        assertArrayEquals(sha("a"), Evidence.root(listOf(DigestData("a", sha("a")))))
        // One RFC 4998 data group: sha256 of the sorted digests concatenated; computed independently in Python.
        val root = Evidence.root(listOf(DigestData("a", sha("a")), DigestData("b", sha("b")), DigestData("c", sha("c"))))
        assertEquals("46c4cf3be906323205e07cbafdad7e8927571191219c9e48b052ddc906d44495", Hex.toHexString(root))
        // Order of the objects does not matter.
        assertArrayEquals(root, Evidence.root(listOf(DigestData("c", sha("c")), DigestData("a", sha("a")), DigestData("b", sha("b")))))
    }

    @Test
    fun `a token over the root becomes an evidence record that proves each data object`() {
        val only = DigestData("getprop.txt", imprint)
        val record = Evidence.record(listOf(only), fixture("digicert"))
        val at = TimeStampResponse(fixture("digicert")).timeStampToken.timeStampInfo.genTime
        Evidence.validatePresent(record, only, at)
        assertThrows(ERSException::class.java) { Evidence.validatePresent(record, DigestData("other", sha("x")), at) }
        // A token over something else is refused.
        assertThrows(Exception::class.java) { Evidence.record(listOf(DigestData("a", sha("a"))), fixture("digicert")) }
    }

    @Test
    fun `the manifest lists every data object with its base64 digest and the record it belongs to`() {
        val xml = String(Evidence.manifest(listOf(DigestData("getprop.txt", sha("a")), DigestData("dumpsys/\"q\".txt", sha("b"))), "META-INF/evidencerecord001.ers"))
        assertTrue(xml.contains("URI=\"META-INF/evidencerecord001.ers\""))
        assertTrue(xml.contains("URI=\"getprop.txt\""))
        assertTrue(xml.contains("URI=\"dumpsys/&quot;q&quot;.txt\""))
        assertTrue(xml.contains(java.util.Base64.getEncoder().encodeToString(sha("b"))))
    }
}

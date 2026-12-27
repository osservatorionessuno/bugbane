package org.osservatorionessuno.bugbane.update

import android.util.Log
import org.osservatorionessuno.libbhttp.BhttpRequest
import org.osservatorionessuno.libbhttp.BhttpResponse
import org.osservatorionessuno.libbhttp.decodeResponseStream
import org.osservatorionessuno.libbhttp.encodeRequest
import org.osservatorionessuno.libohttp.KEM_MLKEM768_X25519
import org.osservatorionessuno.libohttp.MEDIA_TYPE_CHUNKED_REQUEST
import org.osservatorionessuno.libohttp.MEDIA_TYPE_CHUNKED_RESPONSE
import org.osservatorionessuno.libohttp.OhttpClient
import org.osservatorionessuno.libohttp.bouncycastle.BouncyCastleHpkeBackend
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * Oblivious HTTP transport for the indicator update feed, using the chunked variant
 * (draft-ietf-ohai-chunked-ohttp) for every request: response chunks are decrypted and released
 * as they arrive — each only after its own AEAD tag verified — so even the full bundle is never
 * held in memory. Chunked-ness is part of the gateway configuration the client knows, and per the
 * draft's consistency considerations (§7) there is no fallback to the non-chunked variant.
 *
 * Every request is encoded as BHTTP, encapsulated against the gateway's key config, and POSTed
 * through an Oblivious relay so the gateway never sees the client address. The key config is
 * shipped with the app ([EMBEDDED_KEY_CONFIG]).
 */
class OhttpTransport : UpdateTransport {
    // Post-quantum only: no fallback to the X25519 entry, which stays in the list for older apps.
    private val client: OhttpClient =
        OhttpClient.fromKeyConfigList(EMBEDDED_KEY_CONFIG, BouncyCastleHpkeBackend(), kems = listOf(KEM_MLKEM768_X25519))

    override fun get(path: String): BhttpResponse = getStream(path) { status, body -> BhttpResponse(status, emptyList(), body.readBytes()) }

    override fun post(path: String, contentType: String, body: ByteArray): BhttpResponse =
        exchange("POST", path, listOf("content-type" to contentType, "accept" to "*/*"), body) { status, resp ->
            BhttpResponse(status, emptyList(), resp.readBytes())
        }

    /**
     * Issue an oblivious GET for [path] (an absolute path on the update origin, e.g.
     * `/v1/update.json`) and hand the inner status and body to [consume] while the response
     * streams from the wire.
     */
    override fun <T> getStream(
        path: String,
        consume: (Int, InputStream) -> T,
    ): T = exchange("GET", path, listOf("accept" to "*/*", "accept-encoding" to "gzip"), null, consume)

    private fun <T> exchange(
        method: String,
        path: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?,
        consume: (Int, InputStream) -> T,
    ): T {
        val request = client.encapsulateChunkedRequest()
        val inner = encodeRequest(
            BhttpRequest(
                method = method,
                scheme = TARGET_SCHEME,
                authority = TARGET_AUTHORITY,
                path = path,
                headers = headers,
                body = body ?: ByteArray(0),
            ),
        )
        val wire = request.header + request.sealFinalChunk(inner)

        val conn = (URL(RELAY_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", MEDIA_TYPE_CHUNKED_RESPONSE)
            setRequestProperty("Content-Type", MEDIA_TYPE_CHUNKED_REQUEST)
            // Ask intermediaries (the relay) to forward the body progressively instead of buffering
            setRequestProperty("Incremental", "?1")
            doOutput = true
            setFixedLengthStreamingMode(wire.size)
        }
        try {
            conn.outputStream.use { it.write(wire) }
            val code = conn.responseCode
            if (code !in 200..299) {
                // Only the size is reported, so drain counting bytes — buffering would hand the
                // untrusted relay an unbounded allocation on the error path.
                val errSize = conn.errorStream?.use { drainCounting(it) } ?: 0L
                throw IOException("POST $RELAY_URL -> HTTP $code ($errSize bytes of error body)")
            }
            if (conn.contentType?.contains(MEDIA_TYPE_CHUNKED_RESPONSE) != true) {
                throw IOException("unexpected relay content type ${conn.contentType}")
            }
            conn.inputStream.use { raw ->
                val plaintext = request.decapsulateChunkedResponse(BoundedInputStream(raw, MAX_RESPONSE_BYTES, "relay response"))
                val response = decodeResponseStream(plaintext)
                Log.i(TAG, "$method $path -> inner status ${response.statusCode}")
                return consume(response.statusCode, decoded(response.headers, response.body))
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Apply the response's content-encoding. Only gzip is offered ([accept-encoding]); the body is
     * streamed through the decompressor and bounded, since a small gzip can expand hugely and the
     * bytes are unverified until the hash check downstream. An unencoded body passes through.
     */
    internal fun decoded(
        headers: List<Pair<String, String>>,
        body: InputStream,
        maxBytes: Long = MAX_DECOMPRESSED_BYTES,
    ): InputStream {
        val gzip = headers.any { it.first.equals("content-encoding", ignoreCase = true) && it.second.trim().equals("gzip", ignoreCase = true) }
        return if (gzip) BoundedInputStream(GZIPInputStream(body), maxBytes, "decompressed response") else body
    }

    /** Count [input]'s bytes without retaining them, giving up at [MAX_RESPONSE_BYTES]. */
    private fun drainCounting(input: InputStream): Long {
        val chunk = ByteArray(8 * 1024)
        var total = 0L
        while (total <= MAX_RESPONSE_BYTES) {
            val n = input.read(chunk)
            if (n < 0) break
            total += n
        }
        return total
    }

    /**
     * Caps how many bytes [input] can yield, throwing past [limit]. Used on the wire (a rogue relay
     * must not stream forever) and on the decompressed body (a small gzip must not expand without
     * bound). Both limits leave generous headroom over the real bundle size.
     */
    internal class BoundedInputStream(
        input: InputStream,
        private val limit: Long,
        private val what: String,
    ) : FilterInputStream(input) {
        private var total = 0L

        override fun read(): Int = super.read().also { if (it >= 0) count(1) }

        override fun read(
            b: ByteArray,
            off: Int,
            len: Int,
        ): Int = super.read(b, off, len).also { if (it > 0) count(it) }

        private fun count(n: Int) {
            total += n
            if (total > limit) throw IOException("$what exceeds $limit bytes")
        }
    }

    companion object {
        const val TAG = "OhttpTransport"

        /**
         * Gateway key config (RFC 9458 §3, the `application/ohttp-keys` length-prefixed list format),
         * shipped with the app. On key rotation, regenerate from `https://update.bugbane.org/ohttp-keys`
         * and ship the new bytes in an app update.
         * Two entries: key id 2 is MLKEM768-X25519 (X-Wing, post-quantum), key id 1 the original
         * X25519 key that older apps still use. This app only ever encapsulates to the X-Wing key.
         * sha256 = 98e9bc309c77c7b7a1bb2015001778b1f02490080e6c343a2db23d902ded9fb2 (pinned 2026-12-06).
         */
        internal val EMBEDDED_KEY_CONFIG: ByteArray =
            Base64.getDecoder().decode(
                """
                BM0CZHoWJ80KGlI0GYa3S3NrK8MBdCMQayNWIrgepTd7nJpOQKlVoIGuAgWru2J5pRz5GZo3ao7a6oef63ntBJ5sGQgRxLbA9q9D
                mJF80pLH9YlWenDqOTvjwiAphJxy8XfCe6RJuCbLmwZC3HpYNIaIps2tBba46Kj0yYgLk6C+JAJZ/EbwAcrYKIvn93Le8R5zkX8y
                +jQxnKLXtoyovJg8UsEVS8gx4HT15izTJDrXg0zLcpcu/LnRN4a6wQPA9glWpBhYGaAyu5LbBC1iwSIiZ62vUwy8khIN8Ysc3Ddy
                K5B2Ajroo7XtqhJhJA48Wkk32op0SyHio5Z1mqRMkWsAqi67M8IoMpqSNYcZgg+2l6DlsoJWJm3wp2dknI4RbJbIcSfSYHkpJZb0
                A4uuKl45l1mluZ27sYrK/GlwcJFdm1MijKGh1RQ8Jo89JEHlc0b/gLk3iAayghJRqIYCpkJKPKFY60Oe014HFQjJ0ZsR9RsglTYY
                wUrVRmisajhm9lXZlMHUum9sWiQ1ZszFSRtyawK70YHBO5zZUnh5XHgQ0FMzIGQXtQmbYELX0WrywrHkzMo3Q4Imc1+o0G/g4iFU
                SbNzVorU8k7X+1bP/F7IMwwFBoY17I6U0Jo4iTsb7Ksk40IZvLvPlCMIw7W0Fj2nJ8LS25WAPDmWh8uqLDXEsmQUBC1VwEPzQ3vi
                SMwuBQYo8AONpjVZKFcXg6YLIMi1AZNacKVXxMMpARahkbGfmmbJOTEnoce2QYhpUJk96bmC8q/EdIFKjLC0SS+75WHFCz4r1bHH
                Ki/y6Jtwq7skS5t88sm2VSi6BC48ahFgIZlaSW+RHGMu4ViLOqWPXHyaqYJGgwDUNnOIoAPR+w3QNat1MGyxBAX/mZcY52lOnL0b
                t5ytTCLYU6AQY4WiqqBI5ZotIBHEwFoU8mOqPLwOu056YzfaNZ4AkrkS2LRzkSOEs6np6obL01w9tXxs2ZiKALecVTIocIe0x1df
                EUbr0awDJcl2l11x3Fd4RhuxKqB+1VZlzHVraLCMxKiqsawIxXjqqETsMMyhGmUjq3fC56jYkXaDnMzOxB+AVmtGZJaG+XiNhzo0
                EpyUp7lZ2i0TtVVEOZ1uwFldCEYxmahtoAyx0qZNGysmM3n2FsQ+5X78V0yoyq6XXFizsZ5047Eo82Y0Ng6dcUxrmEfjWgo02c6i
                Sy7c1BSUx71L1CQR+ToF6pp1MLQLt1Mo5aTJlowM5C3iwzK42joHknOZDM6t2CfTOEQVkkCz9MnlqDA/kiu4R7EoqoL/TM1O+Ku4
                S0jYusQKJ7w94mtkE61o08nNlRqZuz+K9UGQy5+YMSdLE4eZyIPPBTGwGQO7QoxxAwgv+2EcuVYK2IWZh40namxqGl6biapwtqrs
                kza+MiVHqXgAvA8Tl29WwCCgDDV9aC142iaFFRUJBimd9HGfAYbq+C/viRFgMgBjl6hC0zKBrJfIlHkw1yOqVcIOsn+ccRiXyKjQ
                wYrh87jzMrtojF0kpDOOsQtwQTJporSgzBNNGxvZNcL7bYUmTn+7gO5OF9gJQrgFyQFORj9tjTcMv+W/YIc4lSKfCXnxBjcTVR6u
                cXHqgvRjribwXjPX8Zk25ywU7GM1AAgAAQABAAEAAwAtAQAgQ/3yqOZPyFCdPGTr6sIau22WBDup6Edmpfr24SiLMhMACAABAAEA
                AQAD
                """.trimIndent().replace("\n", ""),
            )

        /**
         * Oblivious relay resource that forwards encapsulated requests to our gateway. This relay
         * resource is configured to forward to the `/gateway` endpoint on [TARGET_AUTHORITY].
         */
        const val RELAY_URL = "https://relay.oblivious.network/moving-mist-26"

        /** Inner (gateway-side) request origin — where update.json / fulls / deltas live. */
        const val TARGET_SCHEME = "https"
        const val TARGET_AUTHORITY = "update.bugbane.org"

        private const val TIMEOUT_MS = 15_000

        /** Hard ceiling on the total wire bytes of a single relay response (128MB). */
        private const val MAX_RESPONSE_BYTES = 128L * 1024 * 1024

        /** Hard ceiling on a gzip-decompressed response body (128MB). */
        private const val MAX_DECOMPRESSED_BYTES = 128L * 1024 * 1024
    }
}

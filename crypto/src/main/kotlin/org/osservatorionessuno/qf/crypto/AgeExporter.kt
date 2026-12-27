package org.osservatorionessuno.qf.crypto

import org.osservatorionessuno.qf.crypto.age.AgeFormat
import org.osservatorionessuno.qf.crypto.age.Age
import org.osservatorionessuno.qf.crypto.age.AgePayload
import org.osservatorionessuno.qf.crypto.age.AgePrimitives
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import org.osservatorionessuno.qf.crypto.age.AgeIdentity
import org.osservatorionessuno.qf.crypto.age.AgeRecipient
import org.osservatorionessuno.qf.crypto.age.AgeStanza
import java.io.InputStream
import java.io.OutputStream

/**
 * Verbatim re-wrap export.
 *
 * Reads an at-rest bugbane archive, unwraps the age file key via one of
 * [identities] (verifying the at-rest header MAC), re-wraps that same file key
 * to [recipient] (e.g. an analyst's passphrase or X25519 key), and writes a
 * standard age file whose **payload is copied byte-for-byte**. The bulk
 * ciphertext is never decrypted or re-encrypted — only the file key is
 * re-wrapped and a fresh header MAC computed.
 */
object AgeExporter {
    fun export(atRest: InputStream, identities: List<AgeIdentity>, recipient: AgeRecipient, out: OutputStream) {
        val header = AgeFormat.parse(atRest)            // atRest is now positioned at the payload
        val fileKey = unwrap(identities, header.stanzas)
        AgeFormat.verifyMac(fileKey, header)
        AgeFormat.write(out, recipient.wrap(fileKey), fileKey)
        atRest.copyTo(out)                              // payload, verbatim
    }

    /**
     * Exact byte length [export] would produce for an at-rest archive of
     * [atRestTotalSize] bytes re-wrapped to [recipient] — without decrypting or
     * copying the payload. Since the payload is copied verbatim, the result is
     * (new header) + (payload = total − old header). Useful to answer an
     * `OpenableColumns.SIZE` query when streaming the export to a share target.
     */
    fun exportedSize(atRest: InputStream, identities: List<AgeIdentity>, recipient: AgeRecipient, atRestTotalSize: Long): Long {
        val header = AgeFormat.parse(atRest)
        val fileKey = unwrap(identities, header.stanzas)
        val newHeaderSize = AgeFormat.serializeHeader(recipient.wrap(fileKey), fileKey).size.toLong()
        return newHeaderSize + (atRestTotalSize - header.headerBytes)
    }

    /**
     * [export] with [extras] added as entries of the ZIP inside the payload: the decrypted
     * archive up to its central directory, then the new stored entries, the old directory
     * records, the new ones and a fresh end record, all encrypted as a **new age file** under a
     * fresh file key and nonce. Re-encrypting only the tail would reuse the at-rest stream key
     * with the same chunk counters over different plaintext, so the whole payload is redone;
     * the cost is one decrypt-and-encrypt pass, still streamed. Without extras this is exactly
     * [export].
     */
    fun exportAppending(file: File, identities: List<AgeIdentity>, recipient: AgeRecipient, extras: List<AppendedEntry>, out: OutputStream) {
        if (extras.isEmpty()) return file.inputStream().use { export(it, identities, recipient, out) }
        FileRandomAccess(file).use { access ->
            AgePayload.open(access, identities).use { payload ->
                val (cdOffset, tail) = appendedTail(payload, extras)
                // The encryptor closes what it writes to; the caller owns [out].
                val keepOpen = object : FilterOutputStream(out) {
                    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                    override fun close() = flush()
                }
                Age.encryptingStream(listOf(recipient), keepOpen).use { enc ->
                    payload.stream(0, cdOffset).copyTo(enc, 1 shl 16)
                    enc.write(tail)
                }
            }
        }
    }

    /** Exact byte length [exportAppending] would produce, without decrypting the payload body. */
    fun appendedSize(file: File, identities: List<AgeIdentity>, recipient: AgeRecipient, extras: List<AppendedEntry>): Long {
        if (extras.isEmpty()) return file.inputStream().use { exportedSize(it, identities, recipient, file.length()) }
        FileRandomAccess(file).use { access ->
            AgePayload.open(access, identities).use { payload ->
                val (cdOffset, tail) = appendedTail(payload, extras)
                // Header length depends on the recipient, not on the key.
                val anyKey = AgePrimitives.randomBytes(AgeFormat.FILE_KEY_SIZE)
                val header = AgeFormat.serializeHeader(recipient.wrap(anyKey), anyKey).size.toLong()
                val plain = cdOffset + tail.size
                // One tag per chunk; an exact multiple of the chunk size ends on a full final chunk.
                val cipher = (plain / PLAIN) * CIPHER + (plain % PLAIN).let { if (it > 0) it + TAG else 0 }
                return header + AgeFormat.PAYLOAD_NONCE_SIZE + cipher
            }
        }
    }

    private const val PLAIN = 65536L
    private const val TAG = 16L
    private const val CIPHER = PLAIN + TAG

    /** The plaintext ZIP from its central directory offset on, with [extras] inserted before the directory. */
    private fun appendedTail(payload: AgePayload, extras: List<AppendedEntry>): Pair<Long, ByteArray> {
        val tailLen = minOf(payload.length, ZipTail.MAX_TAIL.toLong()).toInt()
        val zip = ZipTail.parse(payload.read(payload.length - tailLen, tailLen), payload.length - tailLen)
        require(zip.cdSize <= Int.MAX_VALUE) { "central directory too large" }
        val tail = ByteArrayOutputStream()
        val (locals, offsets) = ZipTail.locals(extras, zip.cdOffset)
        tail.write(locals)
        tail.write(payload.read(zip.cdOffset, zip.cdSize.toInt()))
        val centrals = ZipTail.centrals(extras, offsets)
        tail.write(centrals)
        tail.write(ZipTail.end(zip.entries + extras.size, zip.cdOffset + locals.size, zip.cdSize + centrals.size, zip.zip64))
        return zip.cdOffset to tail.toByteArray()
    }

    private fun unwrap(identities: List<AgeIdentity>, stanzas: List<AgeStanza>): ByteArray =
        identities.firstNotNullOfOrNull { it.unwrap(stanzas) }
            ?: throw IllegalStateException("no usable recipient stanza in archive")
}

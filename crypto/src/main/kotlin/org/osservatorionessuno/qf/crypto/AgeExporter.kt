package org.osservatorionessuno.qf.crypto

import org.osservatorionessuno.qf.crypto.age.AgeFormat
import org.osservatorionessuno.qf.crypto.age.AgeIdentity
import org.osservatorionessuno.qf.crypto.age.AgeRecipient
import org.osservatorionessuno.qf.crypto.age.AgeStanza
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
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
        if (!rewrap(atRest, identities, recipient, out)) throw IllegalStateException(NO_STANZA)
    }

    /**
     * Re-wrap [archive] to [recipient] in place. The new file is written beside the
     * archive and renamed over it; a crash leaves either the old or the new one. The
     * file key is unchanged, so a cached one keeps opening it. Returns false and leaves
     * the archive untouched when none of [identities] opens it (already re-wrapped).
     */
    fun rewrapInPlace(archive: File, identities: List<AgeIdentity>, recipient: AgeRecipient): Boolean {
        val tmp = File(archive.parentFile, archive.name + ".tmp")
        try {
            val done = archive.inputStream().use { src ->
                FileOutputStream(tmp).use { out ->
                    rewrap(src, identities, recipient, out).also { out.fd.sync() }
                }
            }
            if (done && !tmp.renameTo(archive)) throw IOException("unable to replace ${archive.name}")
            return done
        } finally {
            tmp.delete() // no-op after the rename; removes a half-written copy otherwise
        }
    }

    private fun rewrap(atRest: InputStream, identities: List<AgeIdentity>, recipient: AgeRecipient, out: OutputStream): Boolean {
        val header = AgeFormat.parse(atRest)            // atRest is now positioned at the payload
        val fileKey = identities.firstNotNullOfOrNull { it.unwrap(header.stanzas) } ?: return false
        AgeFormat.verifyMac(fileKey, header)
        AgeFormat.write(out, recipient.wrap(fileKey), fileKey)
        atRest.copyTo(out)                              // payload, verbatim
        return true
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

    private const val NO_STANZA = "no usable recipient stanza in archive"

    private fun unwrap(identities: List<AgeIdentity>, stanzas: List<AgeStanza>): ByteArray =
        identities.firstNotNullOfOrNull { it.unwrap(stanzas) } ?: throw IllegalStateException(NO_STANZA)
}

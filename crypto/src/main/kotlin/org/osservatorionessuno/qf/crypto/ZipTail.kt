package org.osservatorionessuno.qf.crypto

import org.osservatorionessuno.qf.crypto.age.AgeFormatException
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.zip.CRC32

/** A small file appended to an exported archive, stored uncompressed as entry [name]. */
class AppendedEntry(val name: String, val bytes: ByteArray, val modifiedTime: Long = System.currentTimeMillis())

/**
 * The end of a ZIP as java.util.zip writes it: central directory, then (ZIP64 only) the
 * ZIP64 end record and its locator, then the end record. Offsets are plaintext offsets.
 */
internal class ZipTail(val entries: Long, val cdOffset: Long, val cdSize: Long, val zip64: Boolean) {
    companion object {
        private const val LOCAL_SIG = 0x04034b50
        private const val CENTRAL_SIG = 0x02014b50
        private const val EOCD_SIG = 0x06054b50
        private const val Z64_LOC_SIG = 0x07064b50
        private const val Z64_EOCD_SIG = 0x06064b50
        private const val MAX16 = 0xFFFFL
        private const val MAX32 = 0xFFFFFFFFL

        /** Longest tail that can hold the end records: a ZIP comment is at most 65535 bytes. */
        const val MAX_TAIL = 22 + 65535 + 20 + 56

        /** Parse the end records from [tail], the archive's last bytes starting at plaintext offset [tailStart]. */
        fun parse(tail: ByteArray, tailStart: Long): ZipTail {
            var p = tail.size - 22
            while (p >= 0 && le32(tail, p) != EOCD_SIG) p--
            if (p < 0) throw AgeFormatException("archive has no ZIP end record")
            var entries = le16(tail, p + 10).toLong()
            var cdSize = le32(tail, p + 12).toLong() and MAX32
            var cdOffset = le32(tail, p + 16).toLong() and MAX32
            val zip64 = p >= 20 && le32(tail, p - 20) == Z64_LOC_SIG
            if (zip64) {
                val r = le64(tail, p - 20 + 8) - tailStart
                if (r < 0 || r + 56 > tail.size || le32(tail, r.toInt()) != Z64_EOCD_SIG) throw AgeFormatException("bad ZIP64 end record")
                entries = le64(tail, r.toInt() + 32)
                cdSize = le64(tail, r.toInt() + 40)
                cdOffset = le64(tail, r.toInt() + 48)
            }
            return ZipTail(entries, cdOffset, cdSize, zip64)
        }

        /** Local headers and data for [extras] written back to back from offset [at]; returns the bytes and each entry's offset. */
        fun locals(extras: List<AppendedEntry>, at: Long): Pair<ByteArray, LongArray> {
            val out = ByteArrayOutputStream()
            val offsets = LongArray(extras.size)
            for ((i, e) in extras.withIndex()) {
                offsets[i] = at + out.size()
                val name = e.name.toByteArray(Charsets.UTF_8)
                out.le32(LOCAL_SIG); out.le16(20); out.le16(0x800); out.le16(0)
                out.le32(dosTime(e.modifiedTime)); out.le32(crc(e.bytes)); out.le32(e.bytes.size); out.le32(e.bytes.size)
                out.le16(name.size); out.le16(0)
                out.write(name); out.write(e.bytes)
            }
            return out.toByteArray() to offsets
        }

        /** Central directory records for [extras] whose local headers sit at [offsets]. */
        fun centrals(extras: List<AppendedEntry>, offsets: LongArray): ByteArray {
            val out = ByteArrayOutputStream()
            for ((i, e) in extras.withIndex()) {
                val name = e.name.toByteArray(Charsets.UTF_8)
                val far = offsets[i] >= MAX32
                val version = if (far) 45 else 20
                out.le32(CENTRAL_SIG); out.le16(version); out.le16(version); out.le16(0x800); out.le16(0)
                out.le32(dosTime(e.modifiedTime)); out.le32(crc(e.bytes)); out.le32(e.bytes.size); out.le32(e.bytes.size)
                out.le16(name.size); out.le16(if (far) 12 else 0); out.le16(0); out.le16(0); out.le16(0); out.le32(0)
                out.le32(if (far) MAX32 else offsets[i])
                out.write(name)
                if (far) { out.le16(1); out.le16(8); out.le64(offsets[i]) }
            }
            return out.toByteArray()
        }

        /** End records for a directory of [entries] entries at [cdOffset] spanning [cdSize] bytes; ZIP64 when [zip64] or any field overflows, as java.util.zip does. */
        fun end(entries: Long, cdOffset: Long, cdSize: Long, zip64: Boolean): ByteArray {
            val out = ByteArrayOutputStream()
            if (zip64 || entries >= MAX16 || cdOffset >= MAX32 || cdSize >= MAX32) {
                out.le32(Z64_EOCD_SIG); out.le64(44); out.le16(45); out.le16(45); out.le32(0); out.le32(0)
                out.le64(entries); out.le64(entries); out.le64(cdSize); out.le64(cdOffset)
                out.le32(Z64_LOC_SIG); out.le32(0); out.le64(cdOffset + cdSize); out.le32(1)
            }
            out.le32(EOCD_SIG); out.le16(0); out.le16(0)
            out.le16(minOf(entries, MAX16)); out.le16(minOf(entries, MAX16))
            out.le32(minOf(cdSize, MAX32)); out.le32(minOf(cdOffset, MAX32)); out.le16(0)
            return out.toByteArray()
        }

        private fun crc(b: ByteArray): Long = CRC32().apply { update(b) }.value

        private fun dosTime(epochMillis: Long): Long {
            val t = Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault())
            val year = maxOf(t.year, 1980)
            return (((year - 1980).toLong() shl 25) or (t.monthValue.toLong() shl 21) or (t.dayOfMonth.toLong() shl 16) or
                (t.hour.toLong() shl 11) or (t.minute.toLong() shl 5) or (t.second / 2).toLong())
        }

        private fun le16(b: ByteArray, p: Int): Int = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
        private fun le32(b: ByteArray, p: Int): Int = le16(b, p) or (le16(b, p + 2) shl 16)
        private fun le64(b: ByteArray, p: Int): Long = (le32(b, p).toLong() and MAX32) or ((le32(b, p + 4).toLong() and MAX32) shl 32)
        private fun ByteArrayOutputStream.le16(v: Long) { write((v and 0xFF).toInt()); write(((v ushr 8) and 0xFF).toInt()) }
        private fun ByteArrayOutputStream.le16(v: Int) = le16(v.toLong())
        private fun ByteArrayOutputStream.le32(v: Long) { le16(v and 0xFFFF); le16((v ushr 16) and 0xFFFF) }
        private fun ByteArrayOutputStream.le32(v: Int) = le32(v.toLong() and MAX32)
        private fun ByteArrayOutputStream.le64(v: Long) { le32(v and MAX32); le32((v ushr 32) and MAX32) }
    }
}

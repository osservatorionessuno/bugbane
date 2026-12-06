package org.osservatorionessuno.qf.storage

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import org.bouncycastle.util.encoders.Hex
import org.osservatorionessuno.qf.evidence.DigestData
import org.osservatorionessuno.qf.evidence.Evidence
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import org.json.JSONObject
import org.osservatorionessuno.qf.Utils
import org.osservatorionessuno.libmvt.common.ReopenableInput
import org.osservatorionessuno.qf.crypto.AgeZipArchiveReader
import org.osservatorionessuno.qf.crypto.AgeZipArchiveWriter
import org.osservatorionessuno.qf.crypto.age.AgeIdentity
import org.osservatorionessuno.qf.crypto.age.AgeRecipient

/** Timestamped acquisition log (androidqf's name), see AcquisitionLog. */
const val COMMAND_LOG_FILE: String = "command.log"

/** Single encrypted archive holding every artifact of an acquisition. */
const val ARCHIVE_FILE: String = "acquisition.age"

/*
    Writes artifacts as entries of one encrypted+compressed archive (a standard
    ZIP inside age) in the acquisition directory. The ZIP only exists as a
    transient stream inside the age encryptor, so artifact plaintext never
    touches disk; the file key is wrapped to [recipients] (the device acquisition
    identity — encrypting needs no secret and never prompts). [onFileKey] receives
    a copy of the fresh file key so the writer's session can read the archive back
    without unlocking the identity (see SessionKeyCache).
*/
class EncryptedAcquisitionWriter(
    private val acquisitionDir: File,
    recipients: List<AgeRecipient>,
    onFileKey: ((ByteArray) -> Unit)? = null,
    reserveBytes: Long = ACQUISITION_FREE_SPACE_RESERVE_BYTES,
    // Called as each artifact is opened, and closed; sha256 is null when it was truncated.
    private val onArtifactOpened: ((path: String) -> Unit)? = null,
    private val onArtifact: ((path: String, bytes: Long, sha256: String?) -> Unit)? = null,
) : ArtifactSink {
    private val writer = AgeZipArchiveWriter(FileOutputStream(File(acquisitionDir, ARCHIVE_FILE)), recipients, onFileKey).apply {
        putStoredEntry(MIMETYPE_FILE, Evidence.MIMETYPE.toByteArray(Charsets.US_ASCII))
    }
    private val writtenPaths = mutableSetOf<String>()
    // Every data object the commitment covers: artifacts as hashed, then the manifest and the index.
    private val objects = mutableListOf<DigestData>()
    val dataObjects: List<DigestData> get() = objects
    private var indexWritten = false
    private val hashManifest = ByteArrayOutputStream()
    private var hashManifestArchived = false
    private val guard = FreeSpaceGuard(reserveBytes) { availableAcquisitionBytes(acquisitionDir) }

    /** True once a write hit the free-space reserve. */
    val outOfSpace: Boolean get() = guard.tripped

    /** Artifacts the reserve cut short, in order; listed in the manifest with the digest of the bytes actually stored. */
    val truncatedArtifacts = mutableListOf<String>()

    /** Hex RFC 4998 root over the archive's data objects; null until the index is written. */
    var commitment: String? = null
        private set

    /** Proactively samples free space, tripping the guard if it is already low. */
    fun refreshOutOfSpace() = guard.checkNow()

    override fun openArtifact(path: String, modifiedTime: Long?): OutputStream {
        check(!hashManifestArchived) { "hash manifest already written" }
        val name = normalizeArtifactPath(path)
        if (isReservedArtifact(name) || !writtenPaths.add(name)) {
            throw IOException("Artifact already exists: $path")
        }
        onArtifactOpened?.invoke(name)
        lateinit var stream: DigestingOutputStream
        stream = DigestingOutputStream(writer.putEntry(name, modifiedTime), guard) { sha256 ->
            // Listed even when truncated, so everything in the archive is under the commitment; the index names the truncated ones.
            hashManifest.write(ArtifactHashes.formatLine(name, sha256).toByteArray(Charsets.UTF_8))
            objects += DigestData(name, Hex.decode(sha256))
            if (guard.tripped) truncatedArtifacts += name
            onArtifact?.invoke(name, stream.bytesWritten, sha256.takeUnless { guard.tripped })
        }
        return stream
    }

    override fun artifactExists(path: String): Boolean {
        val name = normalizeArtifactPath(path)
        return isReservedArtifact(name) || name in writtenPaths
    }

    override fun close() {
        archiveHashManifestIfNeeded()
        writer.close()
    }

    /**
     * Write [COMMAND_LOG_FILE], listed in the hash manifest like any artifact.
     * Bypasses the free-space guard: the log matters most when the disk filled up,
     * and the reserve is kept for finalizing.
     */
    @Throws(IOException::class)
    fun writeCommandLog(log: ByteArray) {
        check(!hashManifestArchived) { "hash manifest already written" }
        check(writtenPaths.add(COMMAND_LOG_FILE)) { "command log already written" }
        DigestingOutputStream(writer.putEntry(COMMAND_LOG_FILE)) { sha256 ->
            hashManifest.write(ArtifactHashes.formatLine(COMMAND_LOG_FILE, sha256).toByteArray(Charsets.UTF_8))
            objects += DigestData(COMMAND_LOG_FILE, Hex.decode(sha256))
        }.use { it.write(log) }
    }

    /** Write [index] as the final [METADATA_FILE] zip entry (before [close]). */
    @Throws(IOException::class)
    fun writeIndex(index: AcquisitionIndex) {
        check(!indexWritten) { "index already written" }
        archiveHashManifestIfNeeded()
        val json = Utils.toJsonString(index.toJsonObject()).toByteArray(Charsets.UTF_8)
        writer.putEntry(METADATA_FILE).use { it.write(json) }
        indexWritten = true
        index.writeSidecar(acquisitionDir)
        objects += DigestData(METADATA_FILE, MessageDigest.getInstance("SHA-256").digest(json))
        commitment = Hex.toHexString(Evidence.root(objects))
    }

    private fun archiveHashManifestIfNeeded() {
        if (hashManifestArchived || hashManifest.size() == 0) return
        writer.putEntry(HASHES_FILE).use { hashManifest.writeTo(it) }
        objects += DigestData(HASHES_FILE, MessageDigest.getInstance("SHA-256").digest(hashManifest.toByteArray()))
        hashManifestArchived = true
    }
}

/*
    Reads artifacts back out of the encrypted archive in a single streaming
    decrypt+unzip pass — bounded memory, and no plaintext written to disk.
*/
class EncryptedAcquisitionReader(
    private val acquisitionDir: File,
    private val identities: List<AgeIdentity>,
) : ArtifactReader {
    override fun forEachArtifact(block: (AcquisitionArtifact) -> Unit) {
        val archive = File(acquisitionDir, ARCHIVE_FILE)
        if (!archive.exists()) return
        AgeZipArchiveReader.forEachEntry(archive, identities) { name, modifiedTime, open ->
            val reopenable = ReopenableInput.of(name) { open() }
            block(AcquisitionArtifact(path = name, modifiedTime = modifiedTime, reopenable = reopenable))
        }
    }

    fun readIndex(): AcquisitionIndex? {
        var index: AcquisitionIndex? = null
        forEachArtifact { artifact ->
            if (artifact.path != METADATA_FILE) return@forEachArtifact
            index = AcquisitionIndex.fromJsonObject(
                JSONObject(artifact.reopenable.openStream().bufferedReader().use { it.readText() }),
            )
        }
        return index
    }

    fun readHashes(): List<Pair<String, String>>? {
        var hashes: List<Pair<String, String>>? = null
        forEachArtifact { artifact ->
            if (artifact.path != HASHES_FILE) return@forEachArtifact
            hashes = ArtifactHashes.parse(
                artifact.reopenable.openStream().bufferedReader().use { it.readText() },
            )
        }
        return hashes
    }

    override fun close(): Unit {
    }
}

/** Read [METADATA_FILE] from the archive, falling back to a legacy sidecar file. */
fun readAcquisitionIndex(acquisitionDir: File, identities: List<AgeIdentity>): AcquisitionIndex? {
    EncryptedAcquisitionReader(acquisitionDir, identities).use { reader ->
        reader.readIndex()?.let { return it }
    }
    val legacy = File(acquisitionDir, METADATA_FILE)
    if (!legacy.exists()) return null
    return try {
        AcquisitionIndex.fromJsonObject(JSONObject(legacy.readText(Charsets.UTF_8)))
    } catch (_: Exception) {
        null
    }
}

private fun normalizeArtifactPath(path: String): String {
    val normalized = path.replace('\\', '/').trimStart('/')
    require(normalized.isNotEmpty() && normalized.split('/').none { it.isEmpty() || it == ".." }) {
        "Invalid artifact path: $path"
    }
    return normalized
}

/*
    Reserved zip entry names must not be claimed by module artifacts.
*/
private fun isReservedArtifact(name: String): Boolean {
    if (name == METADATA_FILE) return true
    if (name == HASHES_FILE || name == COMMAND_LOG_FILE) return true
    if (name.startsWith("${AcquisitionIndex.ANALYSIS_DIR}/")) return true
    return false
}

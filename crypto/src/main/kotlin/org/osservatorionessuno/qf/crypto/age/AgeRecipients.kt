package org.osservatorionessuno.qf.crypto.age

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.InvalidCipherTextException
import org.osservatorionessuno.qf.crypto.Secret

/**
 * age spec "X25519 recipient" stanza:
 * ```
 *   -> X25519 base64(ephemeral share = X25519(eph secret, basepoint))
 *   encrypt[ HKDF[share || recipient pubkey, "age-encryption.org/v1/X25519"]
 *            ( X25519(eph secret, recipient pubkey) ) ]( file key )
 * ```
 * The body `encrypt[]` uses an all-zero nonce — safe because the wrap key is fresh
 * per stanza (fresh ephemeral). Low-order DH results are rejected (see `x25519`).
 */
class X25519Recipient(private val publicKey: ByteArray) : AgeRecipient {
    override fun wrap(fileKey: ByteArray): List<AgeStanza> {
        val ephemeral = AgePrimitives.randomBytes(32)
        val share = AgePrimitives.x25519Base(ephemeral)
        val shared = AgePrimitives.x25519(ephemeral, publicKey)
            ?: throw IllegalArgumentException("X25519 recipient is a low-order point")
        val wrapKey = AgePrimitives.hkdf(share + publicKey, shared, INFO, 32)
        try {
            val body = AgePrimitives.chachaSeal(wrapKey, ZERO_NONCE, fileKey)
            return listOf(AgeStanza("X25519", listOf(AgeFormat.encodeArg(share)), body))
        } finally {
            ephemeral.fill(0)
            shared.fill(0)
            wrapKey.fill(0)
        }
    }

    internal companion object {
        val INFO = "age-encryption.org/v1/X25519".toByteArray()
        val ZERO_NONCE = ByteArray(12)
    }
}

/**
 * age spec "MLKEM768-X25519 recipient" (X-Wing, the post-quantum hybrid) stanza:
 * ```
 *   -> mlkem768x25519 base64(enc)
 *   HPKE SealBase[X-Wing, HKDF-SHA-256, ChaCha20-Poly1305,
 *                 info = "age-encryption.org/mlkem768x25519"]( file key )
 * ```
 * The public key is the 1216-byte X-Wing encapsulation key (ML-KEM-768 ek || X25519 pk).
 * A file encrypted to this type SHOULD NOT also carry non-quantum-resistant stanzas.
 */
class MlKem768X25519Recipient(private val publicKey: ByteArray) : AgeRecipient {
    init { require(publicKey.size == PUBLIC_KEY_SIZE) { "invalid X-Wing public key size ${publicKey.size}" } }

    override fun wrap(fileKey: ByteArray): List<AgeStanza> {
        val hpke = AgePrimitives.xwingHpke()
        val (body, enc) = hpke.seal(hpke.deserializePublicKey(publicKey), INFO, EMPTY, fileKey, null, null, null)
        return listOf(AgeStanza(TYPE, listOf(AgeFormat.encodeArg(enc)), body))
    }

    internal companion object {
        const val TYPE = "mlkem768x25519"
        const val PUBLIC_KEY_SIZE = 1184 + 32
        const val ENC_SIZE = 1088 + 32
        val INFO = "age-encryption.org/mlkem768x25519".toByteArray()
        val EMPTY = ByteArray(0)
    }
}

/** Takes ownership of the 32-byte X-Wing [seed] (held off-heap in a [Secret] and zeroed on [destroy]). */
class MlKem768X25519Identity(seed: ByteArray) : DestroyableAgeIdentity {
    private val secret = Secret(seed)
    private val publicKey = withKeyPair { AgePrimitives.xwingHpke().serializePublicKey(it.public) }
    private var destroyed = false

    fun recipient(): MlKem768X25519Recipient = MlKem768X25519Recipient(publicKey)

    /** The X-Wing public key acquisitions are encrypted to. Safe to store in the clear. */
    fun publicKeyBytes(): ByteArray = publicKey.copyOf()

    override fun destroy() {
        destroyed = true
        secret.close()
    }

    // The expanded key pair lives only for the duration of [block]; its ML-KEM/X25519
    // secrets are released with it (XWingPrivateKeyParameters is Destroyable).
    private fun <T> withKeyPair(block: (AsymmetricCipherKeyPair) -> T): T =
        secret.withBytes { seed ->
            val kp = AgePrimitives.xwingHpke().deserializePrivateKey(seed, null)
            try {
                block(kp)
            } finally {
                (kp.private as? javax.security.auth.Destroyable)?.destroy()
            }
        }

    override fun unwrap(stanzas: List<AgeStanza>): ByteArray? {
        if (destroyed) return null
        for (s in stanzas) {
            if (s.type != MlKem768X25519Recipient.TYPE) continue
            // spec: a stanza of this type that is malformed is rejected, not skipped, and
            // the body size is checked before decrypting (partitioning oracle mitigation).
            if (s.args.size != 1) throw AgeFormatException("malformed mlkem768x25519 stanza")
            val enc = AgeFormat.decodeArg(s.args[0])
            if (enc.size != MlKem768X25519Recipient.ENC_SIZE) throw AgeFormatException("invalid mlkem768x25519 enc size ${enc.size}")
            if (s.body.size != AgeFormat.FILE_KEY_SIZE + 16) throw AgeFormatException("invalid mlkem768x25519 body size ${s.body.size}")
            val fileKey = withKeyPair { kp ->
                try {
                    AgePrimitives.xwingHpke().open(enc, kp, MlKem768X25519Recipient.INFO, MlKem768X25519Recipient.EMPTY, s.body, null, null, null)
                } catch (_: InvalidCipherTextException) {
                    null // not for this identity
                } catch (e: IllegalStateException) {
                    // BouncyCastle rejected the decapsulation; the spec's abort on an all-zero X25519 shared secret (low-order share) is one case.
                    throw AgeFormatException("mlkem768x25519 decapsulation rejected: ${e.message}")
                }
            }
            if (fileKey != null) return fileKey
        }
        return null
    }

    companion object { fun generate(): MlKem768X25519Identity = MlKem768X25519Identity(AgePrimitives.randomBytes(32)) }
}

/** Takes ownership of [secretKey] (held off-heap in a [Secret] and zeroed on [destroy]). */
class X25519Identity(secretKey: ByteArray) : DestroyableAgeIdentity {
    private val secret = Secret(secretKey)
    private val publicKey = secret.withBytes { AgePrimitives.x25519Base(it) }
    private var destroyed = false

    fun recipient(): X25519Recipient = X25519Recipient(publicKey)

    /** The X25519 public key acquisitions are encrypted to. Safe to store in the clear. */
    fun publicKeyBytes(): ByteArray = publicKey.copyOf()

    override fun destroy() {
        destroyed = true
        secret.close()
    }

    override fun unwrap(stanzas: List<AgeStanza>): ByteArray? {
        if (destroyed) return null
        return secret.withBytes { secretKey ->
            for (s in stanzas) {
                if (s.type != "X25519") continue
                // spec: a malformed X25519 stanza is rejected, not skipped; the body size is
                // checked before decrypting and an all-zero shared secret aborts the file.
                if (s.args.size != 1) throw AgeFormatException("malformed X25519 stanza")
                val share = AgeFormat.decodeArg(s.args[0])
                if (share.size != 32) throw AgeFormatException("invalid X25519 share size ${share.size}")
                if (s.body.size != AgeFormat.FILE_KEY_SIZE + 16) throw AgeFormatException("invalid X25519 body size ${s.body.size}")
                val shared = AgePrimitives.x25519(secretKey, share) ?: throw AgeFormatException("X25519 share is a low-order point")
                val wrapKey = AgePrimitives.hkdf(share + publicKey, shared, X25519Recipient.INFO, 32)
                try {
                    runCatching { AgePrimitives.chachaOpen(wrapKey, X25519Recipient.ZERO_NONCE, s.body) }
                        .getOrNull()?.let { return@withBytes it }
                } finally {
                    shared.fill(0)
                    wrapKey.fill(0)
                }
            }
            null
        }
    }

    companion object { fun generate(): X25519Identity = X25519Identity(AgePrimitives.randomBytes(32)) }
}

/**
 * Identity backed by an already-known file key — e.g. one retained in memory
 * right after writing the archive, so the writer's session can read it back
 * without unlocking any identity. Ignores the stanzas entirely; safe because
 * [AgePayload.open] verifies the header MAC with the returned key and rejects
 * any file this key does not belong to.
 */
class FileKeyIdentity(fileKey: ByteArray) : DestroyableAgeIdentity {
    private val secret: Secret
    private var destroyed = false

    init {
        require(fileKey.size == AgeFormat.FILE_KEY_SIZE) { "invalid file key size ${fileKey.size}" }
        // copyOf: the caller may retain fileKey (e.g. a cache entry), so we must not zero it.
        secret = Secret(fileKey.copyOf())
    }

    override fun unwrap(stanzas: List<AgeStanza>): ByteArray? = if (destroyed) null else secret.copyBytes()

    override fun destroy() {
        destroyed = true
        secret.close()
    }
}

/**
 * age spec "scrypt recipient" stanza (must be the file's only recipient):
 * ```
 *   -> scrypt base64(salt) log2(N)
 *   encrypt[ scrypt["age-encryption.org/v1/scrypt" || salt, N](passphrase) ]( file key )
 * ```
 * Body `encrypt[]` uses an all-zero nonce (fresh per-stanza salt ⇒ fresh wrap key).
 */
class ScryptRecipient(private val passphrase: ByteArray, private val logN: Int = 18) : AgeRecipient {
    override fun wrap(fileKey: ByteArray): List<AgeStanza> {
        val salt = AgePrimitives.randomBytes(16)
        val wrapKey = AgePrimitives.scrypt(passphrase, LABEL + salt, logN)
        try {
            val body = AgePrimitives.chachaSeal(wrapKey, X25519Recipient.ZERO_NONCE, fileKey)
            return listOf(AgeStanza("scrypt", listOf(AgeFormat.encodeArg(salt), logN.toString()), body))
        } finally {
            wrapKey.fill(0)
        }
    }

    internal companion object {
        val LABEL = "age-encryption.org/v1/scrypt".toByteArray()
        // Decrypt-side cap on the work factor. scrypt with N=2^logN uses ~2^(logN+10)
        // bytes, so logN=20 ≈ 1 GiB; rejecting higher stops a malicious file from
        // forcing an OOM ("scrypt bomb"). Our own exports use logN=15 (~32 MiB).
        const val MAX_LOG_N = 20
    }
}

class ScryptIdentity(private val passphrase: ByteArray) : AgeIdentity {
    override fun unwrap(stanzas: List<AgeStanza>): ByteArray? {
        val s = stanzas.firstOrNull { it.type == "scrypt" } ?: return null
        // spec: scrypt must be the only stanza, and a malformed one is rejected, not skipped.
        if (stanzas.size != 1) throw AgeFormatException("scrypt must be the only recipient")
        if (s.args.size != 2) throw AgeFormatException("malformed scrypt stanza")
        val salt = AgeFormat.decodeArg(s.args[0])
        val logN = s.args[1].takeIf { it.matches(Regex("[1-9][0-9]*")) }?.toIntOrNull()
        if (salt.size != 16 || logN == null || logN > ScryptRecipient.MAX_LOG_N) {
            throw AgeFormatException("invalid or unsafe scrypt work factor (${s.args[1]})")
        }
        if (s.body.size != AgeFormat.FILE_KEY_SIZE + 16) throw AgeFormatException("invalid scrypt body size ${s.body.size}")
        val wrapKey = AgePrimitives.scrypt(passphrase, ScryptRecipient.LABEL + salt, logN)
        try {
            return runCatching { AgePrimitives.chachaOpen(wrapKey, X25519Recipient.ZERO_NONCE, s.body) }.getOrNull()
        } finally {
            wrapKey.fill(0)
        }
    }
}

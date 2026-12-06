package org.osservatorionessuno.qf.crypto

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.qf.crypto.age.AgeRecipient
import org.osservatorionessuno.qf.crypto.age.DestroyableAgeIdentity
import org.osservatorionessuno.qf.crypto.age.MlKem768X25519Identity
import org.osservatorionessuno.qf.crypto.age.MlKem768X25519Recipient
import org.osservatorionessuno.qf.crypto.age.X25519Identity
import org.osservatorionessuno.qf.crypto.age.X25519Recipient
import org.osservatorionessuno.qf.crypto.age.AgeFormatException
import org.osservatorionessuno.qf.storage.ARCHIVE_FILE
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import android.security.keystore.UserNotAuthenticatedException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKeyFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The device **acquisition identity**: a single post-quantum age keypair (X-Wing:
 * ML-KEM-768 + X25519, the `mlkem768x25519` recipient) every acquisition is
 * encrypted to. Identities from earlier releases are X25519; [migrateToPostQuantum]
 * replaces them and re-wraps their acquisitions.
 *
 * The public key is stored in the clear, so *acquiring* never needs a secret and
 * never prompts. The private key — which reads or exports an acquisition — is
 * stored wrapped according to the tier chosen for the device (see bugbane#86):
 *
 *  - [Tier.STRONGBOX] — wrapped by a StrongBox AES key requiring a
 *    biometric/credential authentication (see [AuthMode]). Unextractable, and
 *    the secure element makes a boot-chain (BFU) attack inert.
 *  - [Tier.TEE_AUTH] — same, in the TEE, for devices without a secure element
 *    that keep only the fingerprint gate. Holds against plain root; a strong
 *    screen lock is what protects it against forensic extraction.
 *  - [Tier.PASSPHRASE] — the identity is Argon2id-sealed with a passphrase and
 *    device-bound by a plain keystore key. The only tier for devices with no
 *    secure lock. A forensic adversary still faces an offline Argon2id search.
 *  - [Tier.STRONGBOX_PASSPHRASE] — opt-in on secure element devices: Argon2id
 *    seal inside, auth-gated StrongBox key outside (fingerprint *and* passphrase).
 *
 * Devices with no secure lock (or no hardware keystore) have no identity created
 * at onboarding; the first acquisition is encrypted to an in-memory ephemeral
 * keypair, and the post-acquisition "set a password" step seals *that* keypair
 * so the archive already written stays readable.
 */
object AcquisitionIdentityVault {
    // Single file, written atomically, so the public key and sealed blob can never
    // be left in a half-written / mismatched state by a crash. Layout:
    //   [public key: PUB_SIZE][tier tag: 1][sealed blob …]
    // where the sealed blob of a biometric tier is [auth mode tag: 1][wrapped …].
    private const val IDENTITY_FILE = "acquisition_identity_pq"
    private const val PUB_SIZE = 1216 // X-Wing public key

    // The legacy identity: same layout with a 32-byte X25519 public key.
    // [migrateToPostQuantum] deletes it after re-wrapping every acquisition.
    private const val LEGACY_IDENTITY_FILE = "acquisition_identity"
    private const val LEGACY_PUB_SIZE = 32

    // Auth mode is a key-creation-time property, so each mode wraps under its own
    // alias: a mode switch creates the new key and atomically rewrites the file
    // before the old key is deleted, and a crash can never strand the identity
    // behind a key with the wrong parameters.
    private const val STRONGBOX_KEY_ALIAS = "bugbane.acquisition.identity.se"
    private const val STRONGBOX_PER_OP_KEY_ALIAS = "bugbane.acquisition.identity.se.perop"
    private const val TEE_AUTH_KEY_ALIAS = "bugbane.acquisition.identity.tee.auth"
    private const val TEE_AUTH_PER_OP_KEY_ALIAS = "bugbane.acquisition.identity.tee.auth.perop"
    private const val TEE_BIND_KEY_ALIAS = "bugbane.acquisition.identity.tee"
    private const val HW_PROBE_ALIAS = "bugbane.hwprobe"

    private val AUTH_KEY_ALIASES = listOf(
        STRONGBOX_KEY_ALIAS,
        STRONGBOX_PER_OP_KEY_ALIAS,
        TEE_AUTH_KEY_ALIAS,
        TEE_AUTH_PER_OP_KEY_ALIAS,
    )

    private const val SECRET_SIZE = 32

    private const val TIER_STRONGBOX: Byte = 1
    private const val TIER_TEE_AUTH: Byte = 2
    private const val TIER_PASSPHRASE: Byte = 3
    private const val TIER_STRONGBOX_PASSPHRASE: Byte = 4
    private const val TIER_TEE_PASSPHRASE: Byte = 5

    enum class Tier(internal val tag: Byte) {
        STRONGBOX(TIER_STRONGBOX),
        TEE_AUTH(TIER_TEE_AUTH),
        PASSPHRASE(TIER_PASSPHRASE),
        STRONGBOX_PASSPHRASE(TIER_STRONGBOX_PASSPHRASE),
        TEE_PASSPHRASE(TIER_TEE_PASSPHRASE),
        ;

        /** Has an auth-gated keystore layer (fingerprint/credential) — every tier but pure passphrase. */
        val usesBiometric: Boolean get() = this != PASSPHRASE

        /** Has an Argon2id password layer. */
        val usesPassphrase: Boolean get() =
            this == PASSPHRASE || this == STRONGBOX_PASSPHRASE || this == TEE_PASSPHRASE
    }

    /**
     * How a biometric tier's auth-gated keystore key demands authentication. Chosen
     * per identity (stored in its sealed blob) and switchable in settings via
     * [setAuthMode]; the auth-window default trades the CryptoObject binding for
     * far fewer prompts.
     */
    enum class AuthMode(internal val tag: Byte) {
        /**
         * Any biometric/credential authentication — the screen unlock included —
         * arms the key for [AndroidKeystoreKeyVault.AUTH_WINDOW_SECONDS]; a prompt
         * appears only when the window lapsed.
         */
        WINDOW(1),

        /**
         * A fresh biometric/credential prompt authorizes each key operation
         * through a `BiometricPrompt.CryptoObject`, so a compromised OS cannot
         * piggyback on an earlier unlock.
         */
        PER_OPERATION(2),
    }

    /** Thrown when the user cancels or fails the biometric/credential prompt. */
    class UserAuthenticationException(message: String) : Exception(message)

    /** What the post-acquisition "set a password" step should offer, by device tier. */
    enum class PasswordPromptKind {
        /** No secure lock: a password is the only protection and must be set. */
        MANDATORY,

        /** TEE-only device with the fingerprint gate: a password is strongly encouraged, skippable. */
        TEE_ENCOURAGED,

        /** Secure element device: a password is an optional extra factor, freely declined. */
        SE_OPTIONAL,

        /** Already has a password, or no prompt applies. */
        NONE,
    }

    fun passwordPromptKind(context: Context): PasswordPromptKind = when {
        // Suspended while a migration is pending: a reseal would cover only the current identity.
        needsPostQuantumMigration(context) -> PasswordPromptKind.NONE
        else -> passwordPromptKindFor(tier(context))
    }

    private fun passwordPromptKindFor(tier: Tier?): PasswordPromptKind = when (tier) {
        Tier.PASSPHRASE, Tier.STRONGBOX_PASSPHRASE, Tier.TEE_PASSPHRASE -> PasswordPromptKind.NONE
        Tier.STRONGBOX -> PasswordPromptKind.SE_OPTIONAL
        Tier.TEE_AUTH -> PasswordPromptKind.TEE_ENCOURAGED
        null -> if (hasPendingEphemeral()) PasswordPromptKind.MANDATORY else PasswordPromptKind.NONE
    }

    // In-memory secret for the first acquisition on a device with no persisted
    // identity yet (no secure lock). Sealed by the mandatory password step; lost
    // with the process if the user never sets one (the orphan archive is then
    // swept on next launch).
    @Volatile
    private var pendingSecret: ByteArray? = null

    @Volatile
    private var hwKeystoreCache: Boolean? = null

    // ---------------------------------------------------------- capabilities

    fun isDeviceSecure(context: Context): Boolean =
        (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceSecure

    fun strongBoxAvailable(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    /** Whether the keystore is hardware-backed (TEE/StrongBox) rather than software (emulator). */
    fun hasHardwareKeystore(): Boolean {
        hwKeystoreCache?.let { return it }
        // null = the probe threw (keystore momentarily unavailable). Cache only a
        // genuine hardware/software determination, never a transient failure.
        val probed: Boolean? = runCatching {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(HW_PROBE_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            val key = gen.generateKey()
            val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
                .getKeySpec(key, KeyInfo::class.java) as KeyInfo
            val hw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                info.securityLevel != KeyProperties.SECURITY_LEVEL_SOFTWARE
            } else {
                @Suppress("DEPRECATION") info.isInsideSecureHardware
            }
            AndroidKeystoreKeyVault.deleteKey(HW_PROBE_ALIAS)
            hw
        }.getOrNull()
        if (probed != null) hwKeystoreCache = probed
        return probed ?: false
    }

    /**
     * Whether the fingerprint onboarding step applies: a hardware keystore plus a
     * secure lock are both required to create an auth-gated key. Otherwise the
     * device goes straight to the mandatory-password path.
     */
    fun onboardingUsesBiometric(context: Context): Boolean =
        hasHardwareKeystore() && isDeviceSecure(context)

    // ---------------------------------------------------------------- state

    fun isInitialized(context: Context): Boolean = stored(context) != null

    /** The tier chosen at setup, or null if no identity is persisted yet. */
    fun tier(context: Context): Tier? = stored(context)?.tier

    /** The identity's [AuthMode], or null when there is no biometric-tier identity. */
    fun authMode(context: Context): AuthMode? {
        val s = stored(context)?.takeIf { it.tier?.usesBiometric == true } ?: return null
        return authModeOf(s.blob)
    }

    // ------------------------------------------------------------ recipients

    /**
     * Recipient a new acquisition is encrypted to. If an identity is persisted,
     * its public key; otherwise an in-memory ephemeral keypair (reused until the
     * password step seals it). No secret is unlocked, so this never prompts.
     */
    fun recipient(context: Context): AgeRecipient {
        stored(context)?.let { return if (it.legacy) X25519Recipient(it.publicKey) else MlKem768X25519Recipient(it.publicKey) }
        val secret = pendingSecret ?: newSecret().also { pendingSecret = it }
        return MlKem768X25519Recipient(publicKeyOf(secret))
    }

    fun hasPendingEphemeral(): Boolean = pendingSecret != null

    // --------------------------------------------------- orphan bookkeeping

    private const val PREFS = "acquisition_protection"
    private const val KEY_UNSEALED = "unsealed_acquisitions"

    // Each entry is "absolutePathbase64(ephemeral public key)": the key the
    // archive was encrypted to. This lets [sweepOrphans] tell a genuine orphan
    // (its ephemeral key never became the persisted identity) from an archive that
    // *was* sealed but whose record wasn't cleared (e.g. a crash between store()
    // and clearUnsealed) — the latter must not be deleted.
    private const val UNSEALED_SEP = ""

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Record an acquisition encrypted to the in-memory ephemeral identity, tagged
     * with that identity's public key. Until the password step seals it the
     * archive is only decryptable within this process; if the process dies first
     * (without sealing) [sweepOrphans] deletes it.
     */
    fun markUnsealed(context: Context, acquisitionDir: File) {
        val pub = pendingSecret?.let { publicKeyOf(it) } ?: return
        val entry = acquisitionDir.absolutePath + UNSEALED_SEP + b64(pub)
        val set = prefs(context).getStringSet(KEY_UNSEALED, emptySet())!!.toMutableSet()
        set.removeAll { it.substringBefore(UNSEALED_SEP) == acquisitionDir.absolutePath }
        set.add(entry)
        prefs(context).edit().putStringSet(KEY_UNSEALED, set).apply()
    }

    private fun clearUnsealed(context: Context) =
        prefs(context).edit().remove(KEY_UNSEALED).apply()

    private fun b64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    // Set when an invalidated identity is discarded (see [beginRecovery]): the
    // device is back to "no identity", and the user must actively re-establish
    // protection — even on a device with no secure lock, where first-run onboarding
    // would otherwise defer the password. Cleared automatically once a new identity
    // is persisted (see [store]).
    private const val KEY_RECOVERY_PENDING = "recovery_pending"

    private const val KEY_PROMPT_DISMISSED = "password_prompt_dismissed"

    /** Whether the user has declined the optional/encouraged password prompt (never for [PasswordPromptKind.MANDATORY]). */
    fun isPasswordPromptDismissed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PROMPT_DISMISSED, false)

    fun setPasswordPromptDismissed(context: Context) =
        prefs(context).edit().putBoolean(KEY_PROMPT_DISMISSED, true).apply()

    /**
     * Delete acquisitions written to an ephemeral identity that was never sealed
     * (the process died before the mandatory password step), since their key is
     * gone and they can never be read. An archive whose recorded ephemeral key is
     * now the persisted identity's public key **was** sealed (its record just
     * wasn't cleared) and is kept. No-op while an ephemeral identity is still live
     * in this process (e.g. across a configuration change). Returns the count.
     */
    fun sweepOrphans(context: Context): Int {
        if (pendingSecret != null) return 0
        val set = prefs(context).getStringSet(KEY_UNSEALED, emptySet())!!
        if (set.isEmpty()) return 0
        val persistedPub = persistedPublicKey(context)?.let { b64(it) }
        var deleted = 0
        for (entry in set) {
            val path = entry.substringBefore(UNSEALED_SEP)
            val recordedPub = entry.substringAfter(UNSEALED_SEP, "")
            // Delete only when we can confirm it's an orphan: a recorded key that
            // is NOT the current persisted identity (so its private key is gone).
            // A match means it was sealed; an empty/legacy record can't be
            // confirmed, so leave it rather than risk deleting readable data.
            if (recordedPub.isNotEmpty() && recordedPub != persistedPub) {
                if (File(path).deleteRecursively()) deleted++
            }
        }
        clearUnsealed(context)
        return deleted
    }

    // --------------------------------------------------------------- setup

    /**
     * [Tier.STRONGBOX] setup (onboarding on secure element devices). One
     * biometric/credential prompt, which also proves the gate works here.
     *
     * @throws android.security.keystore.StrongBoxUnavailableException fall back to [setupTeeAuth].
     * @throws UserAuthenticationException when the prompt is cancelled/fails.
     */
    suspend fun setupStrongBox(activity: Context) {
        check(!isInitialized(activity)) { "acquisition identity already initialized" }
        sealAndStore(activity, Tier.STRONGBOX, newSecret(), passphrase = null)
    }

    /** [Tier.TEE_AUTH] setup (onboarding on TEE-only devices). One biometric/credential prompt. */
    suspend fun setupTeeAuth(activity: Context) {
        check(!isInitialized(activity)) { "acquisition identity already initialized" }
        sealAndStore(activity, Tier.TEE_AUTH, newSecret(), passphrase = null)
    }

    // ----------------------------------------------- password step (deferred)

    /**
     * Establish a [Tier.PASSPHRASE] identity sealed with [passphrase]. Seals the
     * pending ephemeral identity a just-run acquisition was encrypted to, or — when
     * there is none (onboarding without an acquisition, or recovery) — mints a fresh
     * keypair. The mandatory path for devices with no secure lock. Argon2id runs on
     * [Dispatchers.Default].
     */
    suspend fun sealPendingWithPassphrase(context: Context, passphrase: ByteArray) {
        sealAndStore(context, Tier.PASSPHRASE, pendingSecret ?: newSecret(), passphrase)
        pendingSecret = null
        // Any acquisitions encrypted to this now-persisted identity are readable, so
        // they are no longer orphan candidates.
        clearUnsealed(context)
    }

    /**
     * Run [block] with the UTF-8 bytes of [password] held in a [Secret], zeroing the
     * derived char and byte copies afterward. The String itself lives in the caller's
     * Compose state and can't be wiped — this bounds every copy we control.
     */
    suspend fun <T> withPasswordBytes(password: String, block: suspend (ByteArray) -> T): T =
        Secret.ofChars(password.toCharArray()).use { secret ->
            val bytes = secret.copyBytes()
            try {
                block(bytes)
            } finally {
                bytes.fill(0)
            }
        }

    /**
     * Add a password to a biometric-only identity, making it two-factor: the
     * fingerprint/credential gate **and** the password are then both required
     * ([Tier.STRONGBOX]→[Tier.STRONGBOX_PASSPHRASE], [Tier.TEE_AUTH]→[Tier.TEE_PASSPHRASE]).
     * Prompts only if the auth window lapsed. Argon2id on [Dispatchers.Default].
     * Returns false if the current tier can't take a password.
     */
    suspend fun addPassword(activity: Context, passphrase: ByteArray): Boolean {
        val from = tier(activity) ?: return false
        val target = when (from) {
            Tier.STRONGBOX -> Tier.STRONGBOX_PASSPHRASE
            Tier.TEE_AUTH -> Tier.TEE_PASSPHRASE
            else -> return false // already has a password, or is password-only
        }
        return reseal(activity, from, target, oldPassphrase = null, newPassphrase = passphrase)
    }

    // --------------------------------------------------------------- unlock

    /** Unlock a [Tier.STRONGBOX] or [Tier.TEE_AUTH] identity with one biometric/credential prompt. */
    suspend fun unlockWithBiometric(activity: Context): DestroyableAgeIdentity {
        val tier = tier(activity)
        check(tier != null && tier.usesBiometric && !tier.usesPassphrase) {
            "tier does not unlock with biometric alone"
        }
        return identityOf(activity, openOuter(activity, tier))
    }

    /**
     * Unlock the outer auth-gated layer of a passphrase tier and return the Argon2id
     * inner blob. Prompts for the fingerprint on a two-factor tier
     * ([Tier.STRONGBOX_PASSPHRASE] / [Tier.TEE_PASSPHRASE]); on [Tier.PASSPHRASE] it's a
     * silent device-bind unwrap. Feed the result to [tryCachedPassphrase] then, on a
     * miss, [openPassphraseWithPassword]; zero it when done.
     */
    suspend fun unlockPassphraseOuter(activity: Context): ByteArray {
        val tier = tier(activity)
        check(tier != null && tier.usesPassphrase) { "not a passphrase tier" }
        return openOuter(activity, tier)
    }

    /**
     * Open the [inner] blob with the typed [passphrase] and cache the Argon2id-derived
     * key for the session, so later reads skip re-entry and re-derivation. Null on a
     * wrong passphrase. Argon2id on [Dispatchers.Default]. Cache policy is set by tier:
     * process-lifetime for two-factor (the fingerprint still gates every read), else a
     * bounded, screen-off-evicted window (see [PassphraseKeyCache]).
     */
    suspend fun openPassphraseWithPassword(context: Context, inner: ByteArray, passphrase: ByteArray): DestroyableAgeIdentity? {
        val key = withContext(Dispatchers.Default) { PassphraseKeyWrap.deriveKey(inner, passphrase) }
        val secret = PassphraseKeyWrap.openWithKey(inner, key)
        if (secret == null) {
            key.fill(0)
            return null
        }
        cachePassphraseKey(context, key) // copies then zeroes key
        return identityOf(context, secret)
    }

    /**
     * Open the [inner] blob with the session-cached derived key, if any — no prompt, no
     * Argon2. Null when nothing is cached or the cached key no longer fits (then evicted).
     */
    fun tryCachedPassphrase(context: Context, inner: ByteArray): DestroyableAgeIdentity? {
        val key = PassphraseKeyCache.get() ?: return null
        val secret = PassphraseKeyWrap.openWithKey(inner, key)
        key.fill(0)
        if (secret == null) {
            PassphraseKeyCache.evict()
            return null
        }
        return identityOf(context, secret)
    }

    private fun cachePassphraseKey(context: Context, key: ByteArray) {
        if (tier(context)?.usesBiometric == true) {
            // Two-factor: a fresh fingerprint gates every read, so the cached key is
            // inert alone — keep it for the session, no screen-off eviction.
            PassphraseKeyCache.put(context, key, ttlMs = null, evictScreenOff = false)
        } else {
            // Password-only: the password is the sole factor — bound it tightly.
            PassphraseKeyCache.put(context, key, ttlMs = PassphraseKeyCache.DEFAULT_TTL_MS, evictScreenOff = true)
        }
        // put took ownership of key and zeroed it.
    }

    // --------------------------------------------- screen-lock invalidation

    /**
     * Android permanently invalidates an auth-gated key when the secure lock
     * screen is *removed* (a credential *change* preserves it, via the stable
     * Gatekeeper SID). True when we're on a biometric-gated tier but the device is
     * no longer secured — the identity is now unusable and its acquisitions are
     * unrecoverable. Detect this on resume to explain the loss rather than failing
     * with a generic error later.
     */
    fun isIdentityInvalidatedByLockRemoval(context: Context): Boolean =
        tier(context)?.usesBiometric == true && !isDeviceSecure(context)

    /**
     * Discard an identity whose auth-gated key was invalidated by lock removal:
     * remove the identity files and every keystore key so protection can be set up
     * fresh on the next launch. Acquisitions encrypted to it are already
     * unreadable and are deleted separately by the caller.
     */
    fun discardIdentity(context: Context) {
        identityFile(context).delete()
        legacyIdentityFile(context).delete()
        AUTH_KEY_ALIASES.forEach { AndroidKeystoreKeyVault.deleteKey(it) }
        AndroidKeystoreKeyVault.deleteKey(TEE_BIND_KEY_ALIAS)
        prefs(context).edit().remove(KEY_UNSEALED).remove(KEY_PROMPT_DISMISSED).apply()
        pendingSecret = null
        PassphraseKeyCache.evict()
    }

    /**
     * Discard an invalidated identity and mark that protection must be re-established
     * before the app is usable again. Unlike [discardIdentity] this also raises the
     * recovery flag, so onboarding presents the "set a screen lock or a password"
     * step even on a device that no longer has a secure lock (see [SlideshowManager]).
     * The caller deletes the now-unreadable acquisitions.
     */
    fun beginRecovery(context: Context) {
        discardIdentity(context)
        prefs(context).edit().putBoolean(KEY_RECOVERY_PENDING, true).apply()
    }

    /** Whether a discarded-identity recovery is still awaiting a fresh protection setup. */
    fun isRecoveryPending(context: Context): Boolean =
        !isInitialized(context) && prefs(context).getBoolean(KEY_RECOVERY_PENDING, false)

    // ------------------------------------------------- manage protection factors

    /**
     * Change the password on a passphrase tier ([Tier.PASSPHRASE], [Tier.STRONGBOX_PASSPHRASE],
     * [Tier.TEE_PASSPHRASE]). False if [old] is wrong. Argon2id on [Dispatchers.Default].
     */
    suspend fun changePassword(activity: Context, old: ByteArray, new: ByteArray): Boolean {
        val tier = tier(activity)?.takeIf { it.usesPassphrase } ?: return false
        return reseal(activity, tier, tier, old, new)
    }

    /**
     * Remove the password from a two-factor tier, keeping the fingerprint gate
     * ([Tier.STRONGBOX_PASSPHRASE]→[Tier.STRONGBOX], [Tier.TEE_PASSPHRASE]→[Tier.TEE_AUTH]).
     * False if [old] is wrong.
     */
    suspend fun removePassword(activity: Context, old: ByteArray): Boolean {
        val from = tier(activity) ?: return false
        val target = when (from) {
            Tier.STRONGBOX_PASSPHRASE -> Tier.STRONGBOX
            Tier.TEE_PASSPHRASE -> Tier.TEE_AUTH
            else -> return false
        }
        return reseal(activity, from, target, old, newPassphrase = null)
    }

    /**
     * Remove the fingerprint requirement from a two-factor tier, keeping the password
     * ([Tier.STRONGBOX_PASSPHRASE]/[Tier.TEE_PASSPHRASE]→[Tier.PASSPHRASE]). Unlike the
     * two-factor tiers, the result **survives a screen-lock removal** (no auth-gated
     * key), so this is the deliberate downgrade to run *before* removing a lock. Keeps
     * the same password. False if [old] is wrong.
     */
    suspend fun removeFingerprint(activity: Context, old: ByteArray): Boolean {
        val from = tier(activity)?.takeIf { it.usesBiometric && it.usesPassphrase } ?: return false
        return reseal(activity, from, Tier.PASSPHRASE, old, newPassphrase = old)
    }

    /**
     * Switch a biometric tier's [AuthMode], re-wrapping only the outer keystore layer
     * (the keypair — and on a two-factor tier the Argon2id blob and its password — are
     * untouched). One prompt to open under the current mode, plus one to authorize the
     * re-wrap when switching to [AuthMode.PER_OPERATION]. False on a non-biometric tier.
     */
    suspend fun setAuthMode(activity: Context, mode: AuthMode): Boolean {
        if (needsPostQuantumMigration(activity)) return false
        val tier = tier(activity)?.takeIf { it.usesBiometric } ?: return false
        if (authMode(activity) == mode) return true
        val inner = openOuter(activity, tier)
        try {
            val wrapped = wrapAuthGated(activity, tier, mode, inner)
            store(activity, persistedPublicKey(activity)!!, byteArrayOf(tier.tag, mode.tag) + wrapped)
        } finally {
            inner.fill(0)
        }
        pruneKeystore(activity, tier, mode)
        return true
    }

    // ------------------------------------------------- post-quantum migration

    /** True while the identity is the legacy X25519 one, so [migrateToPostQuantum] is due. */
    fun needsPostQuantumMigration(context: Context): Boolean = legacyIdentityFile(context).exists()

    /** Tier of the legacy identity a pending migration still has to unlock. */
    fun pendingMigrationTier(context: Context): Tier? = stored(context, legacy = true)?.tier

    /**
     * Replace the legacy X25519 identity with a fresh post-quantum one under the same
     * tier, auth mode and [passphrase] (required on a passphrase tier), then re-wrap
     * every archive under [acquisitionsDir] to it: only the header changes, the
     * payload is copied as is, one atomic rename per archive. Resumable: the new
     * identity is kept once written, re-wrapped archives are skipped, and the legacy
     * file goes only after the last archive. Prompts as the tier requires. False on
     * a wrong passphrase.
     */
    suspend fun migrateToPostQuantum(activity: Context, passphrase: ByteArray?, acquisitionsDir: File): Boolean = migrationLock.withLock {
        // A malformed legacy file holds nothing recoverable and is deleted.
        val legacy = stored(activity, legacy = true) ?: run { legacyIdentityFile(activity).delete(); return true }
        val tier = checkNotNull(legacy.tier) { "unknown legacy identity tier" }
        val old = X25519Identity(unlockSecret(activity, tier, passphrase, legacy.blob) ?: return false)
        try {
            if (!identityFile(activity).exists()) {
                val mode = if (tier.usesBiometric) authModeOf(legacy.blob) else AuthMode.WINDOW
                sealAndStore(activity, tier, newSecret(), passphrase, mode)
            }
            val recipient = recipient(activity)
            // Each archive flips atomically; cancellation does not stop the loop between two.
            withContext(NonCancellable + Dispatchers.IO) {
                for (dir in acquisitionsDir.listFiles().orEmpty()) {
                    val archive = File(dir, ARCHIVE_FILE)
                    if (!archive.isFile) continue
                    try {
                        AgeExporter.rewrapInPlace(archive, listOf(old), recipient)
                    } catch (_: AgeFormatException) {
                        // A torn or corrupt header is unreadable with any key; the archive is left as is.
                    }
                }
                legacyIdentityFile(activity).delete()
            }
        } finally {
            old.destroy()
        }
        true
    }

    // One migration at a time: a second dialog (rotation, Settings, detail screen) waits.
    private val migrationLock = Mutex()

    /** Both identity files exist: a migration started and has not finished. */
    fun migrationInterrupted(context: Context): Boolean = legacyIdentityFile(context).exists() && identityFile(context).exists()

    // ------------------------------------------------------------- internals

    private fun newSecret(): ByteArray = ByteArray(SECRET_SIZE).also { SecureRandom().nextBytes(it) }

    private fun publicKeyOf(secret: ByteArray): ByteArray {
        // copyOf + destroy: the caller still owns and later zeroes secret.
        val identity = MlKem768X25519Identity(secret.copyOf())
        return identity.publicKeyBytes().also { identity.destroy() }
    }

    /** Identity over the unlocked [secret] (takes ownership), of the persisted identity's kind. */
    private fun identityOf(context: Context, secret: ByteArray): DestroyableAgeIdentity =
        if (stored(context)?.legacy == true) X25519Identity(secret) else MlKem768X25519Identity(secret)

    private fun teeBindVault() = AndroidKeystoreKeyVault.getOrCreateKeyVault(
        TEE_BIND_KEY_ALIAS, AndroidKeystoreKeyVault.StrongBoxPolicy.NEVER,
    )

    /** Alias of the auth-gated key backing a biometric [tier] in [mode]; null for [Tier.PASSPHRASE]. */
    private fun authKeyAlias(tier: Tier, mode: AuthMode): String? = when (tier) {
        Tier.STRONGBOX, Tier.STRONGBOX_PASSPHRASE ->
            if (mode == AuthMode.WINDOW) STRONGBOX_KEY_ALIAS else STRONGBOX_PER_OP_KEY_ALIAS
        Tier.TEE_AUTH, Tier.TEE_PASSPHRASE ->
            if (mode == AuthMode.WINDOW) TEE_AUTH_KEY_ALIAS else TEE_AUTH_PER_OP_KEY_ALIAS
        Tier.PASSPHRASE -> null
    }

    /** Auth-gated keystore vault backing a biometric [tier]'s outer wrap layer in [mode]. */
    private fun authVaultFor(tier: Tier, mode: AuthMode): AndroidKeystoreKeyVault {
        val alias = checkNotNull(authKeyAlias(tier, mode)) { "tier has no auth-gated key" }
        val policy = when (tier) {
            Tier.STRONGBOX, Tier.STRONGBOX_PASSPHRASE -> AndroidKeystoreKeyVault.StrongBoxPolicy.REQUIRE
            else -> AndroidKeystoreKeyVault.StrongBoxPolicy.NEVER
        }
        val auth = when (mode) {
            AuthMode.WINDOW -> AndroidKeystoreKeyVault.Auth.WINDOW
            AuthMode.PER_OPERATION -> AndroidKeystoreKeyVault.Auth.PER_OPERATION
        }
        return AndroidKeystoreKeyVault.getOrCreateKeyVault(alias, policy, auth)
    }

    /**
     * Move the identity from [from] to [target] without changing the keypair (the
     * public key — and thus every acquisition's readability — is preserved): unlock the
     * secret from [from] (needs [oldPassphrase] on a passphrase tier), re-seal it into
     * [target] (needs [newPassphrase] on a passphrase target), and drop any auth-gated
     * keystore key the target no longer uses. Backs add/remove/change of factors. False
     * if [oldPassphrase] is wrong.
     */
    private suspend fun reseal(
        activity: Context,
        from: Tier,
        target: Tier,
        oldPassphrase: ByteArray?,
        newPassphrase: ByteArray?,
    ): Boolean {
        if (needsPostQuantumMigration(activity)) return false // a reseal would cover only the current identity
        // Read before sealAndStore overwrites the file: factor changes keep the mode.
        val mode = authMode(activity) ?: AuthMode.WINDOW
        val secret = unlockSecret(activity, from, oldPassphrase) ?: return false
        sealAndStore(activity, target, secret, newPassphrase, mode) // takes ownership of secret
        pruneKeystore(activity, target, mode)
        return true
    }

    /** Recover the raw secret for [tier]; null on a wrong [passphrase]. Prompts iff auth-gated. */
    private suspend fun unlockSecret(
        activity: Context,
        tier: Tier,
        passphrase: ByteArray?,
        blob: ByteArray = sealedBlob(activity, tier.tag),
    ): ByteArray? {
        val outer = openOuter(activity, tier, blob)
        if (!tier.usesPassphrase) return outer
        val secret = withContext(Dispatchers.Default) { PassphraseKeyWrap.open(outer, passphrase!!) }
        outer.fill(0)
        return secret
    }

    /** Delete the auth-gated keystore keys the now-current [tier]+[mode] doesn't use. */
    private fun pruneKeystore(context: Context, tier: Tier, mode: AuthMode) {
        // The legacy blob is still wrapped by one of these until the migration ends.
        if (needsPostQuantumMigration(context)) return
        val keep = authKeyAlias(tier, mode) // null for PASSPHRASE: (non-auth) device-bind key, kept
        for (alias in AUTH_KEY_ALIASES) {
            if (alias != keep) AndroidKeystoreKeyVault.deleteKey(alias)
        }
    }

    /**
     * Seal [secret] into [tier] and persist it; ownership of [secret] is taken and it
     * is zeroed here. A tier is a stack of wrap layers applied inner→outer: an optional
     * Argon2id passphrase layer (iff [Tier.usesPassphrase]), then the tier's keystore
     * layer — auth-gated in [mode] for a biometric tier ([Tier.usesBiometric]), else a
     * plain device-bound wrap.
     */
    private suspend fun sealAndStore(
        activity: Context,
        tier: Tier,
        secret: ByteArray,
        passphrase: ByteArray?,
        mode: AuthMode = AuthMode.WINDOW,
    ) {
        try {
            val inner = if (tier.usesPassphrase) {
                withContext(Dispatchers.Default) { PassphraseKeyWrap.seal(secret, passphrase!!) }
            } else {
                secret
            }
            val blob = if (tier.usesBiometric) {
                byteArrayOf(tier.tag, mode.tag) + wrapAuthGated(activity, tier, mode, inner)
            } else {
                byteArrayOf(tier.tag) + teeBindVault().wrap(inner)
            }
            store(activity, publicKeyOf(secret), blob)
        } finally {
            secret.fill(0)
        }
    }

    /**
     * Open [tier]'s outer keystore layer and return what's beneath: the raw secret for
     * a biometric-only tier, or the Argon2id blob for a passphrase tier (opened with the
     * password). Prompts as the identity's [AuthMode] requires on a biometric tier.
     */
    private suspend fun openOuter(activity: Context, tier: Tier, blob: ByteArray = sealedBlob(activity, tier.tag)): ByteArray {
        if (!tier.usesBiometric) return teeBindVault().unwrap(blob)
        val mode = authModeOf(blob)
        val wrapped = blob.copyOfRange(1, blob.size)
        val vault = authVaultFor(tier, mode)
        val title = activity.getString(R.string.acquisition_unlock_prompt_title)
        val subtitle = activity.getString(R.string.acquisition_unlock_prompt_subtitle)
        return when (mode) {
            AuthMode.WINDOW -> withAuthWindow(activity, title, subtitle) { vault.unwrap(wrapped) }
            AuthMode.PER_OPERATION -> {
                val cipher = authenticate(activity, vault.beginUnwrap(wrapped), title, subtitle)
                vault.finishUnwrap(cipher, wrapped)
            }
        }
    }

    /** Wrap [inner] under a biometric [tier]'s keystore key in [mode], prompting as the mode requires. */
    private suspend fun wrapAuthGated(activity: Context, tier: Tier, mode: AuthMode, inner: ByteArray): ByteArray {
        val vault = authVaultFor(tier, mode)
        val title = activity.getString(R.string.acquisition_protect_prompt_title)
        val subtitle = activity.getString(R.string.acquisition_protect_prompt_subtitle)
        return when (mode) {
            AuthMode.WINDOW -> withAuthWindow(activity, title, subtitle) { vault.wrap(inner) }
            AuthMode.PER_OPERATION -> {
                val cipher = authenticate(activity, vault.beginWrap(), title, subtitle)
                vault.finishWrap(cipher, inner)
            }
        }
    }

    /** The [AuthMode] tag leading a biometric tier's sealed [blob]. */
    private fun authModeOf(blob: ByteArray): AuthMode =
        checkNotNull(AuthMode.entries.firstOrNull { it.tag == blob[0] }) { "unknown auth mode" }

    private fun sealedBlob(context: Context, expectedTier: Byte): ByteArray {
        val s = stored(context) ?: error("acquisition identity not initialized")
        check(s.sealed[0] == expectedTier) { "acquisition identity tier mismatch" }
        return s.blob
    }

    /**
     * Persist the identity as one atomic file: [publicKey] then the tier-tagged
     * [sealedBlob] the callers already build ([tier][wrapped]).
     */
    private fun store(context: Context, publicKey: ByteArray, sealedBlob: ByteArray) {
        require(publicKey.size == PUB_SIZE)
        writeAtomically(identityFile(context), publicKey + sealedBlob)
        // An identity now exists, so any pending recovery is resolved.
        prefs(context).edit().remove(KEY_RECOVERY_PENDING).apply()
        // A re-seal may have changed the password; the cached derived key is now stale.
        PassphraseKeyCache.evict()
    }

    /** A persisted identity file, split; [sealed] is the tier-tagged blob. */
    private class Stored(val publicKey: ByteArray, val sealed: ByteArray, val legacy: Boolean) {
        val tier: Tier? get() = Tier.entries.firstOrNull { it.tag == sealed[0] }
        val blob: ByteArray get() = sealed.copyOfRange(1, sealed.size)
    }

    /** The current identity if present and well-formed: the post-quantum one, else the legacy X25519 one. */
    private fun stored(context: Context, legacy: Boolean = !identityFile(context).exists()): Stored? {
        val f = if (legacy) legacyIdentityFile(context) else identityFile(context)
        val pubSize = if (legacy) LEGACY_PUB_SIZE else PUB_SIZE
        if (!f.exists()) return null
        val b = f.readBytes()
        if (b.size <= pubSize) return null
        return Stored(b.copyOfRange(0, pubSize), b.copyOfRange(pubSize, b.size), legacy)
    }

    private fun persistedPublicKey(context: Context): ByteArray? = stored(context)?.publicKey

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) throw IOException("unable to write ${target.name}")
    }

    private fun identityFile(context: Context) = File(context.filesDir, IDENTITY_FILE)
    private fun legacyIdentityFile(context: Context) = File(context.filesDir, LEGACY_IDENTITY_FILE)

    /**
     * Run [op] on an auth-gated key; if the authentication window has lapsed
     * ([AndroidKeystoreKeyVault.AUTH_WINDOW_SECONDS]), prompt to refresh it and retry.
     */
    private suspend fun <T> withAuthWindow(
        context: Context,
        title: String,
        subtitle: String,
        op: () -> T,
    ): T = try {
        op()
    } catch (_: UserNotAuthenticatedException) {
        authenticate(context, title, subtitle)
        op()
    }

    /** Show a biometric-or-credential prompt, refreshing the keystore auth window. */
    private suspend fun authenticate(
        context: Context,
        title: String,
        subtitle: String,
    ): Unit = suspendCancellableCoroutine { cont ->
        promptAuthentication(context, title, subtitle, cipher = null, cont) { cont.resume(Unit) }
    }

    /** Show a biometric-or-credential prompt authorizing exactly [cipher]'s operation. */
    private suspend fun authenticate(
        context: Context,
        cipher: Cipher,
        title: String,
        subtitle: String,
    ): Cipher = suspendCancellableCoroutine { cont ->
        promptAuthentication(context, title, subtitle, cipher, cont) { result ->
            val authorized = result.cryptoObject?.cipher
            if (authorized != null) cont.resume(authorized)
            else cont.resumeWithException(UserAuthenticationException("no cipher in authentication result"))
        }
    }

    private fun <T> promptAuthentication(
        context: Context,
        title: String,
        subtitle: String,
        cipher: Cipher?,
        cont: CancellableContinuation<T>,
        onSuccess: (BiometricPrompt.AuthenticationResult) -> Unit,
    ) {
        val prompt = BiometricPrompt.Builder(context)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .build()
        val signal = CancellationSignal()
        cont.invokeOnCancellation { signal.cancel() }
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                onSuccess(result)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                cont.resumeWithException(UserAuthenticationException(errString?.toString() ?: "error $errorCode"))
            }
        }
        if (cipher != null) {
            prompt.authenticate(BiometricPrompt.CryptoObject(cipher), signal, context.mainExecutor, callback)
        } else {
            prompt.authenticate(signal, context.mainExecutor, callback)
        }
    }
}

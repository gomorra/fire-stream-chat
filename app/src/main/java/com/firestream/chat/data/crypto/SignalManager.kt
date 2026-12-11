// region: AGENT-NOTE
// Responsibility: High-level Signal Protocol manager — key generation, rotating
//   one-time pre-key pool replenishment, session setup, and 1:1 encrypt/decrypt.
//   All public methods execute on Dispatchers.IO.
// Owns: Per-peer session locks (`sessionLocks`), initial registration lock
//   (`initMutex`), pre-key replenishment lock (`preKeyMutex`), short-TTL peer
//   identity cache (`identityKeyCache`), and throttled background remote
//   pre-key check state (`lastRemotePreKeyCheckByUid`). Never holds
//   `sessionLocks` across pre-key replenishment network IO, and never blocks
//   `ensureInitialized()` on remote pre-key counting once local keys are
//   confirmed published.
// Collaborators: SignalProtocolStoreImpl (SignalDatabase persistence),
//   KeySource (Firestore + claimPreKeyBundle Cloud Function), AuthSource,
//   AuthRepositoryImpl (calls resetInMemoryState on sign-out).
// Don't put here: outbox retries or plaintext-vs-ciphertext policy
//   (MessageWriter / OutboxSender), Room message persistence (MessageRepositoryImpl).
// endregion

package com.firestream.chat.data.crypto

import android.util.Base64
import com.firestream.chat.data.remote.source.AuthSource
import com.firestream.chat.data.remote.source.KeySource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.util.KeyHelper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

data class EncryptedMessage(
    val ciphertext: String,  // Base64-encoded Signal ciphertext
    val signalType: Int,     // CiphertextMessage.WHISPER_TYPE or PREKEY_TYPE
    /**
     * Base64 identity key of the peer this was encrypted for — set by [SignalManager.encrypt],
     * absent on a received message. A stored ciphertext is only reusable while the peer still
     * publishes this identity ([SignalManager.isCurrentIdentity]): after a re-registration the
     * session it was encrypted under no longer exists on their side.
     */
    val peerIdentity: String? = null,
)

/**
 * High-level Signal Protocol manager.
 *
 * Coordinates key generation, rotating one-time pre-key publication, session
 * establishment, and message encryption/decryption. All public methods execute
 * on [Dispatchers.IO].
 */
@Singleton
class SignalManager internal constructor(
    private val store: SignalProtocolStoreImpl,
    private val keySource: KeySource,
    private val authSource: AuthSource,
    private val preKeyBatchSize: Int,
    private val preKeyLowWatermark: Int,
    private val replenishTimeoutMs: Long = DEFAULT_REPLENISH_TIMEOUT_MS,
    private val remotePreKeyCheckIntervalMs: Long = REMOTE_PREKEY_CHECK_INTERVAL_MS,
    private val identityKeyCacheTtlMs: Long = IDENTITY_KEY_CACHE_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    @Inject
    constructor(
        store: SignalProtocolStoreImpl,
        keySource: KeySource,
        authSource: AuthSource,
    ) : this(
        store = store,
        keySource = keySource,
        authSource = authSource,
        preKeyBatchSize = DEFAULT_PREKEY_BATCH_SIZE,
        preKeyLowWatermark = DEFAULT_PREKEY_LOW_WATERMARK,
    )

    private data class CachedIdentityKey(
        val identityKey: IdentityKey,
        val cachedAtMs: Long,
    )

    private val initMutex = Mutex()

    // One lock per peer, shared by encrypt and decrypt: both load that peer's
    // session record, advance its ratchet and store it back, so two interleaved
    // calls would lose one of the updates. Steady-state encrypts fetch the peer's
    // identity outside the lock; only initial session setup and stale-identity
    // re-verification do network IO under it.
    private val sessionLocks = ConcurrentHashMap<String, Mutex>()

    // Replenishment generates, persists and uploads one-time pre-key batches.
    // Serialized so two concurrent PREKEY decrypts or startup calls do not
    // allocate colliding IDs or upload duplicate batches.
    private val preKeyMutex = Mutex()

    // Short-TTL peer identity cache to avoid repeated Firestore keyBundles/{peer}
    // round-trips during active conversations. Invalidated immediately on PREKEY
    // decrypt, isCurrentIdentity() mismatch, or sign-out/re-registration.
    private val identityKeyCache = ConcurrentHashMap<String, CachedIdentityKey>()

    // Per-uid timestamp of the last successful remote pre-key count check so
    // ensureInitialized() never blocks senders/receivers on a 10 s server count.
    private val lastRemotePreKeyCheckByUid = ConcurrentHashMap<String, Long>()
    private val stateGeneration = AtomicLong(0L)
    private val backgroundReplenishLock = Any()
    @Volatile
    private var backgroundReplenishJob: Job? = null

    private val deviceId = 1
    private val signedPreKeyId = 1
    private val kyberPreKeyId = 1

    /**
     * Clears in-memory identity caches and remote pre-key check cooldowns (e.g.
     * on sign-out or new local key registration).
     */
    fun resetInMemoryState() {
        stateGeneration.incrementAndGet()
        identityKeyCache.clear()
        lastRemotePreKeyCheckByUid.clear()
        synchronized(backgroundReplenishLock) {
            backgroundReplenishJob?.cancel()
            backgroundReplenishJob = null
        }
    }

    /**
     * Generates and publishes keys if this device has never been registered, or
     * retries publishing an unconfirmed bundle (including v1→v2 upgrades that
     * rewrite `/keyBundles/{uid}` without legacy top-level `preKeyId`).
     *
     * Once local keys are confirmed published, returns immediately and kicks off
     * any throttled remote pre-key count check (or pending local upload flush)
     * asynchronously in the background so message sends, chat listeners, and push
     * decrypts never block on a remote count query.
     */
    suspend fun ensureInitialized(): Unit = withContext(Dispatchers.IO) {
        var freshlyPublished = false
        initMutex.withLock {
            if (!store.isInitialized()) {
                resetInMemoryState()
                generateLocalKeys()
            }
            if (!store.isBundlePublished()) {
                publishInitialBundle()
                freshlyPublished = true
            }
        }
        if (freshlyPublished) {
            authSource.currentUserId?.let { lastRemotePreKeyCheckByUid[it] = clock() }
        } else {
            scheduleBackgroundReplenish()
        }
    }

    /**
     * Encrypts [plaintext] for [recipientId].
     *
     * Uses a short-TTL cached identity-key read on steady-state sends so existing
     * sessions never consume a peer's one-time pre-keys or stall on repeated
     * Firestore gets. Claims a full pre-key bundle only when establishing a new
     * session (or rebuilding one after re-registration).
     */
    suspend fun encrypt(recipientId: String, plaintext: String): EncryptedMessage =
        withContext(Dispatchers.IO) {
            val generation = stateGeneration.get()
            // Read the remote identity outside the lock so steady-state sends do
            // not hold the per-peer mutex across normal network IO.
            val remoteIdentity = cachedOrFetchIdentityKey(recipientId, generation)
                ?: error("No key bundle found for $recipientId — they may not have set up encryption")

            sessionLock(recipientId).withLock {
                val address = SignalProtocolAddress(recipientId, deviceId)
                val storedIdentity = store.getIdentity(address)
                var effectiveIdentity = remoteIdentity

                if (storedIdentity != null && storedIdentity != remoteIdentity) {
                    // Stale-bundle race guard: another encrypt may have just rebuilt
                    // the session on a newer identity while our unlocked read held an
                    // older one. Re-fetch once live under the lock before tearing down.
                    val freshIdentity = keySource.fetchIdentityKey(recipientId)
                        ?: run {
                            identityKeyCache.remove(recipientId)
                            error("No key bundle found for $recipientId — they may not have set up encryption")
                        }
                    cacheIdentityKey(recipientId, freshIdentity, generation)
                    effectiveIdentity = freshIdentity
                    if (freshIdentity != storedIdentity) {
                        store.deleteAllSessions(recipientId)
                        store.deleteTrustedIdentity(recipientId)
                    }
                }

                if (!store.containsSession(address)) {
                    val bundle = keySource.fetchPreKeyBundle(recipientId)
                        ?: error("No key bundle found for $recipientId — they may not have set up encryption")
                    val currentTrusted = store.getIdentity(address)
                    if (currentTrusted != null && currentTrusted != bundle.identityKey) {
                        store.deleteAllSessions(recipientId)
                        store.deleteTrustedIdentity(recipientId)
                    }
                    SessionBuilder(store, address).process(bundle)
                    cacheIdentityKey(recipientId, bundle.identityKey, generation)
                    effectiveIdentity = bundle.identityKey
                }

                val cipher = SessionCipher(store, address)
                val ciphertextMessage = cipher.encrypt(plaintext.toByteArray(Charsets.UTF_8))
                EncryptedMessage(
                    ciphertext = Base64.encodeToString(ciphertextMessage.serialize(), Base64.NO_WRAP),
                    signalType = ciphertextMessage.type,
                    peerIdentity = encodeIdentity(effectiveIdentity),
                )
            }
        }

    /**
     * Whether [recipientId] still publishes [peerIdentity], the identity a stored
     * ciphertext was encrypted for. Always reads live from [keySource] so retry
     * reuse checks remain authoritative, and invalidates the peer's cache entry
     * immediately on mismatch.
     */
    suspend fun isCurrentIdentity(recipientId: String, peerIdentity: String): Boolean =
        withContext(Dispatchers.IO) {
            val generation = stateGeneration.get()
            val identityKey = keySource.fetchIdentityKey(recipientId)
            if (identityKey == null) {
                identityKeyCache.remove(recipientId)
                return@withContext false
            }
            val matches = encodeIdentity(identityKey) == peerIdentity
            if (matches) {
                cacheIdentityKey(recipientId, identityKey, generation)
            } else {
                identityKeyCache.remove(recipientId)
            }
            matches
        }

    /**
     * Decrypts an [EncryptedMessage] from [senderId].
     * Returns the plaintext string, or throws on failure.
     */
    suspend fun decrypt(senderId: String, message: EncryptedMessage): String =
        withContext(Dispatchers.IO) {
            if (message.signalType == CiphertextMessage.PREKEY_TYPE) {
                // A PREKEY message may signal that the peer re-registered with a new
                // identity key; invalidate any cached identity immediately.
                identityKeyCache.remove(senderId)
            }
            val bytes = Base64.decode(message.ciphertext, Base64.NO_WRAP)

            val plaintext = sessionLock(senderId).withLock {
                val cipher = SessionCipher(store, SignalProtocolAddress(senderId, deviceId))
                when (message.signalType) {
                    CiphertextMessage.PREKEY_TYPE -> cipher.decrypt(PreKeySignalMessage(bytes))
                    CiphertextMessage.WHISPER_TYPE -> cipher.decrypt(SignalMessage(bytes))
                    else -> error("Unknown Signal message type: ${message.signalType}")
                }
            }
            if (message.signalType == CiphertextMessage.PREKEY_TYPE) {
                // Replenish outside the session lock so sends to this peer never
                // wait on pre-key network IO. Bounded by timeout so offline commits
                // never hang decryption; next ensureInitialized() retries pending keys.
                try {
                    withTimeout(replenishTimeoutMs) {
                        replenishPreKeysIfNeeded(checkRemote = false)
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException && t !is kotlinx.coroutines.TimeoutCancellationException) throw t
                }
            }
            String(plaintext, Charsets.UTF_8)
        }

    // ── Private ───────────────────────────────────────────────────────────────

    private fun sessionLock(userId: String): Mutex = sessionLocks.computeIfAbsent(userId) { Mutex() }

    private fun encodeIdentity(identityKey: IdentityKey): String =
        Base64.encodeToString(identityKey.serialize(), Base64.NO_WRAP)

    private suspend fun cachedOrFetchIdentityKey(recipientId: String, generation: Long): IdentityKey? {
        if (identityKeyCacheTtlMs > 0L) {
            val cached = identityKeyCache[recipientId]
            if (cached != null && clock() - cached.cachedAtMs < identityKeyCacheTtlMs) {
                return cached.identityKey
            }
        }
        val fetched = keySource.fetchIdentityKey(recipientId) ?: return null
        cacheIdentityKey(recipientId, fetched, generation)
        return fetched
    }

    private fun cacheIdentityKey(recipientId: String, identityKey: IdentityKey, generation: Long) {
        if (identityKeyCacheTtlMs > 0L && stateGeneration.get() == generation) {
            identityKeyCache[recipientId] = CachedIdentityKey(identityKey, clock())
        }
    }

    private fun scheduleBackgroundReplenish() {
        val uid = authSource.currentUserId ?: return
        val generation = stateGeneration.get()
        synchronized(backgroundReplenishLock) {
            if (backgroundReplenishJob?.isActive == true) return
            backgroundReplenishJob = backgroundScope.launch {
                try {
                    val now = clock()
                    val lastCheck = lastRemotePreKeyCheckByUid[uid]
                    val shouldCheckRemote = lastCheck == null || now - lastCheck >= remotePreKeyCheckIntervalMs
                    val needsLocalReplenish = !shouldCheckRemote &&
                        (store.getUnuploadedPreKeys().isNotEmpty() || store.countPreKeys() < preKeyLowWatermark)
                    if (!shouldCheckRemote && !needsLocalReplenish) return@launch
                    withTimeout(replenishTimeoutMs) {
                        val remoteChecked = replenishPreKeysInternal(checkRemote = shouldCheckRemote)
                        if (shouldCheckRemote && remoteChecked && stateGeneration.get() == generation) {
                            lastRemotePreKeyCheckByUid[uid] = clock()
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException && t !is kotlinx.coroutines.TimeoutCancellationException) throw t
                }
            }
        }
    }

    /** Test hook to wait for any background replenish launched by [ensureInitialized]. */
    internal suspend fun awaitBackgroundReplenish() {
        backgroundReplenishJob?.join()
    }

    /**
     * Ensures at least [preKeyLowWatermark] one-time pre-keys are available and
     * uploads every locally persisted pre-key whose public half has not yet been
     * acknowledged by [KeySource].
     *
     * When [checkRemote] is true, also queries the backend pool count so remote
     * exhaustion (e.g. abandoned claims) cannot strand Firestore at 0 keys while
     * local keys sit unused in `signal.db`.
     */
    internal suspend fun replenishPreKeysIfNeeded(checkRemote: Boolean = false) {
        replenishPreKeysInternal(checkRemote)
    }

    /**
     * Runs pre-key replenishment under [preKeyMutex]. Returns `true` when
     * [checkRemote] was requested and the remote count query returned a value.
     */
    private suspend fun replenishPreKeysInternal(checkRemote: Boolean): Boolean = preKeyMutex.withLock {
        if (!store.isInitialized() || !store.isBundlePublished()) return@withLock false
        val uid = authSource.currentUserId ?: return@withLock false
        val registrationId = store.getLocalRegistrationId()

        val localCount = store.countPreKeys()
        val pendingCount = store.getUnuploadedPreKeys().size
        val remoteCount = if (checkRemote) {
            try {
                keySource.countRemotePreKeys(uid, registrationId)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                null
            }
        } else {
            null
        }
        // Account for locally generated keys still waiting to upload so offline
        // retries flush the existing pending batch instead of generating duplicates.
        val projectedRemoteCount = remoteCount?.let { it + pendingCount }
        val effectiveCount = if (projectedRemoteCount != null) minOf(localCount, projectedRemoteCount) else localCount

        if (effectiveCount < preKeyLowWatermark) {
            val needed = (preKeyBatchSize - effectiveCount).coerceAtLeast(1)
            val startId = maxOf(store.getNextPreKeyId(), (store.getMaxPreKeyId() ?: 0) + 1)
            val newRecords = generatePreKeyBatch(startId, needed)
            store.storePreKeys(newRecords, uploaded = false)
            store.updateNextPreKeyId(startId + needed)
        }

        val pending = store.getUnuploadedPreKeys()
        if (pending.isNotEmpty()) {
            keySource.uploadPreKeys(uid, registrationId, pending)
            store.markPreKeysUploaded(pending.map { it.id })
        }
        remoteCount != null
    }

    private fun generateLocalKeys() {
        val identityKeyPair = IdentityKeyPair.generate()
        val registrationId = KeyHelper.generateRegistrationId(false)

        val signedPreKeyPair = ECKeyPair.generate()
        val signedPreKeySignature = identityKeyPair.privateKey
            .calculateSignature(signedPreKeyPair.publicKey.serialize())
        val signedPreKeyRecord = SignedPreKeyRecord(
            signedPreKeyId,
            System.currentTimeMillis(),
            signedPreKeyPair,
            signedPreKeySignature,
        )

        val kyberKeyPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val kyberSignature = identityKeyPair.privateKey
            .calculateSignature(kyberKeyPair.publicKey.serialize())
        val kyberPreKeyRecord = KyberPreKeyRecord(
            kyberPreKeyId,
            System.currentTimeMillis(),
            kyberKeyPair,
            kyberSignature,
        )

        val preKeys = generatePreKeyBatch(startId = 1, count = preKeyBatchSize)

        // Single SQLite transaction: identity is never visible without its pre-keys.
        store.saveInitialKeys(
            pair = identityKeyPair,
            registrationId = registrationId,
            signedPreKey = signedPreKeyRecord,
            kyberPreKey = kyberPreKeyRecord,
            preKeys = preKeys,
            nextPreKeyId = 1 + preKeyBatchSize,
        )
    }

    private suspend fun publishInitialBundle() = preKeyMutex.withLock {
        val uid = authSource.currentUserId
            ?: error("Cannot initialize Signal: user not authenticated")
        val identityKeyPair = store.getIdentityKeyPair()
        val registrationId = store.getLocalRegistrationId()
        val signedPreKeyRecord = store.loadSignedPreKey(signedPreKeyId)
        val kyberPreKeyRecord = store.loadKyberPreKey(kyberPreKeyId)
        val pendingPreKeys = store.getUnuploadedPreKeys()

        keySource.publishKeys(
            uid = uid,
            identityKey = identityKeyPair.publicKey,
            registrationId = registrationId,
            signedPreKey = signedPreKeyRecord,
            preKeys = pendingPreKeys,
            kyberPreKey = kyberPreKeyRecord,
        )
        store.markBundlePublished()
        store.markPreKeysUploaded(pendingPreKeys.map { it.id })
    }

    private fun generatePreKeyBatch(startId: Int, count: Int): List<PreKeyRecord> =
        (0 until count).map { offset ->
            PreKeyRecord(startId + offset, ECKeyPair.generate())
        }

    companion object {
        const val DEFAULT_PREKEY_BATCH_SIZE = 50
        const val DEFAULT_PREKEY_LOW_WATERMARK = 20
        const val DEFAULT_REPLENISH_TIMEOUT_MS = 10_000L
        const val REMOTE_PREKEY_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        const val IDENTITY_KEY_CACHE_TTL_MS = 5L * 60L * 1000L
    }
}

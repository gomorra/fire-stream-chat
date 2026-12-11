// region: AGENT-NOTE
// Responsibility: Process-wide concurrency cap on outbound Storage media uploads.
// Owns: Semaphore(MAX_CONCURRENT_MEDIA_UPLOADS = 2) so multi-photo batches do
//   not split a weak cellular uplink across many simultaneous OutboxWorker runs.
// Collaborators: OutboxSender (wraps StorageSource.uploadMedia / uploadEncryptedMedia).
// Don't put here: decode/compress concurrency (MediaProcessingLimiter) or retry
//   scheduling (OutboxScheduler).
// endregion

package com.firestream.chat.data.util

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The process-wide ceiling on how many outbound media uploads may run at once.
 *
 * Each queued send runs in its own `OutboxWorker`, so a multi-photo batch can
 * otherwise launch 5–20 concurrent Storage uploads that starve a weak cellular
 * uplink and stall every photo together. Capping concurrent uploads at 2 keeps
 * the uplink focused so early photos land promptly while the next photo queues
 * smoothly behind them.
 */
@Singleton
class MediaUploadLimiter @Inject constructor() {

    private val permits = Semaphore(MAX_CONCURRENT_MEDIA_UPLOADS)

    suspend fun <T> withPermit(block: suspend () -> T): T = permits.withPermit { block() }

    companion object {
        const val MAX_CONCURRENT_MEDIA_UPLOADS = 2
    }
}

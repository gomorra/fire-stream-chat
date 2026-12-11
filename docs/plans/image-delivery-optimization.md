# Image Delivery Optimization & 3-Tier Quality Controls

Status: proposed for owner review on 2026-12-11.

## Problem

Sending and receiving photos over degraded mobile networks (both devices on cellular) is noticeably slow — especially for the recipient — even when **Send Images in Full Quality** is switched off (~200–400 KB images) and **Keep Original Images** is enabled.

Root causes audited across the end-to-end pipeline:

1. **Blocking Signal housekeeping on every send, chat open, and push.** `SignalManager.ensureInitialized()` runs `replenishPreKeysIfNeeded(checkRemote = true)` → `FirebaseKeySource.countRemotePreKeys()` (`AggregateSource.SERVER`, 10 s timeout) on *every* invocation — before every 1:1 send (`MessageWriter.encode`), before attaching the chat Firestore listener (`MessageRepositoryImpl.getMessages`), and before decrypting an incoming push (`reconcileFromPush`). In addition, `SignalManager.encrypt()` runs an uncached `fetchIdentityKey()` Firestore `get()` on every 1:1 message.
2. **Recipient mobile-data download traps.**
   - Default `AutoDownloadOption` is `WIFI_ONLY` (`PreferencesDataStore.kt`), yet `MessageBubble.kt` renders an infinite indeterminate `CircularProgressIndicator` when an encrypted image has `localUri == null` — hiding the fact that nothing is downloading until tapped, while `ChatViewModel.downloadMedia()` silently discards failures.
   - When `AutoDownloadOption.ALWAYS` is enabled, `FCMService.onMessageReceived()` returns after posting the notification while `tryAutoDownload()` runs fire-and-forget on `downloadScope`. Android 12+ freezes the background process mid-transfer, leaving a dead socket registered in `MediaFileManager.inFlightDownloads`. Opening the chat hits `deduplicated()` and waits 30+ seconds on the default `OkHttpClient` (which has no `pingInterval` and no `callTimeout`).
   - Interrupted downloads delete `encPart` in `finally` (no HTTP `Range` resume), pending-media DAO queries lack `ORDER BY timestamp DESC` and run sequentially (older missing media blocks new photos), and `MediaBackfillWorker` scans every media row in Room before downloading and swallows exceptions to return `Result.success()` instead of `Result.retry()`.
3. **No preview or download progress for encrypted images.** Unlike videos, `IMAGE` messages send no thumbnail, and Coil cannot stream `.enc` blobs. The recipient sees a blank spinning box until 100% of the blob finishes downloading, decrypting, and copying through MediaStore (currently 3 full disk passes + unbuffered `MediaCrypto` I/O with per-chunk `Cipher.getInstance()`).
4. **Sender-side contention & `Keep Original Images` latency.** Multi-photo batches launch concurrent `OutboxWorker` uploads that starve a weak cellular uplink, and `OutboxSender.uploadKeepingOriginal()` copies the full original into MediaStore *before* encrypting and writing the Firestore message document.
5. **HD / Full Quality 3×–5× file inflation.** `ImageCompressor.kt` decodes `fullQuality = true` images and re-encodes at JPEG quality `100`, inflating a ~3.5 MB camera JPEG/HEIC to ~10–18 MB with no resolution cap and no visual gain.
6. **Cross-region push trigger.** `functions/index.js` deploys `syncPresenceToFirestore` in `europe-west1`, while `sendPushNotification` leaves `region` unset (defaulting to `us-central1`) and reads `chatSnap` and `senderSnap` sequentially.

## Decisions

Agreed with the owner on 2026-12-11:

- **All four phases in scope:** network/Signal/download hardening, honest download UI + instant inline preview, 3-tier image quality + metadata preference, and Cloud Function region alignment.
- **3-tier Image Quality setting** replacing the binary *Send Images in Full Quality* toggle (matching the existing 3-tier *Video Quality* row in Settings → Storage, and mirrored in the per-photo quality picker inside `ImagePreviewScreen`):
  - **Standard** (default, WhatsApp-style): 1600 px long-edge cap, JPEG q80 (~200–400 KB).
  - **High**: up to 4096 px long-edge cap, JPEG q90 (~1–2.5 MB, minimal visible loss).
  - **Original**: actual original file bytes without re-compression (no q100 inflation).
- **Keep Original Images** stays an independent local-only toggle (keeps the sender's untouched original on their own device regardless of send quality).
- **Include Photo Metadata (EXIF)** is a separate preference in Settings → Storage, **default OFF**:
  - When **OFF**: `Original` strips EXIF/XMP/IPTC/comment metadata losslessly (no pixel re-encoding) on JPEG and PNG while preserving orientation and ICC color profiles; containers without lossless stripping (e.g., HEIC) fall back safely to `High` re-encoding so metadata is never leaked.
  - When **ON**: `Original` sends the untouched file bytes with full metadata intact.
- **Deferred:** an in-process foreground bypass around WorkManager for sends remains deferred (`TECH_DEBT.md`).

## Architecture & Invariants to Preserve

- **Konsist layer rules (`ArchitectureTest.kt`):** New shared types (`ImageQuality`, `MediaDownloadState`) go in `domain/model/` so `ui/`, `domain/`, and `data/` all import them without adding `UI_ALLOWED_DATA_IMPORTS` entries. UI code continues reading only `Message.displayMediaSource` / `displayRemoteMediaUrl` / `displayThumbSource` (never raw `.mediaUrl` / `.mediaThumbnailUrl`). All new JSON parsing uses `opt(key) as? String` (never `optString`).
- **Composable parameter ceiling (`app/build.gradle.kts`):** `COMPOSABLE_PARAM_MAX = 10`. Bubble download state folds into `MessageBubbleState` (zero new parameters on `MessageBubble`).
- **Room migrations (`docs/PATTERNS.md#room-version-bump-rule`):**
  - Phases 1 and 2 require **no** Room schema migration (reusing existing `MessageEntity.localThumbUri` and `MessageRecord.fileSize`).
  - Phase 3 bumps `AppDatabase` `36 → 37` with explicit `MIGRATION_36_37`, commits `app/schemas/com.firestream.chat.data.local.AppDatabase/37.json`, and adds a migration test in `AppDatabaseMigrationTest`. Per-send quality/metadata columns live on `MessageEntity` alongside the other `outbox*` columns (not inside `MessageRecord` / `MessageColumns`) and are cleared by `MessageDao.clearOutbox()`.
- **Wire backward compatibility:** `MessageEnvelope` v1 stays additive — older clients ignore unknown `"inline"` under `"thumb"` and continue reading `"hd"` (`true` for `HIGH` and `ORIGINAL`) and `"fileSize"`.
- **Risk-tiered review:** Run `bug-hunt` on Phase 1 (Signal locks/caching, `MediaCrypto`, resumable download/MediaStore streaming) and Phase 3 (`ImageMetadataStripper` privacy guarantees, `MIGRATION_36_37`). Run `code-review` at each phase boundary.

---

## Phase 1 — Unblock & Harden Delivery (Signal, Outbox, Resumable Downloads, Local I/O)

**Goal:** Eliminate blocking Signal server checks, dead-socket hangs, broken retries, oldest-first download stalls, upload contention, and redundant full-file disk copies — immediately speeding up even Standard ~300 KB photos on degraded mobile data.

### Step 1.1 — Take Signal housekeeping off the critical path
- **`SignalManager.kt`:**
  - Keep `initMutex` checking local `store.isInitialized()` and `store.isBundlePublished()` synchronously (fast local SQLite reads once registered; still publishes on fresh install / v1→v2 upgrade).
  - Move `replenishPreKeysIfNeeded(checkRemote = true)` out of the synchronous `ensureInitialized()` await into a non-blocking, throttled background trigger (`REMOTE_PREKEY_CHECK_INTERVAL_MS = 6 hours`, tracked per signed-in uid and reset on sign-out / new registration). `ensureInitialized()` returns immediately once local keys are confirmed published.
  - Add a short-TTL in-memory peer identity cache (`IDENTITY_KEY_CACHE_TTL_MS = 5 minutes`) used by `encrypt()` to skip repeated Firestore `keyBundles/{peer}` round-trips during active conversations. Invalidate a peer's entry immediately when `decrypt()` processes a `PREKEY_TYPE` message or when `isCurrentIdentity()` detects a mismatch; `isCurrentIdentity()` always reads live from `keySource` so re-attempt reuse checks remain authoritative.
  - Preserve `internal suspend fun replenishPreKeysIfNeeded(checkRemote: Boolean)` for direct testing and explicit startup/refresh hooks.
- **`MessageRepositoryImpl.kt`:**
  - In `getMessages(chatId)`, because `ensureInitialized()` no longer waits on a remote count query, `messageSource.observeMessages(chatId)` attaches immediately without a 10 s cellular stall.

### Step 1.2 — Resilient, resumable, single-pass media downloads & faster `MediaCrypto`
- **`NetworkModule.kt`:**
  - Add `@MediaDownloadClient` `OkHttpClient` tuned for cellular media blobs: `connectTimeout(20s)`, `readTimeout(30s)`, `callTimeout(3, TimeUnit.MINUTES)`, `pingInterval(15, TimeUnit.SECONDS)` (fast dead-socket detection on half-open cellular TCP/HTTP2 connections), `retryOnConnectionFailure(true)`, and **no HTTP disk cache** (encrypted `.enc` blobs are persisted by `MediaFileManager`, not OkHttp's cache).
  - Inject `@MediaDownloadClient` into `MediaFileManager`.
- **`MediaCrypto.kt`:**
  - Wrap input and output streams in `BufferedInputStream(..., 64 * 1024)` / `BufferedOutputStream(..., 64 * 1024)` inside `encryptStream()` and `decryptStreamRaw()` so 1-byte `PushbackInputStream` peeks and 4-byte headers avoid unbuffered syscalls.
  - Hoist `Cipher.getInstance(CIPHER_TRANSFORMATION)` outside the per-chunk `while (true)` loop (re-calling `cipher.init(...)` with each chunk's unique nonce and AAD).
- **`MediaFileManager.kt` & `FireStreamApp.kt`:**
  - **Resumable `.enc.part` downloads:** Store in-flight encrypted downloads at a deterministic path `cacheDir/downloads/<messageId>.enc.part`. If the file exists with `size > 0`, send `Range: bytes=<size>-`:
    - `206 Partial Content`: append to `.enc.part`.
    - `200 OK`: truncate and write from byte 0.
    - `416 Range Not Satisfiable`: delete `.enc.part` and retry once from byte 0.
    - Keep `.enc.part` across transient I/O errors so retries resume where they left off; delete `.enc.part` on success, permanent HTTP errors (`401`/`403`/`404`/`410`), or crypto verification failure (`SecurityException`).
    - Sweep `cacheDir/downloads/` entries older than 24 h in `FireStreamApp.onCreate()` (alongside `cleanOldSharedMedia()`).
  - **Single-pass decrypt directly into MediaStore:** In `downloadAndDecryptToMediaStore()`, stream from `encPart` directly through `MediaCrypto.decryptStream()` into `writeViaMediaStore()`'s `IS_PENDING = 1` `OutputStream` instead of writing an intermediate `decPart` file. If any GCM chunk tag or final SHA-256 check throws, `writeViaMediaStore()`'s `catch` deletes the pending MediaStore entry so unverified bytes are never published.
  - **Stale in-flight replacement:** Track the active `Job` / OkHttp `Call` per key in `inFlightDownloads`. Allow an explicit user tap (`forceRestart = true` when a previous in-flight attempt has made no byte progress for >10 s) to cancel the stalled call and start cleanly rather than awaiting a frozen socket.

### Step 1.3 — Newest-first download ordering, real WorkManager retries, and safe push downloads
- **`MessageDao.kt`:**
  - Add `ORDER BY timestamp DESC` to `getMessagesWithoutLocalMedia()`, `getMessagesWithoutLocalMediaForChat()`, `getMessagesWithoutLocalThumb()`, and `getMessagesWithoutLocalThumbForChat()` so newly arrived photos always download before older missing media.
- **`MessageRepositoryImpl.kt`:**
  - In `savePendingMediaForChat()`, process pending rows with bounded concurrency (`Semaphore(2)`) so one slow older video cannot head-of-line block a new image.
  - Split `reconcileRawMessage()`'s auto-download trigger by origin:
    - Open-chat listener (foreground): launches `tryAutoDownload()` directly in-process on `downloadScope`.
    - `reconcileFromPush()` (background, chat not active): instead of launching an unprotected `downloadScope.launch` that Android 12+ freezes mid-socket, enqueue an expedited `MediaBackfillScheduler.enqueuePushDownload()` run (respecting `AutoDownloadOption` constraints) so WorkManager owns background execution cleanly without poisoning `inFlightDownloads`.
- **`MediaBackfillScheduler.kt` & `MediaBackfillWorker.kt`:**
  - Mark `retryDownloads()` (and push download runs) expedited (`OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST`), pass `KEY_RETRY_ONLY = true`, and configure exponential backoff from 10 s.
  - In `MediaBackfillWorker.doWork()`:
    - When `KEY_RETRY_ONLY == true` (and `!isManual`), skip `migrateOldStorage()` and skip the full-DB `getAllMediaMessages()` `File.exists()` sweep (keep those strictly for the 24 h periodic sweep and manual *Download All Media*).
    - Track transient download failures; if any occurred and `runAttemptCount < MAX_RETRY_ATTEMPTS` (e.g. `5`), return **`Result.retry()`** instead of silently returning `Result.success()`.

### Step 1.4 — Sender upload concurrency bound & non-blocking `Keep Original Images`
- **`data/util/MediaUploadLimiter.kt` (new `@Singleton`):**
  - Shared `Semaphore(MAX_CONCURRENT_MEDIA_UPLOADS = 2)` following the `MediaProcessingLimiter` pattern so multi-photo batches do not split a weak cellular uplink 5–20 ways.
  - Wrap `storageSource.uploadMedia` / `uploadEncryptedMedia` calls inside `OutboxSender.upload()` with `uploadLimiter.withPermit { ... }`.
- **`OutboxSender.kt`:**
  - Record the uploaded image's byte length (`fileSize`) on `IMAGE` messages (persisted via `updateSendProgress` and carried in `MessageEnvelope.MediaPayload.fileSize` — already supported in Room and envelope) so Phase 2 can display accurate download sizes.
  - In `uploadKeepingOriginal()`, avoid blocking the Firestore message write behind the local 3.5 MB `MediaStore` original copy: after `upload()` returns, run `mediaFileManager.copyToLocal(source)` concurrently alongside `encodeOnce()` + `messageWriter.write()`, awaiting `copyToLocal` before `markSent()` and `outboxFiles.delete()`. Preserves full crash-atomicity while letting the recipient receive the message immediately.

### Phase 1 Verification
- **Unit tests:**
  - `SignalManagerTest`: verify `ensureInitialized()` does not block on a hung `countRemotePreKeys()`, remote check throttles within cooldown, `encrypt()` hits the short-TTL identity cache and invalidates on `PREKEY_TYPE` decrypt, `isCurrentIdentity()` always reads live.
  - `MediaCryptoTest`: verify buffered streaming + hoisted `Cipher` reuse produces identical framing, detects tampering/truncation/SHA-256 mismatch across multi-chunk payloads.
  - `MediaFileManagerTest` (with `MockWebServer`): verify `Range` resume (`206` append, `200` full overwrite, `416` reset, permanent error deletes `.enc.part`, transient error retains `.enc.part`), single-pass streaming decrypt into MediaStore (no `decPart`, deletes pending MediaStore row on GCM/SHA-256 failure), and stalled-download cancellation.
  - `MessageDao` / `MessageRepositoryPushReconcileTest`: verify `ORDER BY timestamp DESC`, push reconcile routes background download via `MediaBackfillScheduler`, `MediaBackfillWorker` skips full-DB scan on `KEY_RETRY_ONLY` and returns `Result.retry()` on transient errors (stopping after max attempts).
  - `OutboxSenderTest`: verify `MediaUploadLimiter` bounds concurrent uploads, `fileSize` is persisted for `IMAGE`, and `uploadKeepingOriginal` writes message without losing the local original copy.
- **Review & Gate:** `bug-hunt` on SignalManager + MediaCrypto + MediaFileManager + OutboxSender; `./gradlew :app:testFirebaseDebugUnitTest assembleFirebaseDebug` and `./gradlew test`.

---

## Phase 2 — Honest Recipient Download UI & Instant Inline Image Previews

**Goal:** Eliminate the misleading infinite spinner on mobile data, show real determinate download progress and retry controls, and give the recipient an instant blurred image preview the millisecond the message lands.

### Step 2.1 — Download state & progress tracking
- **`domain/model/MediaDownloadState.kt` (new):**
  ```kotlin
  sealed interface MediaDownloadState {
      data class Downloading(val progress: Float?) : MediaDownloadState // null = connecting / unknown size
      data class Failed(val message: String?) : MediaDownloadState
  }
  ```
- **`MediaFileManager.kt`:**
  - Expose `downloadStates: StateFlow<Map<String, MediaDownloadState>>`.
  - Update `fetch()` to track `bytesTransferred` (including already-resumed bytes from `Range` offset) against total length (`Content-Range` total or `Content-Length`), emitting throttled progress updates (e.g. every ≥2% or ≥100 ms so Compose doesn't recompose on every 8 KB read).
  - Transition: `Downloading(null)` → `Downloading(progress)` → remove on completion, or `Failed(error)` on failure (auto-cleared when a retry starts or `localUri` lands).
- **`MessageRepository.kt` / `MessageRepositoryImpl.kt` / `FakeMessageRepository.kt` / `ChatViewModel.kt`:**
  - Expose `val downloadStates: StateFlow<Map<String, MediaDownloadState>>` mirroring `uploadProgress`.
  - Update `ChatViewModel.downloadMedia(message)` to pass `forceRestart = true` on manual tap and surface failures via `downloadStates` (plus an optional snackbar on explicit manual tap failure).

### Step 2.2 — Honest `MessageBubble` download overlay
- **`MessageBubble.kt` & `ChatScreen.kt`:**
  - Add `val downloadState: MediaDownloadState? = null` to `@Immutable data class MessageBubbleState` (zero new parameters on `MessageBubble`, keeping `checkComposableParamCount` green).
  - In `MessageBubbleBody` (`MessageType.IMAGE` and `MessageType.VIDEO` encrypted-missing-local branch):
    - **`MediaDownloadState.Downloading`:** Show a dark-scrim circle with determinate `CircularProgressIndicator(progress = { progress })` (or indeterminate while `progress == null`).
    - **`MediaDownloadState.Failed`:** Show a Retry scrim button (*"Tap to retry"* + file size if available); tapping invokes `callbacks.onDownloadMedia`.
    - **`null` (idle — e.g., held back by `AutoDownloadOption.WIFI_ONLY` or `NEVER`):** Show a Download scrim pill with `Icons.Default.Download` + formatted `message.fileSize` (e.g., `1.8 MB`, or `"Download"` when size is null); tapping invokes `callbacks.onDownloadMedia` and immediately transitions to `Downloading`.

### Step 2.3 — Instant blurred inline image preview in `MessageEnvelope`
- **`ImageCompressor.kt`:**
  - Add `generateInlinePreview(uri: Uri): ByteArray?` — decodes via `ImageDecoder` capped at **64 px** on the long edge (EXIF-oriented, negligible memory, does not require full-res bitmap), encodes as lossy WebP (or JPEG) at quality ~40, and enforces a strict ceiling of **≤ 3 KiB** (stepping quality down once if needed, or returning `null` if somehow still over cap).
- **`MediaFileManager.kt`:**
  - Add `saveLocalThumbnailBytes(messageId: String, bytes: ByteArray): File` writing atomically (`.part` → rename) to `filesDir/thumbs/{messageId}.jpg` (or `.webp` — Android `ImageDecoder`/Coil sniffs bytes regardless of extension, matching existing `getLocalThumbFile(messageId)`).
- **`OutboxSender.kt` & `MessageWriter.kt` & `MessageEnvelope.kt`:**
  - For 1:1 E2EE `IMAGE` sends, generate the ≤3 KiB preview during `prepareMedia()`, save it locally via `saveLocalThumbnailBytes()`, and persist `localThumbUri` via `updateSendProgress()`.
  - Add optional `val inlineB64: String? = null` to `MessageEnvelope.ThumbPayload` (JSON key `"inline"`, omitted when null).
  - In `MessageWriter.encode()`, when `message.type == MessageType.IMAGE` and `message.localThumbUri != null`, read the ≤3 KiB file and attach Base64 `inlineB64` to `MessageEnvelope.ThumbPayload`. (Zero extra Firestore top-level fields, zero extra Storage round-trips, 100% backward-compatible with older clients.)
- **`MessageRepositoryImpl.kt`:**
  - In `reconcileRawMessage()`, when an incoming `IMAGE` message decodes `thumb.inlineB64` (and `existing?.localThumbUri == null`), validate Base64 length (`<= 8 KiB` decoded cap) and save it via `mediaFileManager.saveLocalThumbnailBytes(message.id, bytes)` + `messageDao.updateLocalThumbUri(message.id, file.absolutePath)` immediately inside the reconcile pass.
  - Ensure `OWED_LOCAL_THUMB` in `MessageDao.kt` remains unchanged (`thumbKey IS NOT NULL ...`), so images with inline previews never trigger remote video-thumbnail downloads.
- **`MessageBubble.kt`:**
  - When `imageModel == null` and `message.localThumbUri != null`, render `AsyncImage` of `File(localThumbUri)` with `Modifier.fillMaxSize().blur(12.dp)` as the background underneath the Download / Progress / Retry overlay. When `localUri` arrives, `AsyncImage` transitions cleanly to the crisp full image.

### Phase 2 Verification
- **Unit tests:**
  - `MessageEnvelopeTest`: round-trip `ThumbPayload.inlineB64`, verify absence when null, verify unknown-key compatibility.
  - `MediaFileManagerTest`: verify `downloadStates` progress emission (including across `Range` resume), failure state, cleanup on completion, and `saveLocalThumbnailBytes`.
  - `MessageRepositorySyncDecryptTest` / `MessageRepositoryPushReconcileTest`: verify inline preview bytes are persisted to `localThumbUri` on receive and oversized/corrupt payloads (>8 KiB or bad Base64) are safely ignored without breaking message delivery.
- **Robolectric Compose UI tests:**
  - `MessageBubbleDownloadStateUiTest`: verify encrypted image bubble renders Download button + formatted size when idle (never a fake spinner), determinate progress ring when `Downloading`, Retry state when `Failed`, and blurred `localThumbUri` preview underneath.
  - Verify `checkComposableParamCount` passes and check `MessageBubbleBody` dex register count per `docs/GOTCHAS.md`.
- **Gate:** `./gradlew :app:testFirebaseDebugUnitTest assembleFirebaseDebug` + `./gradlew test`.

---

## Phase 3 — 3-Tier Image Quality (`Standard` / `High` / `Original`) & Photo Metadata Preference

**Goal:** Give users explicit control over **Standard** (WhatsApp-like), **High** (lightly compressed), and **Original** (true original bytes without q100 bloat), plus an opt-in **Include Photo Metadata** preference (default OFF) with lossless metadata stripping.

### Step 3.1 — Domain model & DataStore preferences
- **`domain/model/ImageQuality.kt` (new):**
  ```kotlin
  enum class ImageQuality {
      STANDARD, // 1600 px long edge, JPEG q80 (~200–400 KB)
      HIGH,     // Up to 4096 px long edge, JPEG q90 (~1–2.5 MB)
      ORIGINAL, // Actual original file (lossless metadata strip unless includePhotoMetadata=true)
  }
  ```
  Helper `val isHdBadge: Boolean get() = this != STANDARD`.
- **`PreferencesDataStore.kt`:**
  - Add `imageQualityKey = stringPreferencesKey("image_quality")` and `imageQualityFlow: Flow<ImageQuality>`:
    - Seamless legacy migration: if `image_quality` is absent, read legacy `send_images_full_quality` (`true` → `ImageQuality.ORIGINAL`, `false`/absent → `ImageQuality.STANDARD`).
    - `setImageQuality(quality: ImageQuality)` writes `image_quality` (and keeps legacy key cleaned/consistent).
  - Add `includePhotoMetadataKey = booleanPreferencesKey("include_photo_metadata")` and `includePhotoMetadataFlow: Flow<Boolean>` (default **`false`**), plus `setIncludePhotoMetadata(include: Boolean)`.

### Step 3.2 — Room migration (`AppDatabase` v36 → v37)
- **`MessageEntity.kt` & `MessageDao.kt`:**
  - Add local-only outbox columns on `MessageEntity` (beside `outboxAttempts`, *not* on `MessageRecord` / `MessageColumns`):
    - `val outboxImageQuality: String? = null`
    - `val outboxIncludeMetadata: Boolean? = null`
  - Clear both in `MessageDao.clearOutbox()`.
  - Update `MessageEntity.outbox(...)` so `MessageRepositoryImpl.sendMediaMessage()` records the resolved `ImageQuality` and `includePhotoMetadata` snapshot at compose time — surviving process death, offline queuing, and setting changes before retry.
- **`AppDatabase.kt`:**
  - Bump `CURRENT_VERSION = 37`, add `MIGRATION_36_37` (`ALTER TABLE messages ADD COLUMN outboxImageQuality TEXT`, `ALTER TABLE messages ADD COLUMN outboxIncludeMetadata INTEGER`), register in `ALL_MIGRATIONS`, export and commit `app/schemas/com.firestream.chat.data.local.AppDatabase/37.json`.
  - Add v36 → v37 migration + row preservation test in `AppDatabaseMigrationTest.kt`.

### Step 3.3 — Lossless metadata stripper & 3-tier `ImageCompressor`
- **`data/util/ImageMetadataStripper.kt` (new, pure JVM-testable):**
  - **JPEG lossless strip (`stripJpeg`):** Walks JPEG markers (`SOI` → segments → `SOS` + verbatim scan data → `EOI`). Drops `APP1` (EXIF/XMP: GPS, camera make/model, timestamps, MakerNotes, embedded thumb), `APP13` (IPTC/Photoshop), and `COM` (comments). Keeps `APP0` (JFIF), `APP2` (ICC color profile), quantization/Huffman/SOF/DRI tables, and the compressed entropy scan **byte-for-byte intact**. If source EXIF had `Orientation != NORMAL` (e.g. 90°/180°/270°), injects a minimal 1-tag APP1 EXIF header containing **only** `TAG_ORIENTATION` so photos stay upright with zero pixel re-encoding.
  - **PNG lossless strip (`stripPng`):** Copies critical chunks (`IHDR`, `PLTE`, `IDAT`, `IEND`) and color chunks (`iCCP`, `sRGB`, `gAMA`, `cHRM`, `tRNS`) while dropping metadata chunks (`eXIf`, `tEXt`, `zTXt`, `iTXt`, `tIME`).
  - Returns `StrippedResult.Lossless(file, mimeType)` or `StrippedResult.Unsupported` (e.g. HEIC/AVIF/malformed stream) so the caller falls back safely to `HIGH` re-encoding when `includeMetadata == false` — guaranteeing metadata never leaks when the toggle is OFF.
- **`ImageCompressor.kt`:**
  - Replace `processImage(uri: Uri, fullQuality: Boolean)` with `processImage(uri: Uri, quality: ImageQuality, includeMetadata: Boolean = false)`:
    - `STANDARD`: 1600 px long-edge cap, JPEG q80 (via `ImageDecoder` with `setTargetSize` to avoid the `BitmapFactory` subsample-to-black bug and avoid allocating a second rotated bitmap).
    - `HIGH`: 4096 px long-edge cap (never upscales), JPEG q90 via `ImageDecoder`.
    - `ORIGINAL`:
      - If `includeMetadata == true`: copy original bytes verbatim (no decode/re-encode), read orientation-adjusted width/height from header, preserve original `mimeType` (`image/jpeg`, `image/png`, `image/webp`, `image/heic`).
      - If `includeMetadata == false`: run `ImageMetadataStripper` (lossless for JPEG/PNG); if `Unsupported`, fall back to `HIGH` (≤4096 px JPEG q90).
- **`OutboxSender.kt` & `MediaFileManager.kt`:**
  - Resolve `quality = entity.outboxImageQuality?.let { ... } ?: if (row.isHd) ImageQuality.HIGH else ImageQuality.STANDARD` and `includeMetadata = entity.outboxIncludeMetadata ?: false`.
  - Pass `encoded.mimeType` (not hardcoded `image/jpeg`) when uploading and persisting `row.mimeType` for `ORIGINAL` non-JPEG files (PNG/WebP/HEIC), and extend `MediaFileManager.extensionForEncryptedMedia()` + `mimeFromExtension()` to support `heic`/`heif`.

### Step 3.4 — Settings UI & per-photo Send Preview quality picker
- **`SettingsViewModel.kt` & `SettingsScreen.kt`:**
  - Replace `sendImagesFullQuality: Boolean` with `imageQuality: ImageQuality` and add `includePhotoMetadata: Boolean = false`.
  - In Settings → Storage:
    - Replace the *"Send Images in Full Quality"* switch with an **Image Quality** picker row (same `AlertDialog` radio-list pattern as *Video Quality*):
      - **Standard** — *"Faster to send, smaller file (recommended)"*
      - **High** — *"Light compression, minimal quality loss"*
      - **Original** — *"Full original file without re-compression"*
    - Update **Keep Original Images** subtitle to *"Your local copy stays untouched regardless of the send quality"*.
    - Add **Include Photo Metadata** toggle (default **OFF**): *"Keep camera info and GPS location (EXIF) when sending Original images"*.
- **`ImageEditGeometry.kt` & `ImageEditRasterizer.kt`:**
  - Update `estimatedSize(...)` / `estimatedBytes(...)` to accept `ImageQuality`:
    - `STANDARD`: 1600 px cap, q80 estimate.
    - `HIGH`: 4096 px cap, q90 estimate (~0.75–0.95× source bpp, capped sensibly).
    - `ORIGINAL`: true source dimensions and exact `sourceBytes` (no more 1.6× q100 inflation factor!).
- **`PendingMedia.kt`, `HdQualitySheet.kt`, `ImageEditToolbar.kt`, `ImagePreviewScreen.kt`, `AdjustImageScreen.kt`, `ImageEditServices.kt`, `ChatViewModel.kt`, `ChatMessageSender.kt`, `MessageRepository.kt`, `SharePickerViewModel.kt`:**
  - Replace `PendingMedia.isHd: Boolean?` with `imageQuality: ImageQuality?` (update `ListSaver` cleanly).
  - Update `HdQualitySheet` to present all 3 tiers (`Standard`, `High`, `Original`) with per-tier dimension & byte estimates.
  - Update the preview toolbar pill (`ImageEditToolbar.kt`): unlit `"HD"` (or `"SD"`) for `STANDARD`, orange `"HD"` for `HIGH`, orange `"ORIG"` for `ORIGINAL`.
  - Update `MessageRepository.sendMediaMessage(..., imageQuality: ImageQuality? = null, ...)` (replacing `isHd: Boolean?`) and all callers (`ChatMessageSender`, `SharePickerViewModel`, tests). Note per `docs/PATTERNS.md`: audit every positional call site in main + tests!

### Phase 3 Verification
- **Unit tests:**
  - `ImageMetadataStripperTest`: crafted JPEG with EXIF GPS + Make/Model + XMP + COM + ICC profile + Orientation 90° → verify GPS/Make/Model/XMP/COM are completely gone, ICC profile is preserved, Orientation 90° is preserved, and SOS scan bytes are byte-for-byte identical; same for PNG (`eXIf`/`tEXt` removed, `IHDR`/`IDAT`/`sRGB` intact); unsupported container returns `Unsupported`.
  - `ImageCompressorTest`: verify all 3 tiers (`STANDARD` ≤1600 px, `HIGH` ≤4096 px q90 and smaller than q100, `ORIGINAL` + `includeMetadata=false` strips EXIF without bloating file size, `ORIGINAL` + `includeMetadata=true` preserves exact bytes).
  - `PreferencesDataStore` migration test: legacy `send_images_full_quality=true` resolves to `ImageQuality.ORIGINAL`; `includePhotoMetadataFlow` defaults to `false`.
  - `AppDatabaseMigrationTest`: v36 → v37 migration preserves existing rows and adds nullable `outboxImageQuality` / `outboxIncludeMetadata`.
  - `ImageEditGeometryTest`, `PendingMediaTest`, `MessageRepositoryHdPrecedenceTest` (updated for 3-tier precedence).
- **Robolectric Compose UI tests:**
  - `SettingsScreen` Image Quality picker + Include Photo Metadata toggle (default OFF).
  - `HdQualitySheet` / `ImagePreviewScreen` 3-tier selection and pill label.
- **Review & Gate:** `bug-hunt` on `ImageMetadataStripper`, `ImageCompressor`, `MIGRATION_36_37`; `./gradlew :app:testFirebaseDebugUnitTest assembleFirebaseDebug` + `./gradlew test`.

---

## Phase 4 — Cloud Function Region Alignment & Storage Bucket Audit

**Goal:** Eliminate unnecessary cross-Atlantic latency on push notifications and verify where media blobs are physically stored.

### Step 4.1 — Co-locate Firestore push triggers in `europe-west1`
- **`functions/index.js`:**
  - Add `region: "europe-west1"` to Firestore document triggers `sendPushNotification`, `sendReactionPushNotification`, and `sendCallPushNotification` (matching `syncPresenceToFirestore`).
  - **Do NOT change region on `onCall` functions (`claimPreKeyBundle`, `getTurnCredentials`)** yet — existing installed APKs call `FirebaseFunctions.getInstance()` (default `us-central1`), so moving callable functions without a coordinated client release would break older installs.
  - Inside `sendPushNotification`, parallelize the independent `chatSnap` and `senderSnap` reads via `Promise.all` (cutting one sequential Firestore read from every push).
- **Tests:** Run `cd functions && npm test` and `node --check functions/index.js`.

### Step 4.2 — Safe deploy & Storage bucket region check (human/owner step)
- Deploy functions (`firebase deploy --only functions`) and confirm via `firebase functions:list` that the old `us-central1` Firestore triggers were removed (no duplicate push triggers).
- Check the Firebase Storage bucket location in Firebase Console (Storage → Files / Bucket details, or `gcloud storage buckets describe gs://<bucket>`):
  - If already in Europe (`europe-west1` / `eur3`), no action needed.
  - If in `us-*`, record the finding before deciding whether a future bucket migration is worthwhile (migrating an active bucket is non-trivial because stored `mediaUrl`s embed the bucket name).

---

## Cross-Cutting Housekeeping & On-Device Verification

- Update `docs/FEATURE-MAP.md` for every added/renamed file (`MediaUploadLimiter.kt`, `MediaDownloadState.kt`, `ImageQuality.kt`, `ImageMetadataStripper.kt`).
- Append user-visible changes under the top `## [UNRELEASED]` header in `CHANGELOG.md`.
- Record hardware checks in `docs/BACKLOG.md` § *Pending on-device verification*:
  1. Two phones on mobile data (weak LTE/throttled), release build (1:1 E2EE): measure send → recipient visible latency for `Standard`, `High`, and `Original` (with `Include Photo Metadata` OFF and ON) and confirm `Original` file size matches the camera file (not 10–18 MB) and strips GPS/camera EXIF when OFF.
  2. Recipient with `Auto-download Media = WiFi only` on mobile data: confirm blurred inline preview + Download button with file size appears (no fake spinner), tapping downloads with determinate progress ring, and airplane-mode interruption shows Retry and resumes from partial bytes on reconnect.
  3. Recipient with `Auto-download Media = Always` and app backgrounded: send photo, wait 10–15 s, tap notification → confirm no 30 s frozen-socket hang.
  4. Send a 5-photo batch on mobile data: confirm photos arrive smoothly one/two at a time instead of stalling together.
  5. Confirm `sendPushNotification` fires once (no duplicates) after moving to `europe-west1`.

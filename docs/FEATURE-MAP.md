<!-- last-verified: 2026-11-25 -->

# Feature → File Map

For each cross-cutting feature, the files that implement it across all layers. Lookup table only — for the *why* behind a pattern, see [PATTERNS.md](PATTERNS.md); for product description, see [SPEC.md](SPEC.md).

> **Maintenance.** When you add, move, rename, or delete a file in `app/src/main/java/`, check whether it's listed below and update if so. Refresh `last-verified` quarterly. Stale entries are worse than missing ones — prune aggressively.

Only features that span **4+ packages** are listed here. Single-screen features (Settings sections, Starred, Archived, Profile setup, etc.) are obvious from the package layout in [ARCHITECTURE.md §12](ARCHITECTURE.md).

---

## Voice and Video Call (1-on-1, WebRTC)

Real-time call via WebRTC, signalled through Firestore, woken by a high-priority FCM push. A voice call is a call with both cameras off. A call between two apps with video sets up one video line, and each side switches its own camera onto it from the call screen.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/data/call/CallService.kt` | Foreground service — Android side of a call: foreground type and notifications, the permissions, the audio session (router + proximity lock), one `CallSession` at a time; all on the main thread; stops with the latest start id; a Decline that names a call no session holds declines it directly |
| `app/src/main/java/com/firestream/chat/data/call/CallSession.kt` | One call, without Android or WebRTC: its states, ring and timers, the status of the call document, the end-of-call writes, the call's kind, the other side's camera and microphone, the chat lookup for the dock |
| `app/src/main/java/com/firestream/chat/data/call/CallHost.kt` | What a `CallSession` needs from Android; `CallService` implements it |
| `app/src/main/java/com/firestream/chat/data/call/CallLocalMedia.kt` | One call's microphone, camera and connections as the session sees them |
| `app/src/main/java/com/firestream/chat/data/call/WebRtcCallLocalMedia.kt` | `CallLocalMedia` over WebRTC: the factory, the tracks, one `PeerSession` per remote person, the tracks given to `CallVideoSinks`; camera calls and the release of a finished call run on one worker, and every callback comes back to the main thread |
| `app/src/main/java/com/firestream/chat/data/call/CameraSwitch.kt` | Pure — whether the own camera runs: the user's switch, the `CAMERA` permission, the video line, the screens, a refused foreground type, the preview of a ring |
| `app/src/main/java/com/firestream/chat/data/call/PeerSession.kt` | One `PeerConnection` to one remote person — offer/answer, the video line and whether both sides agreed to it, ICE candidates held until the remote description is set, duplicate filter, events through a channel |
| `app/src/main/java/com/firestream/chat/data/call/PeerSignaling.kt` | What a session needs for one pair, and `OneToOneSignaling` over the call document |
| `app/src/main/java/com/firestream/chat/data/call/IcePath.kt` | Pure — direct or relayed, from the selected candidate pair, and the server behind this side's relay candidate; logged on connect |
| `app/src/main/java/com/firestream/chat/data/call/IceServerProvider.kt` | `@Singleton` — the STUN and relay servers a connection is built with. Keeps a fetched set for twelve hours, waits at most three seconds, answers with STUN only on a failure or a timeout |
| `app/src/main/java/com/firestream/chat/data/remote/source/IceServerSource.kt` | Where the relay's servers and login come from |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirebaseIceServerSource.kt` | Calls the `getTurnCredentials` function and reads its answer |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseIceServerSource.kt` | No relay on this backend — returns nothing |
| `app/src/main/java/com/firestream/chat/domain/model/IceServerData.kt` | One entry of a connection's server list: URLs and an optional login, which `toString` leaves out |
| `app/src/main/java/com/firestream/chat/data/call/LocalCamera.kt` | The call's own camera — front first, 1280×720 at 30 fps, start, stop, flip, and the release order |
| `app/src/main/java/com/firestream/chat/data/call/CallVideoSinks.kt` | `@Singleton` — hands a screen one video `View` per participant, keeps it on that participant's track, reports first frames |
| `app/src/main/java/com/firestream/chat/data/call/CallMediaPublisher.kt` | Writes the own camera and microphone state to the call document — only once the call is connected and both sides agreed on the video line |
| `app/src/main/java/com/firestream/chat/data/call/CallStateHolder.kt` | `@Singleton` — bridges service ↔ UI via `StateFlow`s of `CallState`, `CallUiControls` and the `CallParticipant`s. Also holds the call's chat, the `CallSurface`s on screen, and `onScreen`. The placing of an outgoing call: `prepareOutgoingCall` before the permission prompt, then `startPlacing`, `placingCreated`, `takeOverPlacing`, `failPlacing`, `cancelPlacing`, each keyed by the placing's id (compare-and-set, so the setup and the service never both win) |
| `app/src/main/java/com/firestream/chat/domain/model/CallState.kt` | Call states, `Placing` included, `CallState.Live`, `isOngoing` (the one "am I in a call" rule), `dockable`, `CallUiControls`, `CallParticipant`, `CallSurface` |
| `app/src/main/java/com/firestream/chat/domain/model/CallLogEntry.kt` | Call-log row with the call's kind; `CallLogType.of` — the one rule for how a call reads (outgoing, no answer, incoming, missed, declined), used by the Calls tab and `MessageBubble`'s call row |
| `app/src/main/java/com/firestream/chat/data/call/CallAudioRoutePolicy.kt` | Pure policy — which route wins, and `AudioDeviceInfo.TYPE_*` → `CallAudioRoute` |
| `app/src/main/java/com/firestream/chat/data/call/CallAudioRouter.kt` | `AudioManager.setCommunicationDevice()` wrapper — device callbacks, live `RouteState` |
| `app/src/main/java/com/firestream/chat/data/call/ProximityLock.kt` | Proximity wake lock — held only while the playing route is the earpiece and no video shows |
| `app/src/main/java/com/firestream/chat/data/call/CallNotificationManager.kt` | Ongoing-call + incoming-call notifications, titled for the call's kind; the incoming channel rings until answered (`FLAG_INSISTENT`); the fallback ring, which opens the call screen when a push may not start the service, and whose Decline names its call |
| `app/src/main/java/com/firestream/chat/data/call/FullScreenIntentAccess.kt` | The special access *Full screen notifications* (Android 14 and later): whether the app holds it, and the intent for its page in the system settings. Calls and timer alarms both depend on it |
| `app/src/main/java/com/firestream/chat/domain/util/FullScreenAccessPrompt.kt` | `shouldPromptForFullScreenAccess` — the rule for when the app asks for that access |
| `app/src/main/java/com/firestream/chat/ui/main/FullScreenAccessViewModel.kt` | The prompt's state: the access, read again on every resume, and the remembered *Not now* |
| `app/src/main/java/com/firestream/chat/ui/main/FullScreenAccessPrompt.kt` | The card above `MainScreen`'s bottom bar that asks for the access |
| `app/src/main/java/com/firestream/chat/ui/settings/SettingsScreen.kt` | Notifications → *Full-screen call alerts* (`FullScreenAlertsRow`), hidden below Android 14 |
| `app/src/main/java/com/firestream/chat/data/call/WebRtcPeerConnectionFactory.kt` | WebRTC factory with its own audio module, the call's EGL context and video codecs. `createPeerConnection` takes the ICE servers |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreCallSource.kt` | Signalling — `calls/{callId}` doc (status, offer, answer, `video`, `media.<uid>`) + ICE subcollections; creates a call in a transaction, which fails offline instead of ringing later |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseCallSignalingSource.kt` | No calls on the PocketBase backend: every call fails with `UnsupportedOperationException`, and `BuildConfig.SUPPORTS_CALLS` hides the call buttons |
| `app/src/testPocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseCallSignalingSourceTest.kt` | A call placed on PocketBase fails instead of crashing |
| `app/src/main/java/com/firestream/chat/data/repository/CallRepositoryImpl.kt` | Domain wrapper around the call source; lets cancellation through (`cancellableResultOf`). `createCall` reads the callee's `callVideoLine` and has the relay's servers fetched before it rings. `prepareCall` starts that fetch early |
| `app/src/main/java/com/firestream/chat/data/repository/AuthRepositoryImpl.kt` | `announceCallVideoLine()` — writes `callVideoLine: true` to the own user document at app start (`FireStreamApp`) and when an existing user signs in |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirebaseAuthSource.kt` | Writes and reads `users/{uid}.callVideoLine`; a new user document carries it from its creation |
| `app/src/main/java/com/firestream/chat/ui/call/CallActivity.kt` | Separate Android Activity (lock-screen support) — *not* a NavHost route. Owns the launch decision, the microphone and camera requests, the lock state, picture-in-picture, docking the call over its chat, and `outgoingIntent` / `stageIntent`. Reports itself as `CallSurface.STAGE` |
| `app/src/main/java/com/firestream/chat/ui/call/CallLaunch.kt` | What an intent that opens `CallActivity` asks for — place, answer, show, or close (a Recents relaunch); a ring from the fallback notification; `PermissionAction`, what waits on the permission prompt; `closesUnseen`, which closes a screen whose call ended while it was not shown |
| `app/src/main/java/com/firestream/chat/ui/call/CallScreen.kt` | The stateful `CallScreen`, and the stateless `CallStage` with its scenes: placing and ring, connected, ended, picture-in-picture. Video tiles come in through the `videoTile` slot. A swipe up minimises |
| `app/src/main/java/com/firestream/chat/ui/call/DockedCallCard.kt` | The call docked over its chat: the stateful `DockedCall(chatId)` that `ChatScreen` hosts, the stateless card and strip, and `docksIn`, the rule for where it shows. Reports itself as `CallSurface.DOCK` |
| `app/src/main/java/com/firestream/chat/ui/call/CallStageTiles.kt` | The stage's colours, avatar, glow and name block, the floating self tile and its corner arithmetic (`SelfTileCorners`) |
| `app/src/main/java/com/firestream/chat/ui/call/CallStageControls.kt` | The dock, the top bar and the answer row of an incoming ring |
| `app/src/main/java/com/firestream/chat/ui/call/CallViewModel.kt` | UI state from `CallStateHolder`, control intents, video views from `CallVideoSinks`; outgoing-call setup on the application scope, bounded at every step, ended instead if the screen closed or Cancel was pressed; a created call that no service holds is ended and recorded in the chat; the action waiting on the permission prompt |
| `app/src/main/java/com/firestream/chat/ui/call/CallControlButton.kt` | The round control button and `CallControlColors` |
| `app/src/main/java/com/firestream/chat/ui/call/CallAudioRouteSheet.kt` | Route button + `ModalBottomSheet` of available routes; shared icon/label mapping |
| `app/src/main/java/com/firestream/chat/ui/calls/CallsScreen.kt` | Call-log tab in MainScreen pager |
| `app/src/main/java/com/firestream/chat/ui/calls/CallsViewModel.kt` | Call-log derived from message store |
| `functions/index.js` | `sendCallPushNotification` Cloud Function (`europe-west1`) — high-priority FCM on `calls/{id}` create, kept by FCM for 30 s, with the call's kind; `sendPushNotification` (`europe-west1`) counts a call message as unread only when it was missed. `getTurnCredentials` — callable (default region), hands a signed-in user the relay's servers and a one-day login |
| `functions/callPush.js` | What the call pushes decide: a missed call, the unread updates, the call push's Android options (tested by `functions/test/callPush.test.js`, `npm test`) |
| `app/src/main/java/com/firestream/chat/data/remote/fcm/FCMService.kt` | `incoming_call` push → `CallService.startIncoming` with the call's kind, or the fallback ring when Android refuses the start; a call-message push notifies only a missed call (`callPushNotificationText`) |
| `firestore.rules` | `calls/{callId}`: only the caller and the callee read and write it; the status only moves forward; each side writes its own SDP, its own ICE candidate list and its own entry under `media`; `video` is set at creation and never changes |
| `firestore-rules-tests/calls.test.js` | Every call write the app makes passes the rules, and the abuses fail (Firestore emulator; `npm test` in that folder) |
| `app/src/test/java/com/firestream/chat/data/call/CallSessionTest.kt` | A call's transitions on fakes of `CallHost` and `CallLocalMedia`: which side offers and with what, the clock, the timeouts, how each end is recorded, late events after the end; a call started as video, the video line offered only with the capability, the camera switch, the other side's `media`, the end of a call while the camera runs |
| `app/src/test/java/com/firestream/chat/data/call/CameraSwitchTest.kt` | The camera rule: on only with the permission and a video line, a refused foreground type, paused off screen, a failed camera, the preview offered once |
| `app/src/test/java/com/firestream/chat/data/call/IceServerProviderTest.kt` | A kept set, expiry, the three-second wait, a late answer kept, a failure and the minute after it, one fetch for two callers |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirebaseIceServerSourceTest.kt` | The function's answer read: a list, a single entry, URLs that are not STUN or TURN, other shapes |
| `app/src/test/java/com/firestream/chat/data/call/CallStateHolderTest.kt` | State-flow transitions, fresh controls per call, mute toggles racing route updates, the placing transitions by placing id, the service racing a Cancel for a placing, participants, the call's chat, and the visibility rule: stage to card without a pause, off screen after a second with neither |
| `app/src/test/java/com/firestream/chat/data/call/CallNotificationManagerTest.kt` | The titles for the call's kind; the incoming channel rings and vibrates on the ringtone stream, insistently, and alerts once; the old silent channel is removed; the fallback ring times out with the ring, opens the call screen to ring, names the kind, and declines the call it names (Robolectric) |
| `app/src/test/java/com/firestream/chat/data/call/FullScreenIntentAccessTest.kt` | The access below and from Android 14, the settings intent, the fallback page (Robolectric) |
| `app/src/test/java/com/firestream/chat/domain/util/FullScreenAccessPromptTest.kt` | The prompt rule as a table of API level, access and *Not now* |
| `app/src/test/java/com/firestream/chat/ui/main/FullScreenAccessViewModelTest.kt` | The prompt shown, gone after *Not now*, gone with the access on, and following a resume |
| `app/src/test/java/com/firestream/chat/ui/main/FullScreenAccessPromptUiTest.kt` | The card's text and its two buttons (Robolectric) |
| `app/src/test/java/com/firestream/chat/ui/settings/FullScreenAlertsRowUiTest.kt` | The settings row's *On* and *Off* and its tap (Robolectric) |
| `app/src/test/java/com/firestream/chat/data/call/CallServiceStartIntentTest.kt` | The start intents carry the call's kind and the video line apart |
| `app/src/test/java/com/firestream/chat/domain/model/CallStateTest.kt` | `isOngoing` per state |
| `app/src/test/java/com/firestream/chat/data/call/PeerSessionTest.kt` | Offer and answer flow, the offer with and without a video line, an app without video on either side, `setCamera`, held and duplicate candidates, events, failures, `close()` twice (MockK `PeerConnection`, fake `PeerSignaling`) |
| `app/src/test/java/com/firestream/chat/data/call/CallMediaPublisherTest.kt` | No write without an agreed video line or before connect, every change written in order, the end of a call and the next one |
| `app/src/test/java/com/firestream/chat/data/repository/CallRepositoryImplTest.kt` | `createCall`: the callee's `callVideoLine` read true, missing, failed and too slow, and read before the call document exists. The relay's servers fetched before it too, side by side with that read. A cancelled caller stops instead of getting a failure. An end is written as its wire name |
| `app/src/test/java/com/firestream/chat/data/repository/AuthRepositoryImplCallVideoLineTest.kt` | The announcement at the sign-in of an existing user, none for a new one, signed out, a failed write |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirebaseAuthSourceTest.kt` | `callVideoLine` written as an update and with a new user document, and read as false unless stored `true` |
| `app/src/test/java/com/firestream/chat/data/call/LocalCameraTest.kt` | Which camera opens, start/stop/flip, failures, the release order (MockK capturer) |
| `app/src/test/java/com/firestream/chat/data/call/CallVideoSinksTest.kt` | Bind and rebind of views, first frames, mirroring, a late EGL context, sinks off before anything is disposed (MockK views and tracks) |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirestoreCallSourceTest.kt` | A call is created in a transaction that only writes; the call document's `video` and `media` fields, written and read |
| `app/src/test/java/com/firestream/chat/data/call/OneToOneSignalingTest.kt` | Caller/callee → candidate subcollection, answer written with the status, the offer handed over by the session |
| `app/src/test/java/com/firestream/chat/data/call/IcePathTest.kt` | Direct, relayed and unknown pairs, and the relay's server named only for this side's relay candidate |
| `app/src/test/java/com/firestream/chat/domain/model/CallLogTypeTest.kt` | The call-log rule — a received call that never connected is missed, a declined call is declined on both sides |
| `app/src/test/java/com/firestream/chat/ui/call/CallLaunchTest.kt` | Recents never places, answers or rings a call again; a call screen closes when its call ends unseen |
| `app/src/test/java/com/firestream/chat/ui/call/CallScreenAnswerUiTest.kt` | Every answer button goes to the host's permission check, not straight to the service |
| `app/src/test/java/com/firestream/chat/ui/call/CallViewModelTest.kt` | Outgoing setup — handed to the service once, with the call's kind and the video line `createCall` found; ended if the screen closed or Cancel was pressed, every timeout, a late create ended and recorded, a cancelled call's late create leaves the next call alone, a failure leaves a call that rang meanwhile alone (Robolectric) |
| `app/src/test/java/com/firestream/chat/ui/call/CallScreenPlacingUiTest.kt` | A call being placed shows the callee and *Calling…*; hanging up ends it without the service |
| `app/src/test/java/com/firestream/chat/ui/chat/CallMessageBubbleUiTest.kt` | The call row's label in a chat |
| `app/src/test/java/com/firestream/chat/data/remote/fcm/CallPushNotificationTextTest.kt` | Only a missed call notifies; a push without the duration says "Call" |
| `app/src/test/java/com/firestream/chat/ui/calls/CallsScreenUiTest.kt` | The Calls tab's labels match the chat's, in the row and the details sheet (Robolectric) |
| `app/src/test/java/com/firestream/chat/data/call/CallAudioRoutePolicyTest.kt` | Route-resolution table + device-type mapping |
| `app/src/test/java/com/firestream/chat/data/call/CallAudioRouterTest.kt` | Which device is selected, pick clearing, start/stop idempotency (MockK, no Robolectric) |
| `app/src/test/java/com/firestream/chat/data/call/ProximityLockTest.kt` | Acquire/release per route, re-acquire after a timed-out lock, shutdown latch |
| `app/src/test/java/com/firestream/chat/ui/call/CallAudioRouteUiTest.kt` | Route button branch (≤2 toggles, 3 opens the sheet) + sheet rows |
| `app/src/test/java/com/firestream/chat/ui/call/CallStageUiTest.kt` | The stage from plain state: the camera button's states, avatar or tile, the voice call, the answer rows, the dock hiding only while video shows, the swipe up, a call being placed, the small window |
| `app/src/test/java/com/firestream/chat/ui/call/DockedCallCardUiTest.kt` | The docked call from plain state: which size a call rests in, what the strip and the card show, the tap and the drags, *Call ended* |
| `app/src/test/java/com/firestream/chat/ui/call/DockedCallRuleTest.kt` | `docksIn`: only the call's own chat, not while the stage shows, not an incoming ring |
| `app/src/test/java/com/firestream/chat/ui/call/CallKindLabelsTest.kt` | What the call log and the call bubble say for a video call, the self tile's corners, whether any video shows |
| `app/src/test/java/com/firestream/chat/ui/calls/CallsViewModelTest.kt` | Call-log derivation; names that arrive after the log, and profile names that outlive a contacts reload |

**Entry point:** the phone or camera icon in `ChatScreen.kt`, a call-log row or a call bubble → `CallActivity.outgoingIntent` (`ACTION_OUTGOING`) → `CallStateHolder.prepareOutgoingCall()` → the permission prompt → `CallViewModel.placeCall()` → `CallStateHolder.startPlacing()` → `CallRepository.createCall()` → `CallService.startOutgoing()` → `CallSession.startOutgoing()`. Incoming: the `incoming_call` push → `FCMService.handleIncomingCall` → `CallService.startIncoming()` → `CallSession.startIncoming()`.

---

## Voice Dictation (composer)

System `SpeechRecognizer` powering the composer mic button. Language picker in Settings.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/data/util/SpeechRecognizerManager.kt` | Wraps `SpeechRecognizer` — emits `DictationEvent` flow + handles offline-pack errors |
| `app/src/main/java/com/firestream/chat/data/local/PreferencesDataStore.kt` | `dictationLanguageFlow` — `de` / `en` |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatDictationManager.kt` | Slice owner — drives `ChatUiState.dictation` |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatDictationState.kt` | Slice definition |
| `app/src/main/java/com/firestream/chat/ui/chat/DictationControlBar.kt` | Composer overlay — record/cancel, audio-level meter |
| `app/src/main/java/com/firestream/chat/ui/chat/TypingRow.kt` | Typing+dictation status row |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatViewModel.kt` | Wires the manager + listens to `commits` SharedFlow |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatScreen.kt` | Composer mic button + state observation |
| `app/src/main/java/com/firestream/chat/ui/settings/SettingsScreen.kt` | Language picker (Settings → Chat) |
| `app/src/main/res/values/strings.xml` | Dictation strings (`dictation_unavailable`, `dictation_in_call`, …) |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatDictationManagerTest.kt` | Manager state-machine tests |

**Entry point:** mic icon in `ChatScreen.kt` composer → `ChatDictationManager.start()`.

---

## Image / Media Pipeline

Local-first image send: compress → store locally → display immediately → upload with progress → backfill on first launch.

Editing sits *before* that pipeline and leaves it untouched: each editor screen rasterizes its layer into a new JPEG in `cacheDir/edits/` and `PendingMedia` points at the newest one, so `sendMediaMessage` receives a different URI and is otherwise unaware editing exists (`docs/plans/image-editor.md` §2.1).

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/model/ImageQuality.kt` | 3-tier image send quality enum (`STANDARD`, `HIGH`, `ORIGINAL`) + `isHdBadge` helper, shared across DataStore, Settings, preview/editor, repository, and compressor |
| `app/src/main/java/com/firestream/chat/data/util/ImageCompressor.kt` | 3-tier `ImageDecoder`-based compress (`STANDARD` 1600px q80, `HIGH` 4096px q90, `ORIGINAL` lossless strip or verbatim copy) + 64 px inline WebP preview |
| `app/src/main/java/com/firestream/chat/data/util/ImageMetadataStripper.kt` | Pure-JVM lossless metadata stripper for JPEG (keeps ICC/APP0/scan bytes + minimal Orientation APP1) and PNG (keeps critical + color chunks, drops `eXIf`/`tEXt`/`zTXt`/`iTXt`/`tIME`) |
| `app/src/main/java/com/firestream/chat/domain/util/ImageEditGeometry.kt` | `RasterOp` + `Stroke`/`StrokePoint`/`StrokeTool` + the pure dimension arithmetic (ceiling, crop rects, resize, size estimates) — no Android, so both the editor screens and the rasterizer depend on it |
| `app/src/main/java/com/firestream/chat/domain/util/StrokeGeometry.kt` | The draw screen's arithmetic — stroke width against the long edge, the smoothed path via `PathSink`, the blur/painted layer split, mosaic block size. The one copy, because Compose and `android.graphics` both render strokes and must not disagree |
| `app/src/main/java/com/firestream/chat/data/util/ImageEditRasterizer.kt` | The platform half: `ImageDecoder` decode, JPEG encode, stroke flattening, the pixelate mosaic, limiter permit, `cacheDir/edits/` lifecycle and byte budget |
| `app/src/main/java/com/firestream/chat/data/util/MediaFileManager.kt` | `Android/media/com.firestream.chat/{chatId}/{messageId}.{ext}` storage + gallery export; resumable `.enc.part` HTTP Range downloads + single-pass MediaStore decrypt; `downloadStates` progress/failure tracking + atomic `saveLocalThumbnailBytes`; `downloadFor` routes a DOCUMENT to `DocumentFiles` instead of MediaStore |
| `app/src/main/java/com/firestream/chat/domain/model/MediaDownloadState.kt` | Sealed download UI state (`Downloading(progress)` / `Failed(message)`) keyed by `messageId`, shared across `MediaFileManager`, `MessageRepository`, `ChatViewModel`, and `MessageBubble` |
| `app/src/main/java/com/firestream/chat/data/util/MediaUploadLimiter.kt` | `@Singleton` process-wide `Semaphore(2)` capping concurrent outbound Storage uploads in `OutboxSender` so multi-photo batches do not starve weak cellular uplinks |
| `app/src/main/java/com/firestream/chat/data/util/DocumentFiles.kt` | Documents' home, `filesDir/documents/<id>.<ext>` — the extension rule (name → type → URL → `bin`), a picked uri's name and size, the sent copy's move out of the outbox |
| `app/src/main/java/com/firestream/chat/data/worker/MediaBackfillWorker.kt` | WorkManager job — daily (24h) periodic backfill, respects `AutoDownloadOption` + WiFi; also the one-time run a failed download queues |
| `app/src/main/java/com/firestream/chat/data/worker/MediaBackfillScheduler.kt` | `retryDownloads` — the failed-download retry (`media-download-retry`, KEEP, network constraint from the preference); the periodic run is scheduled in `FireStreamApp`, the manual one in `SettingsViewModel` |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirebaseStorageSource.kt` | Upload with `addOnProgressListener` → `uploadProgress` flow |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | `sendMediaMessage` (limit guard, optimistic row, block check), `downloadFor` (in-flight dedup map), per-chat scan; a failed auto-download or scan row hands off to `MediaBackfillScheduler.retryDownloads` |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxSender.kt` | The pipeline behind every retryable send — compress / transcode → thumbnail → upload (owns `uploadProgress`) → encrypt once → write → SENT, persisting each step with a column update and skipping any step the row already records |
| `app/src/main/java/com/firestream/chat/data/outbox/SendClock.kt` | Send timestamps, strictly increasing within the process (`max(now, last + 1)`), so a multi-photo batch keeps a fixed order and the newer-only chat preview (`ChatDao.updateLastMessage`, `ChatDao.upsertRemote`, `FirestoreMessageSource.writeBackChatPreview`) has no ties within it — tests `MessageRepositorySendClockTest`, `ChatDaoLastMessageTest` |
| `app/src/main/java/com/firestream/chat/ui/chat/MessageBubble.kt` | IMAGE/VIDEO branches — aspect ratio from `mediaWidth/mediaHeight`, prefers `localUri`, honest `MediaDownloadOverlay` (`Download` + size / determinate progress / `Tap to retry`), blurred `localThumbUri` inline preview underneath |
| `app/src/main/java/com/firestream/chat/ui/chat/ImagePreviewScreen.kt` | Pager over the picked batch — per-item caption, thumbnail strip, remove-before-send, editor rail; a page's pinch-zoom plus the crop-shape pill are the crop that is sent (`PendingCrop`), flattened on Send and before Draw/Overlay open, transferred into Adjust's crop tool |
| `app/src/main/java/com/firestream/chat/ui/chat/PendingMedia.kt` | The queued-but-unsent item (original uri + mime + caption + per-item `imageQuality` + edit cursor) and its rotation-safe `Saver` |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/ImageEditToolbar.kt` | The overlay rail — quality pill (`HD` / `ORIG`), adjust/overlay/draw entry points, download, and the undo/redo/original history pill |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/HdQualitySheet.kt` | Per-image 3-tier (`Standard` / `High` / `Original`) quality sheet with estimated output sizes |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/ImageFitMapper.kt` | Pure screen ↔ normalized ↔ bitmap-pixel mapping under `ContentScale.Fit`, shared by every overlay tool |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/AdjustImageScreen.kt` | The adjust overlay — rotate / flip / straighten / crop / resize, with `AdjustCallbacks` to stay under the param ceiling |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/AdjustStack.kt` | The adjust screen's op stack + cursor, the collapse rule for slider-driven ops, and its rotation-safe saver |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/CropGeometry.kt` | Pure crop-frame arithmetic — aspect presets across two spaces, corner drags, clamping, handle hit-testing |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/DrawImageScreen.kt` | The draw overlay — pen / highlighter / blur, colour strip, width slider, layer eye, live capture; `DrawCallbacks` keeps it under the param ceiling |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/DrawStack.kt` | The draw screen's stroke list + cursor (one stroke per undo) and its rotation-safe, point-quantising saver |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/ImageEditServices.kt` | The editor's ViewModel-supplied capabilities in one `@Immutable` bundle — keeps every screen under the ~15-param ceiling |
| `app/src/main/java/com/firestream/chat/domain/util/OverlayGeometry.kt` | The overlay screen's arithmetic — base size, handle positions, hit tests, drag→scale/rotation, the 15° snap and its wider cardinal pull. The one copy, for the same reason `StrokeGeometry` is |
| `app/src/main/java/com/firestream/chat/domain/util/StickerPack.kt` | The bundled pack as flat coloured parts in a `0..1` box — no assets to decode, so both renderers build each sticker from the same description |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/OverlayImageScreen.kt` | The overlay editor — emoji / stickers / text / shapes, the picker with four tabs, the layer eye; `OverlayCallbacks` keeps it under the param ceiling |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/OverlayCanvas.kt` | The photo, the placed objects, the dashed selection frame and the two handles, plus the one gesture that selects, moves, scales and rotates |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/OverlayPainter.kt` | The Compose half of drawing an overlay — the twin of the rasterizer's `android.graphics` half, sharing every number with it |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/OverlayStack.kt` | The overlay screen's history — whole-state snapshots (so delete is undoable) with a cursor, and its rotation-safe saver |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/EditorChrome.kt` | The shell every editor screen wears — top bar, tool button, failure banner, flatten scrim, and the colour strip shared by draw, text and shapes |
| `app/src/main/java/com/firestream/chat/ui/chat/ZoomableBox.kt` | Shared pinch-zoom/pan surface with hoistable `ZoomableState` and an optional content-size clamp; `detectZoomAndPan` splits zoom/pan from an enclosing pager's swipe |
| `app/src/main/java/com/firestream/chat/ui/chat/ZoomCropSurface.kt` | `ZoomableBox` whose zoom means a crop: keeps a host-owned `PendingCrop` in step with the gestures (restore once; a resize or a new shape carries the zoom into the box without writing it back; gestures write back) and draws the chosen shape's frame over the photo |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/PendingCrop.kt` | The crop a fullscreen photo would get — zoom viewport + crop-shape preset + decoded size — with its frame arithmetic and saver; carried from the viewer into the preview on Edit |
| `app/src/main/java/com/firestream/chat/ui/chat/imageedit/ViewportGeometry.kt` | Pure arithmetic between a zoom surface's `(scale, offset)` and the normalized frame of the photo it shows — the crop a zoomed preview page sends, the pan clamp, the restore after a rotation, and the zoom kept when the keyboard resizes the box |
| `app/src/main/java/com/firestream/chat/ui/chat/FullscreenImageViewer.kt` | Tap-to-open viewer + `FullscreenImagePager` (swipeable gallery, zoom/pan via `ZoomCropSurface`, pans clamped to the decoded photo, crop-shape pill bottom-left; a crop per page, where a page that isn't current keeps only its decoded size; Edit hands the current page's pending crop to `ChatViewModel.editFromViewer`) |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatMediaGallery.kt` | `chatImageGallery()` — chat messages → gallery pages for the in-chat swipeable viewer |
| `app/src/main/java/com/firestream/chat/ui/search/SearchResults.kt` | Per-type search-result rendering, shared by in-chat and global search — the media grid the three-dot "Shared Media" item lands in |
| `app/src/main/java/com/firestream/chat/ui/search/SearchFilterBar.kt` | Search prefilter chips, date-range picker, active-filter summary — shared by both scopes |
| `app/src/main/java/com/firestream/chat/ui/components/SharedMediaTile.kt` | Shared grid-tile composable used by both the search media grid and `ProfileScreen` |
| `app/src/main/java/com/firestream/chat/ui/components/ScaledImageDecoder.kt` | Coil decoder via Android `ImageDecoder` — avoids the `BitmapFactory` subsample-to-black bug on large old images |
| `app/src/main/java/com/firestream/chat/ui/profile/ProfileScreen.kt` | Profile / chat-detail screen — its Shared Media section reuses `SharedMediaTile` |
| `app/src/test/java/com/firestream/chat/data/util/MediaFileManagerTest.kt` | Local file path semantics, Range resume, and `downloadStates` / `saveLocalThumbnailBytes` |
| `app/src/test/java/com/firestream/chat/data/util/ImageCompressorTest.kt` | 3-tier image compression (`STANDARD`/`HIGH`/`ORIGINAL` + metadata stripping/fallback) and inline 64 px / <= 3 KiB WebP preview generation |
| `app/src/test/java/com/firestream/chat/data/util/ImageMetadataStripperTest.kt` | Pure-JVM lossless JPEG/PNG metadata stripping, EXIF orientation preservation, ICC/scan integrity, and unsupported/malformed fallback |
| `app/src/test/java/com/firestream/chat/data/local/PreferencesDataStoreImageQualityTest.kt` | Legacy `send_images_full_quality` migration to `ImageQuality` and `includePhotoMetadataFlow` default |
| `app/src/test/java/com/firestream/chat/ui/settings/SettingsImageQualityUiTest.kt` | Robolectric UI tests for Settings 3-tier Image Quality picker and Include Photo Metadata toggle |
| `app/src/test/java/com/firestream/chat/ui/chat/MessageBubbleDownloadStateUiTest.kt` | Robolectric UI tests for idle Download pill, determinate/indeterminate progress, Retry state, and blurred inline preview |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryLocalUriTest.kt` | `localUri` Room round-trip |
| `app/src/test/java/com/firestream/chat/ui/chat/ImagePreviewScreenMultiTest.kt` | Batch preview — per-item captions, removal, send-all |
| `app/src/test/java/com/firestream/chat/ui/chat/PendingMediaTest.kt` | Edit-cursor derivation and the saver's fixed-field history encoding |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryHdPrecedenceTest.kt` | Per-item `imageQuality` beats the global preference; null falls through to it; persists `outboxImageQuality`/`outboxIncludeMetadata` |
| `app/src/test/java/com/firestream/chat/domain/util/ImageEditGeometryTest.kt` | JVM dimension arithmetic — ceiling, quarter turns, crop rects, resize, op composition, size estimates |
| `app/src/test/java/com/firestream/chat/data/util/ImageEditRasterizerTest.kt` | Robolectric bitmap round-trips, edit-cache discard/sweep, size estimates |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/ImageFitMapperTest.kt` | Fit-rect mapping round-trips, letterbox and pillarbox |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/ViewportGeometryTest.kt` | Zoom ⇄ frame arithmetic on the JVM — the visible crop at each zoom and pan, the clamp on both axes, the frame's place on screen, the restore round-trip into a box of the same and another shape, and the zoom kept when the keyboard shortens the box |
| `app/src/test/java/com/firestream/chat/ui/chat/ZoomCropSurfaceTest.kt` | When the zoom is worked out again and what that writes — a new shape with the keyboard up fits above it, the keyboard closing puts the user's zoom back, and only a gesture writes the crop, even when a host hands over another photo's crop or the viewer's pager resets a page |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/PendingCropTest.kt` | The pending crop on the JVM — a shape cut from the zoomed viewport, Original and an unsized photo, the pill's cycle, the saver |
| `app/src/test/java/com/firestream/chat/ui/chat/FullscreenImagePagerCropTest.kt` | The crop each gallery page hands Edit — through Coil on two real JPEGs: a shape picked on a page just swiped to is cut from that photo, and a swipe starts a page over at Free and 1x without carrying another page's shape |
| `app/src/test/java/com/firestream/chat/ui/chat/ImagePreviewScreenZoomTest.kt` | A zoom and the crop-shape pill are the crop that is sent — through Coil on a real JPEG: the flatten on Send and before Draw opens, the transfer into Adjust, a crop arriving from the viewer, the failure line, and the frame surviving a recreation |
| `app/src/test/java/com/firestream/chat/ui/chat/ImagePreviewScreenHistoryTest.kt` | Undo/redo/original⇄edited through the screen, and the vanished-step fallback |
| `app/src/test/java/com/firestream/chat/ui/chat/ImagePreviewScreenAdjustTest.kt` | The adjust → `landEdit` → `discard` join: what lands, what is orphaned, and which steps are named live |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/AdjustImageScreenTest.kt` | What the adjust screen hands back — the ops, the skipped no-op flatten, the history controls |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/AdjustStackTest.kt` | Undo/redo cursor, the collapse rule, `previewOps`, and the saver round-trip |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/CropGeometryTest.kt` | Crop drags on the JVM — past the opposite corner, past the photo's edge, and under an aspect lock |
| `app/src/test/java/com/firestream/chat/domain/util/StrokeGeometryTest.kt` | Stroke arithmetic on the JVM — width against the long edge, midpoint smoothing, the layer split, resolution-independent mosaic blocks |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/DrawImageScreenTest.kt` | The draw screen under a real pointer — a swipe becomes one normalized stroke, the layer eye does not change the output, undo/redo per stroke, and a `Bundle` round-trip |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/DrawStackTest.kt` | Stroke cursor, the discarded redo tail, and the saver's quantised, thinned encoding |
| `app/src/test/java/com/firestream/chat/domain/util/OverlayGeometryTest.kt` | Overlay arithmetic on the JVM — resolution-independent size, local⇄world round-trips, rotated hit tests, handle corners, drag→scale/rotation, and the snap tolerances |
| `app/src/test/java/com/firestream/chat/domain/util/StickerPackTest.kt` | The hand-written pack's invariants — unique ids, whole points, every coordinate inside its box |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/OverlayStackTest.kt` | Placement/delete as steps, drags that collapse into a placement, the caps, and the saver round-trip for all four kinds |
| `app/src/test/java/com/firestream/chat/ui/chat/imageedit/OverlayImageScreenTest.kt` | What the overlay screen hands back — the four tabs, delete and its undo, the layer eye not changing the output, and a `Bundle` round-trip |
| `app/src/main/java/com/firestream/chat/ui/chat/FullscreenImageViewer.kt` | The fullscreen single viewer and swipeable pager; Edit, Save and Close side by side, the first two opt-in per host and each handed the photo on screen |
| `app/src/test/java/com/firestream/chat/ui/chat/FullscreenOverlayControlsTest.kt` | The controls — no chevron, granted actions shown at once, opt-in per host, the pager's Edit gets the current page |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatViewModelViewerEditTest.kt` | Edit-from-viewer state machine — local file vs download, unreadable-file refetch, spinner only for a download, failure, cancel, double tap, consume, the placeholder key Ready carries |
| `app/src/main/java/com/firestream/chat/ui/components/OnEnterSettled.kt` | Fires once an `AnimatedVisibility`'s enter has landed — what lets the preview close the viewer it was opened from only once it is opaque over it |
| `app/src/test/java/com/firestream/chat/ui/components/OnEnterSettledTest.kt` | Not during the fade, once when landed, and still once when a dismissal cuts the enter short |
| `app/src/test/java/com/firestream/chat/ui/chat/FullscreenImageRequestTest.kt` | Viewer and preview agree on the memory-cache key: the viewer files its bitmap under it, the preview names it as its placeholder for an unedited original only |

**Entry point:** image picker in `ChatScreen.kt` (`PickMultipleVisualMedia`, capped at `MAX_GALLERY_PICK`) → `ImagePreviewScreen` (editor rail per page) → **`AdjustImageScreen`**, **`DrawImageScreen`** or **`OverlayImageScreen`**, each of which replaces the preview's content rather than floating over it, flattens its layer once on Done and hands back a URI → `ChatMessageSender.sendMediaMessages()` → `MessageRepositoryImpl.sendMediaMessage()` per item, **sequentially** (each send decodes a full bitmap, so a batch must not run concurrently). Each item carries its own `imageQuality`; `null` there is what makes the global preference the fallback.

**Second entry point — a photo already sent:** `FullscreenImagePager` / `FullscreenImageViewer` (Edit, beside Save and Close) → `ChatViewModel.editFromViewer()` → `MediaFileManager.downloadAndSave()` only if there is no readable local file → `ImageEditRasterizer.importSource()` copies it into `cacheDir/edits/sources/` → `OverlaysState.viewerEdit = Ready(uri)` → `ChatScreen` consumes it into a one-item `pendingMedia` (carrying the viewer's memory-cache key as the preview's placeholder) and closes the viewer only once the preview has faded in over it (`OnEnterSettled`) → the same `ImagePreviewScreen` path as above. The copy, not the message's own file, is the batch's `originalUri`, and the result is a new message.

The `ui/chat/imageedit/` package is Phases 1–4 of [`docs/plans/image-editor.md`](../docs/plans/image-editor.md) — the toolbar shell and per-image HD (1), the rasterizer and the fit mapper (2), the adjust screen (3) and the draw screen (4). Phase 5a extracted the shared picker into its own cross-cutting feature (see *Emoji / Sticker Picker* below), 5b added the overlay screen and its three editor-only tabs, and Phase 6 added the entry from the fullscreen viewer above.

---

## Emoji / Sticker Picker (one shell, several hosts)

One panel mounted from several places, which is why it is a feature of its own rather than
a detail of any screen. `PickerPanel` owns the chrome — a search control, an island of
tabs, a delete button for the host's selection — and **implements no content**: what a tab
shows is the host's business, so a tab's own state stays with the host that has it.

**The island's tabs are declared by the host** (`docs/plans/image-editor.md` §2.8), and
a host that declares one tab renders no island at all — so nothing ever ships greyed-out
and unreachable, and the three pre-existing hosts look exactly as they did before the
shell existed.

| Host | Tabs | Where |
|---|---|---|
| Composer | Emoji · Stickers (the library) | `ChatScreen.kt` — `ComposerPickerPanel`, with a backspace key on both tabs |
| Reaction sheet | Emoji | `ChatScreen.kt` — `EmojiHandlerPanel(mode = REACTION)`, with the quick-reactions strip |
| Caption bar | Emoji | `ImagePreviewScreen.kt` — `EmojiHandlerPanel(mode = TEXT_INPUT)` |
| Editor overlay | Emoji · Sticker (the bundled pack) · Text · Shapes | `imageedit/OverlayImageScreen.kt` — the one host with a selection to delete |

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/ui/chat/picker/PickerPanel.kt` | The shell — search button ⇄ expanded field, the tab island, the delete button, the compact layout (results above the search row), and the slots a host fills |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/PickerPanelState.kt` | The active tab, the open search and the per-tab query, hoistable so a host can move the panel while a search runs |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/PickerTab.kt` | Which tabs exist (`STICKER` is the editor's bundled pack, `STICKER_LIBRARY` the user's library, `GIF` is declared by nobody) and the `PickerSelection` a tab hands back |
| `app/src/main/java/com/firestream/chat/ui/chat/ComposerPickerPanel.kt` | The composer's two-tab picker, its callbacks bundle, `composerSearchLayout` (where the picker goes while a search runs), and `StickerSuggestionStrip` above the composer |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/StickerLibraryTab.kt` | The library as a tab: the pack row built by `stickerShelves` (Recents, favourites, one *WhatsApp* shelf for the packs without `shownInRow`, the other packs, **+**, the manage button), the active shelf's grid in sections, the search (`StickerSearch.find`: names, pack name, emoji), the empty state's import button |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/EmojiTab.kt` | The emoji grid, the category rail, the frozen recents order, the long-press size drag, and the quick-reactions strip a host mounts as a header |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/EmojiGridLayout.kt` | Pure layout arithmetic for the emoji grid — which row and column each item lands on once headers span a row, and which side of the held cell the size panel fits on |
| `app/src/test/java/com/firestream/chat/ui/chat/picker/EmojiGridLayoutTest.kt` | That the last cell of a row is the last column, whatever headers sit above it, and that the size panel flips left rather than leave the grid |
| `app/src/main/java/com/firestream/chat/ui/chat/EmojiHandlerPanel.kt` | The one-tab alias the reaction sheet and the caption bar call — `EmojiMode`, the two controls that differ by host, and the shared `PickerBackspaceKey` |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/EmojiSearchData.kt` | Bundled emoji → keyword table for in-panel search; no network |
| `app/src/main/java/com/firestream/chat/ui/chat/SwipeReactionPanel.kt` | The compact swipe-to-react strip; shares `QUICK_REACTION_EMOJIS` with the picker |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatInfoManager.kt` | Owns `recentEmojis` in `OverlaysState` and the DataStore write behind it |
| `app/src/test/java/com/firestream/chat/ui/chat/picker/PickerPanelTest.kt` | That the one-tab hosts are unchanged by the extraction, and the chrome only a multi-tab host sees |
| `app/src/test/java/com/firestream/chat/ui/chat/picker/PickerPanelStateTest.kt` | The state's query and tab rules, and `composerSearchLayout`: emoji search is a strip on the keyboard, sticker and GIF search fill the screen |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/StickerTab.kt` | The bundled pack as a grid, drawn by the same code that paints a placed sticker |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/TextTab.kt` | A single-line draft, its solid/outline style and the shared colour strip; places on an explicit Add |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/ShapeTab.kt` | Rectangle / rounded / ellipse / line / arrow, each previewed in the colour and fill it will be placed with |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatInfoManagerRecentEmojiTest.kt` | Recents ordering and the cap, on the manager side of the panel |

**Entry point:** whichever host mounts it. The panel is `internal` and takes no Hilt
dependency — recents arrive as a `List<String>` and leave as a callback, so every host is
testable without a ViewModel.

---

## Shared Lists

Lists shared into chats as a live `LIST` message bubble. Subcollection-based item storage.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/usecase/list/SendListUpdateToChatsUseCase.kt` | Multi-repo orchestration — creates `LIST` message, updates list, writes history |
| `app/src/main/java/com/firestream/chat/data/repository/ListRepositoryImpl.kt` | List CRUD + share/unshare flows |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreListSource.kt` | `lists/{id}/items/{itemId}` subcollection, denormalized counts |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreListHistorySource.kt` | `lists/{id}/history/{entryId}` audit trail |
| `app/src/main/java/com/firestream/chat/ui/lists/ListsScreen.kt` | Lists tab in MainScreen pager |
| `app/src/main/java/com/firestream/chat/ui/lists/ListsViewModel.kt` | List index + counts |
| `app/src/main/java/com/firestream/chat/ui/lists/ListDetailScreen.kt` | List edit screen |
| `app/src/main/java/com/firestream/chat/ui/lists/ListDetailViewModel.kt` | 30s debounce for `LIST` update bubble fan-out |
| `app/src/main/java/com/firestream/chat/ui/lists/SharedListsScreen.kt` | Lists shared into a specific chat |
| `app/src/main/java/com/firestream/chat/ui/lists/SharedListsViewModel.kt` | Per-chat list filter |
| `app/src/main/java/com/firestream/chat/ui/lists/AvatarStack.kt` | Participant stack |
| `app/src/main/java/com/firestream/chat/ui/lists/ListContextSheet.kt` | Context actions sheet |
| `app/src/main/java/com/firestream/chat/ui/lists/ListShareSheet.kt` | Manage-sharing sheet (toggle a list's chats on and off) |
| `app/src/main/java/com/firestream/chat/ui/lists/ShareListPanel.kt` | Share-to-chats panel from the Lists tab — the shared `ChatPickerPanel` |
| `app/src/main/java/com/firestream/chat/ui/chat/ListBubble.kt` | `LIST` message rendering |
| `app/src/main/java/com/firestream/chat/ui/chat/CreateListSheet.kt` | Create-and-share flow from chat |
| `app/src/test/java/com/firestream/chat/data/repository/ListRepositoryImplRaceTest.kt` | Concurrent-mutation safety |
| `app/src/test/java/com/firestream/chat/data/repository/ListRepositoryUnshareTest.kt` | Unshare semantics |
| `app/src/test/java/com/firestream/chat/ui/lists/ListDetailViewModelTest.kt` | VM behaviour |
| `app/src/test/java/com/firestream/chat/ui/lists/ListDetailViewModelCoalesceTest.kt` | Debounce coalescing |
| `app/src/test/java/com/firestream/chat/ui/lists/ListsViewModelTest.kt` | Index VM |
| `app/src/test/java/com/firestream/chat/domain/usecase/list/SendListUpdateToChatsUseCaseTest.kt` | Use-case orchestration |

**Entry point:** Lists tab → `ListDetailScreen` → mutations debounce in `ListDetailViewModel` → `SendListUpdateToChatsUseCase`.

---

## Polls

Create / vote / close. Lives inside the message stream (no separate collection).

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/repository/PollRepository.kt` | Vote + close interface |
| `app/src/main/java/com/firestream/chat/data/repository/PollRepositoryImpl.kt` | Vote/close, delegates message updates |
| `app/src/main/java/com/firestream/chat/data/repository/PollMapper.kt` | `Poll` ↔ Firestore map serialisation |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSource.kt` | `pollData` field on the message subcollection |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatPollManager.kt` | Slice owner for poll send/vote intents |
| `app/src/main/java/com/firestream/chat/ui/chat/PollBubble.kt` | Vote UI inside a message bubble |
| `app/src/main/java/com/firestream/chat/ui/chat/CreatePollSheet.kt` | Create-poll bottom sheet |
| `app/src/test/java/com/firestream/chat/data/local/entity/PollSerializationTest.kt` | Round-trip serialisation |

**Entry point:** chat composer "+" → `CreatePollSheet` → `ChatPollManager.send()`.

---

## Presence (online / last seen)

RTDB-backed presence with a Cloud Function mirror to Firestore.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/AppLifecycleObserver.kt` | Process-level `DefaultLifecycleObserver` — drives RTDB enter/leave |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/RealtimePresenceSource.kt` | `.info/connected` pattern + `onDisconnect()` registration |
| `app/src/main/java/com/firestream/chat/data/repository/UserRepositoryImpl.kt` | Combines RTDB presence into the `observeUser()` stream |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreUserSource.kt` | Persisted `lastSeen` mirror |
| `functions/index.js` | `syncPresenceToFirestore` Cloud Function — RTDB → Firestore mirror with `lastSeen` transaction guard |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/RealtimePresenceSourceTest.kt` | State-machine reconnect/teardown |
| `app/src/test/java/com/firestream/chat/data/repository/UserRepositoryImplPresenceTest.kt` | Presence stream merge |

**Entry point:** `FireStreamApp.onCreate` → `ProcessLifecycleOwner.observe(AppLifecycleObserver)`.

---

## Offline Outbox (queued, idempotent sends)

A retryable send — text, photo, video, document, voice note, location, forward — is a `SENDING` row in `messages` plus one unique WorkManager job named after it. The row is the queue: it survives leaving the chat, process death and reboot, every attempt resumes from what the row already records, and the client-generated id is at once the Room key, the Firestore document id and the Storage object name, so a lost acknowledgement can never produce a second copy. Design and decisions: `docs/plans/offline-outbox.md`; the convention: [PATTERNS.md#sends-are-idempotent-by-client-id-and-drained-by-outboxworker](PATTERNS.md#sends-are-idempotent-by-client-id-and-drained-by-outboxworker).

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/data/local/entity/MessageEntity.kt` | `MessageRecord` — the backend's columns, Room's partial entity — embedded beside the local-only columns: `localUri`, `isStarred` and the five `outbox*` columns a snapshot upsert cannot reach |
| `app/src/main/java/com/firestream/chat/data/local/dao/MessageDao.kt` | `insertOutbox`, `upsertRecord` / `updateRecord`, `markSent` / `acknowledge` around the one `clearOutbox`, the step column updates, `getQueuedMessages` (the SQL half of `OutboxJob`), `failQueuedOfOtherTypes`, `requeueForRetry` |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxJob.kt` | What a row is queued for — `SEND`, `TOMBSTONE` or nothing — and whether its next attempt uploads; the one Kotlin rule the worker, the scheduler and the repository share |
| `app/src/main/java/com/firestream/chat/data/outbox/BlockCheck.kt` | The per-peer block-list read behind every send, cached 30 s and shared by the repository and the worker, so the worker's re-check is a cache hit when the repository just asked |
| `app/src/main/java/com/firestream/chat/data/outbox/SendTarget.kt` | `Peer(id)` / `NoPeer` — who a send is for. `forChat` resolves it from the chat's Room row and refuses on doubt; `fromColumn` reads it back from `outboxRecipientId`. The only place a target is built ([PATTERNS.md#the-repository-decides-who-a-send-is-for](PATTERNS.md#the-repository-decides-who-a-send-is-for)) |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxFiles.kt` | Stages a send's input under `filesDir/outbox/<id>.<ext>` before the enqueue; the durable-or-not rule for a SENT row's `localUri`; a document's picked type as the copy's extension |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxScheduler.kt` | One unique work per message id (`outbox-<id>`): KEEP on compose, REPLACE on retry, CONNECTED, exponential backoff from 10 s, the expedited rule (API 31+, or an upload); `requeueAll` on app start |
| `app/src/main/java/com/firestream/chat/data/worker/OutboxWorker.kt` | One attempt: the `OutboxJob` gate, the authoritative block check, the foreground for an upload, `OutboxSender.send`, the transient / permanent verdict, give-up after 8 executed attempts |
| `app/src/main/java/com/firestream/chat/data/worker/WorkerForeground.kt` | `tryPromoteForeground`, `dataSyncForegroundInfo`, `ensureLowImportanceChannel` — the foreground scaffolding `OutboxWorker` and `ApkDownloadWorker` share |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxSender.kt` | The pipeline an attempt resumes — compress / transcode → thumbnail → upload → encrypt once → write → the SENT transaction — plus the tombstone of a row deleted while queued and the per-id lock; an uploaded document's staged copy moves into `DocumentFiles` before the write |
| `app/src/main/java/com/firestream/chat/data/outbox/MessageWriter.kt` | `encode` / `write` / `send` by `SendTarget` — Signal ciphertext for a peer, plaintext otherwise |
| `app/src/main/java/com/firestream/chat/data/util/KeyedMutex.kt` | One lock per key, dropped once its last user leaves — `OutboxSender`'s per-message lock |
| `app/src/main/java/com/firestream/chat/data/remote/source/SendErrorClassifier.kt` | `SendFailure` and the backend-neutral verdicts (input and policy errors permanent, plain IO transient), walking the cause chain |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirebaseSendErrorClassifier.kt` | Firestore status codes and Storage error codes, transient or permanent |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseSendErrorClassifier.kt` | v0 stub — neutral rules only |
| `app/src/main/java/com/firestream/chat/data/remote/source/MessageSource.kt` | `sendMessage` / `sendPlainMessage` under a client id with `ifAbsent`; `deleteIfExists`, the tombstone that never creates |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSource.kt` | `writeMessage` — `set()` on the first attempt, flush then create-if-absent on every later one, both under the 30 s ack timeout; `deleteIfExists`; the newer-only chat preview |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | Insert → block verdict (a definite block refuses, an unanswerable one queues; a timer keeps the strict rule) → stage → enqueue (`enqueueSend`); the retry's fresh budget; the forward through the outbox; the tombstone path of `deleteMessage`; the own-echo heal (`acknowledgeOwnEcho`) shared by the listener and the sync |
| `app/src/main/java/com/firestream/chat/domain/model/AppError.kt` | `RecipientBlockedException` — the one permanent "blocked" failure, raised by the repository and the worker alike |
| `app/src/main/java/com/firestream/chat/di/AppModule.kt` | `SystemModule.provideWorkManager`, injected as a `Provider` so the graph never builds WorkManager early |
| `app/src/main/java/com/firestream/chat/FireStreamApp.kt` | `requeueQueuedSends` → `OutboxScheduler.requeueAll` on start |
| `app/src/main/AndroidManifest.xml` | The `SystemForegroundService` merge with `dataSync`, which the upload foreground needs on Android 14+; `ACCESS_NETWORK_STATE` for the connectivity hint |
| `app/src/main/java/com/firestream/chat/domain/util/ConnectivityObserver.kt` | Display-only "is there a validated network" flow — the UI's interface, never read by the send path |
| `app/src/main/java/com/firestream/chat/data/util/AndroidConnectivityObserver.kt` | The default-network callback behind it; validated-only, so a captive portal reads as offline |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatInfoManager.kt` | Mirrors the observer into `SessionState.isOffline`, the top bar's "Waiting for network…" |
| `app/src/main/java/com/firestream/chat/ui/chat/MessageInfoScreen.kt` | A SENDING row reads "Waiting to send" — it is queued, not necessarily in flight |
| `app/src/test/java/com/firestream/chat/data/worker/OutboxWorkerTest.kt` | Verdicts, the budget, the block re-check, the tombstone exemptions, the foreground — via `TestListenableWorkerBuilder` |
| `app/src/test/java/com/firestream/chat/data/outbox/OutboxSchedulerTest.kt` | The work request, KEEP vs REPLACE, the expedited rule on both sides of API 31, `requeueAll` |
| `app/src/test/java/com/firestream/chat/data/outbox/OutboxJobTest.kt` | The queued-for rule and the upload rule |
| `app/src/test/java/com/firestream/chat/data/outbox/OutboxSenderTest.kt` | The pipeline against an in-memory table: resume points, encrypt once, the SENT transaction and the kept `localUri`, the tombstone |
| `app/src/test/java/com/firestream/chat/data/outbox/OutboxFilesTest.kt` | Staging on Robolectric — the extension carries the type, durability, the sweep |
| `app/src/test/java/com/firestream/chat/data/local/dao/MessageDaoOutboxColumnsTest.kt` | A record upsert cannot touch the local columns; `markSent` and `acknowledge` clear the outbox |
| `app/src/test/java/com/firestream/chat/data/local/dao/MessageDaoOutboxQueueTest.kt` | The queue queries: own SENDING rows of sendable types, the stranded-type flip, the budget reset, the echo dedupe |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryBlockTest.kt` | A definite block fails the row, an unanswerable check queues it; the timer keeps the strict rule |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryRetryTest.kt` | The flip, the budget, REPLACE, the block check against the row's target |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryForwardTest.kt` | A forward queues with attempt count 0 and stages nothing |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryDeleteTest.kt` | The tombstone path of a queued or failed own message vs the backend-first delete |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryMediaSendFailureTest.kt` | A staging failure leaves a FAILED bubble; success points the row at the copy |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositorySnapshotTest.kt` | Own echoes: pending never moves a status, acknowledged heals through `acknowledge`, on the listener and the sync alike; chat entry leaves a queued row alone |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSourceTest.kt` | Which SDK call each attempt makes, the ack timeout on first and later attempts, the tombstone body |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirebaseSendErrorClassifierTest.kt` | The verdict table |
| `app/src/test/java/com/firestream/chat/data/util/AndroidConnectivityObserverTest.kt` | Validated vs captive portal, the loss, and unregistering once nothing collects |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatInfoManagerTest.kt` | `isOffline` on the session slice: the current value on open, both transitions, group chats too |

**Entry point:** `ChatMessageSender` → `MessageRepositoryImpl.send*` inserts the row and returns once `OutboxScheduler.enqueue` has it → WorkManager runs `OutboxWorker` when connected → `OutboxSender.send` → `MessageWriter.write` → `FirestoreMessageSource.writeMessage`; the bubble's clock turns into a tick when `MessageDao.markSent` (or the acknowledged echo's `acknowledge`) lands. Tap-to-retry is `retryFailedMessage` → `OutboxScheduler.retryNow`. What the user sees while the queue waits: the top bar's "Waiting for network…" (`ConnectivityObserver` → `SessionState.isOffline`) and "Waiting to send" in the message-info sheet — both display-only, and neither gates a send.

---

## Message sync

The start of the app and pull to refresh ask each chat for what Room lacks. A chat is fetched whole once per install. After that the sync asks for the messages newer than the chat's cursor less three days. Design and decisions: `docs/plans/message-sync.md`. The convention: [PATTERNS.md#a-sync-cursor-lives-beside-the-rows-it-describes](PATTERNS.md#a-sync-cursor-lives-beside-the-rows-it-describes). The three readers: [ARCHITECTURE.md §6 "Message sync"](ARCHITECTURE.md#message-sync).

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/util/MessageSyncPlan.kt` | Pure. From a chat's state it answers *everything* or *after T* (`fetchFor`), and from a fetch's timestamps the cursor it earns (`cursorFrom`). Holds `RESTORE_GENERATION` and `TAIL_OVERLAP_MS` |
| `app/src/main/java/com/firestream/chat/data/local/entity/MessageSyncStateEntity.kt` | `message_sync_state`: one row per restored chat, with its generation and cursor |
| `app/src/main/java/com/firestream/chat/data/local/dao/MessageSyncStateDao.kt` | Read a row, `writeRestored`, `raiseCursor` (never lowers), `deleteAll` |
| `app/src/main/java/com/firestream/chat/data/local/dao/MessageDao.kt` | `deleteChatMessages`: a chat's messages and its state row in one transaction |
| `app/src/main/java/com/firestream/chat/data/local/AppDatabase.kt` | Lists the entity. Its version bump empties both tables together |
| `app/src/main/java/com/firestream/chat/di/DatabaseModule.kt` | Provides `MessageSyncStateDao` |
| `app/src/main/java/com/firestream/chat/data/remote/source/MessageSource.kt` | `fetchMessages` and `fetchMessagesAfter`: from the server, or they throw |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSource.kt` | Both fetches as `get(Source.SERVER)`, ordered by `timestamp` |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseMessageSource.kt` | The bound as a filter on `timestamp`. One page of 200 records |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | `syncAllChatMessages` (three chats at a time, the log line), `syncChatMessages` (plan → fetch → reconcile → state row) |
| `app/src/main/java/com/firestream/chat/data/repository/ChatRepositoryImpl.kt` | `deleteChat` and `leaveGroup` call `MessageDao.deleteChatMessages` |
| `app/src/main/java/com/firestream/chat/ui/chatlist/ChatListViewModel.kt` | Starts the sync once per start and on pull to refresh |
| `app/src/test/java/com/firestream/chat/domain/util/MessageSyncPlanTest.kt` | The plan's table |
| `app/src/test/java/com/firestream/chat/data/local/dao/MessageSyncStateDaoTest.kt` | A raise never lowers and never creates a row. The row leaves with the chat's messages |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositorySyncTest.kt` | The restore, the tail question, and every case that must not move the cursor |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositorySyncDecryptTest.kt` | A sync cancelled during a decrypt still writes the plaintext |
| `app/src/test/java/com/firestream/chat/data/repository/ChatRepositoryImplDeleteTest.kt` | Deleting a chat and leaving a group go through `deleteChatMessages` |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSourceTest.kt` | The bound, the order and the source of both fetches |

**Entry point:** `ChatListViewModel` → `MessageRepositoryImpl.syncAllChatMessages` → per chat `MessageSyncStateDao.getState` → `MessageSyncPlan.fetchFor` → `MessageSource.fetchMessages` or `fetchMessagesAfter` → the reconcile loop → `writeRestored` or `raiseCursor`.

---

## E2E Encryption (always-on 1:1)

Signal Protocol 1:1 message, edit, metadata, and chunked AES-256-GCM media encryption. Always on in `firebase` release builds (`BuildConfig.SUPPORTS_SIGNAL && !BuildConfig.DEBUG`, no user opt-out); bypassed in debug builds and unavailable in `pocketbase`. Group and broadcast chats remain plaintext.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/data/crypto/SignalManager.kt` | Encrypt / decrypt orchestration; per-peer session `Mutex`, rotating 50-key one-time pre-key pool (low-watermark 20, replenished outside session lock), locked stale-bundle re-fetch guard, `isCurrentIdentity` |
| `app/src/main/java/com/firestream/chat/data/crypto/SignalProtocolStoreImpl.kt` | `SignalProtocolStore` backed by `SignalDatabase` |
| `app/src/main/java/com/firestream/chat/data/crypto/MessageEnvelope.kt` | Versioned (`v = 1`) JSON envelope codec for `MSG` and `EDIT` payloads (body, mentions, emoji sizes, reply target, location coords, hidden sticker ref, AES-GCM media/thumb descriptors, and `thumb.inline` Base64 WebP image preview) with legacy plain-string fallback |
| `app/src/main/java/com/firestream/chat/data/crypto/MediaCrypto.kt` | Streaming 64 KiB chunked AES-256-GCM cipher with per-chunk nonce XOR + AAD `(version, index, isFinal)`, SHA-256 verification, and atomic `.dec.part` rename |
| `app/src/main/java/com/firestream/chat/data/local/SignalDatabase.kt` | Dedicated `signal.db` (v2, explicit `MIGRATION_1_2`, no destructive fallback) storing Signal identities, `nextPreKeyId`, `bundlePublished`, sessions, pre-keys, and Kyber pre-keys |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirebaseKeySource.kt` | Publishes `keyBundles/{uid}` + `oneTimePreKeys/{id}` subcollection; claims peer bundles atomically via `claimPreKeyBundle` |
| `functions/index.js` | `claimPreKeyBundle` callable Cloud Function — atomically pops one pre-key inside a Firestore transaction (with blocked-caller guard and signed/Kyber fallback when pool is empty) |
| `firestore.rules` | Owner-only access on `keyBundles/{uid}/oneTimePreKeys/{id}` |
| `app/src/main/java/com/firestream/chat/data/outbox/MessageWriter.kt` | `willEncrypt` / `encode` / `encodeEdit` / `write` / `send` — owns the `SUPPORTS_SIGNAL && !DEBUG` build gate and packs 1:1 messages/edits into v1 `MessageEnvelope` |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxSender.kt` | Encrypts 1:1 media and video thumbnails via `MediaCrypto` before `.enc` upload, caches local thumbs, and persists `outboxCiphertext` + peer identity for idempotent retries |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSource.kt` | `sendMessage` writes routing/delivery fields + `ciphertext` only (zero plaintext metadata) and generic type-only chat previews; `editEncryptedMessage` writes `editCiphertext` and clears plaintext `content` |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirebaseStorageSource.kt` | `uploadEncryptedMedia` writes `media/{chatId}/{storageId}.enc` (`application/octet-stream`) |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | Unified `reconcileRawMessage` under per-message `KeyedMutex` (`receiveLocks`) across listener, chat-list sync, and push reconcile; encrypted edits; forward re-encryption across chats; `downloadMedia` on-demand decrypt |
| `app/src/main/java/com/firestream/chat/data/util/MediaFileManager.kt` | Decrypts `.enc` blobs + encrypted thumbnails to local storage before UI display; refuses direct raw `.enc` playback |
| `app/src/main/java/com/firestream/chat/data/remote/fcm/FCMService.kt` | Bounded `reconcileFromPush` inside `onMessageReceived` for decrypted notification previews with blocked/deleted suppression |
| `app/src/main/java/com/firestream/chat/ui/settings/SettingsScreen.kt` | Privacy → read-only `EndToEndEncryptionRow` ("Always on for 1:1 chats" + active badge) opening `EndToEndEncryptionInfoDialog` (hidden in debug / non-Signal builds) |
| `scripts/scrub-plaintext.mjs` | Host-side Admin SDK one-time plaintext scrub tool (dry-run default, backup safety gate on versioned `db_<ts>_<hex>.enc` & `legacy-media/{keyGen}/`, 1:1 chats only) + `scripts/scrub-plaintext.test.mjs` |
| `app/src/test/java/com/firestream/chat/data/crypto/SignalManagerTest.kt` | Real libsignal: per-peer lock, rotating pre-key pool, empty-pool Kyber fallback, replenish retry, locked stale-bundle re-fetch |
| `app/src/test/java/com/firestream/chat/data/crypto/MessageEnvelopeTest.kt` | Envelope v1 round-trip for every message type + legacy plain-string fallback |
| `app/src/test/java/com/firestream/chat/data/crypto/MediaCryptoTest.kt` | Empty, single-chunk, multi-chunk, wrong key, tamper, truncation, swapped-chunk tests |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositorySyncDecryptTest.kt` | Concurrent listener + sync + push calls `decrypt` exactly once; never overwrites already-decrypted rows |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryEditEncryptTest.kt` | Encrypted 1:1 edits, edits arriving before original sync, sequential edits, failure recovery |
| `app/src/test/java/com/firestream/chat/data/outbox/MessageWriterTest.kt` | Always-on 1:1 policy, metadata-stripped encrypted writes, `willEncrypt` build gate |
| `app/src/test/java/com/firestream/chat/ui/settings/EndToEndEncryptionRowUiTest.kt` | Robolectric Compose test for the read-only status row and 1:1 vs group info dialog |

**Entry point:** every 1:1 send reaches `MessageWriter` (`OutboxSender.send` for queued messages; `MessageRepositoryImpl.editMessage` for edits). Incoming messages from listener, sync, and FCM push all converge on `MessageRepositoryImpl.reconcileRawMessage` under `receiveLocks`.

---

## Encrypted Cloud Backup & Restore

Passphrase-protected backup of `AppDatabase` (`fire_stream_chat.db`) plus pre-E2EE legacy media under `backups/{uid}/` in Firebase Storage. `SignalDatabase` (`signal.db`) is never backed up.

| File | Role |
|---|---|
| `storage.rules` | Strict owner-only `backups/{uid}/` rules split by object class (`manifest.json`, `db_<ts>_<hex>.enc`, `legacy-media/{keyGen}/{id}.enc`), plus participant checks on `media/` |
| `app/src/main/java/com/firestream/chat/data/backup/BackupCrypto.kt` | PBKDF2-HMAC-SHA256 (600,000 iters) + HKDF-SHA256 subkeys (`db`, `manifest`, per-message legacy media), AAD-bound `manifest.json`, key-generation namespacing, and legacy-media framing |
| `app/src/main/java/com/firestream/chat/data/backup/BackupKeyStore.kt` | Android Keystore-wrapped backup key in DataStore with atomic passphrase rotation staging |
| `app/src/main/java/com/firestream/chat/data/backup/BackupSource.kt` | Backend interface for manifest, versioned DB blobs, and key-generation legacy-media blobs |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirebaseBackupSource.kt` | Firebase Storage implementation of `BackupSource` |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseBackupSource.kt` | Unsupported stub (`isSupported = false`) for the PocketBase flavor |
| `app/src/main/java/com/firestream/chat/data/backup/BackupManager.kt` | Syncs chats, downloads & uploads legacy media with bounded 3× parallelism and a local `keyGen`-scoped resumability ledger before snapshotting via `PRAGMA wal_checkpoint(FULL)` + `VACUUM INTO`, gzips + encrypts with `MediaCrypto`, uploads versioned `db_<ts>_<hex>.enc`, and commits `manifest.json` last; supports in-app cancellation without breaking periodic schedules; verifies SQLite integrity + schema version on restore |
| `app/src/main/java/com/firestream/chat/data/backup/LegacyMediaBackupFetcher.kt` | On-demand fallback in `MediaFileManager` that decrypts pre-E2EE media from `backups/{uid}/legacy-media/{keyGen}/` after server plaintext scrub |
| `app/src/main/java/com/firestream/chat/data/worker/BackupWorker.kt` + `BackupScheduler.kt` | `@HiltWorker` running both manual (`encrypted_chat_backup_manual`) and scheduled (`encrypted_chat_backup`, `Off` / `Daily` / `Weekly`) backups with `dataSync` foreground progress notifications, Wi-Fi-by-default (`UNMETERED`) or mobile-data opt-in (`CONNECTED`) constraints, live constraint refresh on toggle, and startup `KEEP` reconciliation in `FireStreamApp` |
| `app/src/main/java/com/firestream/chat/domain/model/BackupModels.kt` + `domain/repository/BackupRepository.kt` | Progress stages, `ManualBackupWorkState`, `LocalBackupStatus`, `RemoteBackupSummary`, `BackupFrequency`, `WrongPassphraseException` |
| `app/src/main/java/com/firestream/chat/ui/settings/BackupScreen.kt` + `BackupViewModel.kt` | Settings → Chat Backup: passphrase setup/change (≥ 12 chars), determinate stage progress + *Waiting for Wi-Fi…* card with Cancel, `All legacy media backed up ✓` status, auto-backup frequency picker, and *"Back up over mobile data"* toggle |
| `app/src/main/java/com/firestream/chat/ui/auth/RestoreBackupScreen.kt` + `RestoreBackupViewModel.kt` | Post-sign-in and cold-start restore prompt when local Room DB is empty and a remote backup exists |
| `app/src/main/java/com/firestream/chat/RestartActivity.kt` | Isolated `:restart` process trampoline for clean app restart after swapping `fire_stream_chat.db` |
| `app/src/test/java/com/firestream/chat/data/backup/BackupCryptoTest.kt` + `BackupManagerTest.kt` | KDF, subkey isolation, wrong passphrase rejection, full backup → wipe → restore round-trip, atomic passphrase rotation |
| `app/src/test/java/com/firestream/chat/ui/settings/BackupViewModelTest.kt` + `BackupScreensUiTest.kt` | ViewModel validation/errors and Robolectric Compose UI tests for `BackupScreen` & `RestoreBackupScreen` |

**Entry points:** manual/scheduled backups via Settings → Chats → *Chat Backup* (`Routes.CHAT_BACKUP`) or `BackupWorker`; fresh-install restore via `AuthViewModel` / `MainActivity` → `Routes.RESTORE_BACKUP` → `BackupManager.restoreBackup` → `RestartActivity`.

---

## Push Notifications

FCM-driven message + call wake-ups. Per-user unread counts in Firestore.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/data/remote/fcm/FCMService.kt` | `FirebaseMessagingService` — extracts payload, hands the named message to `reconcileFromPush`, marks delivered, suppresses for active chat |
| `app/src/main/java/com/firestream/chat/data/remote/fcm/ActiveChatTracker.kt` | `@Singleton` — tracks the foreground chatId for suppression, and for the push reconcile's yield to the open chat's listener |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | `reconcileFromPush(chatId, messageId)` — the one message a push names, through the listener's `reconcileRawMessage` (own-echo guard, decrypt, auto-download); a thrown read is retried three times over the reconnect instant; skipped for the active chat; never throws |
| `app/src/main/java/com/firestream/chat/data/remote/source/MessageSource.kt` | `fetchMessage` — one document by id, `null` when the backend does not hold it |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSource.kt` | `fetchMessage` — a single `get()` under the client id |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseMessageSource.kt` | `fetchMessage` — v0 stub, answers `null` (no FCM in that flavor) |
| `app/src/main/java/com/firestream/chat/data/worker/MediaBackfillScheduler.kt` | `retryDownloads` — a failed auto-download queues one unique `MediaBackfillWorker` run (`media-download-retry`, KEEP; UNMETERED for "Wi-Fi only", nothing for "never") |
| `app/src/main/java/com/firestream/chat/MainActivity.kt` | Reads `chatId` / `senderId` extras → deep link |
| `functions/index.js` | `sendPushNotification` (on message create, `europe-west1`, parallel chat + sender reads) + `sendReactionPushNotification` (on reaction add/change, `europe-west1`) + `sendCallPushNotification` (on call create, `europe-west1`) Cloud Functions (`functions/test/pushNotification.test.js`) |
| `app/src/main/AndroidManifest.xml` | `FirebaseMessagingService` + `POST_NOTIFICATIONS` permission |
| `app/src/test/java/com/firestream/chat/data/remote/fcm/ActiveChatTrackerTest.kt` | Suppression behaviour |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryPushReconcileTest.kt` | A pushed photo lands in Room and downloads with the chat closed; the open chat, a blocked sender, a missing document and a fetch that keeps failing write nothing; a fetch that fails once is tried again; the own-echo guard; a failed download, and "Wi-Fi only" off Wi-Fi, queue the retry once |
| `app/src/test/java/com/firestream/chat/data/worker/MediaBackfillSchedulerTest.kt` | The retry request per auto-download preference |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSourceTest.kt` | `fetchMessage` reads one document, `null` for a missing one |

**Entry point:** Firestore message create → `sendPushNotification` Cloud Function → `FCMService.onMessageReceived` → `MessageRepository.reconcileFromPush` (the message and its media reach the phone before the chat is opened — FCM stores and forwards, so this is what runs on reconnect for a closed chat) alongside the delivery receipt → notification or in-app marker. A download the network drops is re-queued through `MediaBackfillScheduler.retryDownloads`; the daily backfill and the next chat open remain the fallbacks if the process dies mid-download.

---

## In-App Updater + APK Release Pipeline

Sideload-style updates: a tag-driven CI workflow publishes signed APKs + per-flavor manifests to GitHub Releases, and the app fetches the manifest, downloads with sha256 verification, and hands off to the system installer.

| File | Role |
|---|---|
| `.github/workflows/release-apk.yml` | Tag-triggered CI — signs APK, renders `latest-{flavor}.json`, attaches everything to a GitHub Release |
| `app/build.gradle.kts` | Release `signingConfig` from env / `local.properties`; per-flavor `BuildConfig.UPDATE_MANIFEST_URL` |
| `app/src/main/java/com/firestream/chat/domain/model/AppUpdate.kt` | Manifest model + `UpdateCheckResult` |
| `app/src/main/java/com/firestream/chat/domain/repository/AppUpdateRepository.kt` | Interface — check / download / install + `DownloadProgress` |
| `app/src/main/java/com/firestream/chat/data/remote/update/UpdateManifestSource.kt` | OkHttp fetch of `latest-{flavor}.json` + `JSONObject` parse |
| `app/src/main/java/com/firestream/chat/data/repository/AppUpdateRepositoryImpl.kt` | Compares manifest `versionCode` against `BuildConfig.VERSION_CODE` |
| `app/src/main/java/com/firestream/chat/data/util/ApkDownloader.kt` | Streaming download to `cacheDir/apk_updates/`, sha256 verification, progress flow |
| `app/src/main/java/com/firestream/chat/data/util/ApkInstaller.kt` | `PackageInstaller.Session` APK installer; carries over `USE_FULL_SCREEN_INTENT` on Android 14+ when granted |
| `app/src/main/java/com/firestream/chat/data/util/ApkInstallReceiver.kt` | Receives `PackageInstaller` commit status and launches the system confirmation dialog |
| `app/src/main/java/com/firestream/chat/data/util/ApkInstallActivity.kt` | Translucent trampoline for the "Update ready" notification tap so `PackageInstaller` runs under foreground BAL rules |
| `app/src/main/java/com/firestream/chat/data/worker/UpdateCheckWorker.kt` | 24h periodic check, low-priority notification on new version |
| `app/src/main/java/com/firestream/chat/FireStreamApp.kt` | Schedules `UpdateCheckWorker` on app start |
| `app/src/main/java/com/firestream/chat/MainActivity.kt` + `navigation/NavGraph.kt` | `openSettings` extra → deep-link to Settings on notification tap |
| `app/src/main/java/com/firestream/chat/ui/settings/SettingsViewModel.kt` | `UpdateUiState` slice + `checkForUpdate()` / `downloadAndInstall()` |
| `app/src/main/java/com/firestream/chat/ui/settings/SettingsScreen.kt` | "Check for updates" row + Available / Downloading / Failed dialogs |
| `app/src/main/AndroidManifest.xml` + `app/src/main/res/xml/file_paths.xml` | `REQUEST_INSTALL_PACKAGES` + `apk_updates` cache path for FileProvider |
| `docs/RELEASING.md` | Keystore generation, GitHub Secrets, tag-and-publish workflow |
| `app/src/test/java/com/firestream/chat/data/remote/update/UpdateManifestSourceTest.kt` | JSON parse coverage |
| `app/src/test/java/com/firestream/chat/data/repository/AppUpdateRepositoryImplTest.kt` | Version-comparison branches |

**Entry point:** push a `v*` tag → release workflow publishes manifest + APK → `UpdateCheckWorker` (24h) or Settings → Check for updates → `AppUpdateRepository.checkForUpdate()`.

---

## Dot Commands & Timer

Composer-driven `.command` grammar plus the timer as the first command. Typing `.` at message start opens a vertical palette of registered commands; `.timer.set` mounts an hh:mm:ss wheel widget that, on send, persists a TIMER message and schedules a synchronized `AlarmManager` alarm on both devices that rings at the server-stamped fire time.

The sender also picks the alarm's **style** and **sound** (`TimerAlarmStyle` / `TimerAlarmSound`), and both sync to every participant so a shared timer rings identically on both phones. Sound is symbolic, never a `content://` URI — a device-local URI wouldn't resolve on the recipient's phone. Two invariants worth knowing before touching this: the legacy `Message.timerSilent` boolean is still written in agreement with the style enum (older clients read only that), and channel sound/vibration are frozen at creation, which is why there is one channel per sound.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/command/ChatCommand.kt` | Command interface + `ChatCommandWidget` + `CommandPayload` sealed type |
| `app/src/main/java/com/firestream/chat/domain/command/CommandRegistry.kt` | Hilt multibound registry — `@IntoSet` lets each command self-register |
| `app/src/main/java/com/firestream/chat/domain/command/CommandPath.kt` | Value type wrapping `List<String>` (`["timer", "set"]`) |
| `app/src/main/java/com/firestream/chat/domain/command/CommandComposerParser.kt` | Pure parser — composer text → `ParsedCommand(completedSegments, pendingFilter)` |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatCommandsState.kt` | 6th `ChatUiState` slice — palette, navigation path, filter, active widget, exact-alarm banner |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatCommandsManager.kt` | Owns `CommandsState` slice; drives palette and widget mount from composer text |
| `app/src/main/java/com/firestream/chat/ui/chat/CommandPalette.kt` | Vertical scrollable overlay of available commands |
| `app/src/main/java/com/firestream/chat/ui/chat/CommandChip.kt` | AssistChip render of the `.command.subcommand` portion in the composer |
| `app/src/main/java/com/firestream/chat/ui/chat/ExactAlarmBanner.kt` | In-app banner deep-linking to system "Alarms & reminders" settings on Android 12+ when SCHEDULE_EXACT_ALARM is denied |
| `app/src/main/java/com/firestream/chat/ui/chat/command/TimerCommand.kt` | `ChatCommand` impl for `.timer` + `.timer.set` (multibound via `di/CommandModule.kt`) |
| `app/src/main/java/com/firestream/chat/ui/chat/widget/TimerPickerWidget.kt` | hh:mm:ss wheel-picker widget mounted above composer + alarm style/sound segmented rows |
| `app/src/main/java/com/firestream/chat/ui/chat/widget/TimerSetWidgetState.kt` | Widget-local state + duration math + alarm style/sound selection |
| `app/src/main/java/com/firestream/chat/ui/chat/TimerMessageBubble.kt` | Bubble content for TIMER — alarm icon + live countdown / "Timer ended" / struck-through "Cancelled" + caption |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatTimerReactor.kt` | Observes `ChatUiState.messages` for TIMER state changes; schedules / cancels alarms idempotently for both sender and recipient |
| `app/src/main/java/com/firestream/chat/data/timer/TimerAlarmScheduler.kt` | Thin AlarmManager wrapper with exact-vs-inexact fallback; also queues/cancels the NORMAL-style re-alert nag |
| `app/src/main/java/com/firestream/chat/data/timer/TimerAlarmReceiver.kt` | BroadcastReceiver for fire / re-alert / dismiss → posts the alarm notification (insistent + auto-silence for INSISTENT) + flips state to COMPLETED. Holds `TimerAlarmRequest`, which decodes the intent extras incl. the pre-enum legacy fallback |
| `app/src/main/java/com/firestream/chat/data/timer/TimerNotificationChannel.kt` | One `timer_alarm_v2_*` channel **per `TimerAlarmSound`** (channel sound/vibration are frozen at creation); deletes the superseded `timer_alarms`. All ALARM-grade audio attributes |
| `app/src/main/java/com/firestream/chat/data/timer/BootCompletedReceiver.kt` + `BootRestoreLogic.kt` | Re-registers RUNNING-and-still-future timers after device reboot, carrying style/sound/`otherUserId` so the alarm survives intact |
| `app/src/main/java/com/firestream/chat/domain/model/Message.kt` + `TimerState.kt` | TIMER message type + `timerDurationMs` / `timerStartedAtMs` / `timerState` fields |
| `app/src/main/java/com/firestream/chat/domain/model/TimerAlarm.kt` | `TimerAlarmStyle` (SILENT/NORMAL/INSISTENT) + `TimerAlarmSound` (ALARM/RINGTONE/GENTLE) — the sender's synced alarm choice. Read via `Message.alarmStyle` / `.alarmSound`, never the raw nullable fields |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | `sendTimerMessage` / `cancelTimer` / `pauseTimer` / `resumeTimer` / `markTimerCompleted` (server-stamped fire time) |
| `app/src/main/AndroidManifest.xml` | `SCHEDULE_EXACT_ALARM` / `USE_EXACT_ALARM` / `RECEIVE_BOOT_COMPLETED` permissions + receiver registrations |

**Entry point:** type `.` in any chat composer → `ChatCommandsManager.onComposerTextChanged()` → `CommandPalette` opens → tap `.timer.set` (or type it) → `TimerPickerWidget` mounts → send → `MessageRepository.sendTimerMessage()` → `ChatTimerReactor` schedules alarms on both sides via `TimerAlarmScheduler`.

---

## Message Reminders (snooze)

Long-press → Snooze schedules a device-local exact alarm for a message; the fired notification (sender + text snapshot, "+1 hour"/"Done" actions) deep-links back to the chat, which scrolls to and highlights the message. Clone of the timer alarm pipeline, but notification-grade (not alarm-grade) and local-only (no Firestore, like starred messages).

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/model/Reminder.kt` + `ReminderScheduleOutcome.kt` | Domain model with message/sender snapshot fields; EXACT vs INEXACT_FALLBACK outcome |
| `app/src/main/java/com/firestream/chat/domain/repository/ReminderRepository.kt` | schedule / cancel / reschedule / observePending / observePendingIdsForChat |
| `app/src/main/java/com/firestream/chat/domain/reminder/SnoozePreset.kt` + `SnoozePresets.kt` | Pure preset computation (In 1 hour / This evening / Tomorrow morning; past presets roll to next day; detected time prepended) |
| `app/src/main/java/com/firestream/chat/domain/reminder/DateTimeDetector.kt` + `DetectedTimeParser.kt` | Pure detection contract + EN/DE span-text → future-instant parser |
| `app/src/main/java/com/firestream/chat/data/reminder/AndroidDateTimeDetector.kt` | TextClassifier locates date/time spans; parser resolves the value (best-effort, null on anything) |
| `app/src/main/java/com/firestream/chat/data/local/entity/ReminderEntity.kt` + `dao/ReminderDao.kt` | `reminders` table, PK messageId (one pending reminder per message) — AppDatabase v23 |
| `app/src/main/java/com/firestream/chat/data/reminder/ReminderRepositoryImpl.kt` | Room row + alarm armed/cancelled together |
| `app/src/main/java/com/firestream/chat/data/reminder/ReminderAlarmScheduler.kt` + `ReminderAlarmScheduling.kt` | Exact-alarm wrapper (clone of TimerAlarmScheduler), idempotent per messageId |
| `app/src/main/java/com/firestream/chat/data/reminder/ReminderAlarmReceiver.kt` | FIRED (post + consume row) / SNOOZE_1H (rebuild from intent snapshots, re-arm now+1h) / DONE |
| `app/src/main/java/com/firestream/chat/data/reminder/ReminderNotificationPoster.kt` + `ReminderNotificationChannel.kt` | Shared notification builder (tag `message_reminder`); `message_reminders` channel — notification-grade, NOT alarm-grade |
| `app/src/main/java/com/firestream/chat/data/reminder/ReminderActionLogic.kt` + `ReminderBootRestoreLogic.kt` | Pure +1h math; pure boot classify (re-arm future / post overdue) |
| `app/src/main/java/com/firestream/chat/data/timer/BootCompletedReceiver.kt` | Now restores BOTH timers and reminders after reboot |
| `app/src/main/java/com/firestream/chat/ui/chat/SnoozePickerSheet.kt` + `SnoozeOptions.kt` | ModalBottomSheet picker; `SnoozeOptionsList` shared with the `.remind` widget (presets + date/time dialogs) |
| `app/src/main/java/com/firestream/chat/ui/chat/MessageBubble.kt` | Snooze ⇄ Cancel-reminder menu button + bell indicator (via holder fields — param ceiling!) |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatMessageLoader.kt` + `ChatMessagesState.kt` | `pendingReminderIds` combined into the MessagesState slice |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatMessageActions.kt` | snoozeMessage / cancelReminder / detectSnoozeTime; sender-name + media-snapshot resolution |
| `app/src/main/java/com/firestream/chat/ui/chat/command/RemindCommand.kt` + `widget/RemindWidget.kt` | `.remind` leaf command; composer widget targeting reply-target-else-newest |
| `app/src/main/java/com/firestream/chat/ui/reminders/ScheduledRemindersScreen.kt` + `ScheduledRemindersViewModel.kt` | Overview list (Settings → Scheduled Reminders): tap to jump, swipe to cancel |
| `app/src/main/java/com/firestream/chat/navigation/NavGraph.kt` + `MainActivity.kt` | `targetMessageId` route param + `EXTRA_MESSAGE_ID`; `DeepLinkRequest` re-drive incl. `onNewIntent` warm delivery |
| `app/src/main/java/com/firestream/chat/data/remote/fcm/FCMService.kt` | Forwards messageId so push taps also scroll-to-message |

**Entry points:** long-press bubble → Snooze → `SnoozePickerSheet` → `ChatViewModel.snoozeMessage()`; or `.remind` in the composer → `RemindWidget`. Fired path: `ReminderAlarmReceiver` → notification → `MainActivity` (`EXTRA_MESSAGE_ID`) → `Routes.chat(targetMessageId)` → `ChatScreen` jump + highlight.

---

## Video Sharing

Chats can send video — record with the camera or pick one from the gallery. Videos are typed `VIDEO`, guarded at 3 min / 100 MB before the optimistic insert, then transcoded to a configurable quality (480p/720p/1080p, default 720p, set in Settings) with a JPEG thumbnail extracted and uploaded alongside. Bubbles show the thumbnail with a play overlay and duration badge, IMAGE-matched sizing/progress/retry; tapping opens a fullscreen ExoPlayer overlay that mirrors the existing image viewer.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/data/local/PreferencesDataStore.kt` | `videoQualityFlow` preference (480p/720p/1080p, default 720p) |
| `app/src/main/java/com/firestream/chat/ui/settings/SettingsScreen.kt` | Video quality picker |
| `app/src/main/java/com/firestream/chat/ui/settings/SettingsViewModel.kt` | Wires the picker |
| `app/src/test/java/com/firestream/chat/ui/settings/SettingsViewModelTest.kt` | Video quality persistence |
| `app/src/main/java/com/firestream/chat/data/util/VideoTranscoder.kt` | Media3 Transformer wrapper — `ensureWithinLimits` (pre-insert guard), `transcode` to quality preset, per-request `VideoFrameDecoder` thumbnail extraction |
| `app/src/test/java/com/firestream/chat/data/util/VideoTranscoderLogicTest.kt` | Limit-guard and quality-mapping logic coverage |
| `app/src/main/java/com/firestream/chat/data/remote/source/MessageSource.kt` | `mediaThumbnailUrl` added to the cross-flavor `sendMessage`/`sendPlainMessage` contract |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreMessageSource.kt` | `mediaThumbnailUrl` param (firebase flavor) |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseMessageSource.kt` | `mediaThumbnailUrl` param (pocketbase flavor) |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | `sendMediaMessage` — shared image/video entry; runs the limit guard before the optimistic insert |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxSender.kt` | Video branch — transcodes, uploads the thumbnail, uploads the mp4; a retry skips whichever of those the row already records |
| `app/src/main/java/com/firestream/chat/domain/model/AppError.kt` | `MediaLimitException` → `AppError.Validation` mapping |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryMediaSendFailureTest.kt` | Video limit-guard / send-failure coverage |
| `app/src/test/java/com/firestream/chat/data/outbox/OutboxSenderTest.kt` | Video step order and resume — a retry re-uploads without re-transcoding |
| `app/src/main/java/com/firestream/chat/ui/chat/MessageBubble.kt` | `VIDEO` branch — thumbnail, play overlay, duration badge |
| `app/src/main/java/com/firestream/chat/ui/starred/StarredMessagesScreen.kt` | `VIDEO` branch in the starred list |
| `app/src/test/java/com/firestream/chat/ui/chat/MessageBubbleSmokeTest.kt` | `VIDEO` bubble render smoke coverage |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatOverlaysState.kt` | `fullscreenVideo` slice beside `fullscreenImage` |
| `app/src/main/java/com/firestream/chat/ui/chat/FullscreenVideoPlayer.kt` | `PlayerView` in `AndroidView` — release-on-dispose, pause-on-`ON_PAUSE`, `BackHandler` dismiss |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatViewModel.kt` | `showFullscreenVideo` / dismiss actions on the overlays slice |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatViewModelFullscreenImageTest.kt` | Fullscreen video overlay-slice coverage (same file as the image-viewer tests) |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatScreen.kt` | Fullscreen player mount + composer wiring — gallery picker widened to `ImageAndVideo`, `READ_MEDIA_VIDEO` on 13+, new Record-video attachment option via `CaptureVideo` |
| `app/src/main/java/com/firestream/chat/ui/chat/ImagePreviewScreen.kt` | Video mode — decoded frame + play badge, caption flow unchanged |
| `app/src/test/java/com/firestream/chat/test/fakes/FakeMessageRepository.kt` | Fake updated for the `mediaThumbnailUrl` send signature |
| `app/src/test/java/com/firestream/chat/ui/share/SharePickerViewModelTest.kt` | Gallery video share coverage |
| `app/src/main/res/values/strings.xml` | `reply_preview_video`, `attachment_record_video` |

**Entry point:** record or pick a video in `ChatScreen.kt`'s composer → `ImagePreviewScreen` (video mode) → `MessageRepositoryImpl.sendMediaMessage()` guards via `VideoTranscoder.ensureWithinLimits` → `OutboxSender.send()` transcodes, uploads a thumbnail → `MessageBubble` `VIDEO` branch renders it → tap opens `ChatViewModel.showFullscreenVideo()` → `FullscreenVideoPlayer`.

---

## Message Search (in-chat + global)

One search, two scopes. In a chat it is an overlay owned by `ChatSearchManager` on the overlays slice; from the chat list's magnifier it is `Routes.SEARCH`, its own NavHost destination — *not* a panel over the list, because the list is a page inside `MainScreen`'s `HorizontalPager` and the filter chips' `LazyRow` would fight the pager for horizontal drags. Both scopes share one repository method, one DAO query, and the whole of the rendering; the only thing global adds is a `sender · chat` label and a jump-to-message on tap. A blank query plus an active chip is *browse mode* — the filter, not the text, does the selecting.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/model/MessageSearchFilter.kt` | The filter (type / starred / date range), and `MessageSearchLimits` — TEXT 50, GLOBAL 100, BROWSE 200 |
| `app/src/main/java/com/firestream/chat/domain/model/MessageSearchResults.kt` | Results + the `truncated` flag the "200+" rendering depends on |
| `app/src/main/java/com/firestream/chat/domain/usecase/message/SearchMessagesUseCase.kt` | The blank-query guard for both scopes (blank **and** no filter → empty) |
| `app/src/main/java/com/firestream/chat/domain/repository/MessageRepository.kt` | `searchMessages(chatId: String?, query, filter)` — null `chatId` is global |
| `app/src/main/java/com/firestream/chat/data/local/dao/MessageDao.kt` | The one compile-time-verified query; every clause a nullable/zero short-circuit, incl. `deletedAt IS NULL` |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | Browse-mode short-circuit, partial-word matching from `PARTIAL_MATCH_MIN_LENGTH` (single letters still pinned to the whole word), truncation read off the **raw** row count |
| `app/src/main/java/com/firestream/chat/ui/search/SearchResults.kt` | Per-type rendering — media grid / icon rows / text rows; `resultLabel` is the caller's to resolve |
| `app/src/main/java/com/firestream/chat/ui/search/SearchFilterBar.kt` | Chips, date-range picker, active-filter summary, `searchResultsSummary` |
| `app/src/main/java/com/firestream/chat/ui/search/GlobalSearchScreen.kt` | The global destination: auto-focused field, chips, hint / empty / results |
| `app/src/main/java/com/firestream/chat/ui/search/GlobalSearchViewModel.kt` | Debounce (300 ms typing, immediate on a chip), chat + contact maps, `recipientIdFor` |
| `app/src/main/java/com/firestream/chat/ui/search/GlobalSearchLabels.kt` | Pure `sender · chat` labelling; collapses to the title alone in a 1:1 |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatSearchManager.kt` | The in-chat scope: same debounce asymmetry, on the overlays slice |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatScreen.kt` | In-chat search pane; result tap jumps within the conversation, media tiles open the fullscreen viewer |
| `app/src/main/java/com/firestream/chat/navigation/NavGraph.kt` | `Routes.SEARCH`; a global result navigates `Routes.chat(…, targetMessageId = …)` |

**Entry points:** chat list magnifier → `Routes.SEARCH` → `GlobalSearchScreen` → tap a result → `Routes.chat(targetMessageId)` (media tiles included — a cross-chat fullscreen pager would need gallery args spanning chats). In a chat: the ⋮ menu's Search / Shared Media → `ChatSearchManager.openSearchWithFilter()`.

---

## Chat Picker (share intent / forward / share a list)

One panel behind every "send this to a chat" flow. An incoming share intent, a
message forward and sharing a list all ask the user the same question, and each
used to answer it differently — a full screen with search and multi-select for
the share intent, a bare `AlertDialog` list for the other two. `ChatPickerPanel`
is that one answer: it owns the bar, the search field, the rows, the checkboxes
and the send button; each host supplies only the preview of *what* is being sent
and what sending means. Forward and share-a-list mount it as a slide-in overlay
over their host (a message and a list are already in hand, so neither needs a
route); the share intent keeps its own NavHost destination, which is where its
content resolution lives. An overlay slides with `ScreenMotion`, the same curve and duration the NavHost
pushes a screen with, so "the same panel" is also the same motion.
The panel hands over chats and each host sends by chat id. Who a send is for is
not decided here: `data/outbox/SendTarget.kt` resolves it from the chat's Room row
([PATTERNS.md#the-repository-decides-who-a-send-is-for](PATTERNS.md#the-repository-decides-who-a-send-is-for)).
`Chat.partnerIdHint` is for the chat route a host navigates to afterwards.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/ui/components/ChatPickerPanel.kt` | The panel: bar, preview slot, search (it filters its own rows), chat rows, send button |
| `app/src/main/java/com/firestream/chat/ui/components/ChatPickerOverlay.kt` | The panel mounted over an existing screen — slide in/out, back, the latched target, the search query, the ticked chats, one send per opening |
| `app/src/main/java/com/firestream/chat/ui/components/ChatTargets.kt` | The pure rules, free of Compose so a ViewModel can call them: `pickerDisplayName`, `partnerIdHint` (navigation only), `filterChatsByName`, `destinationLabel` |
| `app/src/main/java/com/firestream/chat/ui/chat/ForwardMessagePanel.kt` | "Forward to…" over the conversation; supplies the preview of the message being forwarded |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatMessageActions.kt` | The forward fan-out: one `forwardMessage(message, chat.id)` per picked chat, then the confirmation label |
| `app/src/main/java/com/firestream/chat/ui/lists/ShareListPanel.kt` | "Share list to…" over the Lists tab; supplies the list preview |
| `app/src/main/java/com/firestream/chat/ui/main/MainScreen.kt` | Locks its pager while a tab has a full-screen panel over it, so a sideways drag on the panel isn't a tab swipe |
| `app/src/main/java/com/firestream/chat/ui/components/ScreenMotion.kt` | The slide a screen arrives with, shared with `navigation/NavGraph.kt` so the overlay moves exactly as the routed panel does |
| `app/src/main/java/com/firestream/chat/ui/share/SharePickerScreen.kt` | "Share to…" — the panel plus the shared-content preview (text + link preview, one image, many) |
| `app/src/main/java/com/firestream/chat/ui/share/SharePickerViewModel.kt` | Chats, participant profiles, search, selection and the send fan-out for the share intent |
| `app/src/test/java/com/firestream/chat/ui/components/ChatPickerTargetsTest.kt` | The pure rules — `partnerIdHint` is empty for a group or broadcast, no row ever shows a raw uid |
| `app/src/test/java/com/firestream/chat/ui/components/ChatPickerPanelUiTest.kt` | Selection-before-send, the two empty states |
| `app/src/test/java/com/firestream/chat/ui/chat/ForwardMessagePanelUiTest.kt` | Multi-select forwarding, search keeping the ticks, one send per opening, selection reset between openings |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatMessageActionsForwardTest.kt` | The fan-out: each picked chat forwarded by its id, the confirmation, a failure reported instead |

**Entry points:** long-press a message → Forward; Lists tab → long-press a list → Share; another app's share sheet → FireStream → `Routes.SHARE_PICKER`.

---

## File Messages (documents)

A DOCUMENT is any picked file that is not a photo or a video. It carries its name, size and
type (`Message.fileName` / `fileSize` / `mimeType`), and its bytes live in
`filesDir/documents/<id>.<ext>` on both phones. They never go through MediaStore. The bubble is a
type-coloured card. A tap runs `ChatFileActions`, which gets a readable local copy (downloading it
if needed) and hands the screen a `FileLaunch`; the screen opens it through `FileProvider` with the
system *Open with* chooser. Design, decisions and the remaining steps (previews, send sheet, audio):
`docs/plans/file-handling.md`.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/util/FileKind.kt` | Pure classification (type, then extension) into kinds, `isRisky`, `hasPreview`; the badge label (short extension, else kind); `formatFileSize`, `MAX_DOCUMENT_BYTES` |
| `app/src/main/java/com/firestream/chat/data/util/DocumentFiles.kt` | The documents dir, the extension rule, a picked uri's name/size, the sent copy's move out of the outbox, `discard` |
| `app/src/main/java/com/firestream/chat/data/util/MediaFileManager.kt` | `downloadFor` — a DOCUMENT downloads into `DocumentFiles` with plain file IO |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxSender.kt` | `keepDocument` after the upload; `tombstone` discards a moved copy |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | `sendMediaMessage` fills the file fields; `ensureLocalFile` — kept copy or download, remembered on the row |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatFileActions.kt` | Open / Share / Save for one chat: the preparing set (spinners), `FileLaunch` events, the type offered to other apps |
| `app/src/main/java/com/firestream/chat/ui/chat/FileMessageBubble.kt` | The file card (badge, name, `PDF · 1.4 MB` line, caption), the text and PDF previews, the inline `VoiceMessagePlayer` for a local audio file |
| `app/src/main/java/com/firestream/chat/ui/chat/RiskyFileDialog.kt` | The confirm before opening an APK or a script |
| `app/src/main/java/com/firestream/chat/domain/util/FilePreview.kt` | What a file bubble can show — `None`, `Text`, `Pdf` |
| `app/src/main/java/com/firestream/chat/domain/util/TextPreview.kt` | The text rule — at most 32 KB, binary refused, BOM/UTF-16/CRLF, a cut character dropped; a PDF text layer's cleanup |
| `app/src/main/java/com/firestream/chat/domain/util/FilePreviewSource.kt` | The bubble's way to a preview without a UI→data import; bound to `FilePreviewLoader` in `AppModule` |
| `app/src/main/java/com/firestream/chat/data/util/FilePreviewLoader.kt` | Builds a preview from the local copy on IO; LRU by path + mtime; a PDF's page 1 via `PdfRenderer` into `cacheDir/file_previews/`, under a `MediaProcessingLimiter` permit |
| `app/src/main/java/com/firestream/chat/data/util/PdfText.kt` | PdfBox-Android text layer of a PDF's first 3 pages (temp-file buffered) |
| `app/src/main/java/com/firestream/chat/ui/chat/SendFileSheet.kt` | `PendingFile` (picked uri + name/size, rotation-safe) and the confirm sheet — badge, caption, the 100 MB refusal |
| `app/src/main/java/com/firestream/chat/ui/components/FileIntents.kt` | `FileProvider` uri + *Open with* / share-sheet chooser |
| `app/src/main/res/xml/file_paths.xml` | `documents/` and `outbox/` roots the provider may grant |
| `app/src/test/java/com/firestream/chat/domain/util/FileKindTest.kt` | Classification, risk, size formatting |
| `app/src/test/java/com/firestream/chat/data/util/DocumentFilesTest.kt` | Extension rule and path safety, describe, adopt, discard |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatFileActionsTest.kt` | Launch events, risky flag, fallbacks, failure notice, double tap, save |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryEnsureLocalFileTest.kt` | Kept copy vs download vs refusal |
| `app/src/test/java/com/firestream/chat/domain/util/TextPreviewTest.kt` | Decoding rule — encodings, truncation, binary and blank refusals |
| `app/src/test/java/com/firestream/chat/data/util/FilePreviewLoaderTest.kt` | Reads only the head, caches, None for other kinds; a PdfBox-written PDF's first pages, a damaged PDF |
| `app/src/test/java/com/firestream/chat/ui/chat/SendFileSheetUiTest.kt` | Name/size/caption to send, the over-limit refusal, rotation |
| `app/src/test/java/com/firestream/chat/ui/chat/FileMessageBubbleUiTest.kt` | Preview above the card; Show more / Show less; where the preview ends |

**Entry point:** `MessageBubble` DOCUMENT branch → `FileMessageBubble` → `MessageBubbleCallbacks.onOpenFile` → `ChatViewModel.openFile` → `ChatFileActions.request` → `MessageRepository.ensureLocalFile` → `ChatViewModel.fileLaunches` → `ChatScreen` → `FileIntents.open`.

---

## Stickers & GIFs

A sticker is an immutable file named by the SHA-256 of its bytes, kept in `filesDir/stickers/`.
A pack is an ordered list of sticker ids. Room holds the library, and `StickerRepository` is the
only way into it. Stickers arrive by import: from WhatsApp's sticker folder through a folder grant,
or from picked `.webp`, `.was` and `.tgs` files and `.wastickers` archives. Every imported byte is
untrusted, so the parsers check sizes against the buffer and the archive reader works under caps.

A sticker file is a WebP or a Lottie animation. A Lottie sticker is stored as gzip-compressed JSON
(`<id>.tgs`), whichever container it came in, with its first frame beside it as `<id>.tgs.png`.
Lottie plays it in the bubble, and grids and previews draw the PNG.

A `STICKER` message points at a sticker by that hash and carries no bytes of its own. The file is
one shared Storage object, `stickers/<id>.<ext>`, uploaded the first time anyone sends the sticker.
A receiver hashes what it downloads before storing it. A `GIF` message is plain media sent as it
is: one upload per message, and the file is kept in `filesDir/documents/`, not in the gallery.
A sticker bubble has no fill and no tail, and a GIF bubble is the photo layout with a badge.
Both animate through a decoder attached per request. Previews show the first frame.

A sticker is sent from the composer's picker, whose second tab is the library, or from the
suggestion strip that appears while the composer holds one emoji.

The keyboard can insert a picture into the composer. `KeyboardContentReceiver` wraps the composer's
input connection, names the picture types to the keyboard and takes its `commitContent`. A GIF goes
out as a `GIF` message. Any other picture is put into the `SAVED` pack by
`StickerRepository.saveSticker`, converted to WebP by `StickerMaker.convert` when it is no sticker
file, and sent as a sticker. A GIF picked from the gallery or shared into the app is a `GIF` message
too: `MessageRepositoryImpl.sendMediaMessage` hands an `image/gif` to `sendGifMessage`.

A sticker can be made from a photo. `StickerMaker` prepares a draft in `cacheDir/sticker-maker/`:
the photo, its subject cut out by ML Kit, and the subject with a white outline. The maker's
screen picks one of the three and a crop. `StickerGeometry` places the picture in the square for
the preview and for the saved file alike. The result is a 512 × 512 WebP of at most 100 KB,
stored like an imported sticker.

The library is backed up under the account. Each pack is one Firestore document,
`stickerPacks/{packId}`, a manifest that names its stickers by hash. `StickerSyncWorker` uploads
every pack that changed, and a listener on the user's own manifests restores them into Room while
a sticker surface is open. A restored row comes before its file, which is fetched when the sticker
is first shown. The same document is what **View pack** reads for the pack a received sticker
names, and **Add pack** copies it into the library as an `INSTALLED` pack.

GIFs and stickers can also come from Klipy's online catalogue, in a build that has a Klipy key
(`BuildConfig.KLIPY_API_KEY`). The app calls Klipy itself, and a pick is a message whose `mediaUrl`
is Klipy's url: nothing is uploaded, and no device keeps a copy of the file. `KlipyUrls.isMedia`
says which urls those are, and `MediaFileManager` writes no file for one. `MessageDao` leaves
such a message out of the pending downloads. The composer's picker offers the catalogue as a
GIFs tab, as an **Online** entry in the Stickers tab's pack row and as a *More online* section
under a sticker search. `OnlineMediaViewModel` requests nothing before the first-use notice is
accepted. Design: `docs/plans/stickers-and-gifs.md`.

The editor's bundled vector pack (`domain/util/StickerPack.kt`) is a different thing. It is listed
under *Image / Media Pipeline*.

| File | Role |
|---|---|
| `app/src/main/java/com/firestream/chat/domain/model/Sticker.kt` | `Sticker` and `StickerFormat` (extension, mime type, and where a format's first frame is: `stillPathOf`) |
| `app/src/main/java/com/firestream/chat/domain/model/StickerPack.kt` | `StickerPack`, `StickerPackKind`, `StickerPackPreview`, `WhatsAppStickerFile`, `StickerImportResult` |
| `app/src/main/java/com/firestream/chat/domain/repository/StickerRepository.kt` | Observe packs and recents, list the WhatsApp folder, import, `toggleFavourite`, pack and sticker edits, `markUsed`, `ensureFile`, `viewPack`, `installPack`, `prepareStickerDraft`, `createSticker` |
| `app/src/main/java/com/firestream/chat/domain/util/WebpContainer.kt` | Pure RIFF chunk walk: dimensions, the animation flag, the raw EXIF chunk |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerFiles.kt` | The content-addressed directory: the 1 MB and 2048 px limits, `isValidId`, `fileFor`, `stillFor`, `open` for a uri, and `rowLock`, which keeps a file and its `stickers` row together. `store` tells a WebP, a `.tgs` and bare Lottie JSON apart by their first bytes. `storeReceived` keeps a downloaded file unchanged or not at all |
| `app/src/main/java/com/firestream/chat/data/sticker/LottieContainer.kt` | A Lottie sticker out of its container: a `.tgs` (gzip) or the JSON a `.was` holds. The inflate cap, the nesting cap, no key twice in one object, what makes JSON an animation, no image assets, the layer count with precompositions laid out |
| `app/src/main/java/com/firestream/chat/data/sticker/LottieThumbnails.kt` | The first frame of a Lottie sticker as a PNG, which `StickerFiles` writes beside the file for grids and previews. Also the last gate: an animation Lottie cannot parse, build and draw is not stored |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerDownloads.kt` | A received sticker's local copy: fetched once, hashed against the id the message claims, stored with its row. A mismatch stores nothing |
| `app/src/main/java/com/firestream/chat/data/remote/source/StickerObjectSource.kt` | `ensureUploaded`: the url of a sticker's shared object, uploading only when the backend does not hold it. `urlIfPresent`: the url of a sticker known only by its id |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirebaseStickerObjectSource.kt` | `stickers/<id>.<ext>` in Firebase Storage: look up, then upload when missing |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseStickerObjectSource.kt` | Uploads through this flavor's `StorageSource`, which is a stub in v0 |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerUploads.kt` | One lock per sticker and the write of `stickers.remoteUrl`, shared by a send and the backup |
| `app/src/main/java/com/firestream/chat/data/remote/source/StickerPackSource.kt` | Pack manifests on the backend: the listener on the owner's packs, fetch by id, write, delete. `RemoteStickerPack`, `StickerPackChanges` |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreStickerPackSource.kt` | `stickerPacks/{packId}`: the document shape, the listener that reports removals apart from changes, the acknowledgement timeout |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseStickerPackSource.kt` | Stub. `isSupported` is false, so nothing is synced on this flavor |
| `firestore.rules` | `stickerPacks/{packId}`: get for any signed-in user, list and write for the owner. `stickerNames/{stickerId}`: get and a create as a request for any signed-in user, nothing else |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerManifest.kt` | Library rows to a manifest and back; what of a manifest is let into the library; the cap on stickers per manifest, the names and both automatic-naming switches, and whether a manifest states its stickers' words (`statesWords`) |
| `app/src/main/java/com/firestream/chat/data/worker/StickerSyncWorker.kt` | The backup: uploads each pending pack's files, writes its manifest, marks it synced if it did not change meanwhile; deletes the manifest of a tombstone |
| `app/src/main/java/com/firestream/chat/data/worker/StickerSyncScheduler.kt` | The one unique sync run, queued whenever a pack is unsynced; cancelled on sign-out |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerLibrarySync.kt` | The restore: listens while the packs are observed, merges through `StickerDao.applyRemotePack`, and fences a sign-out |
| `app/src/main/java/com/firestream/chat/data/remote/source/StickerNameSource.kt` | Naming records on the backend, one per sticker id: `request` (create only), `fetch` (one record), `RemoteStickerName`, and the refusal a backend without the rules gives |
| `app/src/firebase/java/com/firestream/chat/data/remote/firebase/FirestoreStickerNameSource.kt` | `stickerNames/{stickerId}`: the three fields of a request, the create-if-absent transaction, the read from the server, permission denied as a refusal |
| `app/src/pocketbase/java/com/firestream/chat/data/remote/pocketbase/PocketBaseStickerNameSource.kt` | Stub. `isSupported` is false, so nothing about automatic names is offered on this flavor |
| `firestore-rules-tests/stickerNames.test.js` | The `stickerNames` rules against the emulator: one `get`, a create as a request only, no list, no update, no delete |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerNameSync.kt` | Automatic names: who is asked for, look before asking, one day between two requests, the answer into the `auto…` columns. The switch and the rows are read again before every batch |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerNameAnswer.kt` | The check of the naming service's answer: the limits, the types, what counts as an emoji. One field that fails drops the whole answer |
| `app/src/main/java/com/firestream/chat/data/worker/StickerNameWorker.kt` | One naming run and its verdict: retry while requests wait or the network failed, failure on a refusal |
| `app/src/main/java/com/firestream/chat/data/worker/StickerNameScheduler.kt` | The one unique naming run, `REPLACE`, queued only while the switch is on; cancelled on sign-out and when the switch goes off |
| `tools/sticker-namer/namer.py` | The naming service on the server owner's PC, outside the app: one request from start to answer (`done`, `skipped` or left `pending`), the wait for the graphics card, and the loop that a Firestore listener wakes |
| `tools/sticker-namer/answer.py` | The question the model is asked, the JSON schema of its answer, and the check that keeps only what `StickerNameAnswer` lets through. The limits are repeated there |
| `tools/sticker-namer/picture.py` | The hash check of a file from Storage, and a WebP's first frame as a PNG on white |
| `tools/sticker-namer/engine.py` | Ollama's `/api/chat` and the OpenAI-style `/v1/chat/completions` behind `Engine.ask`; whether the model is loaded |
| `tools/sticker-namer/firebase_store.py` | `stickerNames` and the Storage bucket through `firebase-admin`. An answer is written in a transaction, only while the document is pending. `store.py` holds the two interfaces it implements |
| `tools/sticker-namer/config.py`, `card.py` | The env file in `~/.config/firestream-sticker-namer/` with its defaults and the key file's mode check; the card's free memory from `nvidia-smi` |
| `tools/sticker-namer/evaluate.py` | A folder of stickers through one or more models, names side by side with the seconds per sticker |
| `tools/sticker-namer/setup.sh`, `sticker-namer.service` | The setup wizard for the server's owner, and the systemd user unit it installs |
| `tools/sticker-namer/tests/` | `pytest`, with fakes for the engine, Firestore and Storage (`fakes.py`): the answer check, the picture, the card, the config, both engine request bodies, and a request from start to answer |
| `app/src/main/java/com/firestream/chat/data/repository/AuthRepositoryImpl.kt` | `signOut` runs inside the restore's fence, so no restore writes into the cleared tables |
| `app/src/main/java/com/firestream/chat/FireStreamApp.kt` | Queues the sticker sync on start, for a pack left pending |
| `app/src/main/java/com/firestream/chat/MainActivity.kt` | Provides `LocalStickerFetcher` from `StickerRepository.ensureFile` for every screen |
| `app/src/main/java/com/firestream/chat/data/remote/source/StickerRef.kt` | A message's sticker id and pack id, crossing the `MessageSource` boundary as one value |
| `app/src/main/java/com/firestream/chat/data/repository/MessageRepositoryImpl.kt` | `sendStickerMessage` (the row is built from the library; which pack ids are shared), `sendGifMessage` (the 8 MB guard) and `sendOnlineMedia` (a row with Klipy's url and no file) |
| `app/src/main/java/com/firestream/chat/data/outbox/OutboxSender.kt` | `withStickerUrl` (the url from `StickerUploads`, persisted on the message) and the GIF's document route |
| `app/src/main/java/com/firestream/chat/data/util/MediaFileManager.kt` | `downloadFor` routes a `STICKER` to `StickerDownloads` and a `GIF` to `DocumentFiles`. A Klipy url gets no file, whatever the type |
| `app/src/main/java/com/firestream/chat/domain/util/KlipyUrls.kt` | Pure: `isMedia`, true for an `https` url on one of Klipy's three media hosts |
| `app/src/main/java/com/firestream/chat/domain/model/OnlineMedia.kt` | `OnlineMedia`, its kind and its two renditions (preview and send), `OnlineMediaPage` |
| `app/src/main/java/com/firestream/chat/domain/repository/OnlineMediaRepository.kt` | `isAvailable`, `noticeAccepted` / `acceptNotice` (the first-use notice), `search`, `trending`, `reportShare` |
| `app/src/main/java/com/firestream/chat/ui/chat/gif/OnlineMediaViewModel.kt` | One feed per kind: a debounced search, trending while the query is empty, paging by `hasNext`, `AppError`. Requests nothing before the notice is accepted. Reports a sent pick on the application scope |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/GifTab.kt` | The GIFs tab, `OnlineMediaCallbacks`, and what the Stickers tab's online section shares with it: `OnlineStickerCell`, `OnlineMediaFooter`, `OnlineMediaNotice`, `PoweredByKlipy` |
| `app/src/test/java/com/firestream/chat/ui/chat/gif/OnlineMediaViewModelTest.kt` | The notice gate, the debounce, paging, a failed page and its retry, a build without a key, the share report |
| `app/src/test/java/com/firestream/chat/ui/chat/OnlineMediaTabsTest.kt` | Robolectric: no GIFs tab without a key, *Search KLIPY*, the notice, the Online shelf, *More online*, a pick |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatMessageSenderOnlineMediaTest.kt` | An online pick is sent without touching the library, and a refused one is not reported |
| `app/src/main/java/com/firestream/chat/data/remote/source/KlipyMediaSource.kt` | Klipy's API on the shared OkHttp client: the four list endpoints and the share report. The key is a path segment, so no error it throws names a url |
| `app/src/main/java/com/firestream/chat/data/repository/OnlineMediaRepositoryImpl.kt` | Adds the customer id (`PreferencesDataStore.klipyCustomerId`, a random UUID) to every call |
| `app/src/test/java/com/firestream/chat/domain/util/KlipyUrlsTest.kt` | The three hosts, look-alike hosts, schemes, ports, user info, urls two parsers read differently |
| `app/src/test/java/com/firestream/chat/data/remote/source/KlipyMediaSourceTest.kt` | MockWebServer: the endpoints, paging, the order kept, a foreign host left out, the share report, errors without the key |
| `app/src/test/java/com/firestream/chat/data/repository/OnlineMediaRepositoryImplTest.kt` | The customer id on every call, a build without a key, a cancelled call |
| `app/src/main/java/com/firestream/chat/ui/components/MessageTypeLabel.kt` | `placeholderLabel` and `stickerLabel`, the words a sticker or a GIF is shown as in a preview |
| `app/src/main/java/com/firestream/chat/ui/components/StickerImage.kt` | `StickerImage`, the one sticker renderer, and `rememberAnimatedImageRequest`, which attaches the animated decoder to one request. `LibraryStickerImage` draws a library sticker and asks `LocalStickerFetcher` for a file that is not there yet. The `format` switch: a Lottie sticker is drawn by Lottie, from a local file only |
| `app/src/main/java/com/firestream/chat/ui/chat/MessageBubble.kt` | `StickerBubbleContent`, the `GIF` branch of the photo layout, `hasStillPreview` and `rememberMessageStillModel` for the reply, forward and starred previews |
| `app/src/main/java/com/firestream/chat/domain/util/StickerSearch.kt` | Pure: the text search by a sticker's names, its automatic words and its pack's name, ranked (`find` for the picker, `sections` for the manager, with a `StickerNameFilter`), stickers by emoji tag across packs, and which composer text earns suggestions |
| `app/src/main/java/com/firestream/chat/domain/util/StickerWords.kt` | Pure: the limits of a sticker's names and emojis, and the add of one, shared by the maker, the edit sheet, the repository and a restore |
| `app/src/main/java/com/firestream/chat/ui/chat/ComposerPickerPanel.kt` | The composer's picker (Emoji and Stickers tabs, and GIFs between them in a build with a Klipy key) and `StickerSuggestionStrip` |
| `app/src/main/java/com/firestream/chat/ui/chat/picker/StickerLibraryTab.kt` | The Stickers tab: pack row with the *WhatsApp* shelf, the **+** that opens the maker and the manage button that opens the library, grid in sections, search, the import button of an empty library |
| `app/src/main/java/com/firestream/chat/ui/chat/KeyboardContentReceiver.kt` | Takes a GIF or a sticker the keyboard inserts into the composer, and the rule for what each type is sent as |
| `app/src/main/java/com/firestream/chat/ui/chat/StickerActionsSheet.kt` | The chat's caller of `StickerDetailSheet` for a tapped sticker bubble. It looks the sticker up in `OverlaysState.stickerPacks`, and puts `StickerWordsSheet` in the sheet's place for *Edit names and emojis* |
| `app/src/main/java/com/firestream/chat/ui/stickers/StickerDetailSheet.kt` | The one sheet a tap on a sticker opens, in a chat, in a pack's grid and in *All stickers*: the sticker (`StickerPreview`, a tap enlarges it), your names and emojis, what was found automatically, and the rows (`StickerActionRows`: the star, *View pack*, *Edit names and emojis*). One state object and one callbacks object |
| `app/src/main/java/com/firestream/chat/ui/stickers/StickerPackSheet.kt` | The pack preview: name, stickers, *Add pack*, or that the library holds it already |
| `app/src/main/java/com/firestream/chat/ui/stickers/StickerPackPreviewViewModel.kt` | Looks a pack up each time the sheet opens, and installs it |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatInfoManager.kt` | Mirrors packs, recents and the favourite ids into `OverlaysState` in one update |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatMessageSender.kt` | `sendSticker`: sends by id and pack, then `markUsed` |
| `app/src/main/java/com/firestream/chat/ui/chat/ChatMessageActions.kt` | `toggleStickerFavourite`: the repository decides the direction; a received sticker the library lacks is fetched first. `saveStickerWords`: the save of the sticker sheet's edit |
| `app/src/main/java/com/firestream/chat/data/sticker/WaStickerMetadata.kt` | Pack id, name, publisher and emojis out of a WhatsApp WebP's EXIF chunk |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerPackArchive.kt` | `.wastickers` / zip reader under caps on entry count, bytes per entry and total bytes |
| `app/src/main/java/com/firestream/chat/data/sticker/WhatsAppStickerFolder.kt` | One child-documents query over the granted folder, newest first |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerText.kt` | Cleans a pack name or publisher read from a file |
| `app/src/main/java/com/firestream/chat/data/local/dao/StickerDao.kt` | Pack and item queries; every multi-statement write is one transaction that marks the pack `PENDING`. The tombstone of a deleted pack, the compare-and-set `markSynced`, and `applyRemotePack`, which holds the restore's merge rules. `setStickerWords` writes a sticker's emojis and names and marks every pack that holds it. `mergeStickers` keeps a known sticker's words, or takes the manifest's with `takeWords`. `markMade` closes a made sticker to automatic naming. `getNameCandidates` is who may be asked for a name, as far as the rows say. `setAutoName` writes an answer into the `auto…` columns only. `keepOutOfNaming` closes a sticker that leaves a pack left out of naming |
| `app/src/main/java/com/firestream/chat/data/local/entity/StickerEntity.kt` | `stickers`, `sticker_packs`, `sticker_pack_items`, `StickerSyncState` |
| `app/src/main/java/com/firestream/chat/data/repository/StickerRepositoryImpl.kt` | Which pack an imported sticker joins, the import key a re-import finds its pack by, the counts. Asks for a backup after every pack change. `ensureFile`, `viewPack`, `installPack`. `mergePacks`, `createPack`, `setPackShownInRow`, `deleteStickers`, `setStickerWords`, and the import that skips what the library knows or the user deleted. The three consent writes of automatic names (`setAutoNaming`, `setPackAutoNaming`, `setStickersAutoNaming`), which finish although their caller is cancelled |
| `app/src/main/java/com/firestream/chat/data/local/PreferencesDataStore.kt` | `recentStickerIdsFlow`, the ids of the stickers deleted from the library (`deletedStickerIds`) and the mark of the last WhatsApp import (`whatsAppImportedUntil`), all device-only. The switch of automatic sticker names (`autoNameStickersFlow`) and whether the backend refused the last look (`stickerNamingRefusedFlow`), both cleared at sign-out |
| `app/src/main/java/com/firestream/chat/ui/stickers/StickerLibraryViewModel.kt` | The library screen's state: the tab, the packs in their two groups, the pack selection with merge and delete, the *Own thumbnail* switch, a dropped order, the open pack, the search text, the sticker selection as `StickerEntry` (a pack id and a sticker id) with its five actions, the sticker whose sheet is open (`openStickerId`) and the one whose names and emojis are edited (`editingStickerId`), the grid-or-list choice of *All stickers* (`isListView`, kept in `SavedStateHandle`), the WhatsApp folder view with its new-only filter, automatic names (`autoNaming`, the name filter, *Name now* and *Do not name automatically* for a selection) |
| `app/src/main/java/com/firestream/chat/ui/stickers/AllStickersTab.kt` | The *All stickers* tab: the search field, the button that switches between the grid and the list, and every sticker with a title per pack. A list row shows the sticker's names and what else it is found by. The search is `StickerSearch.sections` in both views. The chips *No name* and *Named automatically* narrow it (`StickerNameFilter`) |
| `app/src/main/java/com/firestream/chat/ui/stickers/StickerWordsEditor.kt` | A sticker's emojis and names as chips with *Add emoji* and *Add names* (`StickerWordChips`, used by the maker too), and the manager's edit sheet for one sticker, which also shows what was found automatically and takes it over with *Use as mine*. `AutomaticWordLines` draws the automatic group, here and in `StickerDetailSheet` |
| `app/src/main/java/com/firestream/chat/ui/stickers/AutoNamingRow.kt` | The switch *Name my stickers automatically* at the top of the pack list, and the notice that says what it does before it goes on |
| `app/src/main/java/com/firestream/chat/ui/components/ConsentNotice.kt` | The one layout of a first-use notice: a title, what happens, the buttons. `OnlineMediaNotice` and the naming notice draw with it |
| `app/src/main/java/com/firestream/chat/ui/stickers/StickerLabels.kt` | A pack's shown name (the unnamed kinds included), whether it can be renamed, whether it has its own thumbnail (`hasOwnThumbnail`), the import summary line, the two lines of a list row (`nameLine`, `wordLine`) |
| `app/src/main/java/com/firestream/chat/ui/stickers/StickerLibraryScreen.kt` | The sticker manager: the *Packs* and *All stickers* tabs, the **+** menu (the maker and both import routes), the pack list in two groups with the switch and the drag handle (`movedWithinGroup`), the pack selection's merge and delete dialogs, a pack's grid, the bar and the dialogs of a sticker selection (`StickerSelectionActions`, `SelectionDialogs`), the folder and file pickers, the shared `StickerCell` and `StickerTopBar` |
| `app/src/main/java/com/firestream/chat/ui/stickers/WhatsAppImportScreen.kt` | The granted folder as a multi-select grid with *Select all* and *Import N*. After a first import it shows the newer files only, with a *Show all* switch |
| `app/src/main/java/com/firestream/chat/ui/settings/SettingsScreen.kt` | The *Stickers* row |
| `app/src/main/java/com/firestream/chat/navigation/NavGraph.kt` | `Routes.STICKERS`, `Routes.STICKER_CREATE` |
| `app/src/main/java/com/firestream/chat/domain/model/StickerDraft.kt` | `StickerDraft` and `StickerDraftImage` (a prepared photo's pictures), `StickerCrop` (scale and offset in the square) |
| `app/src/main/java/com/firestream/chat/domain/util/StickerGeometry.kt` | Pure: where a picture sits in the square sticker, the crop's limits, the outline's width and the ring it is stamped along |
| `app/src/main/java/com/firestream/chat/data/sticker/SubjectCutout.kt` | ML Kit subject segmentation behind one call. Waits for the model, and answers `null` without Play services or on any failure |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerEncoder.kt` | A bitmap to a lossy WebP, at the first quality that stays under 100 KB |
| `app/src/main/java/com/firestream/chat/data/sticker/StickerMaker.kt` | The draft's files, the trim to the subject, the outline, and the render of one picture onto the 512 px canvas. Runs under `MediaProcessingLimiter` |
| `app/src/main/java/com/firestream/chat/ui/stickers/create/StickerCreateViewModel.kt` | The maker's state: the draft, cutout or photo, outline, crop, emojis, the pack |
| `app/src/main/java/com/firestream/chat/ui/stickers/create/StickerCreateScreen.kt` | The maker: the photo picker, the square preview with pinch and drag, the choices, the emoji and name chips |
| `app/src/test/java/com/firestream/chat/domain/util/WebpContainerTest.kt` | Byte fixtures, truncated and oversize chunks |
| `app/src/test/java/com/firestream/chat/data/sticker/WaStickerMetadataTest.kt` | Metadata present, absent and malformed |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerFilesTest.kt` | Hash naming, the limits, the `cacheDir` fence of `open` |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerPackArchiveTest.kt` | Each cap, entry names, title and author, a `.was` file's animation |
| `app/src/test/java/com/firestream/chat/data/sticker/LottieContainerTest.kt` | Both containers, the inflate and nesting caps, JSON that is no animation, image assets, a repeated key, precompositions that loop or multiply |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerFilesLottieTest.kt` | One stored shape for both containers, the first frame really drawn, a missing one drawn again, an animation Lottie refuses, bare JSON refused on receive |
| `app/src/test/java/com/firestream/chat/ui/chat/LottieStickerUiTest.kt` | Which renderer draws a Lottie sticker in the bubble, a grid and a preview, and the placeholder for a file not here yet |
| `app/src/test/java/com/firestream/chat/test/LottieFixtures.kt` | `animation`, `tgs`, `was`: hand-built Lottie stickers that Lottie parses and draws |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerDownloadsTest.kt` | The hash mismatch, the refusals, a repeat receive, and a receive during a refused archive's undo |
| `app/src/test/java/com/firestream/chat/data/repository/MessageRepositoryStickerGifSendTest.kt` | What is queued for a sticker and a GIF, the shared pack kinds, the GIF size guard |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirebaseStickerObjectSourceTest.kt` | Look up first, upload when missing, an upload refused because the object exists by now |
| `app/src/test/java/com/firestream/chat/data/outbox/OutboxSenderTest.kt` | The second send of a sticker uploads nothing; a GIF is never compressed; both resume points |
| `app/src/test/java/com/firestream/chat/data/sticker/WhatsAppStickerFolderTest.kt` | The folder filter and sort |
| `app/src/test/java/com/firestream/chat/data/local/dao/StickerDaoTest.kt` | Ordering queries and the transaction methods; tombstones, the compare-and-set mark, the newer-only merge, two packs with one import key, the words of a sticker on an edit and on a restore |
| `app/src/test/java/com/firestream/chat/data/repository/StickerRepositoryImplTest.kt` | Grouping, de-duplication, a refused archive, pack edits; the tombstone, the fetch of a missing file, viewing and installing a pack; a made sticker's pack, emojis and refusals |
| `app/src/test/java/com/firestream/chat/data/repository/StickerRepositoryTestFactory.kt` | `newStickerRepository` with mocked collaborators |
| `app/src/test/java/com/firestream/chat/data/worker/StickerSyncWorkerTest.kt` | Pending to synced, each file uploaded once, the delete, a pack changed during its upload, the verdicts |
| `app/src/test/java/com/firestream/chat/data/worker/StickerSyncSchedulerTest.kt` | The unique work's name, policy, constraint and backoff; nothing queued while every pack is synced |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerLibrarySyncTest.kt` | When the listener runs, whose manifests are merged, nothing written after a sign-out, a sign-out that finishes though its caller is cancelled |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerNameSyncTest.kt` | Who is asked for, each condition alone; an answer leaves a person's words and the pack alone; a skipped, malformed or missing record; a refusal; the switch going off during a run |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerNameAnswerTest.kt` | The answer check as a table: too long, too many, not a list, an emoji that is a word |
| `app/src/test/java/com/firestream/chat/data/worker/StickerNameWorkerTest.kt` | The verdict of a naming run |
| `app/src/test/java/com/firestream/chat/data/worker/StickerNameSchedulerTest.kt` | The unique work's name, policy, constraint and backoff; nothing queued while naming is off |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirestoreStickerNameSourceTest.kt` | The request's fields, create only when absent, the read from the server, a refusal |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerUploadsTest.kt` | One upload for two callers at once, the url kept on the row |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerManifestTest.kt` | What a manifest carries, and what of one is refused |
| `app/src/testFirebase/java/com/firestream/chat/data/remote/firebase/FirestoreStickerPackSourceTest.kt` | The document round trip, the encoded import key, a document of any shape, the listener's changes |
| `app/src/test/java/com/firestream/chat/ui/stickers/StickerPackPreviewViewModelTest.kt` | Load, add, already in the library, a second look-up dropping the first |
| `app/src/test/java/com/firestream/chat/ui/stickers/StickerPackSheetTest.kt` | The preview's states, the *View pack* row, the fetch when a cell shows a sticker without a file |
| `app/src/test/java/com/firestream/chat/ui/stickers/StickerDetailSheetTest.kt` | The sticker sheet: the words of both groups, a sticker with none, a sticker that is not in the library, the rows in the manager and in a chat |
| `app/src/test/java/com/firestream/chat/ui/stickers/StickerPreviewTest.kt` | The sticker at the top of the sheet, and its tap to enlarge |
| `app/src/test/java/com/firestream/chat/ui/stickers/StickerLabelsTest.kt` | The two lines of a list row |
| `app/src/test/java/com/firestream/chat/test/WebpFixtures.kt` | Builders for WebP, EXIF and zip test bytes |
| `app/src/test/java/com/firestream/chat/ui/stickers/StickerLibraryViewModelTest.kt` | Both selections, merge, delete of a selection, the switch, a dropped order and one that fails, a sticker selection across packs and each of its actions, the edit of one sticker's words, both import routes, the new-only filter and when its mark moves, the summary line |
| `app/src/test/java/com/firestream/chat/ui/stickers/StickerLibraryScreenTest.kt` | The empty state, the loading state, the **+** menu, the two groups and the switch, the selection bar with its merge and delete questions, the tab row, a drag inside a group, the grid of every sticker, the bar of a sticker selection in both grids |
| `app/src/test/java/com/firestream/chat/ui/stickers/StickerWordsEditorTest.kt` | The edit of one sticker's words: add, repeat, remove, save, the automatic group and *Use as mine*, the limits |
| `app/src/test/java/com/firestream/chat/domain/util/StickerWordsTest.kt` | The cleaning and the caps of names and emojis |
| `app/src/test/java/com/firestream/chat/ui/stickers/WhatsAppImportScreenTest.kt` | The *Show all* switch: absent before a first import, the newer files only, nothing new |
| `app/src/test/java/com/firestream/chat/domain/util/StickerGeometryTest.kt` | The fit, the zoom and the offset, the crop's limits, the outline's width and ring |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerEncoderTest.kt` | The size loop: the first quality that fits, nothing lower tried, a sticker too large at every quality |
| `app/src/test/java/com/firestream/chat/data/sticker/StickerMakerTest.kt` | Real pixels: the trim, the outline, the draft's files, where a crop lands on the canvas, the path fence |
| `app/src/test/java/com/firestream/chat/ui/stickers/create/StickerCreateViewModelTest.kt` | Which picture the choices amount to, the crop's reset and limits, the emoji cap, the names, the pack choice, one save |
| `app/src/test/java/com/firestream/chat/ui/stickers/create/StickerCreateScreenTest.kt` | What the maker offers with and without a cutout, the pack and emoji chips |
| `app/src/test/java/com/firestream/chat/domain/util/StickerSearchTest.kt` | Tag matching, the variation selector, one result per sticker, what earns suggestions. The text search as a table (prefix, two words, umlauts, `ß`, the ranking, a pack-name hit, no repeats), and the manager's sections |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatStickerManagersTest.kt` | The library mirror, `sendSticker` with `markUsed`, the favourite toggle and its fetch for a sticker the library lacks |
| `app/src/test/java/com/firestream/chat/ui/chat/KeyboardContentReceiverTest.kt` | The composer field's `EditorInfo` names the picture types, and a `commitContent` on its connection reaches the callback |
| `app/src/test/java/com/firestream/chat/ui/chat/ChatMessageSenderKeyboardContentTest.kt` | A keyboard GIF is sent as a GIF, any other picture is saved and sent as a sticker, and the keyboard's grant is always released |
| `app/src/test/java/com/firestream/chat/ui/chat/ComposerPickerPanelTest.kt` | The island and backspace key, the empty library, which pack id a pick carries, frozen Recents, the suggestion strip, the search field's focus, the compact emoji strip, a query surviving a move |
| `app/src/test/java/com/firestream/chat/test/fakes/StickerRepositoryMocks.kt` | `emptyStickerRepository`, `testSticker`, `testStickerPack` |

**Entry points:** Settings → Storage → *Stickers*, or the manage button of the Stickers tab's pack row → `Routes.STICKERS` → `StickerLibraryScreen` → `StickerLibraryViewModel` → `StickerRepository.importFrom`. **Making one:** *Create* in the **+** menu there, or the **+** of the Stickers tab's pack row → `Routes.STICKER_CREATE` → `StickerCreateScreen` → `StickerRepository.prepareStickerDraft` → `StickerMaker.prepare`, then *Save* → `createSticker` → `StickerMaker.render` → `StickerFiles.store`. In a chat: the emoji button → `ComposerPickerPanel` → *Stickers* → `ChatViewModel.sendSticker`. **From the keyboard:** `KeyboardContentReceiver` → `ChatViewModel.sendKeyboardContent` → `ChatMessageSender.sendKeyboardContent` → `MessageRepository.sendGifMessage`, or `StickerRepository.saveSticker` and then `sendStickerMessage`.

**Sending:** `MessageRepository.sendStickerMessage` / `sendGifMessage` → the outbox (`OutboxWorker` → `OutboxSender.send`) → `MessageWriter.write`. **Receiving:** `MessageRepositoryImpl.reconcileRawMessage` → `MediaFileManager.downloadFor` → `StickerDownloads.ensureLocal` for a sticker, `DocumentFiles` for a GIF. The chat-open scan and `MediaBackfillWorker` take the same route. **A Klipy pick:** `MessageRepository.sendOnlineMedia` → the outbox, where every upload step is skipped for a row that has its `mediaUrl` → `MessageWriter.write`. On every device `MediaFileManager.downloadFor` returns no file for it, and the bubble plays from the url. It is picked in `GifTab` or the Stickers tab's online section → `ChatViewModel.sendOnlineMedia` → `ChatMessageSender.sendOnlineMedia`, then `OnlineMediaViewModel.onSent` → `OnlineMediaRepository.reportShare`.

**Backup:** any pack change in `StickerRepositoryImpl` → `StickerSyncScheduler.syncIfPending` → `StickerSyncWorker` → `StickerUploads.ensureUploaded` per sticker → `StickerPackSource.writePack` → `StickerDao.markSynced`. **Restore:** collecting `StickerRepository.observePacks` → `StickerLibrarySync.whileObserved` → `StickerPackSource.observeOwnPacks` → `StickerDao.applyRemotePack`. A row's file: `LibraryStickerImage` → `LocalStickerFetcher` → `StickerRepository.ensureFile` → `StickerObjectSource.urlIfPresent` → `StickerDownloads.ensureLocal`. **A shared pack:** a tap on a sticker bubble → `StickerActionsSheet` → `StickerDetailSheet` → *View pack* → `StickerPackSheet` → `StickerRepository.viewPack` / `installPack`.

**Automatic names:** the switch in `AutoNamingRow` → `StickerLibraryViewModel.setAutoNaming` → `StickerRepository.setAutoNaming` → `PreferencesDataStore.setAutoNameStickers` → `StickerNameScheduler.runIfWanted` → `StickerNameWorker` → `StickerNameSync.run` → `StickerDao.getNameCandidates` → `StickerNameSource.fetch`, then `request` when the backend has no record → later runs → `StickerNameAnswer.of` → `StickerDao.setAutoName`. A run is also queued when the manager opens (`refreshAutoNames`), when a pack or a sticker is opened to naming, and by `StickerSyncWorker` after a backup that uploaded a file. The answer is written by the naming service on the server owner's computer, not by the app: `tools/sticker-namer/namer.py` → `FirebaseStore.pending` → `Files.read` → `picture.check_hash` and `png_of` → `Engine.ask` → `answer.fields_of` → `FirebaseStore.answer`.

## Adding a feature here

Create an entry only when the feature spans 4+ packages. Otherwise let the package layout speak for itself. New entries follow the same shape: one-paragraph description → table of files with one-line roles → entry point.

# FireStream Chat — Product Specification

This document is the product-level feature list for **FireStream**, a real-time Android messaging app with end-to-end encryption.

### Core Messaging

- **1-on-1 Chat**: Text messaging with real-time syncing.
- **Media Support**: Send and receive images, voice messages, and generic documents. Includes a fullscreen image viewer and voice media player with adjustable playback speed. Local-first media pipeline: images are compressed (`ImageCompressor`), stored locally (`MediaFileManager` at `filesDir/media/{chatId}/`), displayed immediately from local files, and uploaded to Firebase Storage with a progress overlay. `MediaBackfillWorker` runs on first launch to download existing media. Full quality opt-in via DataStore preference (what the recipient gets); a separate "Keep Original Images" preference makes the sender's own local copy the untouched input instead of the encoding, so a photo taken with the in-app camera — which exists nowhere else — is not lost to compression. **Image Preview with Caption**: Gallery/camera image selection opens a fullscreen preview screen (`ImagePreviewScreen`) with pinch-to-zoom and an optional caption text field before sending (WhatsApp-style). Captions are stored in the message `content` field and displayed below the image in message bubbles. Chat list previews show `📷 caption` for captioned images.
- **Sticker Manager**: Settings → Storage → *Stickers*, or the gear at the end of the Stickers tab's pack row, opens the sticker library. It has two tabs, *Packs* and *All stickers*. The **+** in its top bar makes a sticker from a photo or imports from WhatsApp or from files. *Packs* lists the packs in two groups: *In the picker row*, and *Behind the WhatsApp thumbnail* for the packs that share the picker's *WhatsApp* entry. A pack's *Own thumbnail* switch moves it between the groups. A pack is dragged by its handle to reorder it inside its group. A long press selects packs to merge into one, or to delete. *All stickers* is one grid of every sticker with a title per pack and a search by emoji, by a word for one, or by pack name. A long press there selects stickers across packs, to move them to a pack, make a new pack of them, add them to the favourites, or delete them from the library. A pack's own grid offers the same. The WhatsApp import shows the stickers that arrived since the last import, and a *Show all* switch shows the whole folder.
- **Automatic sticker names**: the manager's *Packs* tab starts with the switch *Name my stickers automatically*, which is off until its owner switches it on and says first what it does. With it on, the pictures of the library's WebP stickers are read by a naming service that the person who runs the server keeps, and each gets an English and a German name, search words, the text on it and emojis. They sit beside the owner's own words and never change them. A sticker made in the app is left out, a pack's menu has *Name automatically* to leave a pack out, and a selection of stickers has *Name now* and *Do not name automatically*. The edit sheet shows what was found and offers *Use as mine*. *All stickers* has the filters *No name* and *Named automatically*. A backend without the service shows none of this.
- **End-to-End Encryption (E2EE)**: 1:1 chats are always end-to-end encrypted in `firebase` release builds using the **Signal Protocol** (v1 `MessageEnvelope` for text, message edits, locations, reply targets, mentions, and hidden sticker references) and chunked **AES-256-GCM** (`MediaCrypto`, 64 KiB chunks) for photos, videos, video thumbnails, voice notes, documents, and GIFs. A rotating 50-key one-time pre-key pool is claimed atomically via `claimPreKeyBundle`, incoming paths share a per-message lock, and push notifications reconcile locally to show decrypted previews. Settings → Privacy shows a read-only *End-to-End Encryption · Always on for 1:1 chats* status row (tappable for a 1:1 vs group explanation) with no opt-out toggle. Group and broadcast chats remain plaintext. Debug builds (`BuildConfig.DEBUG`) and the `pocketbase` flavor (`BuildConfig.SUPPORTS_SIGNAL = false`) do not encrypt.
- **Read Receipts Status**:
  - **Sent** (Single gray tick): Message reached the server.
  - **Delivered** (Double gray tick): Message reached the recipient's device.
  - **Read** (Double blue tick): Recipient opened and viewed the conversation.
  - **Privacy Control**: Users can disable read receipts (Bidirectional enforcement: if disabled by either user, both users see only up to the Delivered status).
- **Typing Indicators**: Real-time "typing..." status. In group chats the typing row shows the avatar of each participant currently typing.
- **Voice Dictation**: Composer microphone button uses the Android system `SpeechRecognizer` to dictate into the input field. Dictation language is selectable in Settings → Chat (German / English). Devices without an offline language pack surface a clear error rather than failing silently.

### Message Interactions

- **Reply**: Swipe-to-reply or long-press context menu to quote/reply to specific messages. Reply previews show an inline thumbnail when the quoted message is an image.
- **React**: Emoji reactions on messages (map of userId → emoji).
- **Forward**: Share messages to other active chats.
- **Star**: Bookmark messages.
- **Edit/Delete**: Edit a previously sent message or delete it entirely for both parties (soft-delete with `deletedAt` timestamp).
- **Message Info**: View exact delivery and read timestamps for participants.
- **Link Previews**: Automatic rich preview card generation for URLs included in messages. `LinkPreviewSource` parses Open Graph and Twitter Card meta tags; falls back to `WebPagePreviewCapture` (off-screen WebView screenshot) when no image metadata is available. Results are LRU-cached.
- **Location Sharing**: Send a location pin as a `LOCATION` message with `latitude`/`longitude` coordinates via `LocationPickerSheet`. Rendered as a map preview in the message bubble.
- **Polls**: Create and vote on polls within group or individual chats. Supports multiple-choice, anonymous voting, and manual close.
- **Mentions**: `@username` and `@everyone` support in group chats. Mentioned users receive targeted notifications.

### Group Chats

- **Create Groups**: Multi-participant group chats with a name and avatar.
- **Group Roles**: Three-tier role system — `OWNER`, `ADMIN`, `MEMBER`.
- **Group Permissions**: Configurable per-chat policies controlling who can send messages, edit group info, add members, and create polls. Announcement Mode restricts sending to admins only.
- **Group Management**: Update group name, avatar, and description. Transfer ownership, promote/demote admins, remove members.
- **Invite Links & QR Codes**: Generate a shareable invite link and QR code for joining a group. Links can be revoked.
- **Member Approval**: Optionally require admin approval before new members join via invite link. Approval/rejection workflow for pending members.
- **Leave Group**: Any non-owner member can leave. Owners must transfer ownership first.

### Broadcast Lists

- **One-Way Messaging**: Send a message to multiple recipients simultaneously. Recipients receive the message as an individual chat — they cannot see other recipients.
- **Broadcast Chat Type**: Implemented as a distinct `ChatType.BROADCAST`. The chat list shows a campaign icon to distinguish broadcasts from regular chats.
- **Read Receipts Hidden**: No delivery/read tracking for broadcast messages.

### Voice and Video Calls

- **1-to-1 Calls**: Real-time calls using WebRTC. There is one kind of call. The phone icon in a 1:1 chat starts it with the camera off, the camera icon with it on, and each side switches its own camera during the call.
- **Call Screen**: Always dark. The other person fills the screen, as video once a frame of their camera has arrived and as avatar, name and timer otherwise. The own picture is a rounded tile that follows a drag, snaps to the nearest corner, and swaps with the other picture on a tap. The controls are a floating dock: camera, flip, microphone, audio route, hang up. While any video shows, the dock and the top bar hide after four seconds and a tap brings them back.
- **Answering**: An incoming video call offers *Decline*, *Voice only* and *With video*. A voice call offers *Decline* and *Answer*. On a locked phone and from the notification a call is answered with the camera off.
- **Camera Permission**: Asked when a call starts as video and when the camera button is first tapped. A refusal leaves the call running with the camera off.
- **Docked Call**: A swipe up on the call screen, its arrow or the back button docks the call over its chat. The chat opens with the call under the top bar, and the thread and the composer below stay usable. A voice call rests as a strip (name, time, camera, microphone, hang up) and a call with video as a card (the other person's picture with the own one in a corner, and every control). A tap on the strip or a drag changes the size. Pulling the card down, or its *Full screen* button, goes back to the call screen. The docked call shows only in the call's own chat, and an incoming ring cannot be docked. A call that ends while docked says *Call ended* for a moment.
- **Picture-in-Picture**: Leaving the app from the call screen while video shows keeps the call in a small window that draws the other person. A docked call has no small window. The camera runs only while the call screen, that window or the docked call is visible, and pauses one second after the last of them left.
- **Older Apps**: A call to an app without video calls runs as a voice call. The camera button is disabled and one line says why.
- **Signaling**: Call state (ringing, connected, ended) is coordinated via Firestore. SDP offer/answer and ICE candidates are exchanged through dedicated call documents.
- **FCM Wake-Up**: Incoming calls trigger a high-priority FCM push notification so the callee's device wakes up even in the background.
- **Lock-Screen UI**: `CallActivity` is a separate Activity (not part of the NavHost) to support rendering on the lock screen.
- **Full-Screen Notification Access**: On Android 14 and later a call shows over the lock screen only with the special access *Full screen notifications*. While it is off, the main screen shows a card above the bottom bar that says why, with *Open settings* and *Not now*. The card goes when the access is on, and *Not now* keeps it away for good. Settings → Notifications has the row *Full-screen call alerts*, which shows *On* or *Off* and opens the same system page. Below Android 14 neither is shown. Without the access a call and a timer alarm still ring as a notification.
- **In-Call Controls**: Mute microphone, and pick the audio route — earpiece, speaker, Bluetooth headset, or wired headset. With only the earpiece and the speaker available the control is a plain speaker toggle; a connected headset adds a picker sheet. A headset connected mid-call takes the audio automatically; unplugging it falls back to the earpiece.
- **Call Log**: Dedicated Calls tab (next to Chats in the bottom nav) shows a history of incoming, outgoing, and missed calls sourced from call-type messages in the Room database. A video call's row and its bubble in the chat show a camera icon, say *video call*, and call back with video.

### Shared Lists

- **List Types**: Three list types — `CHECKLIST`, `SHOPPING`, and `GENERIC` (with bullet/number/dash/none style options).
- **List Items**: Each item has text, check state, optional quantity/unit fields, order index, and the ID of the user who added it.
- **Sharing**: Lists can be shared into one or more chats as a `LIST` message bubble. Recipients see the live list state and can interact with items.
- **Diff & Sync**: Client-side `ListDiff` accumulates mutations (add, update, reorder, check, remove, title change, type change). A 30-second debounce in `ListDetailViewModel` sends a single update bubble to all `sharedChatIds`.
- **History**: Every mutation is recorded via `ObserveListHistoryUseCase` / `FirestoreListHistorySource`. History is written fire-and-forget with a `SupervisorJob` scope so it never blocks the main flow.
- **Undo**: Removed items are filtered from the display via a `pendingRemoval` set; the actual `removeItem()` call fires only on snackbar dismiss.
- **Unshared Lists**: Lists that have been unshared from a chat show a locked-state indicator in the `ListBubble`.

### Organization & User Management

- **Local & Global Search**: Full-text search support to locate messages either within a specific conversation or globally across all chats.
- **Shared Media**: Dedicated screens in User Profile to browse shared images.
- **Online/Last Seen Presence**: Live presence backed by Firebase Realtime Database (`RealtimePresenceSource`). `AppLifecycleObserver` (process-level `DefaultLifecycleObserver` registered on `ProcessLifecycleOwner`) manages the online/offline transition — this eliminates false-offline flickers during Activity transitions (e.g. opening `CallActivity`, permission dialogs). `syncPresenceToFirestore` Cloud Function mirrors RTDB state to Firestore for abrupt-disconnect cases. Privacy controls exist to configure who can view the last seen status.
- **Profile Setup**: Phone-number authentication with profile creation (Display Name, Status Text, Avatar URL).
- **Blocking Mechanism**: Block/unblock users to prevent communication.
- **Encrypted Chat Backup & Restore**: Passphrase-protected (PBKDF2-HMAC-SHA256 + HKDF-SHA256 + AES-256-GCM) encrypted backups in Firebase Storage under `backups/{uid}/`. Managed from Settings → Chats → *Chat Backup* (`BackupScreen`), with a minimum 12-character passphrase, determinate stage progress, legacy media completeness tracking, and optional Daily/Weekly automatic backups on Wi-Fi (or mobile data when opted in) when battery isn't low (`BackupWorker`). `AppDatabase` and pre-E2EE legacy media are backed up, while `SignalDatabase` is never backed up. Fresh installs with an existing remote backup present `RestoreBackupScreen` after sign-in and restore lazily on demand for legacy and encrypted media. A host-side Admin SDK script (`scripts/scrub-plaintext.mjs`) safely scrubs legacy 1:1 plaintext from Firestore and Storage once every active user's backup is verified.
- **Share Intent**: External share intents (text or media) are routed through a `SharePickerScreen` so users can forward content into any chat.

### Distribution & Updates

- **Sideload distribution**: APKs are published to GitHub Releases by a tag-driven CI workflow (`.github/workflows/release-apk.yml`). Pushing a `v*` tag builds the signed `firebase` APK by default and attaches it plus the matching `latest-firebase.json` manifest to a GitHub Release; pocketbase is opt-in via manual `workflow_dispatch` (see [`docs/RELEASING.md`](RELEASING.md#selecting-flavors)). The Play Store is not part of the distribution path.
- **In-app updater**: A 24-hour `UpdateCheckWorker` (unmetered network constraint) plus instant release-triggered FCM topic pokes (`app_updates_<flavor>`, sent by `scripts/send-update-push.mjs` after `release-apk.yml` publishes when `FCM_SERVICE_ACCOUNT_JSON` is configured) fetch the manifest at the GitHub "latest release" alias URL baked into `BuildConfig.UPDATE_MANIFEST_URL`. When the manifest's `versionCode` exceeds the installed one, a low-priority "App updates" notification is posted (or, when *Auto-download updates on Wi-Fi* is opted in, `ApkDownloadWorker` downloads the APK over Wi-Fi with resumable retries and posts *Update ready*); tapping opens Settings → Check for updates or the system installer. No nag dialogs on app start.
- **Manual check**: Settings → Help also exposes a "Check for updates" row above "App Version" for on-demand checks. The dialog shows release notes and a download progress bar.
- **Verified install**: Downloads land in `cacheDir/apk_updates/`, are SHA-256 verified against the manifest, and handed to the system installer via FileProvider + `ACTION_VIEW`. The app declares `REQUEST_INSTALL_PACKAGES`; users grant "Install unknown apps" once on first install.
- **Release signing**: Production APKs are signed with a single CI keystore (passwords + base64 keystore stored in GitHub Secrets). Local `assembleRelease` falls back to the debug keystore when those env vars / `local.properties` keys are absent — see [RELEASING.md](RELEASING.md) for the one-time setup.

---

**See also:** [ARCHITECTURE.md](ARCHITECTURE.md) for how these features are implemented, [BACKLOG.md](BACKLOG.md) for upcoming work, [RELEASING.md](RELEASING.md) for the release pipeline.

# FireStream Chat — Backlog

Open, unshipped work only: features, enhancements, and ideas that have **not** landed yet.

- **Shipped history** lives in [`CHANGELOG.md`](../CHANGELOG.md) (what changed, when, why) and the current product surface in [`SPEC.md`](SPEC.md). This file deliberately keeps no "already implemented" list — that parallel list is what rotted its predecessor.
- **Deferred/declined refactors** with a recorded reason live in [`TECH_DEBT.md`](../TECH_DEBT.md), not here. This file is for work nobody has ruled on yet.
- **Testing requirements** for anything built from this list are in [`TESTING.md`](TESTING.md).
- **Shipped but unverified** work — code that landed but whose on-device check never ran —
  is the one exception to "unshipped only"; it sits in *Pending on-device verification* below.

Items carry their old roadmap number in parentheses (e.g. `3.4`) so external references still resolve. Ordering within a section implies no priority.

**When an item ships, delete it from this file** — ideally as part of cutting the release that shipped it (see the `changelog-release` skill).

---

## Pending on-device verification

Code that has **shipped** but whose behaviour nobody has confirmed on real hardware.
It is not a feature gap and not tech debt — it is an unfinished check, and it is listed
here because a cloud agent has no other way to learn that the work is not fully done.
Delete an item once it has been verified (or once a fix for what the check found ships).

### Full-screen alerts carryover across in-app updates (2026-12-12)

`ApkInstaller` now installs via `PackageInstaller.Session` (`ApkInstallReceiver` + `ApkInstallActivity`) and sets `USE_FULL_SCREEN_INTENT` to `PERMISSION_STATE_GRANTED` on Android 14+ when already granted. Robolectric tests cover session params on API 33/34, streaming/commit/abandon, `SecurityException` fallback, and receiver confirmation launch. Verify on an Android 14+ device:

1. With *Full screen notifications* enabled (*Settings → Notifications → Full-screen call alerts* shows **On**), install an in-app update from **Settings → Check for updates** and confirm the toggle stays **On** after the app restarts.
2. Repeat by tapping the **Update ready** notification while the app is backgrounded — confirm the system installer dialog opens and *Full-screen call alerts* stays **On**.
3. With *Full screen notifications* turned **Off**, install an in-app update and confirm it stays **Off** (not silently enabled).

### Image delivery optimization & 3-tier quality controls (2026-12-12)

`docs/plans/done/image-delivery-optimization.md` Phases 1–4. JVM, Robolectric, Room migration (`36 → 37`), and Cloud Functions tests cover Signal non-blocking init/caching, `MediaCrypto`, resumable `Range` downloads + MediaStore streaming, `MediaBackfillScheduler`/`MediaBackfillWorker`, `MediaUploadLimiter`, `MediaDownloadState` bubble UI, ≤ 3 KiB inline WebP previews, 3-tier `ImageQuality` + `ImageMetadataStripper`, and `europe-west1` push trigger co-location. Verify on hardware & deploy:

1. Deploy Cloud Functions (`firebase deploy --only functions`), confirm via `firebase functions:list` that old `us-central1` Firestore triggers (`sendPushNotification`, `sendReactionPushNotification`, `sendCallPushNotification`) were removed (no duplicate push triggers), and inspect the Firebase Storage bucket region (Firebase Console → Storage → Files / Bucket details or `gcloud storage buckets describe gs://<bucket>`) to confirm whether blobs are already in Europe (`europe-west1` / `eur3`) or `us-*`.
2. Two phones on mobile data (weak LTE/throttled), release build (1:1 E2EE): measure send → recipient visible latency for `Standard`, `High`, and `Original` (with `Include Photo Metadata` OFF and ON) and confirm `Original` file size matches the camera file (not 10–18 MB) and strips GPS/camera EXIF when OFF (while keeping *Keep Original Images* local copy untouched).
3. Recipient with `Auto-download Media = WiFi only` on mobile data: confirm blurred inline preview + Download button with file size appears (no fake spinner), tapping downloads with determinate progress ring, and airplane-mode interruption shows Retry and resumes from partial bytes on reconnect.
4. Recipient with `Auto-download Media = Always` and app backgrounded: send photo, wait 10–15 s, tap notification → confirm no 30 s frozen-socket hang.
5. Send a 5-photo batch on mobile data: confirm photos arrive smoothly one/two at a time instead of stalling together.
6. Confirm `sendPushNotification` fires once (no duplicates) after moving to `europe-west1`.

### Push-triggered app updates & auto-download hardening (2026-11-30)

App-side topic subscription (`app_updates_<flavor>`), `FCMService` poke handling, `ApkDownloader` pre-download SHA-256 short-circuit, `ApkDownloadWorker` network retries + background notification fallback, `AppUpdateRepositoryImpl` stale-installed filtering, and `scripts/send-update-push.mjs` are all covered by JVM/Robolectric/Node tests. One-time setup & hardware check remaining:

1. Create a minimal Google Cloud service account with only **Firebase Cloud Messaging API Admin** (`roles/firebasecloudmessaging.admin`) and save its JSON key as GitHub Actions secret `FCM_SERVICE_ACCOUNT_JSON` (see `docs/RELEASING.md`) to activate instant push delivery on future releases.
2. On a phone with `v2.3.0+` and *Auto-download updates on Wi-Fi* enabled, cut the next release and confirm the phone receives the `app_update` push, downloads in the background with a progress notification, posts *Update ready*, and clears the Settings row cleanly after installing from the notification.

### Reliable background backups, Wi-Fi enforcement, and resumability (2026-11-27)

`docs/plans/done/backup-reliability.md`. JVM and Robolectric tests cover the resumable `keyGen` ledger, bounded 3× parallelism, live constraint replacement, foreground `BackupWorker` promotion/fallback, `BackupViewModel`, and `BackupScreen` UI states. Verify on hardware:

1. Start *Back up now* on Wi-Fi, lock the screen / switch apps, and confirm the *Backing up chats* progress notification stays live and the backup completes in the background.
2. Start *Back up now* on Wi-Fi (with *Back up over mobile data* off), turn Wi-Fi off mid-run, and confirm uploads pause immediately (no mobile data usage), the screen shows *Waiting for Wi-Fi…*, and reconnecting to Wi-Fi resumes from already-uploaded legacy media without starting from 0.
3. While *Waiting for Wi-Fi…* is shown, flip *Back up over mobile data* on and confirm the backup starts immediately over cellular; flip it off mid-run and confirm it pauses again.
4. Tap **Cancel** in *Chat Backup* and from the manual backup notification; confirm the run stops cleanly while leaving any Daily/Weekly automatic backup schedule intact.

### Full 1:1 E2EE, encrypted backups, and plaintext scrub (2026-11-25)

`docs/plans/e2e-encryption.md` Phases 1–4 (Steps 1–9). JVM, Robolectric, Cloud Functions, Firestore rules, and `scripts/scrub-plaintext.test.mjs` tests cover the migrations, pre-key pool, locked receive path, v1 envelope, chunked AES-256-GCM media, encrypted edits, passphrase backup/restore, Settings status row, and scrub safety gate. Before running Step 9's plaintext scrub on production data:

1. Deploy `functions` (`claimPreKeyBundle`), `firestore.rules`, and `storage.rules` (diffing `storage.rules` against the currently deployed Firebase Console rules first).
2. Install the **firebase release** build on both phones. Confirm Settings → Privacy shows the read-only *End-to-End Encryption · Always on for 1:1 chats* row (tapping opens the 1:1 vs group info dialog) with no opt-out toggle.
3. Send text, photo, HD photo, video + thumbnail, voice note, document, GIF, location, sticker, forward, and edit in a 1:1 chat. Verify Firestore holds zero plaintext metadata and Storage holds `.enc` blobs (`application/octet-stream`), and that cold-start FCM notifications show decrypted previews.
4. On both phones: set a passphrase in Settings → Chat Backup, run *Back up now*, and verify both report `All legacy media backed up ✓`. Test a real fresh-install restore on a wiped/test install (confirming text, stars, legacy media, and Phase-2 encrypted media all recover).
5. Run `node scripts/scrub-plaintext.mjs --users <uid1,uid2>` (dry-run) to confirm the safety gate passes, then run `--execute --users <uid1,uid2>` to erase legacy 1:1 plaintext while leaving group chats and `.enc` blobs intact.

### The message sync asks for the tail (2026-10-10)

`docs/plans/message-sync.md` step 1. JVM tests cover the plan, the state table, the sync and the
Firestore questions. Nothing ran on a device. Check it by upgrading over an install, with
`adb logcat -s MessageRepo` open:

1. The first start after the update restores every chat. The line `syncAllChatMessages:` shows
   `restored` equal to `chats`, and `documents` is the whole history.
2. The second start shows `restored=0` and a small `documents`.
3. A message sent to the phone while the app is closed is there after the next start, without
   opening its chat.
4. Start once in flight mode. The line shows `failed` equal to `chats`, and nothing is lost. The
   next start with a network catches up.
5. Search finds an old message.
6. Delete a chat that the other person then writes into again. Its history comes back whole.
7. Read the reads per day in the Firebase console before and after the update.

### The sticker sheet and the list view (2026-10-11)

`docs/plans/sticker-manager-and-names.md` step 7a. JVM and Robolectric tests cover what the sheet
shows, its rows per host, the tap and the selection, and the list rows. Nothing ran on a device.
1. A debug build opens a chat, the sticker manager and the sheet without a crash. `ChatScreen` and
   `StickerLibraryScreen` gained code, and only a device runs the dex verifier. The register
   check of `docs/GOTCHAS.md` on the debug APK gives `ChatScreen` 179, `PackRow` 127 and
   `AllStickersTab` 109, of 255.
2. Chat: tap a sticker your library holds. The sheet shows it large, your names and emojis, and
   *Found automatically* for a named one. A tap on the picture enlarges it, and the sheet scrolls.
3. Chat: tap a received sticker that is in none of your packs. The picture, the star and
   *View pack* show, and no words and no *Edit names and emojis*. `stickerNames/` gets no new
   document.
4. Chat: *Edit names and emojis* opens the edit in the sheet's place. *Save* keeps the names, and
   the sheet shows them the next time. Back closes the edit and returns to the chat.
5. Manager: a tap on a sticker inside a pack and in *All stickers* opens the same sheet, without
   *View pack*. The star adds it to *Favourites* and takes it out. During a selection a tap picks.
6. A sticker whose file is not on the phone yet (after a restore): its sheet shows a broken-image
   mark until the grid has fetched the file. Decide whether that needs a placeholder.
7. *All stickers*: the button beside the search field switches to the list and back. A row shows
   the names in one line and the emojis, search words and text in a second, each cut at one line.
   A sticker without a name shows its emojis and words in the first line, and a row with nothing
   says *No name*. The search and both filters narrow the list like the grid.
8. The list scrolls without a stutter with several hundred stickers. A long press starts a
   selection there, and the top bar's actions work on it.
9. Leave the manager's tab and come back: the list is still the view. Leave the manager and open
   it again: the grid is back.

### The sticker naming service on the PC (2026-10-11)

`docs/plans/sticker-manager-and-names.md` step 7, `tools/sticker-namer/`. Its tests pass on
Python 3.14 with the pinned packages. **Nothing else of it has run:** no engine, no key, no
Firestore, and not `setup.sh`. The first stage of `setup.sh` runs the tests, and
`.github/workflows/sticker-namer.yml` runs them on the push.
1. `bash tools/sticker-namer/setup.sh`, stage 1: the two pinned packages install on this PC's
   Python, and the tests pass. A failure there is a fault in the tool.
2. `evaluate.py` on a folder of about 40 stickers, with `gemma4:26b` and `gemma4:12b`. Neither request
   body in `engine.py` has been sent to an engine. Check that thinking is off (`think: false` for Ollama, `chat_template_kwargs` for
   llama.cpp) and that an answer comes back as the six fields.
3. The service account has the two roles and no other. `firebase_store.py` reads a file and writes
   an answer with them. No test covers that file.
4. One sticker named end to end, as the last stage of the wizard asks. A German and an English
   search find it.
5. With a game on the graphics card, the log says the card is busy, and names arrive after the game
   ends. While a batch runs, `nvidia-smi` shows the model, and it leaves about two minutes after
   the last sticker.
6. With Ollama stopped, requests stay `pending`, and they are answered after it starts again.
   With `MODEL` set to a model Ollama does not have, requests stay `pending` too, and none is
   answered `skipped`.
7. `systemctl --user stop sticker-namer` in the middle of a batch, then `start`: the rest is named,
   and no document is written twice.
8. A reboot: the unit starts with the session, also before the network is up.

### Automatic sticker names (2026-10-11)

`docs/plans/sticker-manager-and-names.md` step 6. JVM and Robolectric tests cover who is asked for,
the answer check, the worker's verdicts, the switch with its notice and the document shape. Nothing
ran on a device, and the rules tests ran only in CI. Items 4 to 8 need the naming service of step 7.
1. **Before the rules are deployed:** the manager's *Packs* tab starts with the row *Name my
   stickers automatically*, off. Switch it on. The notice shows first, and *Switch on* switches it
   on. A moment later the row says that naming is not available. The switch stays on, and nothing
   else in the manager changes.
2. Deploy `firestore.rules`. Open the manager again: the row says *On*.
3. **Before switching on with the real library:** look for stickers you made in the app before
   1.43 and moved out of *My stickers* before the update. The backup of that time does not say
   they were made, so they read as open. Select them → **⋮** → *Do not name automatically*.
4. With the switch on, `stickerNames/` in the Firestore console gets one document per WebP sticker
   whose file is in Storage, with `status`, `format` and `requestedAt` and nothing else. A made
   sticker, a Lottie sticker and a sticker of a pack with *Name automatically* off get none.
5. Switch off, import new stickers: no new document. Switch on again: they are asked for.
6. With the service running, names arrive within minutes of opening the manager. The search finds
   a sticker by its German and its English name. *All stickers* → *Named automatically* shows
   them, and *No name* shows the rest.
7. Edit sheet of a named sticker: *Found automatically* lists what came back. *Use as mine* adds
   the names as chips, *Save* keeps them, and the sticker gets no new request afterwards.
8. Second phone, same account, switch on: it creates no second document for a sticker the first
   phone asked for, and shows the same names.
9. Select a made sticker → *Name now*. The notice names its pack. Switch *Name automatically* on in
   that pack's menu: this one sticker is asked for, and the other made stickers of the pack are not.
10. Sign out and in again: the switch is off.
11. A debug build opens the manager and the pack menu without a crash. Only a device runs the dex
    verifier (`docs/GOTCHAS.md`, the composable parameter ceiling).

### Sticker names and the text search (2026-10-11)

`docs/plans/sticker-manager-and-names.md` step 5. JVM and Robolectric tests cover the search, the
limits, the manifest, the restore rule and the chips. Nothing ran on a device.
1. Install over the previous build. The sticker library is empty for a moment and comes back from
   the backup, with every pack, its order and its thumbnail switch.
2. Sticker maker: *Add names* sits beside *Add emoji* and opens a field. Each name becomes a chip,
   the keyboard's Done adds one, and the field stays for the next. The keyboard does not cover the
   field. Save the sticker.
3. Stickers tab → search: the start of a word of that name finds the sticker, in capitals or not.
   A name with an umlaut is found without it, and *ß* by *ss*. A pack's name finds its stickers.
   *cat* still finds stickers tagged with a cat emoji, after those found by name.
4. Manager → *All stickers*: the same search, under the pack titles. Long-press one sticker →
   **⋮** → *Edit names and emojis*. The sheet shows the sticker and its chips. Add a name and an
   emoji, remove one, *Save*. With two stickers selected the entry is not offered.
5. The edit sheet with the keyboard open: the field and *Save* stay reachable, and the emoji
   picker opens over the sheet and closes back to it.
6. Second phone, same account: the names typed on the first phone arrive, and the search finds
   the sticker there.
7. Second account: *View pack* on a sticker of a named pack, *Add pack*. The owner's names came
   along.
8. A debug build opens the maker and the edit sheet without a crash. Only a device runs the dex
   verifier (`docs/GOTCHAS.md`, the composable parameter ceiling).

### The sticker manager's *All stickers* tab and the new-only WhatsApp import (2026-10-10)

`docs/plans/sticker-manager-and-names.md` step 4. JVM tests cover the selection, its actions, the
search and the filter. Nothing ran on a device.

1. *All stickers* shows every sticker under its pack's title, six in a row on the S24 and the
   S25. With several hundred stickers the grid scrolls without a stutter.
2. The search finds by an emoji, by a word for one (*cat*, *Katze*) and by a pack's name. The
   keyboard does not cover the last row of the grid.
3. A long press starts a selection, and a tap adds a sticker from another pack. The top bar
   shows the count, *Move to pack*, *Delete from library* and a menu with *New pack from these*
   and *Add to favourites*. All of it fits on a narrow phone.
4. *Move to pack* moves stickers from two packs into a third. *New pack from these* makes the
   pack, and the stickers are gone from their old packs.
5. *Delete from library* asks once. The stickers leave every pack and the favourites, and a
   WhatsApp import with *Show all* and *Select all* does not bring them back.
6. A pack's own grid has the same bar, plus *Remove from pack* in the menu.
7. Import from WhatsApp, then open *From WhatsApp* again: the grid says *Nothing new*. Receive
   a sticker in WhatsApp and open it again: only that sticker is shown. *Show all* shows the
   whole folder.
8. Close the WhatsApp view without importing and open it again: the same new files are shown.
9. A debug build opens both grids without a crash (`docs/GOTCHAS.md`, the dex verifier).

### The sticker manager's *Packs* tab (2026-10-10)

`docs/plans/sticker-manager-and-names.md` step 3. JVM tests cover the groups, the switch, the
selection bar and the rule a drag follows. No test drags a row, and nothing ran on a device.

1. Settings → Storage → *Stickers* opens the manager with the tabs *Packs* and *All stickers*.
2. The **+** in the top bar offers *Create*, *From WhatsApp* and *From files*, and each works.
3. Turn on the switch at the right edge of a WhatsApp pack's row. The pack moves to
   *In the picker row*, and the Stickers tab of a chat shows its thumbnail. Turn it off again.
   The name, the count and the publisher of a pack are readable on a narrow phone.
4. Drag a pack by the handle at the left of its row, inside its group. The row stays where it was dropped, also after
   leaving the screen and coming back. A row cannot be dropped into the other group.
5. With several dozen packs, drag one to the edge of the list: the list scrolls.
6. A long press selects a pack, and a tap adds another. *Merge* asks for a name and makes one
   pack with the stickers of both. *Delete* names the count of stickers and asks once.
7. *Favourites* and *Saved stickers* have no switch and cannot be selected.
8. On a narrow phone a pack's name, its switch, the menu and the handle fit in one row, and a
   tap beside the switch opens the pack.
9. A debug build opens the manager without a crash. Only a device runs the dex verifier
   (`docs/GOTCHAS.md`).

### The *WhatsApp* entry of the sticker row (2026-10-10)

`docs/plans/sticker-manager-and-names.md` step 2. JVM tests cover the row's order, the sections and
the pack id a pick carries. Nothing ran on a device. Install over the build before it, so the
library restores from the backup:

1. The Stickers tab's row shows Recents, the favourites, one *WhatsApp* entry with a chat-bubble
   icon, then the packs that were not imported from WhatsApp.
2. *WhatsApp* opens a grid with a title for every pack of four or more stickers and a *More*
   section last. It scrolls smoothly with several hundred stickers.
3. Send a sticker from a titled section and one from *More*. *View pack* on each message shows the
   sticker's own pack.
4. A long press on a sticker there adds it to the favourites.
5. The gear at the end of the row opens the sticker library. Back returns to the chat.
6. A debug build opens the Stickers tab without a crash. Only a device runs the dex verifier
   (`docs/GOTCHAS.md`).

### The prompt for full-screen notifications (2026-10-09)

`docs/plans/video-calls.md` step 5b. JVM tests cover the rule, the access check against a mocked
`NotificationManager`, the card and the settings row. Nothing ran on a device. On a phone with
Android 14 or later:

1. Switch *Full screen notifications* off for the app in the system settings and open the app.
   The card shows above the bottom bar on all three tabs, and the tab's content and its floating
   button sit above it.
2. *Open settings* opens the app's *Full screen notifications* page, not the general
   notification settings. Back returns to the app.
3. Switch the access on there and return. The card is gone without a restart.
4. With the access on and the display off, an incoming call wakes the display and shows the call
   screen. A timer alarm does the same.
5. With the access off, a call still rings as a notification.
6. *Not now* takes the card away, and it stays away after the app is killed and reopened.
7. Settings → Notifications → *Full-screen call alerts* says *Off*, opens the same page, and
   says *On* after the return.
8. Open the Lists tab's chat picker while the card shows. The card hides under the picker and
   comes back when it closes.

### Calls after the video work moved onto `CallSession` (2026-10-09)

`docs/plans/video-calls.md` step 5a. The video work of steps 1 to 5 now runs in main's
`CallSession`, with `PeerSession` as the connection, and no call has run on a device since. JVM
tests cover the session, the camera switch and the connection against fakes. The WebRTC side,
`WebRtcCallLocalMedia`, has no test. The lists below from steps 1 to 5 still apply, and so does
*Calls — teardown, ringing, answering and the call log*. On top of them, with a phone and the
emulator:
1. **Deploy `firestore.rules` first.** Without it every call placed from this build is refused,
   because the call document carries `video`. A camera or microphone switch must not fail
   either: `adb logcat -s CallMediaPublisher` stays silent during a video call.
2. A voice call and a video call in each direction connect, with sound both ways.
3. Cancel a call while it is being placed. Let a call ring out. Both end on both phones, and the
   next call starts normally.
4. Hang up while the camera runs, from each side, a few times. The camera indicator goes out, the
   app does not crash, and the next call's camera opens.
5. Switch the camera on and off quickly, several times, and flip it. The self view follows, and
   the other side shows the avatar while it is off.
6. Kill the app on the phone that is called, then call it with video. The fallback ring says
   *Incoming Video Call*, its Decline ends the ring on the caller's side, and a tap on it rings
   in the call screen with the two answer buttons.
7. Rotate the phone under the permission prompt of a video call. The call is still placed.
8. Call a phone that runs the released app. The call runs as a voice call, the camera button is
   disabled, and the released app does not crash when it answers.
9. Open and close ten calls in a row. Memory does not climb: each call releases its connection
   (`PeerSession.close()` now disposes it).
10. Hang up with the camera on. The other side's sound stops at once, and a video or a voice
    message played right after sounds normal, not in call mode.
11. Answer a video ring from the notification's *Answer*, on an unlocked phone with the camera
    permission. The call starts with the camera off. Watch whether the camera indicator flashes
    first: the stage can come on screen, and start the ring's preview, a moment before the
    answer reaches the service.
12. The rules tests have not run: `npm test` in `firestore-rules-tests/` needs the Firestore
    emulator. Run them before the rules are deployed.

### Voice calls after the `PeerSession` move (2026-10-03)

`docs/plans/video-calls.md` step 1 (`da97e8c3`). The connection handling moved from `CallService`
into `PeerSession`, and no call has run on a device since. JVM tests cover the session against a
mocked `PeerConnection`. These need a phone and the emulator:
1. One voice call in each direction connects, with audio both ways, and the timer runs.
2. `adb logcat -s PeerSession` shows `Connected: direct (…)` or `Connected: relayed (…)`, or a
   `Path: …` line right after `Connected: path not known yet`.
3. Hang up from each side, decline, and let a call ring out. Each ends on both phones, and the
   next call starts normally.
4. Hang up at the moment the call connects, a few times. Media audio afterwards (a video, a voice
   message) plays through the speaker at normal quality, not in call mode.

### The call's kind in the push, the call document and the call log (2026-10-04)

`docs/plans/video-calls.md` step 2. Nothing starts a call as video until step 4, so these wait for
it. The app upgrade wipes the local message database (`AppDatabase` 29 → 30), and messages sync
back from Firestore.
1. After the upgrade, chats and the call log fill again, and old call entries read as voice calls.
2. `firebase deploy --only functions`, then a voice call still rings with *Incoming Voice Call*.
3. With step 4: a call started as video rings with *Incoming Video Call*, and its `CALL` message
   in Firestore has `video: true`.
4. With step 4, before the functions are deployed: the ring starts as *Incoming Voice Call* and
   changes to *Incoming Video Call* without a second vibration or a second full-screen launch.

### The camera and the video line of a call (2026-10-04)

`docs/plans/video-calls.md` step 3. A call between two phones with this build negotiates a video
line, and `CallService` can run the camera. No screen switches the camera on until step 4, so
items 3 to 9 wait for it. JVM tests cover the session, the camera lifecycle and the views against
mocks. Offer and answer between this build and a released one ran on the emulator with a probe
app, without media. Nothing else here has run on a device, and the plan's two emulator checks were
not made.
1. A voice call in each direction still connects with audio both ways, between two phones with
   this build. `adb logcat -s PeerSession` shows no `Session failed` line. Both user documents
   carry `callVideoLine: true` after the apps started once.
2. **An older build as the partner.** A voice call between this build and a build from before
   video calls connects in each direction, with audio both ways, and stays up for a minute. The
   older phone's user document has no `callVideoLine`. Mute on this build during the call: the
   older build does not hang up. An older build crashes on an offer with a video line, so this is
   the check that it is offered none and that its call document is left alone after the answer.
3. **Renderer (plan risk 1).** Two video tiles that overlap, with rounded corners, draw correctly
   on the emulator and on a phone. If `VideoTextureViewRenderer` does not, only
   `CallVideoSinks.createView` changes: it returns a plain `View`.
4. **The emulator's camera (plan risk 3).** `LocalCamera` opens the emulator's camera and the other
   phone shows its picture. If it does not, the emulator joins with its camera off.
5. Camera on mid-call from each side: the other side shows the picture, and the system's camera
   indicator is on. Camera off: the avatar comes back and the indicator goes out.
6. Flip: the back camera shows, and the self view is no longer mirrored.
7. Leave the call screen with the camera on: the indicator goes out, and the other side shows the
   avatar. Come back: the picture returns without a tap.
8. Refuse the `CAMERA` permission, then switch the camera on: the call goes on with sound.
9. While video shows on either side, the audio is on the speaker and a hand over the proximity
   sensor does not blank the screen. With a headset connected the audio stays on the headset.
10. Hang up with the camera on, a few times, and start the next call at once. The indicator goes
    out, nothing crashes, and the next call's camera opens.
11. Mute in one call and hang up. The next call starts with the microphone button not muted.
12. A call placed with the network switched to a slow one still rings within a few seconds. The
    ring waits at most three seconds for the callee's `callVideoLine`, and the call then runs
    without video.

Known limit, not a check: a phone that goes back to a build from before video calls keeps
`callVideoLine: true` on its user document. A call to it crashes it until it updates again.

### The call screen with video (2026-10-04)

`docs/plans/video-calls.md` step 4. The stage, the camera permission, picture-in-picture and the
entry points are new. Robolectric tests draw the stage from plain state with a box in place of a
video tile. No video view, no camera and no picture-in-picture window has run on a device or an
emulator, and items 3 to 9 of the list above are checked through this screen.
1. The camera icon in a 1:1 chat asks for the microphone and the camera, shows *Calling…* at
   once, then the own preview behind the name. The other phone rings with *Incoming Video Call*
   and offers *Decline*, *Voice only* and *With video*.
2. *With video* connects with both pictures. *Voice only* connects with the caller's picture only,
   and a preview that showed during the ring goes off.
3. The self view drags, snaps to the nearest corner, and never rests under the dock. A tap on it
   swaps the two pictures. Rounded corners clip the video.
4. With video showing, the dock and the top bar hide after four seconds and a tap brings them
   back. With both cameras off they stay.
5. The first frame: the avatar stays until the other side's picture has arrived, with no black
   flash in between.
6. Start as voice, then switch the camera on: the permission is asked once. Refuse it: one toast,
   and the call goes on.
7. The home gesture goes into picture-in-picture while video shows, and the small window draws
   only the other person. Closing the window pauses the camera. The *minimise* arrow and the back
   button dock the call, see the next list.
8. A video call to a locked phone offers only *Answer* and connects with the camera off. *Answer*
   in the notification does the same.
9. A call to a phone with an older build: the camera button is disabled, the line under it names
   the reason, and the call starts on the earpiece although it was started as video.
10. Rotate the phone or switch the system theme while *Calling…* shows: the call is still placed.
    Hang up during *Calling…*: the other phone does not ring, or stops at once.
11. The notification of a running video call is titled *Video Call*.
12. The call log row and the call bubble of a video call show the camera icon and say *video
    call*. Tapping either calls back with video.
13. A debug build opens the stage without a `VerifyError`. `ConnectedScene` and `CallStage` are
    the largest composables there; check their register counts with the `dexdump` recipe in
    `docs/GOTCHAS.md`.

Owed on hardware, from the plan's verification list: two phones on mobile data, a Bluetooth
headset connected during video, and a phone with an older app version as the partner.

### The call docked over its chat (2026-10-04)

`docs/plans/video-calls.md` step 4a. Robolectric tests draw the card and the strip from plain
state, and a unit test covers the one-second visibility rule. Nothing here has run on a device or
an emulator: not the hand-over between the two activities, not the swipe, not the card with a
real video view.
1. During a video call, swipe up on the stage. The chat opens with the call as a card under the
   top bar, after a short slide and fade. Neither picture blinks or freezes, and the camera
   indicator stays on throughout.
2. The swipe does not start from the self tile, the dock or the arrow, and a tap on the stage
   still shows and hides the controls. A swipe from the bottom edge goes home, into
   picture-in-picture, and does not dock.
3. The *minimise* arrow and the back button dock the same way. From an outgoing ring too. An
   incoming ring has neither, and its swipe does nothing.
4. Docking never opens the small picture-in-picture window, also on the second and third time.
5. With the card showing, type and send a message with the keyboard open. The composer stays
   above the keyboard and at least one bubble of the thread stays visible on a small phone.
6. A docked voice call rests as the strip. Switch the camera on there: the permission is asked
   once from the chat, and the strip grows into the card. Switch it off: back to the strip.
7. Push the card up: the strip. Tap the strip: the card. Pull the card down, or tap *Full
   screen*: the stage is back, without a blink.
8. Dock a call on the side that answered. Its chat opens, and no second `CALL` bubble appears
   when the call ends.
9. Dock from a locked phone: the unlock is asked first. Cancel it: the stage stays.
10. Hang up on the other phone while docked: the card says *Call ended* and goes, and no call
    task is left in the recents list. Open the chat again later: no *Call ended*.
11. With a docked video call, open another chat, then leave the app: the camera indicator goes
    out after about a second each time, and the other side sees the avatar. The notification
    leads back to the stage.
12. Dock while another chat is open in the main activity, and while the app's main task was
    closed: the call's chat opens in both cases, and back from it does not land on the stage.
13. A debug build opens a chat without a `VerifyError`. `ChatScreen` hosts `DockedCall`; check its
    register count, and `DockedCard`'s, with the `dexdump` recipe in `docs/GOTCHAS.md`.
14. Scroll up in the chat, start a call from it, and dock: the thread is where it was left. Open
    the other person's profile from the docked chat, go to the stage through the notification,
    and dock again: the chat is back, and one press of back leaves it.
15. Dock, leave the app, and let the other side hang up. On return the strip says *Call ended*
    for a moment, however long ago the call ended. Decide whether that is wanted.

### The Cloudflare relay for calls (2026-10-04)

**Open item, with the owner: the TURN credentials.** Release 1.41.0 ships without the relay.
`getTurnCredentials` is not deployed, and the project holds neither `CLOUDFLARE_TURN_KEY_ID` nor
`CLOUDFLARE_TURN_API_TOKEN` (read from the live project on 2026-10-09). The owner provides the
Cloudflare TURN key later and then runs check 1. Until then every install connects a call only
where a direct path exists.

`docs/plans/video-calls.md` step 5. A call takes its relay from the `getTurnCredentials` function,
and the app carries no other relay. **Until that function is deployed with its two secrets, this
build has no relay at all:** a call connects only where a direct path exists,
so a phone and the emulator, or two phones on mobile data, may not connect. Nothing ran on a device
and the function was never deployed or called. JVM tests cover the provider, the reading of the
function's answer and the order of the waits.
1. Create a TURN key in the Cloudflare dashboard. Run `firebase functions:secrets:set
   CLOUDFLARE_TURN_KEY_ID` and `… CLOUDFLARE_TURN_API_TOKEN`, then `firebase deploy --only
   functions`. The deploy goes through and lists `getTurnCredentials`.
2. One call on mobile data connects, and `adb logcat -s PeerSession` shows `Connected: relayed
   (local relay, …) through turn:turn.cloudflare.com:…` or the same as a `Path:` line. If the line
   says *relayed* without a server, WebRTC does not report the server on this path, and the
   candidate's address has to be compared with Cloudflare's by hand.
3. The first call after an app start rings without a visible extra wait, on Wi-Fi and on mobile
   data. `adb logcat -s IceServerProvider` stays silent.
4. Answer an incoming call from the notification with the app not running. It connects, and it
   connects through the relay when the phone is on mobile data.
5. Before the deploy: a call still rings within three seconds, `IceServerProvider` logs one
   warning, and a call between two phones on one Wi-Fi connects directly.
6. Read the function's log in the Firebase console after a few calls. It shows no token, no
   username and no credential.
7. Cloudflare's answer lists several STUN and TURN URLs. Check that the time from the answer to
   *connected* stays under about two seconds on Wi-Fi.
8. Answer a call in the last three seconds of its ring, on a slow connection. The side that
   answers waits up to three seconds for the relay's servers before it writes the answer, and the
   caller's ring timeout keeps running meanwhile. If the caller gives up while the other side
   says *Connecting*, the wait on the answering side needs a shorter bound.

### Picker search above the keyboard (2026-10-07)

`ComposerPickerPanel` search layouts. Robolectric covers the strip, the hoisted state and the
layout decision. No test runs a real keyboard, so nothing about the insets has been seen.
1. Emoji tab → search button: the keyboard opens at once. One row of results and the search
   field sit directly on the keyboard, and the composer stays visible above them.
2. Pick two emoji from the strip: both land in the composer and the search stays open.
   The backspace key in the search row deletes from the composer.
3. Back hides the keyboard: the full emoji panel returns, filtered by the query. Tap the field:
   the strip comes back. A second Back closes the search.
4. Tap the composer during an emoji search: the search closes and the keyboard types into the message.
5. Stickers tab → search button: the picker slides up to just below the top bar, the keyboard
   opens under it, and the conversation and composer are hidden. Nothing behind it takes a tap.
6. Pick a sticker from that search: it is sent, and the picker and keyboard close.
7. Back with the keyboard down, or the field's ×: the overlay slides away and the Stickers tab is
   back in the keyboard's place.
8. Rotate during each search, and repeat once in split screen.

### The GIFs tab and the online stickers (2026-10-05)

`docs/plans/stickers-and-gifs.md` steps 10 and 11. JVM and Robolectric tests cover the
ViewModel, the tabs with stand-in results, the send and Klipy's API against a mock server.
Nothing ran against Klipy, on a device or an emulator. A build needs `klipyApiKey` in
`local.properties`.
1. A build without a key: the emoji panel has two tabs, and the Stickers tab's pack row has
   no *Online* entry.
2. With a key, the first open of the GIFs tab shows the notice and the app contacts no Klipy
   host before *Continue*. The notice does not come back after a restart, and the Stickers
   tab's *Online* entry does not show it again.
3. The GIFs tab shows trending GIFs that play, in two columns, and loads more at the end of
   the grid. Its search button slides the picker up to just below the top bar, as a sticker
   search does (*Picker search above the keyboard*). The field reads *Search KLIPY*, and a
   search replaces the grid after a short pause in typing.
4. A tap sends the GIF. It plays in the bubble on both phones. Nothing new is in Storage or
   under `filesDir`, and the app contacts only `api.klipy.com` and Klipy's three media hosts.
5. Stickers tab → *Online*: Klipy's stickers show with a transparent background, and a tap
   sends one. A long press does nothing. The sent sticker's bubble opens no sheet, and the
   sticker is not under Recents.
6. A sticker search shows the library's results first and *More online* under them. With no
   match in the library the section is still there.
7. A GIF or an online sticker picked from a search is sent, and the picker and the keyboard
   close. A pick made without a search leaves the picker open.
8. Without a connection the tab says so and offers *Try again*, which loads once the
   connection is back.
9. Klipy's share report: with the real key, check in the Partner Panel that a sent pick is
   counted. The body's encoding is unverified.
10. A testing key allows 100 requests an hour. Type a long query and check that one request
   goes out per pause, not per letter.
11. A debug build opens a chat and the emoji panel without a `VerifyError`. The dex register
    check for `ChatScreen` reads 180 after the merge into main (`docs/GOTCHAS.md`).

### GIFs and stickers from the keyboard (2026-10-04)

`docs/plans/stickers-and-gifs.md` step 9. Checked on the emulator (API 36, Gboard with a
hardware keyboard, so its floating toolbar): a GIF and a sticker from Gboard's palette were
each sent and arrived. Nothing ran on a phone.
1. Gboard as an on-screen keyboard on a phone: its GIF and sticker tabs are offered in the
   composer, and a pick is sent at once. Text typed before the pick stays in the composer.
2. Samsung's keyboard: it is reported to refuse content in Compose fields. Check whether its
   GIF and sticker buttons are live in the composer, and what a pick does.
3. A Gboard sticker keeps its transparency in the bubble and is in the Stickers tab
   afterwards, under Recents and in the *Saved* pack. The same sticker sent twice is one
   entry there.
4. A Bitmoji or another large keyboard sticker: it is sent, scaled to 512 px on its long edge.
5. While a message is being edited, a keyboard pick is refused and nothing is sent.
6. A `.gif` picked from the gallery goes through the send preview and arrives animated, with
   its caption. Cropped or drawn on in the preview, it arrives as a still photo.
7. A `.gif` shared into the app from another app arrives animated. One over 8 MB is refused
   with *GIFs over 8 MB can't be sent*.

### The sticker maker (2026-10-04)

`docs/plans/stickers-and-gifs.md` step 8. JVM and Robolectric tests cover the geometry, the
trim, the outline, the size loop with a stand-in encoder, the repository and the screen's
states. ML Kit's cutout, the platform's WebP encoder and the pinch never ran. Nothing ran on
a device.
1. Settings → Storage → *Stickers* → **+** → *Create*, and the **+** at the end of the Stickers
   tab's pack row, both open the maker, and the photo picker opens with it.
2. The first cutout on a phone waits for Play services to fetch the model
   (`SubjectCutout`, at most 45 seconds). Check a fresh install: the cutout arrives, or the
   screen says that no subject was cut out and a second try works once the model is there.
3. The cutout follows the subject. *Outline* puts a white edge around it, round at corners
   and without gaps around thin parts such as hair or fingers.
4. *Original* shows the whole photo. A pinch and a drag crop it, and the picture cannot be
   dragged off an edge it fills.
5. The saved sticker looks like the preview, with a transparent background, in the library,
   in the Stickers tab and in a chat on a second account.
6. The file under `filesDir/stickers/` is a WebP of 512 × 512 and at most 100 KB. A detailed
   photo still saves, at a lower quality.
7. *Add emoji* opens the emoji sheet. The sticker is found by its emoji in the Stickers tab's
   search and in the suggestion strip.
8. A second sticker joins *My stickers* without asking. The pack is in `stickerPacks/` in the
   Firestore console after the save, and the file under `stickers/` in Storage.
9. On a phone without Play services, or the pocketbase flavor on one: the maker offers the
   photo and the crop, and no cutout.
10. A debug build opens the maker and a chat. `ChatScreen` gained one parameter, and only a
    device runs the dex verifier (`docs/GOTCHAS.md`, register pressure).

### Lottie stickers (2026-10-04)

`docs/plans/stickers-and-gifs.md` step 7. JVM and Robolectric tests cover the container, the
import, the receive path and which renderer draws a sticker. One real `.was` from the owner's
phone was read and drawn in a scratch test. Nothing ran on a device.
1. *From WhatsApp* lists the `.was` files among the `.webp` ones, each as a cell with an
   animation mark. Importing one puts it into a pack named after its pack id (`SchoolDays`).
2. The imported sticker shows its first frame in the library, the Stickers tab, the pack row
   and the suggestion strip. Its emojis find it in the search.
3. Sent to a second account, it plays in the bubble on both sides, on the chat background,
   and loops. The reply, forward and starred previews show the first frame.
4. *From files* with a Telegram `.tgs`: it imports, plays and sends the same way.
5. Scroll a chat with a dozen Lottie stickers on a mid-range phone. Each bubble plays its own
   animation, and nothing pauses the ones off screen but leaving the composition.
6. After a reinstall, a restored Lottie sticker shows grey, then its first frame.
7. A release build plays them too: R8 runs over Lottie there, and only its consumer rules
   keep what it needs.

### Sticker library and import (2026-10-03)

`docs/plans/stickers-and-gifs.md` steps 1–2. JVM/Robolectric tests cover the parsers, the import
and the screen's state. Nothing has run on a device:
1. Settings → Storage → *Stickers* → **+** → *From WhatsApp*. The folder picker opens inside
   `Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Stickers`, or says why it cannot.
   Android may refuse a grant for a folder under `Android/media`; if it does, the route needs
   another way in.
2. The grid lists the folder newest first and stays smooth with a few thousand files.
   *Select all*, then *Import N*: the summary line is right and the packs come out grouped by
   the pack each sticker names. Stickers without metadata land in one *WhatsApp* pack.
3. Import the same selection again: nothing is added.
4. *From files* with a `.webp` and a `.wastickers` archive, then with a photo: the photo is
   counted as not imported.
5. Rename, move up, move down and delete a pack. In a pack, long-press to select, move to
   another pack, remove.
6. WhatsApp Business keeps its stickers under `com.whatsapp.w4b`. The picker does not open
   there by itself; navigate to it by hand and import.

### Sticker and GIF bubbles (2026-10-03)

`docs/plans/stickers-and-gifs.md` step 4. Robolectric covers which branch draws a message. No
JVM test decodes a frame, and no screen sends either type before step 5, so check these with it:
1. An animated sticker and a GIF play in the chat. A static sticker keeps its transparency on
   both themes.
2. A sticker has no bubble behind it. Time and ticks sit under it, and the jump highlight frames it.
3. A reply to a sticker or a GIF, the forward preview and the starred list show a still first frame.
4. Link previews and avatars do not animate.
5. A chat with many animated bubbles scrolls smoothly.
6. A debug build opens a chat. `MessageBubble` is close to the dex register ceiling
   (`docs/GOTCHAS.md`), and only a device runs the verifier.

### Sticker backup, restore and shared packs (2026-10-04)

`docs/plans/stickers-and-gifs.md` step 6. JVM and Robolectric tests cover the merge rules, the
worker, the restore and the sheets against mocked backends. Nothing ran against Firestore or on a
device. **First deploy `firestore.rules`**: until then every manifest write is refused, the sync
run fails, and the packs stay pending.
1. Import a pack, then look at `stickerPacks/` in the Firestore console. There is one document per
   pack, with `ownerId`, the pack's fields and a `stickers` array. An imported pack's `importKey`
   reads percent-encoded (`wa%3A…%00…`).
2. Add a favourite and delete a pack. The favourites document changes and the deleted pack's
   document is gone.
3. Clear the app's data, or reinstall, and sign in. Open a chat and the Stickers tab: the packs and
   the favourites return, in their order. Each sticker shows a grey placeholder first and then its
   picture. A sticker can be sent once its picture shows.
4. Import the same WhatsApp stickers again after the restore. No second pack appears.
5. On a fresh install, add a favourite before opening a chat for the first time. After the restore
   there is still one favourites shelf, holding the new favourite and the restored ones.
6. With a second account: receive a sticker sent from a pack, tap it, *View pack*. The sheet shows
   the pack's name and stickers. *Add pack* puts it in the library, and the sheet then says the pack
   is in your library. A sticker from the favourites or from the loose stickers has no *View pack*.
7. View a pack whose owner has deleted it: the sheet says the pack is no longer available.
8. The first backup of a large library. WorkManager stops a run after ten minutes, and the next run
   continues with the files that are left. Check that the packs do end up synced, and how long it takes.
9. Sign out and sign in as another account on the same phone. The first account's packs and recents
   are gone, and the second account's packs arrive.
10. A debug build opens a chat and the sticker sheet. `ChatScreen` gained code, and only a device runs
    the dex verifier (`docs/GOTCHAS.md`).

### Stickers tab in the composer (2026-10-04)

`docs/plans/stickers-and-gifs.md` step 5. JVM and Robolectric tests cover the search, the managers
and the panel's logic. Nothing ran on a device, and no test draws a real sticker file.
1. The emoji button opens the panel with an island: *Emoji* and *Stickers*. The search button, the
   island and the backspace key sit left-aligned in that order.
2. *Stickers* shows Recents, the favourites, the *WhatsApp* entry, then each pack with its own thumbnail. A tap sends the sticker and it appears
   at once, with a clock while offline. An empty library shows *Import stickers*, which opens the library.
3. Between two accounts: a static and an animated sticker arrive with transparency and animation.
   The chat list and the notification say *Sticker*. Forwarding one works. Nothing new is in the gallery.
4. Send the same sticker twice and confirm one object under `stickers/` in Storage. This needs the
   Storage rule from step 3 of the plan.
5. Kill the app during a send. The outbox finishes it.
6. A long press in the grid adds a sticker to the favourites, and a second one takes it out. A
   snackbar says which. Check that it is visible above the panel.
7. Tap a received sticker's bubble: the sheet offers *Add to favourites*, and the sticker then shows
   in the favourites shelf.
8. Search *cat* in the Stickers tab. Stickers tagged with a cat emoji show. The keyboard that opens
   for the search field must not close the panel.
9. Type one emoji that tags a sticker. The strip shows above the composer. A pick sends the sticker
   and clears the composer. Typing a second character hides the strip.
   A sticker the keyboard suggests for that emoji (Gboard's sticker bar) also clears it.
10. Recents does not reorder while the panel stays open, and does after it is reopened.
11. A debug build opens a chat and the panel. `ChatScreen` gained code, and only a device runs the
    dex verifier (`docs/GOTCHAS.md`).

### File messages — card, open with, previews, send sheet (2026-09-27)

`docs/plans/file-handling.md` steps 1–7. JVM/Robolectric tests cover the logic; these need two
phones, with auto-download on:
1. Send a `.txt`, a `.pdf` (several pages), a `.docx`, an `.mp3` and a `.apk` from the attachment
   sheet. The send sheet shows name, type and size; a caption arrives with the file.
2. On the **receiver**, each arrives as a card with the right badge, name and size, and downloads
   by itself (no "Tap to download" left once it lands). This is the fix: before it, no document
   ever downloaded.
3. The `.txt` shows its first 10 lines; *Show more* / *Show less* work; a text file over 32 KB says
   where the preview ends. The `.pdf` shows the top of page 1, the page count and an excerpt; a
   scanned PDF shows the page but no text; a password-protected one shows just the card.
4. Tap each card: the *Open with* chooser lists apps that handle that type, and the chosen app opens
   the file with its **original name**. The `.apk` asks "Open this file?" first.
5. Long-press → *Save to Downloads*: the file appears in Files → Downloads under its own name;
   the snackbar's *Open* works. *Share file* shares the file itself (e.g. into Gmail as an attachment).
6. The `.mp3` plays inline with its length shown before play, on both phones.
7. The **sender** can open its own file right after sending, and again after it is SENT (the kept
   copy, not a re-download). Share a PDF *into* FireStream from Files: it arrives with its real name.
8. Pick a file over 100 MB: the sheet refuses it and Send stays disabled.

### Send addressing — the repository decides who a send is for (2026-10-03)

Shipped in 1.36.1 (`d63ae9b1`, `7abdf337`, `f411a330`, `58de0f05`); nothing has
been on hardware. The JVM tests prove which target each row records. Only a device proves that
the people a message is for can read it. Encryption is off in debug builds, so every check needs
a **release build of the firebase flavor** (where 1:1 E2EE is always on), on at least two
phones plus a third account for the group:

- (a) Receive a message in a group, tap its notification, send a reply from the screen that
  opens → a second member, not only the notification's sender, can read it.
- (b) Forward a message into a group → every member can read it.
- (c) Fresh install, sign in, open a chat from Contacts before the chat list has synced, send →
  the message goes through, or the banner *"This chat isn't ready yet"* shows and no bubble
  appears. It is never delivered as plaintext to a 1:1.
- (d) Let a message fail in a 1:1 chat (flight mode until it gives up, or a blocked recipient),
  then retry it → it reaches the same person. A failed **timer** is different: its retry shows a
  banner and the bubble stays failed, which is the known gap in `TECH_DEBT.md` (*A failed timer
  shows a retry button that cannot retry it*), not a bug to file.
- (e) With one group member blocked, send into the group → the send is not refused. This one
  holds in any build, debug included.

### Multi-character emoji render as one glyph (2026-09-20)

`d175db8e` made `EMOJI_REGEX` match whole emoji sequences so `addEmojiSpans` stops splitting
them. The JVM tests prove the span ranges; only a device proves the glyph. In a chat, from the
emoji panel: pick ❤️‍🔥, 👨‍👩‍👧, 👍🏽, 🇺🇸 and 1️⃣ — each must show as **one** glyph in the composer,
in the sent bubble, and in an emoji-only bubble (the large size path). Long-press-drag one of
them to a bigger size and the whole glyph must scale, not just its first half. Backspace over
each must delete the whole emoji in one press.

Also receive 🙂‍↕️ and 🙂‍↔️ typed from a phone keyboard (not in our panel): the bubble must
show the one nodding/shaking face, not 🙂 followed by an arrow.

### Call audio routes — Bluetooth and wired headsets (2026-09-20)

Shipped in 1.35.0 (`eb241341`, `81fab393`, `b1fbb029`); nothing has been on
hardware. The Bluetooth path is **untestable on the emulator** — it has no Bluetooth stack, so no
device ever appears in `availableCommunicationDevices` and the picker never shows a third row. The
JVM tests cover the policy, the router's bookkeeping and the sheet's rows; none of them proves the
OS actually moves the audio. Needs the phone plus a Bluetooth headset and a wired (or USB-C) one:

- (a) Headset connected **before** the call → audio is on the headset from the first second, both
  as caller and as callee.
- (b) Connect the headset **mid-call** → audio switches to it automatically, even if speaker had
  been picked by hand.
- (c) Disconnect mid-call → audio falls back to the **earpiece**, never the speaker, and holding
  the phone to the face blanks the screen again (proximity follows the playing route).
- (d) With three routes available the button opens a sheet; pick each row in turn and the audio
  follows. On Bluetooth the check mark and the button icon lag the tap by up to ~1 s — that is the
  SCO link coming up and is **correct**, not a bug to file.
- (e) After hanging up, play something in Spotify → it comes out at full A2DP quality, not the
  8 kHz SCO link (this is what proves `clearCommunicationDevice()` ran on the exit path).
- (f) The same with a wired / USB-C headset: plugged in before the call, plugged in mid-call,
  and yanked mid-call. An A2DP-only Bluetooth *headphone* (music profile, no hands-free) correctly
  never appears as a route — the stock dialer cannot use it either.

### "Keep Original Images" (2026-09-18)

The unit tests pin the pipeline (encoding uploaded, input copied, one persist), not what
the copy looks like on a phone. With the setting on, on a device with a second device as
recipient:
1. Take a photo with the in-app camera, send it Standard → your own bubble and the
   fullscreen viewer must show it at full resolution with the right orientation (the copy
   keeps its EXIF, the encoding never had any); the recipient's copy must be 1600 px.
2. Same photo sent High or Original → the recipient's copy matches the chosen tier
   (High up to 4096 px, or Original untouched/metadata-stripped); yours is still the
   untouched file (compare byte sizes in Files: yours keeps the camera's EXIF block even
   when *Include Photo Metadata* is OFF).
3. Send a PNG or HEIC gallery pick → it must render in the bubble, the viewer and in
   Google Photos under `Pictures/FireStream Images/` with its native `.png`/`.heic`
   extension.
4. Flight mode, send a photo, kill the app, go online → the retry must upload the
   encoding, not the original (the row persists nothing until the upload is through).

### Presence: no online flash on a push, "Online" while typing, stale typing bounded (2026-09-18)

Shipped and on `main`; nothing has been on hardware. RTDB's
write queue and Firestore's listener cannot be exercised under Robolectric — the unit tests pin
the write gating, the derived header rule and the expiry timer. Two devices, B's presence
watched from A's open chat with B:
1. **No flash.** B opens the app on a bad connection (airplane mode, or a hotspot with no
   upstream) for a few seconds, backgrounds it, then A sends B a message → A's header must not
   flick to "Online" when the push reaches B. Before, the queued online/offline pair flushed on
   B's reconnect and A saw "Online" for an instant.
2. **Typing shows online.** B backgrounds the app for a minute or two (so B's RTDB socket has
   dropped), reopens the chat and starts typing at once → A's header reads "Online" no later
   than the typing dots appear, even while B's presence flag is still on its way.
3. **Stale typing ends.** B types, then B's connection is cut mid-typing (airplane mode) → A's
   dots, and the "Online" they imply, disappear within about ten seconds without any further
   message in the chat.

### Emoji insertion at the caret (2026-09-18)

Shipped in `39ebf89`. Robolectric drives the caption bar end to end, but a real IME is
what the composer actually faces, and the caption field changed from the plain-String
`BasicTextField` to the `TextFieldValue` one to hold a caret at all — the same conversion
whose composing-region handling once caused a `restartInput` loop (`docs/GOTCHAS.md`).
On a device, with Gboard and its predictive bar live:

- **Mid-sentence insertion.** Type a sentence in the composer, tap between two words,
  open the panel and pick an emoji: it lands at the caret, the caret sits after it, and
  typing continues there. Repeat with a word selected — the emoji replaces the selection.
- **The panel's backspace.** With the caret mid-text, the key deletes in front of it, and
  a flag or a ZWJ family emoji goes in a single press, not code point by code point.
- **A long-pressed size survives a later edit.** Insert an oversized emoji, then type and
  delete text before it: the emoji must keep its size rather than hand it to a neighbour.
- **The caption field still types normally.** In the send preview, type a caption with
  predictive text and an autocorrect, insert an emoji mid-caption, and confirm the field
  never loses input or flickers — that is what a restartInput loop would look like.

### Client-set message ids and the if-absent retry (offline outbox step 1, 2026-09-11)

Shipped in `68a53e75`; nothing has been on hardware. Firestore's transaction, its
`waitForPendingWrites()` flush and `MetadataChanges.INCLUDE` cannot run under Robolectric,
so the unit tests pin only which SDK call each attempt makes. Check on a device, upgrading
over an existing install, with a second device as recipient:
1. Send a text online → the tick must appear no later than before (the ack now arrives as a
   metadata-only event; if it looks slower, `MetadataChanges.INCLUDE` is not reaching the
   listener).
2. Send, kill the app the instant it goes online, reopen the chat → the row must heal to
   sent on its own (acknowledged echo), no retry needed, and the recipient has exactly one copy.
3. Same, but tap retry before the heal → still one copy, and a reaction plus a read tick the
   recipient added beforehand must survive the retry.
4. Airplane mode → tap retry on a failed message → it must land back at failed within
   30 s, not stay on the clock.
5. (Step 2, `97baf879`) Clear app data or pick a contact never messaged since launch, go
   offline, send a photo → the bubble must stay, marked failed with retry, instead of a
   snackbar and nothing. Reconnect, retry → one copy arrives.
The rest of the outbox checklist is the step-6 section below.

### Encrypt once and the per-contact Signal lock (offline outbox step 4, 2026-09-11)

Shipped in `bcd4426c`; nothing has been on hardware. Upgrade over an existing install:
1. The one-time reset (Room 25 → 27) breaks nothing else: every chat reloads its full history
   on open, already-downloaded photos show without a download spinner, and only unsent or
   failed messages, stars and reminders are gone.
2. Forward a video, a voice note and a location to a second device → thumbnail, duration and
   map point arrive, and the forwarded copy carries no mentions.
3. Airplane mode → forward a photo → leave and reopen the chat (it shows failed) → airplane
   off → retry → it arrives once, without the app trying to re-compress anything.

**Before end-to-end encryption is switched on for the phones.** The switch exists and
defaults to off; these checks belong to the double-check before anyone turns it on.
`SignalManagerTest` runs real libsignal only on the JVM, and the encrypted send path is
tested with `SignalManager` mocked. On a **release** build of the firebase flavor (debug
never encrypts) with Settings → End-to-End Encryption on, two devices:
4. Pick a contact never messaged since the upgrade, send four photos at once plus a text →
   all five decrypt on the recipient.
5. Airplane mode → send a text (fails) → airplane off → retry → the recipient reads it once.
6. Retry after the recipient reinstalled: send a text, kill the sender the instant it goes
   online (the write is lost), reinstall on the recipient, retry → the recipient reads it.
7. The recipient's chat list shows "Message" (or "📷 Photo") for an encrypted last message,
   never its text or caption; the sender's own list still shows the text.
Four open items from the step-4 reviews also belong to that check, two of them blocking:
pre-key replenishment (one fixed-id pre-key, replenished only after a successful decrypt),
the double decrypt between the chat-list sync and the open chat, the stale-bundle race when
a peer re-registers, and the lock tests' 300 ms window
(`docs/plans/offline-outbox.md`, "Before end-to-end encryption is switched on").

### Newer-only chat preview and send timestamps (offline outbox step 5, 2026-09-11)

Shipped in `40023dbc`; nothing has been on hardware. The Firestore preview is now a
transaction, which Robolectric cannot run, so only its body is unit-tested. Two devices:
1. Pick four photos plus a text and send them together → on both phones the chat list shows
   the text, not a photo, and the photos keep the order they were picked in.
2. Right after sending, have the other person start typing → the sender's chat list never
   flicks back to the previous message while the preview write is in flight.
3. Airplane mode → send a text (fails) → send another after reconnecting → retry the first →
   the chat list keeps showing the second.

### The offline outbox — queued sends drained by `OutboxWorker` (step 6, 2026-09-12)

Shipped in `f1b5d887` (the messages-row split, Room 27 → 28) and the step-6 commit; nothing
has been on hardware. Firestore transactions, `MetadataChanges`, WorkManager scheduling and the
foreground promotion cannot be exercised under Robolectric — the unit tests pin which SDK call
each attempt makes, the verdict table and the row's transitions. Test on hardware, **upgrading
over an existing install**, with a second device as recipient:
1. Airplane mode → send a text, an image, a video, a voice note and a location → clock icons →
   airplane off → all tick, and the recipient gets exactly one of each.
2. Same, but leave the chat / swipe the app away / reboot before reconnecting.
3. Send offline, reconnect, kill the app mid-upload of a video → it resumes, no duplicate, no
   re-transcode (the row keeps the transcoded file and the thumbnail URL).
4. Retry after a lost ack: send, kill the app the instant it goes online → one message, and
   reactions and receipts intact. Have the recipient react to and read it *before* the sender
   comes back — this is the case `waitForPendingWrites()` exists for. Also confirm the known
   legacy duplicate (step 1) only affects rows that predate the upgrade.
5. Delete a queued message while offline, reconnect → it never appears on the recipient, and
   the sender's row stays deleted (the tombstone path).
6. Send to a user who blocked you: online → the banner as before; offline → a clock, then
   "failed" once connected (the worker's authoritative check).
7. Release build, two devices (1:1 E2EE always on): a burst of mixed media
   and text offline → all decrypt on the recipient.
8. Compose→SENT latency online, before vs after step 6 (logcat timestamps). Confirm no
   notification flashes for a text send; an upload shows the low-importance "Sending"
   notification while it runs.
9. Give-up: keep a captive-portal Wi-Fi (connected, no Firestore) for the eight attempts
   (about 20 minutes of backoff) → the bubble turns failed; tap retry once online → it sends.

First device pass, 2026-09-14 (phone, mobile data): items 1 and 2 **failed for text** — the
image showed its clock, three texts showed nothing at all until the network came back, and a
text sent on a poor mobile connection was lost after swiping the app away. Not the outbox: the
send was waiting on the typing-off Firestore write before it ever reached the repository
(`d199da08`, gotcha *Never await a backend write in front of an optimistic local insert*).
Re-run 1 and 2 for text, and add the poor-mobile-data variant of 2 (signal bars present, no
server reachable): the text must show its clock at once and survive the swipe.
Item 7 of the plan's §4 checklist is the step-8 section below; item 8 is the step-7 section.

### "Waiting for network…" (offline outbox step 7, 2026-09-12)

Shipped in the step-7 commit; nothing has been on hardware. `AndroidConnectivityObserver`'s
unit test drives the recorded default-network callback itself — Robolectric never dispatches a
real one, and it cannot produce a captive portal at all. On a device:
1. **Captive-portal Wi-Fi shows the hint** (§4 checklist item 8): join a network that holds the
   portal page (a hotel / café, or a phone hotspot with no upstream) → the chat's top bar must
   read "Waiting for network…", not the recipient's "Online", and a send must show the clock.
   This is the case `NET_CAPABILITY_VALIDATED` exists for; a plain `isConnected` check would
   claim the phone is online here.
2. Airplane mode in an open chat → the hint appears within a second or two without leaving the
   chat, and disappears again on reconnect. Nothing about the send changes: the queued message
   still ticks on its own.
3. The message-info sheet of a queued message reads "Waiting to send".

### Received media downloads on reconnect without opening the chat (offline outbox step 8, 2026-09-12)

Shipped in the step-8 commit; nothing has been on hardware. FCM's store-and-forward, the
`FirebaseMessagingService` process budget and WorkManager's network constraint cannot be
exercised under Robolectric — the unit tests pin that a pushed message reaches Room and its
download through the listener's reconcile, and which run a failed download queues. Two devices,
the receiver upgrading over an existing install:
1. **§4 checklist item 7.** Receiver in airplane mode, app swiped away → sender sends a photo →
   receiver: airplane off, do **not** open the app → wait for the notification → open Settings →
   Storage or the file manager: the photo must be under `Pictures/FireStream Images/` (or open the
   chat afterwards and see it render at once, no download spinner). Then the same with the chat
   list open but the chat closed.
2. Same, but with the chat **open** when the network returns → the photo appears exactly once, and
   logcat shows no `reconcileFromPush` line for that message (the listener owns it).
3. Auto-download "Wi-Fi only", receiver on mobile data, chat closed → the notification arrives,
   the photo is not downloaded; join Wi-Fi without opening the app → the queued
   `media-download-retry` run (or the next chat open) fetches it.
4. Kill the network the instant the notification arrives (airplane mode within a second) → a
   `tryAutoDownload: download failed` line, then a `MediaBackfillScheduler: retryDownloads`
   line; airplane off → the photo lands without opening the chat.
5. FCM delivers at least once: if a message ever arrives as two notifications, the chat must
   still show one row.
Known limit: a process killed mid-download (the push handler's budget ran out) is not a
failure, so nothing re-queues it — the daily backfill or the next chat open picks it up.
**Findings:** the sender's ticks going read → delivered → read on a plain online text (the push's
delivery receipt landing after the open chat had read the message, pre-existing, not step 8) was
found on this pass and fixed in `69fcfd89` — a receipt never moves a status backwards, on Firestore
and in Room. Re-check it on the next run: orange ticks must stay orange.

### Image editor — the overlay screen and the sticker/text/shape tabs (Phase 5b, 2026-09-10)

**Nothing in this phase has been on hardware.** More of it is machine-checkable than
Phase 3's was — `OverlayGeometryTest` pins every drag, snap and hit-test on the JVM, and
`ImageEditRasterizerTest` reads the flattened pixels back — but the whole phase is a
gesture over a coordinate mapping, and the two claims it was designed on are claims about
a *hand*. Check in **both orientations**: placements are saved and normalized to the
image, so a rotation mid-placement is a supported path and an untested one.

- **A 26 dp handle with a 48 dp reach is grabbable without occluding what it sits on.**
  *The claim the two-handle design rests on.* Place a small sticker, then try to grab the
  bottom-right (scale) and top-right (rotate) corners. If the handle covers the thing it
  is attached to in practice, the fallback is **the readout pill becoming the drag
  target — not a second left-edge slider**, which would read like the draw screen's width
  control and mean something else entirely.
- **The four-segment island plus the search and delete buttons fit a 390 dp row.** The
  island is icon-only except the active segment for exactly this reason. Check on the
  narrowest device to hand, and check that expanding search still slides the island away
  cleanly and that its × brings it back. Since `edce7fdc` the Text and Shapes tabs show
  no search button at all: switch to each and confirm the row is just the island and
  delete, then switch back to Emoji or Stickers and confirm search returns.
- **The rotate snap feels right, not sticky.** 15° everywhere, 8° of pull on the
  cardinals. Confirm a deliberate 22° tilt stays at 22° and that "exactly square" is easy
  to hit.
- **A drag keeps up with the finger.** Place several objects on a full-resolution photo
  and drag the topmost. Also confirm a second finger landing mid-drag does not tug the
  object to it, and that tapping bare photo deselects. Then place a line of text wider
  than the photo, grab it near one end and drag it several times in the same direction:
  it must keep travelling, not jump back to where each drag began — which it did until
  the grab offset landed, and only on hardware was it noticed.
- **The picker rises above the keyboard.** Open the Text tab and tap the field: the field
  and its Add button must sit just above the keyboard, and the panel must drop back to
  the navigation bar, not float, once the keyboard closes. Repeat with the emoji search.
  Check both gesture and three-button navigation, since the panel takes the union of the
  bar's inset and the keyboard's.
- **The flattened file matches the preview.** Place a sticker, a text run and a shape,
  press Done, and inspect the **written file** via the preview's *Save to Downloads*
  button — not the preview. Check position, size, angle and the text's vertical centring,
  which is the one measurement the two renderers compute by different routes.
- **Long text wraps the same way in the preview and in the file.** Type a sentence long
  enough to need three or four lines, place it, and confirm it wraps at the photo's width
  on screen rather than running off both sides. Press Done and inspect the written file:
  the same line breaks, every line centred, and the block's vertical centre where the
  preview had it. Then scale it up until a single word no longer fits a line and confirm
  the preview and the file break that word at the same place. Both renderers lay the
  text out through the same `StaticLayout` with font padding off; a `lineHeight` or an
  `includePadding` on either side would separate them, and only a written file shows it.
- **The layer eye does not change the output.** Place objects, press the eye until they
  vanish, press Done, and confirm they are still in the file (§2.7). Re-open and confirm
  it comes back visible.
- **Placements survive a rotation.** Place several, undo one, turn the phone, and confirm
  both the objects and the redo are still there.
- **The stickers look like what they are called.** Twelve hand-written vector designs
  that no test can eyeball — check the heart, the pin and the speech bubble in particular,
  at both thumbnail and placed size.

### Image editor — the picker extraction (Phase 5a, 2026-09-10)

A pure refactor: the ~700-line emoji panel became a shared `ui/chat/picker/` shell
(`PickerPanel`) plus its emoji content (`EmojiTab`), and `EmojiHandlerPanel` is now a
one-tab alias over it so the composer, the reaction sheet and the caption bar call
exactly what they called before. `PickerPanelTest` asserts the structural half — no
island, no delete button, backspace only where a text field is, the quick strip only on
the reaction sheet, a frozen recents order. What it cannot assert is the half that is
**felt**, which is precisely the half a move puts at risk:

- **The long-press size drag still feels the same.** Hold an emoji in the composer and
  drag up: the size readout, the anchored preview panel, and the fade of the *other*
  emoji in that row. Release and confirm the emoji is inserted at the size chosen.
  Hold one in the **last column** too: the panel must sit to the left of it and stay on
  screen at 500%, and the fade must dim exactly that row (`EmojiGridLayout.kt`).
- **The recents block holds still under the finger.** Tap several emoji in quick
  succession without closing the panel; the Recents row must not reorder while it is open.
  Close and reopen and confirm the new order has been picked up.
- **All three hosts are indistinguishable from before.** Composer, reaction sheet
  (long-press a message) and the caption bar in the send preview — the search field
  expanded with no island, the category rail at the bottom, and the same panel height.

### Image editor — the draw screen (Phase 4, 2026-09-10)

**Nothing in this phase has been on hardware either.** More of it is machine-checkable than
Phase 3's was — `DrawImageScreenTest` drives a real pointer across the canvas, and
`ImageEditRasterizerTest` reads the flattened pixels back — but the two questions that
matter most are still hardware questions, and one of them is a privacy question rather
than a cosmetic one. Check in **both orientations**: the drawing is saved and the strokes
are normalized to the image, so a rotation mid-drawing is a supported path and an
untested one.

- **The flattened file redacts what the preview showed as covered.** *The one check
  nothing else can stand in for.* Blur a face or a card number, press Done, and inspect
  the **written file** — not the preview. A blur landing a few pixels off in the JPEG is a
  privacy failure. The installed APK is not debuggable (`run-as: package not debuggable`)
  and `adb root` is refused, so either reinstall
  `app/build/outputs/apk/firebase/debug/app-firebase-debug.apk` and confirm `run-as`
  reaches `cacheDir/edits/`, or route the check through the preview's **Save to Downloads**
  button, which lands the current image where `adb pull` can reach it and tests a real
  user path besides.
- **The layer eye does not change the output.** Draw, press the eye until the strokes
  vanish, press Done, and confirm the strokes are still in the file (§2.7). Then re-open
  the draw screen and confirm it comes back visible.
- **A stroke keeps up with the finger on a full-resolution photo.** The preview decodes at
  1600 px; drawing on a 12 MP original is where a dropped frame would show. Check a fast
  scribble and a slow curve, and that a second finger landing mid-stroke does not tug the
  line to it.
- **A blur is coarse enough to actually redact.** The mosaic is 48 blocks across the long
  edge. Blur a face at a realistic size and confirm the result reads as redacted rather
  than as softened, and that the blocks look the same size in the preview and in the file.
- **Pen survives a blur drawn over it.** Circle something, then blur across the circle;
  the circle must still be there, because blur is painted under the annotation layer.
- **A drawing survives a rotation.** Draw several strokes, undo one, turn the phone, and
  confirm both the strokes and the redo are still there. A long scribble is thinned on
  save (`StrokeGeometry.MAX_SAVED_POINTS`) — confirm the thinning is invisible in practice.

### Image editor — the adjust screen (Phase 3, 2026-09-09)

**Nothing in this phase has been on hardware.** Every item below is a gesture over a
coordinate mapping, which is exactly the class of bug a Robolectric test passes through:
`AdjustImageScreenTest` renders the screen without ever moving a pointer across it, and
`CropGeometryTest` checks the arithmetic in isolation from the pointer that feeds it.
Check in **both orientations** — the crop frame is normalized to the image and the op
stack is saved, so a rotation mid-crop is a supported path and an untested one.

- **Crop handles land where the finger expects them.** Grab each of the four corners near
  its bracket and confirm the one that moves is the one under the finger, that the
  opposite corner does not drift, and that a drag running off the photo stops at the edge
  rather than cropping black in from outside it. Also drag the frame's interior to move it.
- **Every crop grip is reachable by thumb (margin fix + side grips, 2026-09-11).** With
  gesture navigation on, open Crop on a portrait photo and grab all four corners and all
  four side grips of the full frame, in portrait and in landscape: each should move, and
  back should never fire when the finger lands just inside the bracket. Each grip also takes
  a touch up to 48 dp inside the frame, with nothing drawn there — grab from there too and
  confirm the grip moves with the finger rather than jumping under it. The margin is
  a third of full clearance by choice, so repeat with back sensitivity at its **highest** —
  that is where the reachable band is thinnest, and the case that would argue for raising
  `CropGeometry.MARGIN_FRACTION`. Under 1:1 and 16:9, a side drag should resize the other
  axis about its centre and never push the frame off the photo. Opening and closing Crop
  animates the photo into and out of its margin — confirm nothing jumps.
- **A straighten leaves the image genuinely axis-aligned.** Photograph something with a
  hard horizontal (a windowsill, a table edge), straighten it against the thirds grid, press
  Done, and check the *written file* — not the preview — is level. A degree of drift between
  what the slider showed and what was flattened would be invisible on screen.
- **The live auto-crop matches the flatten.** While dragging the slider the image scales up
  so the corners stay full; confirm the framing Done writes is the framing that was on
  screen when the finger lifted, and that no black triangle survives anywhere in the output.
- **Rotate does not fight the pager's own drag.** The editor replaces the preview's content
  rather than floating over it, so the pager should be unreachable while the editor is open —
  confirm a horizontal crop drag never pages the batch, and that system back closes the
  editor rather than throwing the whole pick away.
- **The resize presets are honest.** Send the same photo at 1080 and at 720 and compare the
  received files against the labels; they say "~" but should be the right order of magnitude
  and in the right order.
- **The whole undo axis end to end.** Adjust a photo three times, undo back to the pick,
  redo forward, then adjust again mid-history and confirm the redo tail is gone and the
  photo that sends is the one on screen.

### Image editor — the rasterizer and the edit cache (Phase 2, 2026-09-09)
- `ImageEditRasterizer` decodes through `ImageDecoder` with a 4096 px target size. Robolectric
  covers the round trip on synthetic bitmaps; what it cannot cover is the pathology the decoder
  was chosen for — large *real* camera originals, which come back black through a subsampled
  `BitmapFactory` (see `ScaledImageDecoder`'s KDoc). **Phase 3 is the first phase that calls
  `rasterize`, so this is now checkable**: open the adjust screen on a 12 MP+ camera original,
  rotate it, press Done, and confirm the preview and the sent photo are the photo rather than
  a black rectangle.
- Also unconfirmed: the HD sheet's size estimates against what actually leaves the device. Send
  the same photo Standard and HD and compare the two labels to the received file sizes — the
  labels say "about", but they should be in the right order and the right order of magnitude.
- Also unconfirmed: that `cacheDir/edits/` is empty after a cold start following a preview
  session older than 24 hours (`ImageEditRasterizer.sweepStale`, called from `FireStreamApp`).

### Link previews — consent walls, fetch de-duplication, Maps metadata (`6ef4abc`, `ae89ec1`, 2026-09-08)
- Nothing here has been seen on hardware. The offscreen `WebView`, `postVisualStateCallback`,
  and `PixelCopy` with a scaling `srcRect` are all outside what a JVM unit test can reach, so
  the whole capture path is build-verified only.
- Check on a device: (a) a news site with a cookie wall — the preview should be the page, not
  the banner; (b) a `maps.app.goo.gl` link shared from the Google Maps app — should now show the
  place name and Google's own map image, *not* a bare link and not a screenshot of
  `consent.google.com`; (c) a chat with several image-less links open at once — previews should
  fill in one at a time without the list stuttering.
- Specifically unconfirmed: that the geometric stripper
  (`WebPagePreviewCapture.OVERLAY_STRIPPER_JS`, `document.elementsFromPoint` at a sampled grid)
  hides banners without also hiding a site's real content — a full-viewport `fixed` wrapper that
  *contains* the page would trip the same size test. If a preview comes back blank white, that
  is the first thing to suspect.
- Also unconfirmed: that `PixelCopy`'s `srcRect` overload scales rather than crops here. A
  preview showing only the top-left corner of the page means it cropped, and the fix is to go
  back to a full-size destination bitmap plus an explicit downscale.
- New with `ae89ec1`, and unconfirmed on hardware: that the crawler User-Agent behaves on a
  phone the way it does from a desktop shell. It was verified against `google.com/maps` with
  `curl` (no consent redirect, `og:image` is a signed static map), but never from the device,
  and never against a real `maps.app.goo.gl` short link — short-link resolution now depends on
  `response.request.url` after redirects, which no unit test exercises.
- Also new and unconfirmed: the one-shot browser retry on 401/403/406/429. No site in testing
  actually refused the crawler UA, so the retry path has only ever run against a stubbed
  response. If previews start failing on a specific domain, check `LinkPreviewSource` there
  first — a refusal that is not one of those four codes still falls into the ten-minute cooldown.

### Message search — prefilter chips + global scope (`56cb67a`…`261704d`, 2026-09-07; global 2026-09-08)
- Device pass still outstanding for the in-chat surface: the date range picker, the
  photo/video grid, and tapping a video tile through to the player. (The chip row's
  horizontal scroll is no longer in doubt — `SearchFilterChipRow` is one composable and it
  was confirmed scrolling in global search on 2026-09-08.)
- Specifically unconfirmed: that a **local** video's frame decodes into a grid tile
  (`ui/search/SearchResults.kt` uses `rememberVideoFrameRequest`; only the remote-thumbnail
  fallback is obviously safe), and that closing the search image pager lands back in the
  grid rather than in the conversation.
- Also unconfirmed: the deferred `(chatId, timestamp)` index. Trigger to revisit is the
  Photos chip feeling sluggish on a real long chat — the browse `LIMIT` is 200
  (`MessageSearchLimits`), and raising it further means doing the index too.
- Partial-word matching (from two characters — `PARTIAL_MATCH_MIN_LENGTH` in
  `MessageRepositoryImpl`, shipped 2026-09-18) makes a short text query fill its page far
  sooner, so the "there may be more" summary now appears on queries that used to report an
  exact count. Left as is: the count is honest either way, and the text caps are the other
  half of what keeps that index deferrable. Trigger to revisit is a two- or three-letter
  search visibly hiding older matches on a real long chat — raising
  `MessageSearchLimits.TEXT` / `GLOBAL` means doing the index too.
- The "Shared Media" three-dot item now opens search pre-filtered to Photos; the standalone
  screen is deleted, so a regression here has no fallback path.
- Confirm on device that **system back closes the search overlay** rather than the chat
  (`261704d` added the `BackHandler`; the deleted screen used to get this from the NavHost),
  and that it still yields to the two fullscreen viewers while either is open.
- Global search (`Routes.SEARCH`, from the chat list magnifier) is **partly verified**
  (release build, emulator API 36, 2026-09-08). Confirmed: the screen renders and survives
  R8 minification; a Links browse returns hits across chats with an honest count and
  newest-first icon rows; and **the chip row scrolls freely** under the pager-free
  destination — the check that motivated making it a destination at all, confirmed by the
  author on device.
  Also confirmed: tapping a global result lands *at the message* in the right conversation
  rather than at the bottom of it. Media tiles are covered by the same check rather than
  by analogy — `GlobalSearchScreen` passes one `openResult` lambda to both `onResultClick`
  and `onMediaClick`, so there is no second path to exercise.
  Still unverified, and the last item here: that the field is focused **with the keyboard
  already up** on entry — `LaunchedEffect` + `FocusRequester` only requests focus, and some
  OEM IMEs need more. An emulator would not prove this either way; it needs a real phone.
- Unverified on device: the **two-line link rows** (`SearchLinkRow`). Specifically that
  previews arrive as rows scroll into view without the list stalling or reflowing — the
  fetch behind one can end in `WebPagePreviewCapture`'s serialised offscreen WebView, so a
  fast scroll through a Links browse queues captures behind each other. Emulator-visible;
  the honest check is a real chat with a dozen image-less links in it.
- Global search has no `MessageSearchFilter` persistence across the destination's
  lifecycle, so process death mid-search drops the chips. Accepted (search is transient),
  recorded so it reads as a decision rather than an oversight.

### Timer alarm prominence — insistent ring (`5176172`…`cf98eb2`, 2026-07-25)
- Unconfirmed on hardware: that `FLAG_INSISTENT` actually loops, and that the 2-minute
  auto-silence cancel stops it.
- **Test by upgrading over an existing install, never a clean one** — notification-channel
  sound/vibration is frozen at creation, so channel-freeze bugs are invisible on a fresh
  install.
- Not load-bearing by design: both audible styles escalate through the same re-post chain,
  so `FLAG_INSISTENT` is additive. Don't "simplify" that chain out for INSISTENT.

### Reaction cue follow-ups (`3309b41`, 2026-07-25)
- The cue itself (`dc1dd24`) is confirmed working on device. `3309b41` is not: list/poll
  bubble highlighting, the flash starting on scroll arrival rather than at tap, and the
  animated `scrollToAndCenter`.
- Note for any new bubble type added outside `MessageBubble`: wire up `isHighlighted` or it
  silently loses every jump highlight.

### Message reminders / snooze (`dd519e5`…`a3669f5`, 2026-07-19)
- Device pass never run: cold / warm / background notification taps, reboot restore, and
  `.remind` both with and without a reply target.

### Baseline profile generation (2026-04-24)
- The `:baselineprofile` module, generator, and testTags are in place; the actual on-device
  generation run has never happened. Blocked on a connected device plus a Firebase console
  test phone number.

### Signal database split — remove the debug-encryption guards (2026-04-26)
- The split moved Signal tables into `signal.db`, which was the reason the debug guards
  existed. Both are still in place **by design**, pending verification across a few schema
  iterations: `!BuildConfig.DEBUG` in `MessageWriter`'s injected constructor
  (`data/outbox/MessageWriter.kt`) and the
  `libsignal_jni.so` debug-variant exclusion in `app/build.gradle.kts`.
- Removing them is the follow-up; until then, debug builds still send plaintext.

---

## Privacy & Security

### Disappearing messages (3.1)
- Per-chat timer setting (off / 5s / 30s / 1min / 5min / 1h / 24h / 7d)
- Timer starts on read for 1-to-1, on send for groups
- Background WorkManager job to prune expired messages
- New field on `Chat`: `disappearingMessagesDuration`
- Files: `domain/model/Chat.kt`, `data/repository/MessageRepositoryImpl.kt`, new `data/worker/MessageExpiryWorker.kt`

### App lock / biometric authentication (3.2)
- Require fingerprint/face unlock to open the app
- Auto-lock timeout setting (immediately / 1min / 5min / 30min)
- Use the AndroidX Biometric library
- Files: new `ui/lock/AppLockScreen.kt`, `data/local/PreferencesDataStore.kt`

### Report users & messages (3.3)
- Blocking is already wired end-to-end; **only the report half is open.**
- Report users/messages into a Firestore admin collection — no report action exists anywhere in the codebase today.
- A dedicated blocked-users list screen in settings with an unblock option; currently only the per-profile block toggle exists.

### Safety number / key verification (3.4)
- Display a safety number for each contact (Signal-style numeric fingerprint)
- QR code generation and scanning for in-person verification
- Mark contacts as "verified" after a successful comparison
- Files: new `ui/verification/SafetyNumberScreen.kt`, `data/crypto/SignalManager.kt`

### Group E2E encryption — sender keys (3.5)
- Still scaffolding only: `SignalSenderKeyEntity` / `SignalProtocolStoreImpl` exist, but there is no `SenderKeyDistributionMessage` / `GroupCipher` usage anywhere. 1:1 chats are always end-to-end encrypted in `firebase` release builds, while group and broadcast messages remain plaintext.
- Implement Sender Key Distribution Messages on group creation and member join
- Encrypt group messages using `SenderKeyMessage` (reusing `MessageEnvelope` and `MediaCrypto`)
- Files: `data/crypto/SignalManager.kt`, `data/repository/MessageRepositoryImpl.kt`

### Screen security (3.6)
- Prevent screenshots in-app (`FLAG_SECURE`)
- Toggle in privacy settings
- Files: `MainActivity.kt`, `data/local/PreferencesDataStore.kt`

---

## Rich Media & Communication

### Call audio routing — the two deferrals

Routing itself ships (earpiece / speaker / Bluetooth / wired, picked in `CallService` via
`AudioManager.setCommunicationDevice()`). Two things were consciously left out, both signed off
on 2026-09-11 in `docs/plans/call-audio-routes.md` §0:

- **Telecom / `androidx.core:core-telecom` integration** (option B to the shipped option A).
  Would hand the call to the platform's call stack instead of routing it ourselves. Trigger for
  revisiting: *"calls need to survive an incoming cellular call"* or *"answer from a car kit"* —
  neither works today. It is a rewrite of the audio session, not an addition to it.
- **Real Bluetooth device names in the picker.** Rows say a generic "Bluetooth"; the product name
  needs the `BLUETOOTH_CONNECT` runtime permission on API 31+, which was not judged worth a
  permission prompt. Nice-to-have, and cheap if the app ever asks for that permission anyway.

### Call signalling is not authenticated end to end

Call media is encrypted between the two phones, a relay included. The key fingerprints of that
encryption travel in the offer and the answer, through `calls/{callId}` in Firestore. Whoever can
rewrite a call document could therefore put themselves between the two phones. `firestore.rules`
lets only the caller and the callee update a call, so today that is Firebase itself or a stolen
account. Closing it means signing the offer and the answer with the Signal identity keys, or
showing a short code both sides compare. Not planned (`docs/plans/video-calls.md`, risk 7).

### The relay hands a login to every signed-in user

`getTurnCredentials` checks only that the caller is signed in. Any account can ask for a relay
login as often as it likes, each good for a day, and use it for traffic that has nothing to do
with a call. Cloudflare bills relayed traffic beyond its free allowance to the owner. The app has
no App Check, so a script with a valid account can call the function too. Options, cheapest
first: a per-user limit in the function (one login per hour, counted in Firestore), a shorter
lifetime with a fetch per call, App Check on the callable, or a login only for someone who is
caller or callee of a ringing call document. Not planned. Watch the Cloudflare usage page.

### Group voice/video calls (4.3)
- SFU (Selective Forwarding Unit) server for multi-party calls
- Grid layout for participant video feeds
- Per-participant mute/video toggles
- Files: `ui/call/` package extension, backend SFU integration

### Stories / status updates (4.4)
- Post text/image/video stories visible for 24 hours
- Story viewer with progress bar and navigation
- Privacy controls (my contacts / selected contacts / everyone)
- Stories tab or section in the chat list
- Files: new `ui/stories/` package, new `domain/model/Story.kt`, `navigation/NavGraph.kt`

### Live location sharing (4.5)
- Static location send already ships (OpenStreetMap tiles, `MessageType.LOCATION`); **only live sharing is open.**
- Live location sharing with a configurable duration (15min / 1h / 8h)

### Stickers & GIFs (4.6)

Stickers are imported or made from a photo, sent from the composer's Stickers tab and shown
in a chat. Lottie stickers (`.was`, `.tgs`) are among them. Packs and favourites are saved
under the account, and a received sticker's pack can be viewed and added. A GIF and a
sticker can be inserted from the keyboard. In a build with a Klipy key (`klipyApiKey` in
`local.properties`, or `KLIPY_API_KEY` in the environment) the picker has a GIFs tab and
Klipy's stickers. The plan is `docs/plans/stickers-and-gifs.md`, and these parts of it are open:

- **Drawing on a made sticker, and placing emoji, text and shapes on it.** The sticker maker
  has the cutout, the outline and the crop. The image editor's Draw and Overlay screens are
  not mounted on it. They get their rasterizer through `ImageEditServices`, which only
  `ChatViewModel` builds, and `ImageEditRasterizer.rasterize` writes JPEG, which drops the
  cutout's transparency. Mounting them needs an output format on `rasterize` that keeps a
  source with alpha as PNG, and a host for the services outside the chat screen.
- **A made sticker's outline scales with the crop.** The outline is drawn once, around the
  whole subject, when the photo is prepared. A zoom into the subject thickens it. An outline
  of constant width would be drawn after the crop.
- **A Lottie sticker sent to an older build shows as a broken image.** That build stores
  WebP only, and its bubble hands the url to an image decoder.
- **The Stickers tab's search field does not say *Search KLIPY*.** Klipy's attribution rules
  ask for that placeholder on a field that searches Klipy. The GIFs tab has it. The Stickers
  tab's field searches the library first and shows Klipy's matches in *More online*, under a
  *Powered by KLIPY* mark, and keeps *Search stickers…*. If Klipy's review asks for the
  wording there too, `PickerTab.searchHint` needs a per-host value.
- **Klipy's requests set no content filter and no locale.** Klipy's defaults apply.
  `KlipyMediaSource.fetchPage` is where `content_filter` and `locale` would go, and a
  setting would have to choose them.
- **The GIFs tab and the online stickers are sent as picked.** There is no preview before
  the send and no caption, as for a sticker from the library.
- **A Klipy pick on the released `v1.38.0`.** That build knows `STICKER` and `GIF`, and not
  the no-copy rule. A `STICKER` without a `stickerId` gets no local file there and plays
  from Klipy's url. A tap on it opens the sticker sheet, whose *Add to favourites* does
  nothing. A `GIF` whose url is Klipy's is downloaded into `filesDir/documents/` under the
  auto-download preference, so that build keeps a copy, which Klipy's rules do not allow.
  Builds before `v1.38.0` show either as an empty text bubble.
- **Coil's disk cache holds what it loads from Klipy.** A pick is not copied into the app's
  files, and the image loader still caches the bytes it fetched, like any picture loaded
  from a url. Klipy's rules ask for written approval for caching. Either ask for it, or
  load Klipy's urls with the disk cache switched off for that request.
- **Klipy's share report is unverified.** `KlipyMediaSource.reportShare` posts
  `{"customer_id": …}` as JSON to `gifs/share/{slug}`. Klipy's docs name the endpoint and
  the field. The body's encoding was not checked against a real key.
- **A picture pasted from the keyboard's clipboard becomes a sticker.** Every keyboard
  picture that is not a GIF is sent as a sticker, at most 512 px on its long edge. A
  screenshot pasted from Gboard's clipboard row is such a picture. A rule that tells a
  photo from a sticker, by its size or its lack of transparency, would send it as a photo.
- **The provider-privacy rule for GIFs is decided.** The app calls Klipy itself, because
  Klipy forbids a proxy. Klipy sees the IP and the searches of a user of the GIFs tab or
  the online stickers, and the IP of everyone whose device shows a pick. Everything else is
  fetched from Storage only.
- **A merged pack can come back small.** A merge keeps the import key of the first pack and
  frees the keys of the others. A later WhatsApp import of a new sticker from one of those
  packs makes that pack again, with that one sticker. Keeping the freed keys on the merged
  pack would need a pack to hold several keys.
- **The list of deleted stickers does not survive a reinstall.** It is kept on the device
  (`PreferencesDataStore`, `deleted_sticker_ids`) and not in the backup. After a reinstall,
  or on a second phone, a full WhatsApp import brings deleted stickers back. Sign-out clears
  the list too.
- **A pack made in the app and named *WhatsApp* has no thumbnail of its own.** The sticker
  maker finds a pack by its name, so that name gives the import key `loose:WhatsApp`, which
  is the key of the pack a WhatsApp import fills. The made sticker joins that pack.
- **A GIF on a photo stays impossible.** The editor's pipeline ends at JPEG, and a
  flattened animation is one frame (`docs/plans/image-editor.md` §2.8).
- **A tap on a GIF opens nothing.** The fullscreen viewer has no animated decoder.

### Document sharing enhancements (4.7)
The file card, *Open with*, text/PDF previews, the send sheet, Save/Share and inline audio shipped
in 1.37.0 (`docs/plans/file-handling.md`). Ideas for the next round, none decided:
- **In-app PDF viewer** — every page, swipe and pinch-zoom, without leaving the chat. `PdfRenderer`
  already renders page 1 in `FilePreviewLoader`; a pager rendering pages on demand (bounded by
  `MediaProcessingLimiter`) inside the existing `ZoomableBox` would do it. Tapping the PDF thumbnail
  would open the viewer, with *Open with* kept in the viewer's bar and the long-press menu.
- **Text snippets for Word, Excel and PowerPoint** — `.docx`/`.xlsx`/`.pptx` are ZIP files of XML, so
  the first lines can be read with no library: the `w:t` runs of `word/document.xml`, the first rows
  of `xl/worksheets/sheet1.xml` resolved through `xl/sharedStrings.xml`, the `a:t` runs of the first
  slides. It slots into `FilePreviewLoader` as another `FilePreview.Text`; read the ZIP entry with a
  byte cap, since an XML bomb is the one thing to guard against.
- **Download progress as a percentage** — the file card shows a spinner while it downloads.
  `MediaFileManager.fetch` can read `Content-Length` and publish progress per message id the way
  `OutboxSender.uploadProgress` does for uploads; the badge already draws a determinate ring.
- **Stream audio files that are not downloaded yet** — the inline player shows only for a local
  file; needs the asynchronous prepare in TECH_DEBT "The voice-message player prepares on the main
  thread" first.
- Cloud storage integration (Google Drive picker)
- Files: `data/util/FilePreviewLoader.kt`, `data/util/MediaFileManager.kt`, `ui/chat/FileMessageBubble.kt`,
  `ui/chat/ChatScreen.kt` (see FEATURE-MAP "File Messages (documents)")

---

## Platform & Reliability

### Multi-device support (6.2)
- Link secondary devices (tablet, web) via QR code
- Device-specific Signal Protocol sessions
- Message sync across linked devices
- Files: `data/crypto/SignalManager.kt`, new `ui/settings/LinkedDevicesScreen.kt`

### Web app
- A browser client for the same account: chat list, 1:1 and group chats, sending and receiving
  text and media, presence and typing.
- Nothing exists today. The repo is a single Android module, and no stack or hosting is decided.
- **Backend integration.** Firestore, RTDB presence, Storage and the Cloud Functions are reachable
  from the Firebase JS SDK, so the web client reads and writes the collections in
  `SCHEMA-FIRESTORE.md` as they are. The pocketbase flavor would need its own client.
- **Sign-in.** Phone auth in a browser needs reCAPTCHA. Linking by QR code from the phone is the
  alternative, and it is the same flow as *Multi-device support (6.2)*.
- **Encryption is the blocker for parity.** Signal sessions are per device, so a browser can only
  read encrypted chats once 6.2 gives it its own session. Until then the web client works for
  plaintext chats only and must say so for an encrypted one.
- **Sends must follow the app's rules.** A send takes a chat id, and a client-set message id makes
  the retry idempotent (`PATTERNS.md`, *The repository decides who a send is for* and *Sends are
  idempotent by client id*).
- **Push.** Web push through FCM needs a service worker and a second token type in the
  notification functions (`CLOUD-FUNCTIONS.md`).
- Open decisions: the UI stack (Compose Multiplatform for web to share the domain layer, or a
  separate TypeScript app), hosting (Firebase Hosting is the obvious fit), and whether Firestore
  security rules are strict enough for a client that anyone can open in dev tools.

### Offline resilience — what is left after the outbox (6.3)
- The durable outbox itself shipped in step 6 of `docs/plans/offline-outbox.md` (queued sends, reconnect, reboot, retry with backoff — see *Pending on-device verification* above).
- The plan is complete: the "Waiting for network…" hint (step 7) and received media catching up on reconnect without opening the chat (step 8, reconcile on push + a download retry) shipped — see *Pending on-device verification* above.
- The message-info sheet still says "Message not delivered" for a message the worker failed because the recipient is blocked; a "you can't message this user" line needs a failure reason on the row.

### Performance & pagination (6.4)
- Paginated message loading (Paging 3)
- Database query optimisation with proper indices. `messages` has one on `(chatId, timestamp)`.
- The message sync asks by `timestamp` until step 3 of `docs/plans/message-sync.md` ships. Two
  things then reach a chat only when it is opened:
  - An edit, a delete, a reaction or a receipt on a message older than three days.
  - A message that lands more than three days after it was written, when its push is lost.
- Files: `data/local/dao/MessageDao.kt`, `ui/chat/ChatViewModel.kt`

### Notifications enhancement (6.5)
- Grouping by chat already ships (`FCMService` recovers the per-chat `MessagingStyle` and bundles with `setGroupConversation`, which also gives message preview for free). The rest is open:
- Inline reply from the notification (`RemoteInput`)
- Privacy option to hide message content in the notification
- Per-chat-category notification channels — today there is a single "Messages" channel plus the separate updates and timer channels

### Accessibility (6.6)
- Content descriptions on all interactive elements
- Screen reader support throughout
- Dynamic font sizing across the app. The chat font size setting (Settings → Chat → Font Size)
  covers message text and the composer only.
- High contrast mode
- Files: all UI files across the `ui/` package

---

## Growth & Engagement

### Invite system (7.1)
- Deep link invitations ("Join me on FireStream")
- SMS invite for contacts not on the platform
- Referral tracking
- Files: new `ui/invite/` package

### Payment integration — optional (7.2)
- In-chat peer-to-peer payments
- Integration with payment APIs (Google Pay, UPI)
- Payment request messages
- Files: new `domain/model/Payment.kt`, new `data/remote/PaymentSource.kt`

### Channels (7.3)
- Public one-way broadcast channels (Telegram-style)
- Subscribe/unsubscribe model
- Admin posting with a comments section
- Files: new `domain/model/Channel.kt`, new `ui/channel/` package

---

## Ideas

Less-specified than the items above — kept because the thinking is worth not re-deriving.

### UX improvements
- **Swipe actions on chat list** — swipe right to pin, swipe left to archive/delete
- **Chat wallpapers** — per-chat or global custom backgrounds
- **Message scheduling** — compose a message and schedule it for later delivery
- **Quick-switch between chats** — edge swipe gesture to jump to the next unread chat
- **Compact/comfortable density toggle** — spacious vs. compact chat layouts
- **Animated transitions** — shared element transitions between chat list and chat detail
- **Haptic feedback** — subtle vibrations on message send, reactions, and gestures
- **Save from the profile's shared-media gallery** — it shows the same chat photos as the chat's own gallery, which has Save to Downloads, but offers no save. Needs `MediaFileManager` and a snackbar channel in `ProfileViewModel`; found in the image editor's Phase 6 download-button audit and deliberately left out of that commit (`docs/plans/image-editor.md`, Phase 6)

### AI-powered features
- **Smart replies** — contextual quick responses based on incoming messages
- **Message summarization** — summarize long unread conversations (on-device or via API)
- **Auto-translation** — translate incoming messages inline, with language detection
- **Intelligent notification priority** — ML-based ranking (urgent vs. casual)
- **Voice-to-text transcription** — auto-transcribe voice messages with on-device ML

### Social & community features
- **Communities** — a group of groups with shared membership (WhatsApp-style)
- **Events** — create and RSVP to events within group chats
- **Shared media albums** — collaborative photo/video albums within a chat
- **Custom group roles** — roles beyond admin/member with configurable permissions

### Developer & power-user features
- **Bot framework** — API for building automated bots (weather, reminders, integrations)
- **Webhook support** — connect external services to send messages to chats
- **Custom themes** — user-created colour schemes, sharable as theme files
- **Keyboard shortcuts** — for tablet / desktop companion use
- **Export chat as PDF/HTML** — export full conversation history

### Infrastructure & technical
- **Certificate pinning** — pin Firebase and API certificates to prevent MITM
- **Reproducible builds** — deterministic builds for security auditing
- **Crash reporting** — Firebase Crashlytics for production monitoring
- **Analytics** — privacy-respecting, anonymous, opt-in usage analytics
- **App size optimisation** — split APKs per ABI, asset optimisation, R8 fine-tuning
- **Modularization** — split into Gradle modules (`:core`, `:feature:chat`, `:feature:auth`, …) for build speed and team scalability
- **CI/CD remaining work** — the tag-driven release path ships (`release-apk.yml` builds signed APKs for both flavors, publishes manifests + APKs to GitHub Releases, and the in-app updater consumes them), and `ci.yml` gates `test assembleDebug` on push and PR. Still open: **`lint` in the CI gate**, and **Firebase App Distribution** for closed beta tracks.
- **Widget** — home-screen widget showing recent unread messages, or quick-compose

### Accessibility & inclusion
- **RTL language support** — full right-to-left layout mirroring
- **Colour-blind friendly palette** — alternate schemes for different types of colour blindness
- **Reduced motion mode** — disable animations for users sensitive to motion
- **Voice navigation** — TalkBack-optimised flow with a logical focus order

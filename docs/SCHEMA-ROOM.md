# Database Entity Schema (Room)

Local Room database schema — tables, columns, and relationships. Room is the single source of truth for the UI; Firestore and RTDB sync into it.

The app uses **two Room databases** to keep Signal Protocol key material separate from application data:

| Database         | File              | Tables                                                                                                                                                  |
| ---------------- | ----------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `AppDatabase`    | `fire_stream_chat.db` | `users`, `chats`, `messages`, `contacts`, `lists`, `reminders`, `stickers`, `sticker_packs`, `sticker_pack_items`, `message_sync_state` |
| `SignalDatabase` | `signal.db`       | `signal_identity`, `signal_sessions`, `signal_prekeys`, `signal_signed_prekeys`, `signal_kyber_prekeys`, `signal_sender_keys`, `signal_trusted_identities` |

Both databases export their schemas under `app/schemas/` and register explicit `Migration`s in `ALL_MIGRATIONS`. Destructive fallback is limited to legacy `AppDatabase` versions `1..34` and disabled completely on `SignalDatabase`.

**`messages` is two halves (version 28).** `MessageEntity` embeds a `MessageRecord` — every column the backend or decrypted `MessageEnvelope` holds — and keeps the local-only columns beside it: `localUri`, `localThumbUri`, `isStarred`, and the outbox bookkeeping below. `MessageRecord` doubles as Room's partial entity for the table: a snapshot, a sync, an edit echo or a poll vote is `MessageDao.upsertRecord`, which inserts the row when it is new and otherwise overwrites exactly the record's columns, so the local ones survive without being copied across. The local columns change only through column updates, the outbox insert of an own send (`MessageDao.insertOutbox`) and the SENT transaction (`MessageDao.markSent`). `isStarred` and `outboxAttempts` carry `DEFAULT 0` so a partial insert can omit them.

**Encrypted media columns (AppDatabase v36, `MIGRATION_35_36`).** `MessageRecord` carries six nullable Base64 columns for chunked AES-256-GCM media decryption (`mediaKey`, `mediaIv`, `mediaSha256`, `thumbKey`, `thumbIv`, `thumbSha256`). They are populated from the decrypted v1 `MessageEnvelope` (or on upload in `OutboxSender`) and remain `NULL` for legacy plaintext or group media. `localThumbUri` sits beside `localUri` on `MessageEntity` (local-only, never wiped by `upsertRecord`) and caches decrypted video thumbnails and inline image previews (`thumb.inline`, ≤ 3 KiB sent / ≤ 8 KiB received) under `filesDir/thumbs/{messageId}.jpg`.

**Rotating pre-key metadata (SignalDatabase v2, `MIGRATION_1_2`).** `signal_identity` adds `nextPreKeyId` (default `2`, monotonic so deleted pre-key IDs are never reused) and `bundlePublished` (default `0`, forcing v1→v2 upgrades to republish the subcollection-backed key bundle). `signal_prekeys` adds `uploaded` (default `1`) to track which local one-time pre-keys have been published to Firestore.

**Outbox columns.** Local send bookkeeping for an own row that has not reached `SENT`, written by the outbox insert and `OutboxSender`'s column updates, and cleared by one statement — `MessageDao.clearOutbox` — inside `markSent` and `acknowledge` (the heal of a row the backend turns out to hold):

| Column | Meaning |
|---|---|
| `outboxRecipientId` | The 1:1 peer to encrypt for, recorded at insert; `""` for group and broadcast chats; `null` = not recorded, and `OutboxSender` refuses the row rather than send it in plaintext |
| `outboxCiphertext`, `outboxSignalType` | The Signal ciphertext of `content`, encrypted on the first attempt that reaches the write and reused by every later one |
| `outboxPeerIdentity` | The peer identity key that ciphertext was encrypted for; a later attempt reuses the bytes only while the peer still publishes it (`SignalManager.isCurrentIdentity`), and encrypts again after a re-registration |
| `outboxAttempts` | Pipeline runs started for the row; above 0 an earlier write may have landed, so the next write is create-if-absent |
| `outboxImageQuality` | Resolved `ImageQuality` name captured at compose time for queued `IMAGE` sends (`AppDatabase` v37, `MIGRATION_36_37`), cleared by `MessageDao.clearOutbox()` |
| `outboxIncludeMetadata` | Snapshot of `includePhotoMetadata` captured at compose time for queued `IMAGE` sends (`AppDatabase` v37, `MIGRATION_36_37`), cleared by `MessageDao.clearOutbox()` |

From `AppDatabase` v35 and `SignalDatabase` v1 onward, every version bump ships an explicit `Migration` and test in `AppDatabaseMigrationTest`. The current version is `CURRENT_VERSION` in `AppDatabase.kt` / `SignalDatabase.kt`.

`isVideoCall` is a backend column on `MessageRecord`. It is true for a `CALL` message whose call was started as video, and it mirrors the Firestore field `video`.

**The sticker library is three tables.** `stickers` holds one row per sticker file. Its `id` is the SHA-256 of the file's bytes, which is also the file's name under `filesDir/stickers/`. `sticker_packs` holds the packs, and `sticker_pack_items` puts a sticker into a pack at a `position`. A sticker can be in several packs and is in each at most once.

| Column | Meaning |
|---|---|
| `sticker_packs.id` | A random UUID. It is not derived from the pack's source, because it will be a backend document id that only its owner may write |
| `sticker_packs.importKey` | What an import made the pack from: a WhatsApp pack's id, name and publisher, an archive's title and author, or the loose pack's name. Unique. A second import finds the pack through it. The `FAVOURITES` and `SAVED` packs have the fixed keys `kind:FAVOURITES` and `kind:SAVED`, so the unique index keeps them at one each. `null` for a pack made by hand |
| `sticker_packs.kind` | `USER`, `INSTALLED`, `FAVOURITES` or `SAVED` |
| `sticker_packs.sortOrder` | The pack's place in the user's order |
| `sticker_packs.shownInRow` | Whether the pack has its own thumbnail in the picker's row. A new pack gets `false` when a WhatsApp import made it (import key `wa:…` or `loose:WhatsApp`) and `true` otherwise (`StickerPackEntity.shownInRowByDefault`). The owner can switch it for a `USER` or `INSTALLED` pack. Always `true` for `FAVOURITES` and `SAVED` |
| `sticker_packs.autoNameAllowed` | Whether the naming service may be asked about the pack's stickers. `false` for a pack the sticker maker created. A manifest without the field is read by `StickerPackEntity.autoNameAllowedByDefault`, which goes by the import key |
| `sticker_packs.syncState` | `PENDING`, `SYNCED` or `DELETED`. Every `StickerDao` write that changes a pack or its items sets `PENDING`. `StickerSyncWorker` uploads a `PENDING` pack and marks it `SYNCED`. `DELETED` is a tombstone: the pack is gone from the library, and the row stays until the worker has deleted the backend's copy |
| `sticker_packs.updatedAt` | Moves strictly forward on every change, even on two changes in one millisecond. The worker marks a pack `SYNCED` only while this is still the value it uploaded, and a restore applies a backend copy only when that copy's value is later |
| `sticker_pack_items.position` | Order inside the pack, ascending. A favourite is added in front, so positions can be negative |
| `stickers.remoteUrl` | Where the backend holds the file. `null` until this device has uploaded the sticker or found it there (`StickerObjectSource.ensureUploaded`). Never taken from a received message |
| `stickers.emojis`, `stickers.names` | The words of a person: the emoji tags from the file or an edit, and up to eight typed names of at most 40 characters (`StickerWords`). `StickerDao.setStickerWords` writes both and marks every pack that holds the sticker `PENDING`, because a manifest lists them |
| `stickers.autoNameEn`, `autoNameDe`, `autoWords`, `autoText`, `autoEmojis` | What the naming service found: a name in English and in German, search words, the text on the sticker, emojis. `null` or an empty list until an answer is stored. No edit by a person writes them, and no manifest carries them |
| `stickers.autoNameAllowed` | `false` for a sticker the naming service must not be asked about. A sticker made in the app starts with `false`. A sticker that leaves a pack whose `autoNameAllowed` is `false`, by a move, a removal, a merge or the pack's delete, is set to `false` too (`StickerDao.keepOutOfNaming`) |
| `stickers.nameRequestedAt` | When this device last asked for a name, or last found a record on the backend that holds no usable answer. `null` before the first look. `StickerNameSync` asks again a day after it at the earliest. No pack is marked when it changes |

**The stickers deleted from the library are not in Room.** Their ids are a string set in `PreferencesDataStore` (`deleted_sticker_ids`), on this device only. A version bump empties the tables, and this list has to outlive it. A sticker is on the list when `deleteStickers`, `deletePack` or `removeStickers` left it in no pack. Its `stickers` row and its file stay. A WhatsApp import leaves a listed sticker out, and adding it on purpose takes it off the list. Sign-out clears the list.

Removing a sticker from a pack deletes its item row. Deleting a pack deletes its item rows and turns the pack row into a tombstone without an import key. In both cases the `stickers` row and the file stay. A received sticker has a `stickers` row and no pack item.

A row can be there before its file. A restored pack, and a pack added from someone else, write `stickers` rows from a manifest, and each file is fetched when the sticker is first shown (`StickerRepository.ensureFile`). An `INSTALLED` pack has the import key `installed:<root pack id>`, which keeps a pack from being added twice.

**A `STICKER` message names its sticker (version 31).** `messages.stickerId` is the sticker's hash and `messages.stickerPackId` the pack it was sent from, or `null`. Both are part of `MessageRecord`, so a snapshot writes them. On a received row they are the sender's claim: the id is checked with `StickerFiles.isValidId` before it reaches a path, and against the downloaded bytes before a file is stored. The row's `localUri` is the sticker's file in `filesDir/stickers/`, shared by every message that points at that sticker. A `GIF` row's `localUri` is its copy in `filesDir/documents/`.

**`message_sync_state` holds one row per restored chat (version 33).** A row exists only for a chat whose whole history was fetched from the server on this install. `MessageRepositoryImpl.syncAllChatMessages` is its only writer. `messages` has an index on `(chatId, timestamp)` from the same version.

| Column | Meaning |
|---|---|
| `chatId` | Primary key |
| `restoreGeneration` | The `MessageSyncPlan.RESTORE_GENERATION` the whole fetch ran under. A row of an older generation counts as no row, and the next sync fetches the chat whole again |
| `cursorMs` | The highest `timestamp` among the documents a sync fetched for the chat. `MessageSyncStateDao.raiseCursor` and `writeRestored` never lower it within one generation |

The row leaves with the chat's messages. `MessageDao.deleteChatMessages` deletes both in one transaction, and sign-out clears every table. `writeRestored` writes nothing for a chat without a row in `chats`, so a restore that outlives its chat leaves no row behind. A destructive migration empties both tables, so the next start restores every chat.

```mermaid
erDiagram
    users {
        String uid PK
        String phoneNumber
        String displayName
        String avatarUrl
        String statusText
        Long lastSeen
        Boolean isOnline
        String publicIdentityKey
        Boolean readReceiptsEnabled
    }

    chats {
        String id PK
        String type
        String name
        String avatarUrl
        Long createdAt
        String createdBy
        String admins
        String owner
        Boolean isPinned
        Boolean isArchived
        Long muteUntil
        String description
        String inviteLink
        Boolean requireApproval
        String pendingMembers
        String permissions
        String lastMessageId
        String lastMessageContent
        Long lastMessageTimestamp
    }

    messages {
        String id PK
        String chatId FK
        String senderId FK
        String content
        String type
        String status
        String mediaUrl
        String mediaThumbnailUrl
        String mediaKey
        String mediaIv
        String mediaSha256
        String thumbKey
        String thumbIv
        String thumbSha256
        String localUri
        String localThumbUri
        Int mediaWidth
        Int mediaHeight
        String fileName
        Long fileSize
        String mimeType
        String stickerId
        String stickerPackId
        Long timestamp
        Long editedAt
        Boolean isStarred
        Boolean isForwarded
        Boolean isPinned
        String reactionsJSON
        String replyToId
        Int duration
        String readByJSON
        String deliveredToJSON
        String pollDataJSON
        String mentionsJSON
        Long deletedAt
        String emojiSizesJSON
        String listId
        String listDiffJSON
        Boolean isVideoCall
        String outboxRecipientId
        String outboxCiphertext
        Int outboxSignalType
        String outboxPeerIdentity
        Int outboxAttempts
        String outboxImageQuality
        Boolean outboxIncludeMetadata
    }

    contacts {
        String uid PK
        String phoneNumber
        String displayName
        String avatarUrl
        Boolean isRegistered
    }

    lists {
        String id PK
        String title
        String type
        String createdBy
        Long createdAt
        Long updatedAt
        String participantsJSON
        String itemsJSON
        String sharedChatIdsJSON
        String genericStyle
    }

    stickers {
        String id PK
        String format
        Int width
        Int height
        Boolean isAnimated
        String emojisJSON
        Long createdAt
        String remoteUrl
        String namesJSON
        String autoNameEn
        String autoNameDe
        String autoWordsJSON
        String autoText
        String autoEmojisJSON
        Boolean autoNameAllowed
        Long nameRequestedAt
    }

    sticker_packs {
        String id PK
        String name
        String publisher
        String kind
        String originPackId
        String importKey
        Int sortOrder
        Long createdAt
        Long updatedAt
        String syncState
        Boolean shownInRow
        Boolean autoNameAllowed
    }

    sticker_pack_items {
        String packId PK
        String stickerId PK
        Int position
    }

    signal_identity {
        Int id PK
        Blob identityKeyPair
        Int registrationId
        Int nextPreKeyId
        Boolean bundlePublished
    }

    signal_sessions {
        String address PK
        String deviceId PK
        String sessionRecord
    }

    signal_prekeys {
        Int preKeyId PK
        String preKeyRecord
        Boolean uploaded
    }

    signal_signed_prekeys {
        Int signedPreKeyId PK
        String signedPreKeyRecord
    }

    signal_kyber_prekeys {
        Int kyberPreKeyId PK
        String kyberPreKeyRecord
        Boolean isLastResort
    }

    signal_sender_keys {
        String distributionId PK
        String address PK
        String senderKeyRecord
    }

    chats ||--o{ messages : "contains"
    users ||--o{ messages : "sends"
    users ||--o{ contacts : "has"
    users ||--o{ lists : "owns"
    sticker_packs ||--o{ sticker_pack_items : "orders"
    stickers ||--o{ sticker_pack_items : "is in"
```

_The seven Signal tables (`signal_identity`, `signal_sessions`, `signal_prekeys`, `signal_signed_prekeys`, `signal_kyber_prekeys`, `signal_sender_keys`, `signal_trusted_identities`) live in the dedicated `signal.db` (v2) and preserve the persistent cryptographic state required by the Signal Protocol, including post-quantum Kyber pre-keys. `signal_trusted_identities` is omitted from the diagram above for clarity._

---

**See also:** [SCHEMA-FIRESTORE.md](SCHEMA-FIRESTORE.md) (remote source of truth), [DOMAIN-MODELS.md](DOMAIN-MODELS.md) (the Kotlin data classes these rows map to), [ARCHITECTURE.md](ARCHITECTURE.md) (overall architecture).

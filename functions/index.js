const { onDocumentCreated, onDocumentUpdated } = require("firebase-functions/v2/firestore");
const { onValueWritten } = require("firebase-functions/v2/database");
const { onCall, HttpsError } = require("firebase-functions/v2/https");
const { defineSecret } = require("firebase-functions/params");
const admin = require("firebase-admin");
const { logger } = require("firebase-functions");
const { callMessagePushData, incomingCallAndroidConfig, unreadUpdates } = require("./callPush");
const { parseTargetUid, claimBundleInTransaction } = require("./preKeyBundle");

admin.initializeApp();

// The Cloudflare TURN key that relays calls. Set both before the first deploy:
//   firebase functions:secrets:set CLOUDFLARE_TURN_KEY_ID
//   firebase functions:secrets:set CLOUDFLARE_TURN_API_TOKEN
const cloudflareTurnKeyId = defineSecret("CLOUDFLARE_TURN_KEY_ID");
const cloudflareTurnApiToken = defineSecret("CLOUDFLARE_TURN_API_TOKEN");

// How long a relay login is good for. The app keeps a set for half of this, so a
// call that starts on a kept set never outlives its login.
const TURN_CREDENTIAL_TTL_SECONDS = 86400;

// Hands a signed-in user the relay's servers and a short-lived login for them.
// The API token never leaves this function. Nothing here logs the token, the
// request or Cloudflare's answer: the answer is a credential.
exports.getTurnCredentials = onCall(
    { secrets: [cloudflareTurnKeyId, cloudflareTurnApiToken] },
    async (request) => {
        if (!request.auth) {
            throw new HttpsError("unauthenticated", "Sign in to place a call.");
        }

        const keyId = encodeURIComponent(cloudflareTurnKeyId.value());
        let response;
        try {
            response = await fetch(
                `https://rtc.live.cloudflare.com/v1/turn/keys/${keyId}/credentials/generate-ice-servers`,
                {
                    method: "POST",
                    headers: {
                        "Authorization": `Bearer ${cloudflareTurnApiToken.value()}`,
                        "Content-Type": "application/json"
                    },
                    body: JSON.stringify({ ttl: TURN_CREDENTIAL_TTL_SECONDS }),
                    signal: AbortSignal.timeout(10000)
                }
            );
        } catch (error) {
            // Only the kind of failure. A fetch error can carry the request it failed on.
            logger.error(`Cloudflare TURN request failed: ${error.name}`);
            throw new HttpsError("unavailable", "The relay is not reachable.");
        }

        if (!response.ok) {
            logger.error(`Cloudflare TURN request answered ${response.status}`);
            throw new HttpsError("unavailable", "The relay gave no credentials.");
        }

        const body = await response.json().catch(() => null);
        if (!body || !body.iceServers) {
            logger.error("Cloudflare TURN answer had no iceServers");
            throw new HttpsError("unavailable", "The relay gave no credentials.");
        }
        return { iceServers: body.iceServers };
    }
);

// Atomically claims one unused one-time pre-key from `/keyBundles/{targetUid}/oneTimePreKeys`
// and returns the peer's full Signal PreKeyBundle. Senders never read or delete
// another user's oneTimePreKeys directly, preventing concurrent senders from
// claiming the same one-time pre-key or draining a peer's pool.
exports.claimPreKeyBundle = onCall(async (request) => {
    if (!request.auth) {
        throw new HttpsError("unauthenticated", "Sign in to fetch encryption keys.");
    }
    const targetUid = parseTargetUid(request.data);
    if (!targetUid) {
        throw new HttpsError("invalid-argument", "targetUid must be a non-empty string.");
    }
    const result = await claimBundleInTransaction(admin.firestore(), targetUid, request.auth.uid);
    if (result.blocked) {
        throw new HttpsError("permission-denied", "Cannot fetch encryption keys for this user.");
    }
    return result;
});

// Mirrors RTDB presence changes to Firestore.
// This is the fallback for abrupt disconnects (power off, crash) where the Android
// onStop() lifecycle method never fires. Firebase RTDB runs onDisconnect() server-side
// in those cases, writing to RTDB — this function propagates that to Firestore.
exports.syncPresenceToFirestore = onValueWritten(
    // Must be co-located with the RTDB instance (europe-west1). A 2nd-gen RTDB
    // trigger validates against databases in its own region; without this it
    // defaults to us-central1, where no RTDB exists, and the deploy fails.
    { ref: "/presence/{userId}", region: "europe-west1" },
    async (event) => {
        const userId = event.params.userId;
        const presence = event.data.after.val();
        if (!presence) return null;

        const isOnline = presence.isOnline === true;
        const lastSeen = presence.lastSeen || Date.now();

        // Use a transaction to prevent a stale write (e.g. reordered invocations on
        // multi-device or rapid connect/disconnect) from overwriting a newer value.
        const userRef = admin.firestore().collection("users").doc(userId);
        await admin.firestore().runTransaction(async (tx) => {
            const snap = await tx.get(userRef);
            const existing = snap.exists ? (snap.data().lastSeen || 0) : 0;
            // Only write if this event is newer than what Firestore already has
            if (lastSeen >= existing) {
                tx.update(userRef, { isOnline, lastSeen });
            }
        });
        return null;
    }
);

exports.sendCallPushNotification = onDocumentCreated(
    { document: "calls/{callId}", region: "europe-west1" },
    async (event) => {
        const callData = event.data.data();
        const callId = event.params.callId;

        if (callData.status !== "ringing") return null;

        const callerId = callData.callerId;
        const calleeId = callData.calleeId;

        logger.info(`Incoming call ${callId} from ${callerId} to ${calleeId}`);

        try {
            const [callerSnap, calleeSnap, blockedSnap] = await Promise.all([
                admin.firestore().collection("users").doc(callerId).get(),
                admin.firestore().collection("users").doc(calleeId).get(),
                admin.firestore().collection("users").doc(calleeId)
                    .collection("blockedUsers").doc(callerId).get()
            ]);

            if (blockedSnap.exists) {
                logger.info(`Callee ${calleeId} has blocked caller ${callerId}, skipping call notification`);
                return null;
            }

            if (!calleeSnap.exists) {
                logger.error(`Callee ${calleeId} not found`);
                return null;
            }

            const fcmToken = calleeSnap.data().fcmToken;
            if (!fcmToken) {
                logger.info(`Callee ${calleeId} has no FCM token`);
                return null;
            }

            const callerData = callerSnap.exists ? callerSnap.data() : {};
            const callerName = callerData.displayName || "Unknown";
            const callerAvatarUrl = callerData.avatarUrl || "";

            const payload = {
                token: fcmToken,
                data: {
                    type: "incoming_call",
                    callId: callId,
                    callerId: callerId,
                    callerName: callerName,
                    callerAvatarUrl: callerAvatarUrl,
                    // FCM data values are strings. A call document without the
                    // field comes from an older app and is a voice call.
                    video: callData.video === true ? "true" : "false"
                },
                android: incomingCallAndroidConfig()
            };

            const response = await admin.messaging().send(payload);
            logger.info(`Call push sent to ${calleeId}:`, response);
            return null;
        } catch (error) {
            logger.error("Error sending call push notification:", error);
            return null;
        }
    }
);

// Returns the reaction entries (userId → emoji) that are new or changed in
// `after` compared to `before`. Removed reactions are ignored — removing a
// reaction must not notify anyone.
function diffAddedReactions(before, after) {
    const added = {};
    for (const [userId, emoji] of Object.entries(after || {})) {
        if ((before || {})[userId] !== emoji) {
            added[userId] = emoji;
        }
    }
    return added;
}

exports.sendReactionPushNotification = onDocumentUpdated(
    { document: "chats/{chatId}/messages/{messageId}", region: "europe-west1" },
    async (event) => {
        // This trigger fires on every message update (status changes like
        // DELIVERED/READ included), so bail out before any Firestore reads
        // unless a reaction was actually added or changed.
        const before = event.data.before.data();
        const after = event.data.after.data();
        const addedReactions = diffAddedReactions(before.reactions, after.reactions);
        if (Object.keys(addedReactions).length === 0) return null;

        const chatId = event.params.chatId;
        const messageId = event.params.messageId;
        const messageAuthorId = after.senderId;

        try {
            const chatSnap = await admin.firestore().collection("chats").doc(chatId).get();
            if (!chatSnap.exists) {
                logger.error(`Chat ${chatId} not found`);
                return null;
            }
            const chatData = chatSnap.data();
            const participants = chatData.participants || [];
            const chatType = chatData.type || "INDIVIDUAL";

            await Promise.all(Object.entries(addedReactions).map(async ([reactorId, emoji]) => {
                // 1:1 chats: always notify the other person, even for a
                // reaction on the reactor's own message. Groups/broadcasts:
                // only the message author, and never the reactor themself.
                const recipients = chatType === "INDIVIDUAL"
                    ? participants.filter(id => id !== reactorId)
                    : [messageAuthorId].filter(id => id && id !== reactorId);
                if (recipients.length === 0) return;

                const reactorSnap = await admin.firestore().collection("users").doc(reactorId).get();
                const reactorName = reactorSnap.exists ? reactorSnap.data().displayName : "Someone";

                await Promise.all(recipients.map(async (recipientId) => {
                    try {
                        const [receiverSnap, blockedSnap] = await Promise.all([
                            admin.firestore().collection("users").doc(recipientId).get(),
                            admin.firestore().collection("users").doc(recipientId)
                                .collection("blockedUsers").doc(reactorId).get()
                        ]);
                        if (!receiverSnap.exists) {
                            logger.info(`Recipient ${recipientId} not found`);
                            return;
                        }
                        if (blockedSnap.exists) {
                            logger.info(`Recipient ${recipientId} has blocked reactor ${reactorId}, skipping notification`);
                            return;
                        }

                        const fcmToken = receiverSnap.data().fcmToken;
                        if (!fcmToken) {
                            logger.info(`Recipient ${recipientId} has no FCM token saved`);
                            return;
                        }

                        // No messageContent on purpose: in release builds the
                        // content field holds Signal ciphertext.
                        const payload = {
                            token: fcmToken,
                            data: {
                                type: "reaction",
                                chatId: chatId,
                                senderId: reactorId,
                                senderName: reactorName || "Someone",
                                messageId: messageId,
                                messageAuthorId: messageAuthorId || "",
                                emoji: emoji,
                                chatType: chatType,
                                chatName: chatData.name || ""
                            },
                            android: {
                                priority: "high"
                            }
                        };

                        const response = await admin.messaging().send(payload);
                        logger.info(`Reaction push sent to ${recipientId}:`, response);
                    } catch (err) {
                        logger.error(`Error sending reaction push to ${recipientId}:`, err);
                    }
                }));
            }));
            return null;
        } catch (error) {
            logger.error("Error sending reaction push notification:", error);
            return null;
        }
    }
);

exports.sendPushNotification = onDocumentCreated(
    { document: "chats/{chatId}/messages/{messageId}", region: "europe-west1" },
    async (event) => {
        const messageData = event.data.data();
        const chatId = event.params.chatId;
        const senderId = messageData.senderId;
        const mentions = messageData.mentions || [];

        logger.info(`New message in chat ${chatId} from ${senderId}`);

        try {
            // 1. Fetch the chat document and sender's display name concurrently
            const db = admin.firestore();
            const [chatSnap, senderSnap] = await Promise.all([
                db.collection("chats").doc(chatId).get(),
                senderId
                    ? db.collection("users").doc(senderId).get()
                    : Promise.resolve({ exists: false })
            ]);
            if (!chatSnap.exists) {
                logger.error(`Chat ${chatId} not found`);
                return null;
            }

            const chatData = chatSnap.data();
            const participants = chatData.participants || [];
            const chatType = chatData.type || "INDIVIDUAL";

            const senderName = senderSnap.exists ? senderSnap.data().displayName : "New Message";

            // 2. Identify recipients (all participants except the sender)
            const recipients = participants.filter(id => id !== senderId);
            if (recipients.length === 0) {
                logger.info("No recipients found (could be a self-chat)");
                return null;
            }

            // 3. Increment per-user unread counts + send push notifications concurrently.
            // A call message counts as unread only when it was missed.
            const unread = unreadUpdates(messageData, recipients, admin.firestore.FieldValue.increment(1));
            const unreadPromise = Object.keys(unread).length > 0
                ? db.collection("chats").doc(chatId).update(unread)
                : Promise.resolve();

            const mentionsStr = Array.isArray(mentions) ? mentions.join(",") : "";
            const pushPromise = Promise.all(recipients.map(async (recipientId) => {
                try {
                    const [receiverSnap, blockedSnap] = await Promise.all([
                        db.collection("users").doc(recipientId).get(),
                        senderId
                            ? db.collection("users").doc(recipientId)
                                .collection("blockedUsers").doc(senderId).get()
                            : Promise.resolve({ exists: false })
                    ]);
                    if (!receiverSnap.exists) {
                        logger.info(`Recipient ${recipientId} not found`);
                        return;
                    }
                    if (blockedSnap.exists) {
                        logger.info(`Recipient ${recipientId} has blocked sender ${senderId}, skipping notification`);
                        return;
                    }

                    const fcmToken = receiverSnap.data().fcmToken;
                    if (!fcmToken) {
                        logger.info(`Recipient ${recipientId} has no FCM token saved`);
                        return;
                    }

                    const payload = {
                        token: fcmToken,
                        data: {
                            chatId: chatId,
                            senderId: senderId || "",
                            senderName: senderName || "New Message",
                            messageId: event.params.messageId,
                            chatType: chatType,
                            chatName: chatData.name || "",
                            mentions: mentionsStr,
                            messageType: messageData.type || "TEXT",
                            messageContent: messageData.content || "",
                            // Every call message is pushed, so the callee's app stores it and
                            // its Calls tab lists the call. The app notifies only a missed one.
                            ...callMessagePushData(messageData)
                        },
                        android: {
                            priority: "high"
                        }
                    };

                    const response = await admin.messaging().send(payload);
                    logger.info(`Push sent to ${recipientId}:`, response);
                } catch (err) {
                    logger.error(`Error sending push to ${recipientId}:`, err);
                }
            }));

            await Promise.all([unreadPromise, pushPromise]);
            return null;
        } catch (error) {
            logger.error("Error sending push notification:", error);
            return null;
        }
    }
);

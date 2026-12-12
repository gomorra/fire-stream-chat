const assert = require("node:assert/strict");
const { describe, test } = require("node:test");
const admin = require("firebase-admin");
const functions = require("../index");

function deferred() {
    let resolve;
    let reject;
    const promise = new Promise((res, rej) => {
        resolve = res;
        reject = rej;
    });
    return { promise, resolve, reject };
}

describe("Cloud Function regions", () => {
    test("Firestore and RTDB triggers are co-located in europe-west1", () => {
        for (const name of [
            "sendPushNotification",
            "sendReactionPushNotification",
            "sendCallPushNotification",
            "syncPresenceToFirestore",
        ]) {
            assert.deepEqual(
                functions[name].__endpoint.region,
                ["europe-west1"],
                `${name} should target europe-west1`,
            );
        }
    });

    test("onCall functions stay in the default region for older clients", () => {
        for (const name of ["claimPreKeyBundle", "getTurnCredentials"]) {
            assert.equal(
                functions[name].__endpoint.region,
                undefined,
                `${name} must not override region`,
            );
        }
    });
});

function makeFakeDb({ getChat, getUser, getBlockedUser } = {}) {
    const startedReads = [];
    const chatUpdates = [];

    const db = {
        collection(col) {
            return {
                doc(id) {
                    if (col === "chats") {
                        return {
                            get() {
                                startedReads.push(`chats/${id}`);
                                return getChat(id);
                            },
                            async update(fields) {
                                chatUpdates.push({ id, fields });
                            },
                        };
                    }
                    if (col === "users") {
                        return {
                            get() {
                                startedReads.push(`users/${id}`);
                                return getUser(id);
                            },
                            collection(sub) {
                                assert.equal(sub, "blockedUsers");
                                if (!getBlockedUser) {
                                    throw new Error("Unexpected blockedUsers lookup");
                                }
                                return {
                                    doc(blockedId) {
                                        return {
                                            get: () => getBlockedUser(id, blockedId),
                                        };
                                    },
                                };
                            },
                        };
                    }
                    throw new Error(`Unexpected collection: ${col}`);
                },
            };
        },
    };

    return { db, startedReads, chatUpdates };
}

async function withMockedAdmin(fakeDb, fn) {
    const FieldValue = admin.firestore.FieldValue;
    const sentPayloads = [];
    const fakeFirestore = () => fakeDb;
    fakeFirestore.FieldValue = FieldValue;

    Object.defineProperty(admin, "firestore", { value: fakeFirestore, configurable: true });
    Object.defineProperty(admin, "messaging", {
        value: () => ({
            async send(payload) {
                sentPayloads.push(payload);
                return "msg-ok";
            },
        }),
        configurable: true,
    });

    try {
        return await fn({ sentPayloads });
    } finally {
        delete admin.firestore;
        delete admin.messaging;
    }
}

describe("sendPushNotification", () => {
    test("starts chats/{chatId} and users/{senderId} reads concurrently before either resolves", async () => {
        const chatRead = deferred();
        const senderRead = deferred();

        const { db, startedReads, chatUpdates } = makeFakeDb({
            getChat: () => chatRead.promise,
            getUser: (id) => {
                if (id === "alice") return senderRead.promise;
                return Promise.resolve({
                    exists: true,
                    data: () => ({ fcmToken: `token-${id}` }),
                });
            },
            getBlockedUser: async () => ({ exists: false }),
        });

        await withMockedAdmin(db, async ({ sentPayloads }) => {
            const event = {
                params: { chatId: "chat-1", messageId: "msg-1" },
                data: {
                    data: () => ({
                        senderId: "alice",
                        type: "TEXT",
                        content: "hello",
                        mentions: [],
                    }),
                },
            };

            const pending = functions.sendPushNotification.run(event);

            // Both independent reads must be initiated before either promise settles.
            assert.deepEqual(startedReads, ["chats/chat-1", "users/alice"]);

            senderRead.resolve({
                exists: true,
                data: () => ({ displayName: "Alice" }),
            });
            chatRead.resolve({
                exists: true,
                data: () => ({
                    participants: ["alice", "bob"],
                    type: "INDIVIDUAL",
                }),
            });

            await pending;
            assert.equal(sentPayloads.length, 1);
            assert.equal(sentPayloads[0].token, "token-bob");
            assert.equal(sentPayloads[0].data.senderName, "Alice");
            assert.equal(chatUpdates.length, 1);
        });
    });

    test("handles missing senderId safely without reading users/ or throwing", async () => {
        const { db, startedReads } = makeFakeDb({
            getChat: async () => ({
                exists: true,
                data: () => ({
                    participants: ["bob"],
                    type: "INDIVIDUAL",
                }),
            }),
            getUser: async () => ({
                exists: true,
                data: () => ({ fcmToken: "token-bob" }),
            }),
        });

        await withMockedAdmin(db, async ({ sentPayloads }) => {
            await functions.sendPushNotification.run({
                params: { chatId: "chat-2", messageId: "msg-2" },
                data: {
                    data: () => ({
                        type: "TEXT",
                        content: "system",
                    }),
                },
            });

            assert.deepEqual(startedReads, ["chats/chat-2", "users/bob"]);
            assert.equal(sentPayloads.length, 1);
            assert.equal(sentPayloads[0].data.senderId, "");
            assert.equal(sentPayloads[0].data.senderName, "New Message");
        });
    });
});

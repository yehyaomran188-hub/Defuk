const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user: cannot read or write user settings, conversations, or messages", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("conversations").get()
  );
  await assertFails(
    unauthDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_1")
      .set({
        userId: ALICE_UID,
        title: "Test",
        lastMessagePreview: "Hi",
        mode: "TEXT",
        messageCount: 1,
        createdAt: new Date(Date.now() - 1000),
        updatedAt: new Date(Date.now() - 1000),
      })
  );
});

test("User settings: owner create, partial voice update, and cross-user denial", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      displayName: "Alice",
      email: "alice@example.com",
      selectedVoiceId: "kore_ar",
      voiceSpeed: 1.0,
      voicePitch: 1.0,
      createdAt: now,
      updatedAt: now,
    })
  );

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      selectedVoiceId: "charon_deep",
      voiceSpeed: 1.15,
      voicePitch: 0.9,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Cross-user read/write denied
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).update({
      selectedVoiceId: "puck_ar",
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject ghost field & future timestamp
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      isAdmin: true,
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(
    aliceDb.collection("users").doc(BOB_UID).set({
      userId: BOB_UID,
      displayName: "Spoof",
      email: "spoof@example.com",
      selectedVoiceId: "kore_ar",
      voiceSpeed: 1.0,
      voicePitch: 1.0,
      createdAt: new Date(Date.now() + 60000),
      updatedAt: new Date(Date.now() + 60000),
    })
  );
});

test("Conversations and messages: create, list, rate message, and prevent cross-user or ghost-field access", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const created = new Date(Date.now() - 10000);

  const convRef = aliceDb
    .collection("users")
    .doc(ALICE_UID)
    .collection("conversations")
    .doc("conv_1");

  await assertSucceeds(
    convRef.set({
      userId: ALICE_UID,
      title: "سؤال عن الفضاء",
      lastMessagePreview: "مرحباً بك",
      mode: "TEXT",
      messageCount: 1,
      createdAt: created,
      updatedAt: created,
    })
  );

  // List own conversations succeeds even when empty or populated
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("conversations").get()
  );

  // Cross-user list/read/write fails
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("conversations").get()
  );
  await assertFails(
    bobDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("conv_1")
      .get()
  );

  // Create message inside existing conversation
  const msgRef = convRef.collection("messages").doc("msg_1");
  await assertSucceeds(
    msgRef.set({
      userId: ALICE_UID,
      conversationId: "conv_1",
      role: "MODEL",
      content: "أهلاً بك! كيف يمكنني مساعدتك اليوم؟",
      inputType: "TEXT",
      audioDurationSec: 0,
      rating: "NONE",
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject creating message with @DocumentId 'id' field or missing parent conversation
  await assertFails(
    convRef.collection("messages").doc("msg_with_id").set({
      id: "msg_with_id",
      userId: ALICE_UID,
      conversationId: "conv_1",
      role: "USER",
      content: "test",
      inputType: "TEXT",
      audioDurationSec: 0,
      rating: "NONE",
      createdAt: created,
      updatedAt: created,
    })
  );
  await assertFails(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("conversations")
      .doc("nonexistent_conv")
      .collection("messages")
      .doc("msg_orphan")
      .set({
        userId: ALICE_UID,
        conversationId: "nonexistent_conv",
        role: "USER",
        content: "orphan",
        inputType: "TEXT",
        audioDurationSec: 0,
        rating: "NONE",
        createdAt: created,
        updatedAt: created,
      })
  );

  // Partial update on rating succeeds; mutating content or createdAt fails
  await assertSucceeds(
    msgRef.update({
      rating: "UP",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertFails(
    msgRef.update({
      content: "Tampered",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertFails(
    msgRef.update({
      rating: "UP",
      createdAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );
});

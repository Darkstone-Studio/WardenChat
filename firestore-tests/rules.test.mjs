// Firestore security rules tests. Run with: npm test (starts the Firestore emulator).
import { after, before, beforeEach, describe, test } from "node:test";
import { readFileSync } from "node:fs";
import {
  assertFails,
  assertSucceeds,
  initializeTestEnvironment,
} from "@firebase/rules-unit-testing";
import {
  Timestamp,
  addDoc,
  collection,
  deleteDoc,
  doc,
  getDoc,
  getDocs,
  setDoc,
  updateDoc,
} from "firebase/firestore";

const ALICE = "alice-uid";
const BOB = "bob-uid";
const MALLORY = "mallory-uid";
const ALICE_CODE = "AAA-222-AAA";
const BOB_CODE = "BBB-333-BBB";
const FREE_CODE = "CCC-444-CCC";

let env;

const db = (uid) => (uid ? env.authenticatedContext(uid) : env.unauthenticatedContext()).firestore();

const inDays = (d) => Timestamp.fromMillis(Date.now() + d * 24 * 60 * 60 * 1000);

const message = (overrides = {}) => ({
  text: "merhaba",
  senderId: ALICE_CODE,
  senderName: "Alice",
  timestamp: Date.now(),
  delivered: false,
  expireAt: inDays(7),
  ...overrides,
});

before(async () => {
  env = await initializeTestEnvironment({
    projectId: "demo-wardenchat",
    firestore: { rules: readFileSync(new URL("../firestore.rules", import.meta.url), "utf8") },
  });
});

after(async () => env.cleanup());

beforeEach(async () => {
  await env.clearFirestore();
  await env.withSecurityRulesDisabled(async (ctx) => {
    const admin = ctx.firestore();
    await setDoc(doc(admin, "identity_map", ALICE_CODE), { ownerUid: ALICE });
    await setDoc(doc(admin, "identity_map", BOB_CODE), { ownerUid: BOB });
    await setDoc(doc(admin, "mailbox", BOB_CODE, "messages", "m1"), message());
  });
});

describe("identity_map", () => {
  test("claiming a free code succeeds", async () => {
    await assertSucceeds(setDoc(doc(db(MALLORY), "identity_map", FREE_CODE), { ownerUid: MALLORY }));
  });

  test("claiming a code for another uid fails", async () => {
    await assertFails(setDoc(doc(db(MALLORY), "identity_map", FREE_CODE), { ownerUid: ALICE }));
  });

  test("taking over an existing code fails", async () => {
    await assertFails(setDoc(doc(db(MALLORY), "identity_map", ALICE_CODE), { ownerUid: MALLORY }));
  });

  test("re-writing your own mapping fails (no updates)", async () => {
    await assertFails(setDoc(doc(db(ALICE), "identity_map", ALICE_CODE), { ownerUid: ALICE }));
  });

  test("invalid code format or extra fields fail", async () => {
    await assertFails(setDoc(doc(db(MALLORY), "identity_map", "BOSS-007"), { ownerUid: MALLORY }));
    await assertFails(setDoc(doc(db(MALLORY), "identity_map", FREE_CODE), { ownerUid: MALLORY, x: 1 }));
  });

  test("unauthenticated claim fails", async () => {
    await assertFails(setDoc(doc(db(null), "identity_map", FREE_CODE), { ownerUid: "x" }));
  });

  test("owner can read own mapping; a free code can be read", async () => {
    await assertSucceeds(getDoc(doc(db(ALICE), "identity_map", ALICE_CODE)));
    await assertSucceeds(getDoc(doc(db(MALLORY), "identity_map", FREE_CODE)));
  });

  test("someone else's mapping cannot be read or listed", async () => {
    await assertFails(getDoc(doc(db(MALLORY), "identity_map", ALICE_CODE)));
    await assertFails(getDocs(collection(db(MALLORY), "identity_map")));
  });

  test("only the owner can delete a mapping", async () => {
    await assertFails(deleteDoc(doc(db(MALLORY), "identity_map", ALICE_CODE)));
    await assertSucceeds(deleteDoc(doc(db(ALICE), "identity_map", ALICE_CODE)));
  });
});

describe("mailbox", () => {
  const bobInbox = (uid) => collection(db(uid), "mailbox", BOB_CODE, "messages");

  test("owner can list, read and delete own messages", async () => {
    await assertSucceeds(getDocs(bobInbox(BOB)));
    await assertSucceeds(getDoc(doc(bobInbox(BOB), "m1")));
    await assertSucceeds(deleteDoc(doc(bobInbox(BOB), "m1")));
  });

  test("others cannot list, read or delete someone's mailbox", async () => {
    await assertFails(getDocs(bobInbox(MALLORY)));
    await assertFails(getDoc(doc(bobInbox(ALICE), "m1")));
    await assertFails(deleteDoc(doc(bobInbox(ALICE), "m1")));
    await assertFails(getDocs(bobInbox(null)));
  });

  test("sending under your own code succeeds", async () => {
    await assertSucceeds(addDoc(bobInbox(ALICE), message()));
  });

  test("sending without the optional delivered field succeeds", async () => {
    const { delivered, ...rest } = message();
    await assertSucceeds(addDoc(bobInbox(ALICE), rest));
  });

  test("impersonating another sender fails", async () => {
    await assertFails(addDoc(bobInbox(MALLORY), message({ senderId: ALICE_CODE })));
  });

  test("sending under an unclaimed code fails", async () => {
    await assertFails(addDoc(bobInbox(MALLORY), message({ senderId: FREE_CODE })));
  });

  test("unauthenticated send fails", async () => {
    await assertFails(addDoc(bobInbox(null), message()));
  });

  test("invalid payloads fail", async () => {
    await assertFails(addDoc(bobInbox(ALICE), message({ text: "" })));
    await assertFails(addDoc(bobInbox(ALICE), message({ text: "x".repeat(4097) })));
    await assertFails(addDoc(bobInbox(ALICE), message({ senderName: "x".repeat(21) })));
    await assertFails(addDoc(bobInbox(ALICE), message({ timestamp: "now" })));
    await assertFails(addDoc(bobInbox(ALICE), message({ delivered: true })));
    await assertFails(addDoc(bobInbox(ALICE), message({ extra: 1 })));
  });

  test("old clients (<= 1.14.0) without expireAt can still send (transition period)", async () => {
    const { expireAt, ...oldClientMessage } = message();
    await assertSucceeds(addDoc(bobInbox(ALICE), oldClientMessage));
    const { senderName, ...noName } = oldClientMessage;
    await assertSucceeds(addDoc(bobInbox(ALICE), noName));
    await assertSucceeds(addDoc(bobInbox(ALICE), { ...noName, senderName: null }));
  });

  test("old clients still cannot impersonate", async () => {
    const { expireAt, ...oldClientMessage } = message();
    await assertFails(addDoc(bobInbox(MALLORY), oldClientMessage));
  });

  test("expireAt, when present, must be a timestamp within 8 days", async () => {
    await assertFails(addDoc(bobInbox(ALICE), message({ expireAt: inDays(-1) })));
    await assertFails(addDoc(bobInbox(ALICE), message({ expireAt: inDays(30) })));
    await assertFails(addDoc(bobInbox(ALICE), message({ expireAt: Date.now() + 1000 })));
  });

  test("sending to an invalid mailbox code fails", async () => {
    await assertFails(addDoc(collection(db(ALICE), "mailbox", "not-a-code", "messages"), message()));
  });

  test("messages cannot be updated, even by the owner", async () => {
    await assertFails(updateDoc(doc(bobInbox(BOB), "m1"), { delivered: true }));
  });
});

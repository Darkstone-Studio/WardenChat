# Warden Chat

Anonymous Android messenger: each user gets a random 9-char identity code (`45H-68Y-U8T`, alphabet
`23456789ABCDEFGHJKLMNPQRSTUVWXYZ`), no phone/email. Messages wait in Firestore only until the
recipient's app receives them, then are deleted. Kotlin + Jetpack Compose, single module `app/`.

The user writes in Turkish; answer in Turkish. UI strings are hardcoded Turkish in the composables
(no `strings.xml` yet). Commit style: `feat: ...` / `fix: ...`, committed straight to `main`.

## Layout

- `ui/LinkUpViewModel.kt` — the single ViewModel for everything (identity, contacts, in-memory
  conversations, sending, self-destruct, background notifications). Shared by all screens.
- `data/MailboxRepository.kt` — all Firestore access: `claimIdentity`, `sendMessage`,
  `listenToMailbox` (deletes each doc after processing), `clearMailbox`.
- `data/MailboxCheckWorker.kt` — 15-min periodic WorkManager fallback that notifies about waiting
  messages when the app is not running. `data/MessageNotifier.kt` builds all notifications.
- `data/room/` — Room `contacts` table (peerId, displayName, lastMessage). Messages themselves are
  **in memory only** (`_conversations`); they vanish when the process dies.
- `firestore.rules` + `firestore-tests/` — security rules and their emulator tests.
- `docs/` — GitHub Pages site (invite page `add.html`, privacy policy). Deep links:
  `wardenchat://add/<code>` and `https://darkstone-studio.github.io/WardenChat/add.html?id=<code>`.

## Firestore model and rules

- `identity_map/{code} = { ownerUid }` — create-once, never updatable; readable only by its owner
  (or when it does not exist). The app relies on PERMISSION_DENIED meaning "taken by another account".
- `mailbox/{code}/messages/{id} = { text, senderId, senderName, timestamp, delivered, expireAt }` —
  owner-only read/delete; create requires the sender to own `senderId`.
- **Transition mode:** `expireAt` and `senderName` are optional so app <= 1.14.0 keeps working.
  Make them required in `isValidMessage` once old versions are gone.
- The TTL policy on `messages.expireAt` (in `firestore.indexes.json`) is **not active**: the project is
  on the Spark plan and TTL needs billing. Deploy rules alone with `--only firestore:rules`.
- Any change to message fields must be made in the app, `firestore.rules` and the tests together.
- Rules are live infrastructure: confirm with the user before deploying.

## Commands

```bash
./gradlew :app:assembleDebug                         # build (needs network; --offline lacks aapt2)

# Rules tests (Firestore emulator needs Java 11+; system java is 1.8, use Android Studio's JBR)
cd firestore-tests && npm install
JAVA_HOME="/c/Program Files/Android/Android Studio/jbr" PATH="/c/Program Files/Android/Android Studio/jbr/bin:$PATH" npm test

# Deploy rules (user must have run `npx firebase login` in firestore-tests/)
npx --prefix firestore-tests firebase deploy --only firestore:rules --project warden-chat-a706b
```

## Testing on the user's phone

- adb: `$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe`. Device is a Samsung SM-M156B (Android 16)
  with the user's real data: install with `adb install -r` (keeps data), never uninstall or clear.
- Logs: `adb logcat -s WardenChat:*` (all app logs use tag `WardenChat`).
- The phone has a secure lock screen; if it locks, ask the user to unlock. Never try to enter a PIN.
- To simulate another user, sign up anonymously via the Identity Toolkit REST API (API key in
  `app/google-services.json`), claim a test code in `identity_map`, then write to the phone's mailbox
  via the Firestore REST API. Clean up afterwards: delete the test `identity_map` doc and the test
  contact on the phone (long-press → Sil), and restore any settings you toggled.
- UI automation: `uiautomator dump` + `input tap`. Match labels exactly: "Mesajlar" (tab) is also a
  prefix of "Mesajları Yok Et" (setting).

## Gotchas

- Never call `Tasks.await()` from `viewModelScope` (main thread: it throws and was silently caught,
  which broke auth/identity writes). Use `kotlinx.coroutines.tasks.await`.
- Samsung kills the backgrounded app almost immediately **and wipes its WorkManager jobs**, so the
  periodic worker may not run until the app is reopened. Real fix is FCM.
- While the process is alive in the background, the live listener consumes messages, so it posts the
  notification itself (`notifyIfInBackground`); the worker would find an empty mailbox.
- Self-destruct (5 s) starts when the bubble is on screen (`ChatDetailScreen.MessageBubble`), not on
  receipt.
- `uiEvent` is a buffered Channel collected only by `ChatListScreen`; other screens need their own
  feedback (e.g. `generateNewId(onResult)`).
- Source files are CRLF; keep line endings when scripting edits.
- `applicationId` is still `com.example.wardenchat` (Play Store rejects it). Release build has R8 off.

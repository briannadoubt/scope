# Scope for Android

A native Android app for Scope boards, matching the SwiftUI app in [`App/`](../App).
Kotlin, Jetpack Compose and Material 3. It needs Android 8.0 or later.

## Build and run

You need JDK 21 and the Android SDK (platform 37.2, build-tools 37.0.0).

```bash
cd Android
./gradlew :app:installDebug
```

Tests:

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug
```

`DeviceTest` checks the Android Keystore, Android's own cryptography, network discovery and
whether the QR code can be read as it is drawn, so it needs an emulator or device. CI doesn't run it:

```bash
./gradlew :app:connectedDebugAndroidTest
```

To try the app against a hub without touching your own boards, start one with a
temporary home folder in its own terminal, from `Android/`. Then connect an
emulator to `http://10.0.2.2:4700`:

```bash
export HOME="$(mktemp -d)" REPO="$PWD/.."
mkdir "$HOME/board" && cd "$HOME/board"
node "$REPO/bin/scope.js" init
node "$REPO/bin/scope.js" serve -p 4700 --no-open
```

To try sharing boards without the public mailbox, start your own and build the app with
its address. `adb reverse` lets an emulator or phone reach it as `localhost`:

```bash
node ../bin/scope.js mailbox --port 4330 --file "$(mktemp -d)/mailbox.db"
adb reverse tcp:4330 tcp:4330
./gradlew :app:installDebug -PscopeMailbox=http://localhost:4330
```

With `SCOPE_MAILBOX=http://localhost:4330` set, the unit tests also run against it.

Release builds are unsigned. Keep signing keys and passwords out of this
repository; it is public.

## Layout of the code

| Folder | What it holds |
|---|---|
| `model/` | The hub's JSON |
| `local/` | Boards kept on this device, locking their changes, and sharing them with the person's other devices ([how](../docs/your-devices.md)) |
| `net/` | HTTP, live updates (SSE), certificate rule, discovery, pairing |
| `store/` | `AppStore` (what the screens show), work that outlives a screen (`Task`, `AddingDevice`), saved connection, offline copy |
| `ui/` | Compose screens |

## Certificates

`net/HubTrust.kt` decides which hubs may be trusted:

- A hub on the local network may use its own certificate. If the app knows the
  hub's authority, from its announcement or from pairing, the certificate must
  be signed by it. If you type the address of a hub that isn't announced, the
  app accepts the authority it shows the first time and requires it afterwards.
- A hub on the internet needs `https://` and a certificate Android trusts,
  because it is sent the API key.
- Redirects are never followed, so a key can't be passed on to another server.

## Parity with iOS

"Seen" means tried in an emulator against a throwaway hub.

| Feature | Status |
|---|---|
| Start, rename and delete boards kept on this device, next to the hub's | Seen |
| Add a device with a QR code, by scanning, link or copying, in both directions | Seen, with the iOS app's code on the other side and a local mailbox |
| Every board on every device, edits, deleting, removing a device, stopping | Seen, with the iOS app's code on the other side and a local mailbox |
| Screen lock before adding or removing a device | Seen, with a PIN |
| Own mailbox for a board | Seen |
| Recovery code | Not yet. A code made on another device isn't listed as a device |
| Connect with a hub address and API key | Seen |
| Find hubs on the local network (`_scope._tcp`) | Seen, with an announcement made inside the emulator |
| Pair with a 6-digit code and client certificate | Seen, including a wrong code, a revoked device, a connection that fails after pairing, and a hub with a new authority |
| Connection remembered, secrets in the Android Keystore | Seen |
| Board with its own columns | Seen |
| Search | Seen |
| Ticket detail with Markdown and Mermaid diagrams | Seen |
| Create, edit and delete tickets | Seen |
| Move cards: touch and hold for "Move to", or drag | Seen |
| Graph: epics, links, spotlight, zoom by pinch or buttons, collapse | Seen |
| Overview, history, settings | Seen |
| Online and local boards labelled | Seen, with a stand-in for the online board |
| Live updates | Seen |
| Read-only saved copy when offline | Seen |
| No editing for viewers | Seen, with a stand-in for the viewer role |
| Phone, foldable (open, half open, closed) and tablet, light and dark | Seen |

Not checked: a physical device and its camera, the real hosted hub, and discovery of a hub
on another computer, which an emulator's network can't reach. Retrying a failed
lookup on Android 13 and older has a unit test only.

### Different on purpose

- Boards kept on this device are not in Android's backups, because the app keeps
  everything out of them. On iOS they are part of the device's backup.
- The type of an existing ticket is shown, not editable. The hub ignores
  changes to it.
- Editing sends only the fields that changed, and asks before dropping edits,
  also when you switch boards.
- A paired hub is remembered after the app restarts.
- The graph asks an online hub for links slowly enough to stay under its request
  limit, so a change to a link can take a minute or more to show there.
- History shows an error when it can't load.
- Boards are synced while the app is on screen and once more when you leave it.
- A ticket opens beside the board when there is room.
- Pictures in Markdown show their text only, so reading a ticket doesn't contact
  other servers. Mermaid diagrams do load Mermaid from a public CDN, as on iOS.

### Later

- The app targets Android 16 (API 36). Targeting 37 will need the local network
  permission for finding and reaching hubs.

# Changelog

Semver; versionCode +1 every release. Mirrors in-app Version
Ingredients (`VersionIngredients.kt`) — keep both in sync.

## 1.0.1 (versionCode 2) — 2027-01-02

What: field-log connection fixes. Host re-listens in a loop
(was accept-once; QR stayed up with nothing listening, joiner
retries died "read ret: -1"). Generation-guarded sockets (a
stopped session could close the next connection). Explicit
bonding with wait + pairing-prompt guidance, connect retries on
fresh sockets, handshake/session-cap watchdogs, single close
notification, error messages naming exact next step
(ConnectionErrors, unit-tested), send/image disabled while
disconnected with draft preserved, one-tap Resume chat for
known peers (host/join role derived from identity keys so
either side taps Resume; join side retries ~1 min), discovery
name-changed handling, navigation-bar/IME insets so chat input
clears bottom system controls in portrait. Invite flow for
people without the app: download QR from the live manifest,
share-sheet invite link, and offline APK-file send (Nearby/
Bluetooth) of the exact installed build, then pairing QR.
Permission/Bluetooth prompts now continue the original tap.

Why: Dan's 2027-01-02 debug log — repeated connect failures
and "send failed: socket closed" against a dead session with
no guidance and no way back in.

## 1.0.0 (versionCode 1) — 2027-01-01

What: proper secure rebuild (Dan's option 2). Noise XX handshake
(X25519 + ChaCha20-Poly1305 + SHA-256, Signal's noise-java) over
secure RFCOMM, QR pairing with identity-key pinning, safety-number
comparison, peer trust store with key-change blocking, per-device
identity wrapped by AndroidKeyStore, forward-secret sessions with
strict replay protection and rekeying, text/emoji + chunked image
messages, CameraX+ZXing QR scanner, in-app update check via
app-releases manifest, Version Ingredients, crypto unit tests in
CI. Package changed to `com.dannwold.chemochat`; old
`com.example.chemochat` (AES-CBC shared-password, insecure socket)
is replaced — uninstall it.

Why: the old app's crypto was encryption in name only. This is the
vetted-protocol version: no homebrew primitives, honest threat
model (SECURITY.md), no server, fully offline chat.

Signing: debug-signed until Dan adds the RELEASE_* + RELEASES_TOKEN
secrets to this repo (see README). Nothing published as an update
until release-signed.

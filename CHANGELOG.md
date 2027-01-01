# Changelog

Semver; versionCode +1 every release. Mirrors in-app Version
Ingredients (`VersionIngredients.kt`) — keep both in sync.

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

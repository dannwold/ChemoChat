# ChemoChat

Private phone-to-phone chat over Bluetooth, with a real secure
protocol instead of encryption theatre. Built by Dan Wold + Whoney,
2027-01-01. Package `com.dannwold.chemochat` (the old
`com.example.chemochat` app is replaced — uninstall it; this is a
fresh install with a fresh identity).

## What it does (1.0.0)

- **Noise XX handshake** (`Noise_XX_25519_ChaChaPoly_SHA256`, Noise
  rev34) via Signal's noise-java fork — X25519 static + ephemeral
  DH, ChaCha20-Poly1305 AEAD, transcript-bound, forward-secret
  sessions. No homebrew crypto.
- **Secure RFCOMM transport** (`listenUsingRfcommWithServiceRecord`
  / `createRfcommSocketToServiceRecord`): authenticated, encrypted
  Bluetooth link underneath, Noise end-to-end on top.
- **QR pairing**: host shows a QR carrying its identity public key;
  the joiner pins that key and aborts the handshake if any other
  key answers. Paste-code fallback included.
- **Safety numbers**: 60-digit grouped number both phones derive
  from the pair of identity keys; compare in person to verify.
- **Peer trust store**: known peers, QR-verified vs
  trust-on-first-use state, and hard blocking when a known
  Bluetooth device presents a different identity key.
- **Text/emoji and images** (chunked, authenticated, replay-proof).
  Audio is deferred — see docs/PROTOCOL.md. No stubs pretending.
- **Offline chat**: no server, no account. INTERNET permission is
  only for the in-app update check (below).
- **Version Ingredients** in-app (More), in sync with CHANGELOG.
- **In-app update** via `chemochat.json` manifest in the public
  releases-only repo `dannwold/app-releases`, SHA-256 verified
  before install. Only release-signed builds are ever published.

## How to use (two phones)

1. Both phones: install ChemoChat, set a display name, Bluetooth on.
2. Host phone: **Host — show my QR code**, accept the discoverable
   prompt.
3. Join phone: **Join — scan their QR code**, point at the host.
   Accept the Bluetooth pairing prompt if one appears.
4. Both phones land in chat. Compare the **Safety #** on both
   screens; tap "Numbers match" when they do.
5. Next time, reconnect from Known peers (identity key is pinned;
   a changed key is blocked, not silently accepted).

## Security

Read [SECURITY.md](SECURITY.md) for the honest threat model and
[docs/PROTOCOL.md](docs/PROTOCOL.md) for protocol design, the
XX-vs-IK/KK reasoning, RFCOMM-vs-BLE, identity-key storage, and
minSdk decision.

## Signing

Release signing comes from CI secrets only; no keystore in the repo.
Until Dan adds these secrets to `dannwold/ChemoChat`, CI builds a
**debug-signed** APK with a loud warning and publishes nothing.
Secret values are write-only on GitHub and cannot be copied between
repos — each app repo needs its own copy set:

| Secret | Value |
|---|---|
| `RELEASE_KEYSTORE_B64` | base64 of the one release keystore (alias `dannwold-release`) |
| `RELEASE_STORE_PASSWORD` | keystore store password |
| `RELEASE_KEY_ALIAS` | `dannwold-release` |
| `RELEASE_KEY_PASSWORD` | same as store password (PKCS12) |
| `RELEASES_TOKEN` | fine-grained PAT scoped **only** to `dannwold/app-releases`, Contents read/write |

Token values never go in chat. A debug-signed install cannot be
updated by a release-signed build — if a signed build is imminent,
wait for it rather than installing debug first.

## Build

AGP 9.5.3 (built-in Kotlin; do not apply
`org.jetbrains.kotlin.android`), Kotlin 2.5.0, Gradle 9.9.4,
Compose BOM 2026.12.00, compileSdk 37.1, targetSdk 37, minSdk 26,
JDK 21 in CI. CameraX 1.7.0, ZXing core 3.6.0,
org.signal.forks:noise-java 0.1.1. Versions in
`gradle/libs.versions.toml`, re-verified 2027-01-01.

CI (`.github/workflows/build.yml`): unit tests (crypto handshake,
pinning, tamper, replay, rekey, safety numbers, RFC 7748 vector) →
signed release APK if secrets exist, else debug APK + warning →
artifact → publish to app-releases only when signed +
`RELEASES_TOKEN` set + main branch.

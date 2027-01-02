package com.dannwold.chemochat

/**
 * Version Ingredients: tappable in-app per-version what + why.
 * Keep in sync with CHANGELOG.md on every release (semver,
 * versionCode +1 each time).
 */
data class Ingredient(val version: String, val what: String, val why: String)

val VERSION_INGREDIENTS: List<Ingredient> = listOf(
    Ingredient(
        "1.0.1",
        "Connection reliability from Dan's field log: host keeps " +
            "listening after a failed attempt or disconnect " +
            "(was one-shot, leaving a dead QR), pairing is " +
            "started and awaited explicitly, transient RFCOMM " +
            "failures retry on a fresh socket, handshake has a " +
            "real watchdog, stale sessions can no longer close " +
            "the next connection, errors name the exact next " +
            "step, send disables when disconnected, known peers " +
            "get one-tap Resume chat (roles derived from identity " +
            "keys, either side taps and hops in), and the chat " +
            "input clears the system navigation bar / keyboard. " +
            "Invite flow: download QR, share-sheet link, or " +
            "offline APK send, then pairing QR. Permission " +
            "prompts continue the original tap.",
        "First field test: connect died with Android's opaque " +
            "'read ret: -1', retries hit a host that had stopped " +
            "listening, and sends kept failing against a zombie " +
            "session. Every failure now either heals itself or " +
            "tells you the one tap that fixes it."
    ),
    Ingredient(
        "1.0.0",
        "Proper secure rebuild (option 2). Noise XX handshake " +
            "(X25519 + ChaCha20-Poly1305 + SHA-256) over a secure " +
            "RFCOMM Bluetooth socket, QR pairing that pins the host " +
            "identity key, safety-number comparison, peer trust " +
            "store with key-change blocking, per-device identity " +
            "wrapped by AndroidKeyStore, forward-secret sessions " +
            "with strict replay protection and rekeying, text/emoji " +
            "and chunked image messages, in-app update check, " +
            "Version Ingredients, full unit-test suite in CI.",
        "The old ChemoChat used AES-CBC with a shared password, no " +
            "MAC, no forward secrecy, and an insecure Bluetooth " +
            "socket — encryption in name only. Dan chose the proper " +
            "rebuild: vetted Noise protocol instead of homebrew, " +
            "honest threat model in SECURITY.md, no server, chat " +
            "works fully offline phone-to-phone."
    )
)

package com.dannwold.chemochat

/**
 * Version Ingredients: tappable in-app per-version what + why.
 * Keep in sync with CHANGELOG.md on every release (semver,
 * versionCode +1 each time).
 */
data class Ingredient(val version: String, val what: String, val why: String)

val VERSION_INGREDIENTS: List<Ingredient> = listOf(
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

# ChemoChat security model

Honest version. If a claim is not listed under "protects", assume
ChemoChat does **not** provide it.

## Protects

- **Message content confidentiality and integrity** against anyone
  in Bluetooth range (or relaying the link) who is not the pinned
  peer: Noise XX with X25519 + ChaCha20-Poly1305 AEAD. Every frame
  is authenticated; tampering, replay, duplication, and reordering
  are detected and the session fails closed.
- **Peer identity authentication**: each phone has a long-term
  X25519 identity keypair. QR pairing pins the host's key before
  the handshake completes; known-peer reconnects pin the stored
  key; a changed key for a known Bluetooth device is blocked.
  Safety numbers let both humans verify the key pair out of band.
- **Forward secrecy**: session keys derive from fresh ephemeral DH
  every connection, with deterministic rekeying every 1000 messages
  per direction and a 2-hour / 100k-message session cap. Stealing
  a phone later does not decrypt recorded past sessions (assuming
  ephemerals were not captured from live memory).
- **Identity key at rest**: the private identity bytes are
  AES-256-GCM encrypted under a non-exportable AndroidKeyStore key
  (StrongBox when available), backup disabled.
- **Update integrity**: update APKs are SHA-256 verified against
  the app-releases manifest before the installer launches, and
  only release-signed builds are ever published as updates.

## Does not protect against

- **Metadata and proximity**: Bluetooth device names/addresses,
  connection timing, message sizes and counts, and the fact that
  two phones are chatting nearby are visible to a radio observer.
  ChemoChat is not an anonymity tool.
- **Device compromise**: malware, a rooted phone, an unlocked
  stolen phone, screenshots, screen recording, notification
  previews, or the peer simply showing someone the chat. Endpoint
  security is the phone's job.
- **Physical coercion** or a peer who is not who you think socially:
  safety numbers verify keys, not people. Verify the human too.
- **Denial of service**: Bluetooth jamming, range limits, pairing
  spam, battery drain, or a peer flooding frames. The app fails
  closed, but it cannot make the radio work.
- **Bluetooth stack vulnerabilities** below the app layer. The
  secure RFCOMM socket requires bonding/encryption, and Noise sits
  on top, but a broken Bluetooth firmware is out of scope.
- **Key loss**: uninstalling or clearing app data destroys the
  identity. Peers will see a key change and block until a human
  verifies and forgets the old key. There is no recovery, by
  design.
- **Post-quantum attackers**: X25519 is not post-quantum. Recorded
  traffic could theoretically be decrypted by a future large
  quantum computer. Noted, not solved.
- **Traffic analysis via the update check**: the optional update
  check contacts GitHub over HTTPS, revealing IP + timing to
  GitHub/your network. Chat itself never touches the internet.

## Design choices worth knowing

- Noise **XX** for every connection (not IK/KK): uniform roles,
  mutual authentication, both static keys encrypted in transit.
  QR pinning + safety numbers provide the authentication strength
  KK would need pre-shared keys for. Full reasoning in
  docs/PROTOCOL.md.
- Display names are self-asserted labels, not identities. The
  fingerprint / safety number is the identity.
- The QR code contains a public key and Bluetooth name. It is not
  a secret, but showing it lets anyone nearby attempt to connect;
  the host should only host when expecting a peer.

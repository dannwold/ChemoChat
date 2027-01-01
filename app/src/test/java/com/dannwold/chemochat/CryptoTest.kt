package com.dannwold.chemochat

import com.southernstorm.noise.protocol.HandshakeState
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CryptoTest {

    private fun establishedPair(
        initiatorId: Identity = Identity.generate(),
        responderId: Identity = Identity.generate(),
        pinResponder: Boolean = true
    ): Pair<SecureSession, SecureSession> {
        val initiator = SecureSession.initiator(
            initiatorId, if (pinResponder) responderId.publicKey else null
        )
        val responder = SecureSession.responder(responderId)
        val m1 = initiator.writeHandshake("Alice")
        responder.readHandshake(m1)
        val m2 = responder.writeHandshake("Bob")
        initiator.readHandshake(m2)
        val m3 = initiator.writeHandshake("Alice")
        responder.readHandshake(m3)
        assertTrue(initiator.isEstablished)
        assertTrue(responder.isEstablished)
        return initiator to responder
    }

    @Test
    fun mutualAuthenticationAndNames() {
        val alice = Identity.generate()
        val bob = Identity.generate()
        val (a, b) = establishedPair(alice, bob)
        assertArrayEquals(bob.publicKey, a.remotePublicKey)
        assertArrayEquals(alice.publicKey, b.remotePublicKey)
        assertEquals("Bob", a.remoteDisplayName)
        assertEquals("Alice", b.remoteDisplayName)
        // Same transcript hash on both sides = same handshake.
        assertArrayEquals(a.handshakeHash, b.handshakeHash)
    }

    @Test
    fun textRoundTripBothDirections() {
        val (a, b) = establishedPair()
        val frame = a.encrypt(MsgType.TEXT, "hello 🖤".toByteArray())
        val received = b.decrypt(frame)
        assertEquals(MsgType.TEXT, received.type)
        assertEquals("hello 🖤", String(received.payload))
        val reply = b.encrypt(MsgType.TEXT, "hi back".toByteArray())
        assertEquals("hi back", String(a.decrypt(reply).payload))
    }

    @Test
    fun wrongQrPinnedIdentityAbortsBeforeMessage3() {
        val alice = Identity.generate()
        val bob = Identity.generate()
        val impostor = Identity.generate()
        // Alice scanned Bob's QR but an impostor answers.
        val initiator = SecureSession.initiator(alice, bob.publicKey)
        val responder = SecureSession.responder(impostor)
        responder.readHandshake(initiator.writeHandshake("Alice"))
        val m2 = responder.writeHandshake("Bob")
        val error = assertThrows(SecurityException::class.java) {
            initiator.readHandshake(m2)
        }
        assertTrue(error.message!!.contains("does not match"))
        assertFalse(initiator.isEstablished)
    }

    @Test
    fun tamperedHandshakeMessageRejected() {
        val alice = Identity.generate()
        val bob = Identity.generate()
        val initiator = SecureSession.initiator(alice, bob.publicKey)
        val responder = SecureSession.responder(bob)
        responder.readHandshake(initiator.writeHandshake("Alice"))
        val m2 = responder.writeHandshake("Bob")
        m2[m2.size - 1] = (m2[m2.size - 1].toInt() xor 1).toByte()
        assertThrows(SecurityException::class.java) {
            initiator.readHandshake(m2)
        }
    }

    @Test
    fun tamperedCiphertextRejectedAndSessionPoisoned() {
        val (a, b) = establishedPair()
        val frame = a.encrypt(MsgType.TEXT, "secret".toByteArray())
        frame[frame.size - 1] = (frame[frame.size - 1].toInt() xor 1).toByte()
        assertThrows(SecurityException::class.java) { b.decrypt(frame) }
        // Poisoned: even a fresh valid frame is refused on this session.
        val good = a.encrypt(MsgType.TEXT, "again".toByteArray())
        assertThrows(SecurityException::class.java) { b.decrypt(good) }
    }

    @Test
    fun replayedFrameRejected() {
        val (a, b) = establishedPair()
        val frame = a.encrypt(MsgType.TEXT, "once".toByteArray())
        b.decrypt(frame)
        assertThrows(SecurityException::class.java) { b.decrypt(frame) }
    }

    @Test
    fun outOfOrderAndDuplicateRejected() {
        val (a, b) = establishedPair()
        val first = a.encrypt(MsgType.TEXT, "first".toByteArray())
        val second = a.encrypt(MsgType.TEXT, "second".toByteArray())
        assertThrows(SecurityException::class.java) { b.decrypt(second) }
        // Session is poisoned after the violation; first is refused too.
        assertThrows(SecurityException::class.java) { b.decrypt(first) }
    }

    @Test
    fun sequenceHeaderTamperRejected() {
        val (a, b) = establishedPair()
        val frame = a.encrypt(MsgType.TEXT, "bound".toByteArray())
        frame[7] = 9 // seq is AEAD associated data, not just a label
        assertThrows(SecurityException::class.java) { b.decrypt(frame) }
    }

    @Test
    fun sessionsAreSeparatedForwardSecretKeys() {
        val alice = Identity.generate()
        val bob = Identity.generate()
        val (a1, b1) = establishedPair(alice, bob)
        val (a2, b2) = establishedPair(alice, bob)
        val plaintext = "same plaintext".toByteArray()
        val c1 = a1.encrypt(MsgType.TEXT, plaintext)
        val c2 = a2.encrypt(MsgType.TEXT, plaintext)
        // Fresh ephemerals => unrelated session keys/ciphertexts even
        // with identical static identities and plaintext.
        assertFalse(c1.contentEquals(c2))
        // A frame from session 1 does not decrypt in session 2.
        assertThrows(SecurityException::class.java) { b2.decrypt(c1) }
        assertEquals("same plaintext", String(b1.decrypt(c1).payload))
    }

    @Test
    fun rekeyBoundaryKeepsWorking() {
        val (a, b) = establishedPair()
        repeat((REKEY_EVERY + 5).toInt()) { i ->
            val frame = a.encrypt(MsgType.TEXT, "m$i".toByteArray())
            assertEquals("m$i", String(b.decrypt(frame).payload))
        }
    }

    @Test
    fun safetyNumberStableOrderIndependentAndKeySensitive() {
        val alice = Identity.generate()
        val bob = Identity.generate()
        val eve = Identity.generate()
        val ab = safetyNumber(alice.publicKey, bob.publicKey)
        assertEquals(ab, safetyNumber(bob.publicKey, alice.publicKey))
        assertEquals(ab, safetyNumber(alice.publicKey, bob.publicKey))
        assertNotEquals(ab, safetyNumber(alice.publicKey, eve.publicKey))
        assertEquals(60, ab.replace(" ", "").length)
        assertTrue(ab.replace(" ", "").all { it.isDigit() })
    }

    @Test
    fun identityFromPrivateKeyRoundTrips() {
        val identity = Identity.generate()
        val restored = Identity.fromPrivateKey(identity.privateKey)
        assertArrayEquals(identity.publicKey, restored.publicKey)
        assertEquals(identity.fingerprint, restored.fingerprint)
    }

    /**
     * RFC 7748 X25519 known-answer vector, exercised through the
     * same DHState the Noise handshake uses.
     */
    @Test
    fun x25519Rfc7748KnownAnswer() {
        fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }
            .toByteArray()
        val alicePrivate = hex(
            "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"
        )
        val alicePublic = hex(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
        )
        val bobPrivate = hex(
            "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
        )
        val bobPublic = hex(
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
        )
        val shared = hex(
            "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        )
        val alice = Identity.fromPrivateKey(alicePrivate)
        assertTrue(
            alicePublic.contentEquals(alice.publicKey),
            "alice public was " +
                alice.publicKey.joinToString("") { "%02x".format(it) }
        )
        val bob = Identity.fromPrivateKey(bobPrivate)
        assertArrayEquals(bobPublic, bob.publicKey)

        val hs = HandshakeState(PROTOCOL_NAME, HandshakeState.INITIATOR)
        try {
            hs.localKeyPair.setPrivateKey(alicePrivate, 0)
            val remote = hs.remotePublicKey
            remote.setPublicKey(bobPublic, 0)
            val result = ByteArray(32)
            hs.localKeyPair.calculate(result, 0, remote)
            assertArrayEquals(shared, result)
        } finally {
            hs.destroy()
        }
    }

    @Test
    fun qrPayloadRoundTripAndStrictParsing() {
        val identity = Identity.generate()
        val qr = QrPayload(
            identity.publicKey, "Dan Wold", "Dan's Phone",
            SERVICE_UUID, PROTOCOL_VERSION
        )
        val parsed = QrPayload.parse(qr.encode())
        assertTrue(parsed != null)
        assertArrayEquals(identity.publicKey, parsed!!.publicKey)
        assertEquals("Dan Wold", parsed.displayName)
        assertEquals("Dan's Phone", parsed.bluetoothName)
        // Wrong version / wrong UUID / garbage are all refused.
        assertNull(QrPayload.parse(qr.encode().replace("v=1", "v=2")))
        assertNull(
            QrPayload.parse(
                qr.encode().replace(SERVICE_UUID, "00000000-0000-0000-0000-000000000000")
            )
        )
        assertNull(QrPayload.parse("https://example.com"))
        assertNull(QrPayload.parse(""))
    }

    @Test
    fun peerTrustEvaluation() {
        val known = Identity.generate()
        val other = Identity.generate()
        assertEquals(
            PeerTrust.NEW,
            evaluatePeerTrust(null, emptyList(), known.publicKey)
        )
        assertEquals(
            PeerTrust.KNOWN,
            evaluatePeerTrust(
                known.publicKey, listOf(known.publicKey), known.publicKey
            )
        )
        assertEquals(
            PeerTrust.KEY_CHANGED,
            evaluatePeerTrust(
                known.publicKey, listOf(known.publicKey), other.publicKey
            )
        )
    }

    @Test
    fun imageChunkReassemblyAndConflicts() {
        val image = ByteArray(50_000) { (it % 251).toByte() }
        val chunks = ImageChunks.split(42, image)
        val reassembler = ImageChunks.Reassembler()
        var result: ByteArray? = null
        // Out-of-order chunk delivery still reassembles.
        for (chunk in chunks.reversed()) {
            reassembler.offer(chunk)?.let { result = it }
        }
        assertArrayEquals(image, result)

        val conflicting = ImageChunks.Reassembler()
        conflicting.offer(chunks[0])
        val evil = chunks[0].copyOf()
        evil[evil.size - 1] = (evil[evil.size - 1].toInt() xor 1).toByte()
        assertThrows(SecurityException::class.java) {
            conflicting.offer(evil)
        }
    }

    @Test
    fun oversizePayloadRefused() {
        val (a, _) = establishedPair()
        assertThrows(IllegalArgumentException::class.java) {
            a.encrypt(MsgType.TEXT, ByteArray(MAX_FRAME_BYTES))
        }
    }
}

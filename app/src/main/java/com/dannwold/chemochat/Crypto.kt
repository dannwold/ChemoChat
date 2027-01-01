package com.dannwold.chemochat

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/**
 * ChemoChat secure session core. Pure JVM (no Android imports) so the
 * whole handshake/transport is unit-tested in CI.
 *
 * Protocol: Noise_XX_25519_ChaChaPoly_SHA256 (Noise rev34) via
 * Signal's noise-java fork. No homebrew primitives and no novel
 * composition: X25519 static+ephemeral DH, HKDF chaining inside
 * Noise, ChaCha20-Poly1305 AEAD, transcript hash bound into every
 * handshake payload. See docs/PROTOCOL.md for the full reasoning,
 * including why XX (not IK/KK) and how QR pinning layers on top.
 *
 * This file adds only application framing around Noise:
 *  - a prologue binding protocol name/version + service UUID,
 *  - display-name payloads inside the (encrypted) handshake,
 *  - QR-pinned responder verification before the initiator reveals
 *    its own static key,
 *  - strict per-direction sequence numbers as AEAD associated data
 *    (replay / duplicate / out-of-order frames are rejected and the
 *    session fails closed),
 *  - deterministic rekey every [REKEY_EVERY] messages per direction
 *    and a hard session cap ([MAX_MESSAGES] / caller-side expiry).
 */

const val PROTOCOL_NAME = "Noise_XX_25519_ChaChaPoly_SHA256"
const val PROTOCOL_VERSION = 1

/** RFCOMM service UUID. Also bound into the Noise prologue. */
const val SERVICE_UUID = "c9e0a1b2-7f3d-4a5e-9b1c-2d3e4f5a6b7c"
const val SERVICE_NAME = "ChemoChat"

private val PROLOGUE: ByteArray =
    "ChemoChat/$PROTOCOL_VERSION/$PROTOCOL_NAME/$SERVICE_UUID"
        .toByteArray(Charsets.UTF_8)

const val REKEY_EVERY = 1000L
const val MAX_MESSAGES_PER_DIRECTION = 100_000L

/** Noise transport messages are capped at 65535 bytes on the wire. */
const val MAX_FRAME_BYTES = 65535

class SecurityException(message: String) : Exception(message)

/** Long-term per-device identity: an X25519 static keypair. */
class Identity(val privateKey: ByteArray, val publicKey: ByteArray) {
    init {
        require(privateKey.size == 32 && publicKey.size == 32)
    }

    val fingerprint: String get() = fingerprintOf(publicKey)

    companion object {
        fun generate(): Identity {
            val hs = HandshakeState(PROTOCOL_NAME, HandshakeState.INITIATOR)
            try {
                val local = hs.localKeyPair
                local.generateKeyPair()
                val priv = ByteArray(32).also { local.getPrivateKey(it, 0) }
                val pub = ByteArray(32).also { local.getPublicKey(it, 0) }
                return Identity(priv, pub)
            } finally {
                hs.destroy()
            }
        }

        /** Rebuild from stored private bytes; public key is re-derived. */
        fun fromPrivateKey(privateKey: ByteArray): Identity {
            require(privateKey.size == 32)
            // noise-java's DH expects a clamped X25519 scalar
            // (generateKeyPair produces one; setPrivateKey does not
            // clamp). Clamp on load per RFC 7748 decodeScalar25519;
            // idempotent for keys we generated and stored.
            @Suppress("NAME_SHADOWING")
            val privateKey = privateKey.copyOf().also {
                it[0] = (it[0].toInt() and 248).toByte()
                it[31] = ((it[31].toInt() and 127) or 64).toByte()
            }
            val hs = HandshakeState(PROTOCOL_NAME, HandshakeState.INITIATOR)
            try {
                val local = hs.localKeyPair
                local.setPrivateKey(privateKey, 0)
                val pub = ByteArray(32).also { local.getPublicKey(it, 0) }
                return Identity(privateKey.copyOf(), pub)
            } finally {
                hs.destroy()
            }
        }
    }
}

/** SHA-256 fingerprint, grouped hex for eyeballing. */
fun fingerprintOf(publicKey: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(publicKey)
    return digest.take(16).joinToString("") { "%02x".format(it) }
        .chunked(8).joinToString(" ")
}

/**
 * Human-comparable safety number for a pair of identity keys.
 * Order-independent (keys sorted), 60 decimal digits in 12 groups of
 * 5, derived by iterated SHA-256 over a domain-separated transcript
 * of both keys. Both phones show the same number iff they hold the
 * same pair of identity keys — compare out loud / in person.
 */
fun safetyNumber(a: ByteArray, b: ByteArray): String {
    require(a.size == 32 && b.size == 32)
    val (first, second) =
        if (compareUnsigned(a, b) <= 0) a to b else b to a
    var state = MessageDigest.getInstance("SHA-256").digest(
        "ChemoChat safety number v1".toByteArray(Charsets.UTF_8) +
            first + second
    )
    // Iterate to make grinding a colliding pair expensive.
    repeat(1000) {
        state = MessageDigest.getInstance("SHA-256").digest(state + first + second)
    }
    val digits = StringBuilder()
    var block = state
    while (digits.length < 60) {
        for (byte in block) {
            digits.append("%02d".format(byte.toInt() and 0xFF))
            if (digits.length >= 60) break
        }
        block = MessageDigest.getInstance("SHA-256").digest(block)
    }
    return digits.substring(0, 60).chunked(5).joinToString(" ")
}

private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
    for (i in a.indices) {
        val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
        if (d != 0) return d
    }
    return 0
}

fun ByteArray.toBase64Url(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(this)

fun String.fromBase64Url(): ByteArray =
    Base64.getUrlDecoder().decode(this)

/** Message types carried inside the encrypted transport payload. */
object MsgType {
    const val TEXT: Byte = 1
    const val IMAGE_CHUNK: Byte = 2
    const val BYE: Byte = 3
}

data class DecryptedMessage(val type: Byte, val payload: ByteArray)

/**
 * One Noise XX session, either role. Drive the handshake with
 * [writeHandshake] / [readHandshake] in strict alternation, then
 * [encrypt] / [decrypt] transport frames. Any authentication,
 * sequence, or state failure throws [SecurityException] and poisons
 * the session: callers must drop the connection, never retry on it.
 */
class SecureSession private constructor(
    private val identity: Identity,
    val isInitiator: Boolean,
    private val expectedRemoteKey: ByteArray?
) {
    private val handshake = HandshakeState(
        PROTOCOL_NAME,
        if (isInitiator) HandshakeState.INITIATOR else HandshakeState.RESPONDER
    )
    private var ciphers: CipherStatePair? = null
    private var sendSeq = 0L
    private var recvSeq = 0L
    private var poisoned = false

    var remotePublicKey: ByteArray? = null
        private set
    var remoteDisplayName: String? = null
        private set
    var handshakeHash: ByteArray? = null
        private set

    val isEstablished: Boolean get() = ciphers != null && !poisoned

    init {
        handshake.setPrologue(PROLOGUE, 0, PROLOGUE.size)
        handshake.localKeyPair.setPrivateKey(identity.privateKey, 0)
        handshake.start()
    }

    companion object {
        /**
         * Initiator (the phone that scanned a QR / tapped connect).
         * [expectedRemoteKey] is the QR-pinned responder identity;
         * the handshake aborts before message 3 if the responder
         * presents any other static key.
         */
        fun initiator(identity: Identity, expectedRemoteKey: ByteArray?): SecureSession =
            SecureSession(identity, true, expectedRemoteKey)

        /** Responder (the host phone showing the QR / listening). */
        fun responder(identity: Identity): SecureSession =
            SecureSession(identity, false, null)
    }

    private fun fail(message: String): Nothing {
        poisoned = true
        runCatching { handshake.destroy() }
        runCatching { ciphers?.destroy() }
        throw SecurityException(message)
    }

    /**
     * Produce the next handshake message. [displayName] rides as the
     * handshake payload: plaintext in XX message 1 (initiator, so we
     * send only a version marker there), encrypted in messages 2/3.
     */
    fun writeHandshake(displayName: String): ByteArray {
        if (poisoned) fail("session poisoned")
        if (handshake.action != HandshakeState.WRITE_MESSAGE) {
            fail("handshake write out of turn")
        }
        val payload = if (isInitiator && remotePublicKey == null) {
            // Message 1 payload is NOT encrypted in XX. Send nothing
            // identifying — just the protocol version.
            byteArrayOf(PROTOCOL_VERSION.toByte())
        } else {
            displayName.take(64).toByteArray(Charsets.UTF_8)
        }
        val out = ByteArray(MAX_FRAME_BYTES)
        val len = try {
            handshake.writeMessage(out, 0, payload, 0, payload.size)
        } catch (e: Exception) {
            fail("handshake write failed: ${e.message}")
        }
        maybeSplit()
        return out.copyOf(len)
    }

    /** Consume a handshake message from the peer. */
    fun readHandshake(message: ByteArray) {
        if (poisoned) fail("session poisoned")
        if (message.isEmpty() || message.size > MAX_FRAME_BYTES) {
            fail("bad handshake frame size")
        }
        if (handshake.action != HandshakeState.READ_MESSAGE) {
            fail("handshake read out of turn")
        }
        val payload = ByteArray(MAX_FRAME_BYTES)
        val len = try {
            handshake.readMessage(message, 0, message.size, payload, 0)
        } catch (e: Exception) {
            fail("handshake authentication failed")
        }
        // After XX message 2 (initiator) / message 3 (responder) the
        // remote static key is known and authenticated by the DH
        // transcript. Capture and, for QR pairing, pin-check it
        // before we send anything further.
        val remote = handshake.remotePublicKey
        if (remote != null && remote.hasPublicKey()) {
            val key = ByteArray(32).also { remote.getPublicKey(it, 0) }
            if (key.all { it == 0.toByte() }) fail("null remote identity key")
            remotePublicKey = key
            val expected = expectedRemoteKey
            if (expected != null && !MessageDigest.isEqual(expected, key)) {
                fail(
                    "peer identity does not match the scanned QR code — " +
                        "possible impersonation, connection refused"
                )
            }
        }
        if (len > 0 && !(isInitiator.not() && remotePublicKey == null)) {
            // Responder reading message 1 gets only the version byte;
            // every other payload is an encrypted display name.
            val text = String(payload, 0, len, Charsets.UTF_8)
            if (text.length > 1 || (text.isNotEmpty() && text[0].code > 31)) {
                remoteDisplayName = text.take(64)
            }
        }
        maybeSplit()
    }

    private fun maybeSplit() {
        if (handshake.action == HandshakeState.SPLIT) {
            handshakeHash = handshake.handshakeHash
            ciphers = handshake.split()
            if (remotePublicKey == null) fail("handshake split without peer identity")
        } else if (handshake.action == HandshakeState.FAILED) {
            fail("handshake failed")
        }
    }

    /**
     * Encrypt one transport frame: [seq:8][AEAD(type||payload)] with
     * seq bound as associated data. The Noise CipherState nonce
     * increments in lockstep, so a replayed or reordered frame fails
     * both the sequence check and AEAD verification.
     */
    fun encrypt(type: Byte, payload: ByteArray): ByteArray {
        val pair = ciphers ?: fail("session not established")
        if (poisoned) fail("session poisoned")
        if (sendSeq >= MAX_MESSAGES_PER_DIRECTION) {
            fail("session message cap reached — reconnect for fresh keys")
        }
        val plaintext = ByteArray(1 + payload.size)
        plaintext[0] = type
        payload.copyInto(plaintext, 1)
        require(plaintext.size + 16 + 8 <= MAX_FRAME_BYTES) {
            "payload too large for one Noise frame; chunk it"
        }
        val ad = associatedData(sendSeq)
        // ChaCha20-Poly1305 tag is 16 bytes (Noise MAC length).
        val ciphertext = ByteArray(plaintext.size + 16)
        val len = try {
            pair.sender.encryptWithAd(ad, plaintext, 0, ciphertext, 0, plaintext.size)
        } catch (e: Exception) {
            fail("encrypt failed: ${e.message}")
        }
        val frame = ByteBuffer.allocate(8 + len)
            .putLong(sendSeq).put(ciphertext, 0, len).array()
        sendSeq++
        if (sendSeq % REKEY_EVERY == 0L) rekey(pair.sender)
        return frame
    }

    /** Decrypt one transport frame, enforcing strict sequence order. */
    fun decrypt(frame: ByteArray): DecryptedMessage {
        val pair = ciphers ?: fail("session not established")
        if (poisoned) fail("session poisoned")
        if (frame.size < 8 + 16 + 1 || frame.size > MAX_FRAME_BYTES) {
            fail("bad transport frame size")
        }
        val seq = ByteBuffer.wrap(frame, 0, 8).long
        if (seq != recvSeq) {
            fail("replay/out-of-order frame rejected (seq $seq, expected $recvSeq)")
        }
        val ad = associatedData(seq)
        val plaintext = ByteArray(frame.size - 8)
        val len = try {
            pair.receiver.decryptWithAd(
                ad, frame, 8, plaintext, 0, frame.size - 8
            )
        } catch (e: Exception) {
            fail("message authentication failed — tampered or wrong session")
        }
        recvSeq++
        if (recvSeq % REKEY_EVERY == 0L) rekey(pair.receiver)
        if (len < 1) fail("empty transport payload")
        return DecryptedMessage(plaintext[0], plaintext.copyOfRange(1, len))
    }

    /**
     * Session key evolution (rekey). Noise spec section 11.3
     * defines Rekey as ENCRYPT(k, 2^64-1, "", zeros32)[:32], but
     * noise-java exposes no rekey() and refuses the reserved nonce.
     * Same construction, different reserved nonce: data nonces in
     * an epoch are 0..REKEY_EVERY-1, so nonce REKEY_EVERY is never
     * used for a real message; both sides encrypt 32 zero bytes at
     * that nonce on their copy of the direction cipher, take the
     * first 32 ciphertext bytes as the next key, and reset the
     * nonce under the fresh key. Deterministic and synchronised by
     * message count; the ever-increasing sequence AD keeps frames
     * distinct across epochs. Knowing a later epoch key does not
     * reveal earlier keys (AEAD keystream is one-way here).
     */
    private fun rekey(cipher: com.southernstorm.noise.protocol.CipherState) {
        val zeros = ByteArray(32)
        val out = ByteArray(32 + 16)
        // Cipher nonce currently equals REKEY_EVERY (one increment
        // per message this epoch) on both copies.
        val len = cipher.encryptWithAd(ByteArray(0), zeros, 0, out, 0, 32)
        if (len < 32) fail("rekey failed")
        cipher.initializeKey(out, 0)
        out.fill(0)
    }

    private fun associatedData(seq: Long): ByteArray =
        "ChemoChat/$PROTOCOL_VERSION/transport".toByteArray(Charsets.UTF_8) +
            ByteBuffer.allocate(8).putLong(seq).array()

    fun destroy() {
        poisoned = true
        runCatching { handshake.destroy() }
        runCatching { ciphers?.destroy() }
    }
}

/**
 * QR pairing payload. Carries the host's identity public key (the
 * pin), display name, Bluetooth device name (locator only — Android
 * does not let an app read its own real MAC, and a name alone proves
 * nothing; identity is proven by the Noise handshake against the
 * pinned key), service UUID and protocol version.
 */
data class QrPayload(
    val publicKey: ByteArray,
    val displayName: String,
    val bluetoothName: String,
    val serviceUuid: String,
    val version: Int
) {
    fun encode(): String {
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        return "chemochat://pair?v=$version&k=${publicKey.toBase64Url()}" +
            "&n=${enc(displayName)}&bt=${enc(bluetoothName)}&u=$serviceUuid"
    }

    companion object {
        fun parse(text: String): QrPayload? {
            return try {
                val trimmed = text.trim()
                if (!trimmed.startsWith("chemochat://pair?")) return null
                val params = trimmed.substringAfter('?').split('&')
                    .mapNotNull {
                        val i = it.indexOf('=')
                        if (i <= 0) null
                        else it.substring(0, i) to
                            java.net.URLDecoder.decode(it.substring(i + 1), "UTF-8")
                    }.toMap()
                val version = params["v"]?.toIntOrNull() ?: return null
                if (version != PROTOCOL_VERSION) return null
                val key = params["k"]?.fromBase64Url() ?: return null
                if (key.size != 32 || key.all { it == 0.toByte() }) return null
                val uuid = params["u"] ?: return null
                if (!uuid.equals(SERVICE_UUID, ignoreCase = true)) return null
                QrPayload(
                    publicKey = key,
                    displayName = (params["n"] ?: "").take(64),
                    bluetoothName = (params["bt"] ?: "").take(64),
                    serviceUuid = uuid,
                    version = version
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}

/** Trust evaluation for a presented peer identity. */
enum class PeerTrust {
    /** Never seen this Bluetooth device / identity before (TOFU). */
    NEW,

    /** Same identity key as previously pinned for this device. */
    KNOWN,

    /** This Bluetooth device previously presented a different key. */
    KEY_CHANGED
}

fun evaluatePeerTrust(
    knownKeyForBluetoothAddress: ByteArray?,
    knownKeys: Collection<ByteArray>,
    presentedKey: ByteArray
): PeerTrust = when {
    knownKeyForBluetoothAddress != null &&
        !MessageDigest.isEqual(knownKeyForBluetoothAddress, presentedKey) ->
        PeerTrust.KEY_CHANGED
    knownKeys.any { MessageDigest.isEqual(it, presentedKey) } -> PeerTrust.KNOWN
    else -> PeerTrust.NEW
}

/**
 * Image chunking over transport frames. Chunk payload:
 * [transferId:4][index:2][total:2][bytes]. Reassembly is strict:
 * inconsistent totals, duplicate-with-different-bytes, or oversize
 * transfers are rejected.
 */
object ImageChunks {
    const val CHUNK_BYTES = 16 * 1024
    const val MAX_IMAGE_BYTES = 2 * 1024 * 1024

    fun split(transferId: Int, image: ByteArray): List<ByteArray> {
        require(image.isNotEmpty() && image.size <= MAX_IMAGE_BYTES)
        val total = (image.size + CHUNK_BYTES - 1) / CHUNK_BYTES
        return (0 until total).map { index ->
            val start = index * CHUNK_BYTES
            val end = minOf(start + CHUNK_BYTES, image.size)
            ByteBuffer.allocate(8 + (end - start))
                .putInt(transferId)
                .putShort(index.toShort())
                .putShort(total.toShort())
                .put(image, start, end - start)
                .array()
        }
    }

    class Reassembler {
        private var transferId: Int? = null
        private var total = 0
        private val parts = HashMap<Int, ByteArray>()
        private var bytesSoFar = 0

        /** Returns the complete image when the last chunk lands. */
        fun offer(chunk: ByteArray): ByteArray? {
            if (chunk.size < 9) throw SecurityException("bad image chunk")
            val buf = ByteBuffer.wrap(chunk)
            val id = buf.int
            val index = buf.short.toInt() and 0xFFFF
            val count = buf.short.toInt() and 0xFFFF
            if (count == 0 || count > MAX_IMAGE_BYTES / CHUNK_BYTES + 1 ||
                index >= count
            ) throw SecurityException("bad image chunk header")
            if (transferId == null) {
                transferId = id; total = count
            } else if (transferId != id || total != count) {
                throw SecurityException("interleaved image transfers rejected")
            }
            val data = chunk.copyOfRange(8, chunk.size)
            val existing = parts[index]
            if (existing != null) {
                if (!existing.contentEquals(data)) {
                    throw SecurityException("conflicting image chunk")
                }
                return null
            }
            bytesSoFar += data.size
            if (bytesSoFar > MAX_IMAGE_BYTES) {
                throw SecurityException("image too large")
            }
            parts[index] = data
            if (parts.size < total) return null
            val out = ByteArray(bytesSoFar)
            var offset = 0
            for (i in 0 until total) {
                val part = parts[i] ?: throw SecurityException("missing chunk")
                part.copyInto(out, offset); offset += part.size
            }
            transferId = null; total = 0; parts.clear(); bytesSoFar = 0
            return out
        }
    }
}

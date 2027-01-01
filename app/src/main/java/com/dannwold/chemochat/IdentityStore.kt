package com.dannwold.chemochat

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * On-device identity + peer trust storage.
 *
 * The Noise static private key must be usable by noise-java's DH
 * implementation, so it cannot live inside AndroidKeyStore as an
 * X25519 key (Keystore Curve25519 support is hardware-gated and not
 * a general app API). Honest design: the 32 private bytes are
 * encrypted at rest with AES-256-GCM under a non-exportable
 * AndroidKeyStore key (StrongBox when available), stored in private
 * preferences with backup disabled. Plaintext exists only in memory
 * while the app runs. See SECURITY.md for what this does and does
 * not protect against.
 */
class IdentityStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("chemochat_identity", Context.MODE_PRIVATE)

    fun loadOrCreateIdentity(): Identity {
        val stored = prefs.getString(KEY_IDENTITY, null)
        if (stored != null) {
            val plain = decrypt(Base64.decode(stored, Base64.NO_WRAP))
            if (plain != null && plain.size == 32) {
                return Identity.fromPrivateKey(plain)
            }
            DebugLog.log("identity decrypt failed; generating fresh identity")
        }
        val identity = Identity.generate()
        prefs.edit()
            .putString(
                KEY_IDENTITY,
                Base64.encodeToString(encrypt(identity.privateKey), Base64.NO_WRAP)
            )
            .apply()
        return identity
    }

    var displayName: String
        get() = prefs.getString(KEY_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_NAME, value.take(64)).apply()

    // ---- Peer trust store ----

    data class Peer(
        val publicKey: ByteArray,
        val displayName: String,
        val bluetoothAddress: String,
        val bluetoothName: String,
        val qrVerified: Boolean,
        val safetyVerified: Boolean,
        val firstSeenMs: Long,
        val lastSeenMs: Long
    ) {
        val fingerprint: String get() = fingerprintOf(publicKey)
    }

    fun peers(): List<Peer> {
        val raw = prefs.getString(KEY_PEERS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                Peer(
                    publicKey = o.getString("k").fromBase64Url(),
                    displayName = o.optString("n"),
                    bluetoothAddress = o.optString("addr"),
                    bluetoothName = o.optString("bt"),
                    qrVerified = o.optBoolean("qr"),
                    safetyVerified = o.optBoolean("sv"),
                    firstSeenMs = o.optLong("first"),
                    lastSeenMs = o.optLong("last")
                )
            }
        }.onFailure { DebugLog.log("peer store parse failed: ${it.message}") }
            .getOrDefault(emptyList())
    }

    fun rememberPeer(peer: Peer) {
        val existing = peers().filterNot {
            it.publicKey.contentEquals(peer.publicKey)
        }
        savePeers(existing + peer)
    }

    fun forgetPeer(publicKey: ByteArray) {
        savePeers(peers().filterNot { it.publicKey.contentEquals(publicKey) })
    }

    private fun savePeers(peers: List<Peer>) {
        val array = JSONArray()
        peers.forEach { p ->
            array.put(
                JSONObject()
                    .put("k", p.publicKey.toBase64Url())
                    .put("n", p.displayName)
                    .put("addr", p.bluetoothAddress)
                    .put("bt", p.bluetoothName)
                    .put("qr", p.qrVerified)
                    .put("sv", p.safetyVerified)
                    .put("first", p.firstSeenMs)
                    .put("last", p.lastSeenMs)
            )
        }
        prefs.edit().putString(KEY_PEERS, array.toString()).apply()
    }

    // ---- Keystore wrapping ----

    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        fun spec(strongBox: Boolean): KeyGenParameterSpec {
            val builder = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
            if (strongBox && Build.VERSION.SDK_INT >= 28) {
                builder.setIsStrongBoxBacked(true)
            }
            return builder.build()
        }
        return try {
            generator.init(spec(strongBox = true))
            generator.generateKey()
        } catch (e: Exception) {
            // No StrongBox on this device; TEE/software Keystore it is.
            DebugLog.log("StrongBox unavailable, using standard Keystore")
            generator.init(spec(strongBox = false))
            generator.generateKey()
        }
    }

    /** Output: [ivLength:1][iv][ciphertext+tag], AAD-bound to purpose. */
    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        cipher.updateAAD(AAD)
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        return byteArrayOf(iv.size.toByte()) + iv + body
    }

    private fun decrypt(stored: ByteArray): ByteArray? = runCatching {
        val ivLength = stored[0].toInt() and 0xFF
        val iv = stored.copyOfRange(1, 1 + ivLength)
        val body = stored.copyOfRange(1 + ivLength, stored.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, wrappingKey(),
            GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(AAD)
        cipher.doFinal(body)
    }.getOrNull()

    private companion object {
        const val KEY_ALIAS = "chemochat_identity_wrap"
        const val KEY_IDENTITY = "identity_v1"
        const val KEY_NAME = "display_name"
        const val KEY_PEERS = "peers_v1"
        val AAD = "ChemoChat identity v1".toByteArray(Charsets.UTF_8)
    }
}

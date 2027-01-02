package com.dannwold.chemochat

/**
 * Pure (no Android imports) translation of raw Bluetooth failures
 * into an exact next step for the user, plus the connect-retry
 * policy. Unit-tested in CI; BluetoothChat feeds it the platform
 * exception message and the device's bond state.
 *
 * Field evidence (Dan, 2027-01-02): "connect failed: read failed,
 * socket might closed or timeout, read ret: -1" is Android's
 * generic RFCOMM connect() IOException. It fires when the peer is
 * not listening on the service UUID, pairing was rejected or
 * timed out, the stored bond keys are stale, or discovery was
 * still running. The raw string tells the user none of that, so
 * it must never reach the screen untranslated.
 */
object ConnectionErrors {

    /** Connect attempts before giving up (fresh socket each time). */
    const val MAX_CONNECT_ATTEMPTS = 3

    /** Pause between connect attempts; lets SDP/pairing settle. */
    const val RETRY_DELAY_MS = 1_500L

    fun isRetryableConnectFailure(message: String?): Boolean {
        val m = message?.lowercase() ?: return true
        // Permission and adapter-off failures will not heal by
        // retrying; everything else (read ret: -1, timeout, reset)
        // is the classic transient RFCOMM flake worth a retry.
        return !m.contains("permission") && !m.contains("bluetooth is off")
    }

    /**
     * User-facing connect failure with the exact next step.
     * [bonded] is whether the peer was bonded when we tried:
     * bonded + read-ret--1 usually means stale bond keys or the
     * host stopped listening; unbonded usually means the pairing
     * prompt was missed/rejected or the host is not hosting.
     */
    fun connectFailure(message: String?, bonded: Boolean, peerName: String): String {
        val m = message?.lowercase() ?: ""
        return when {
            m.contains("permission") ->
                "Bluetooth permission is missing. Next step: grant " +
                    "Nearby devices permission to ChemoChat in " +
                    "Settings → Apps → ChemoChat → Permissions, then retry."
            (m.contains("timeout") || m.contains("timed out")) &&
                    !m.contains("read failed") ->
                "Connecting to $peerName timed out. Next step: put " +
                    "both phones next to each other, make sure the " +
                    "host phone shows its QR code (hosting), accept " +
                    "any pairing prompt, then tap Reconnect."
            bonded ->
                "Could not connect to $peerName. The phones are " +
                    "paired but the connection was refused — either " +
                    "the host stopped hosting, or the pairing keys " +
                    "went stale. Next step: on the host phone tap " +
                    "Host again so it is listening, then Reconnect. " +
                    "If it still fails, forget $peerName in Android " +
                    "Bluetooth settings on BOTH phones and join by " +
                    "QR code to pair fresh."
            else ->
                "Could not connect to $peerName. Next step: make " +
                    "sure the host phone is on the Host screen " +
                    "showing its QR code, both phones are nearby " +
                    "with Bluetooth on, and accept the pairing " +
                    "prompt on both phones when it appears. Then " +
                    "tap Reconnect."
        }
    }

    fun handshakeFailure(message: String?): String {
        val m = message?.lowercase() ?: ""
        return when {
            m.contains("timed out") || m.contains("timeout") ->
                "Connected, but the other phone never finished " +
                    "the secure handshake. Next step: make sure " +
                    "BOTH phones run the same ChemoChat version " +
                    "(More → Check for updates), then reconnect."
            m.contains("key") || m.contains("identity") ||
                m.contains("pin") ->
                "Security check failed: the other phone's " +
                    "identity does not match the QR code. Do not " +
                    "retry with this code — scan a fresh QR from " +
                    "the host phone in person."
            else ->
                "Secure handshake failed (${message ?: "unknown"}). " +
                    "Next step: update both phones to the same " +
                    "ChemoChat version and reconnect."
        }
    }

    /**
     * Resume-chat role for a known peer: both phones compute the
     * same answer from the two identity keys, so either side can
     * just tap Resume — the lower key hosts (listens), the higher
     * key joins (connects). No QR, no choosing roles.
     */
    fun resumeHosts(myPublicKey: ByteArray, peerPublicKey: ByteArray): Boolean {
        for (i in myPublicKey.indices) {
            val a = myPublicKey[i].toInt() and 0xFF
            val b = peerPublicKey[i].toInt() and 0xFF
            if (a != b) return a < b
        }
        return true // identical keys cannot happen for distinct peers
    }

    /** Attempts for a resume join: ~1 minute of trying while the
     *  peer taps Resume on their side. */
    const val RESUME_CONNECT_ATTEMPTS = 20

    fun connectionLost(peerName: String): String =
        "Connection to ${peerName.ifBlank { "peer" }} lost. " +
            "Next step: keep both phones nearby with Bluetooth " +
            "on and tap Reconnect below — your draft and chat " +
            "history stay put."
}

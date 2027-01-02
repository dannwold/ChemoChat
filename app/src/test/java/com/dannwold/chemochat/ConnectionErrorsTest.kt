package com.dannwold.chemochat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Field-log regressions: Dan's 2027-01-02 debug log showed raw
 *  "read ret: -1" connect failures and repeated "send failed:
 *  socket closed" with no next step. These pin the translation. */
class ConnectionErrorsTest {

    private val readRetMinusOne =
        "read failed, socket might closed or timeout, read ret: -1"

    @Test
    fun `bonded read-ret--1 names host-listening and stale-bond steps`() {
        val msg = ConnectionErrors.connectFailure(readRetMinusOne, true, "BLU")
        assertTrue(msg.contains("host"))
        assertTrue(msg.contains("forget BLU"))
        assertFalse(msg.contains("read ret"))
    }

    @Test
    fun `unbonded read-ret--1 names pairing prompt step`() {
        val msg = ConnectionErrors.connectFailure(readRetMinusOne, false, "BLU")
        assertTrue(msg.contains("pairing prompt"))
        assertFalse(msg.contains("read ret"))
    }

    @Test
    fun `permission failure is not retryable and names settings path`() {
        assertFalse(
            ConnectionErrors.isRetryableConnectFailure("permission denied")
        )
        val msg = ConnectionErrors.connectFailure("permission denied", false, "BLU")
        assertTrue(msg.contains("Settings"))
    }

    @Test
    fun `transient rfcomm failure is retryable`() {
        assertTrue(ConnectionErrors.isRetryableConnectFailure(readRetMinusOne))
        assertTrue(ConnectionErrors.isRetryableConnectFailure(null))
    }

    @Test
    fun `handshake timeout names version-match step`() {
        val msg = ConnectionErrors.handshakeFailure("handshake timed out")
        assertTrue(msg.contains("same ChemoChat version"))
    }

    @Test
    fun `resume roles agree on both phones`() {
        val a = ByteArray(32) { 0x10 }
        val b = ByteArray(32) { 0x20 }
        // Exactly one side hosts, whichever phone computes it.
        assertTrue(ConnectionErrors.resumeHosts(a, b))
        assertFalse(ConnectionErrors.resumeHosts(b, a))
        // Unsigned comparison: 0xFF is greater than 0x01.
        val hi = ByteArray(32) { 0xFF.toByte() }
        val lo = ByteArray(32) { 0x01 }
        assertTrue(ConnectionErrors.resumeHosts(lo, hi))
        assertFalse(ConnectionErrors.resumeHosts(hi, lo))
        assertEquals(20, ConnectionErrors.RESUME_CONNECT_ATTEMPTS)
    }
}

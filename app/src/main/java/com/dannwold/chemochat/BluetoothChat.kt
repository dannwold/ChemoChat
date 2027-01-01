package com.dannwold.chemochat

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Secure RFCOMM transport + Noise session driver.
 *
 * "Secure" socket APIs (listenUsingRfcommWithServiceRecord /
 * createRfcommSocketToServiceRecord) require an authenticated,
 * encrypted Bluetooth link (bonding) underneath; the Noise session
 * on top provides end-to-end identity authentication and forward
 * secrecy independent of Bluetooth link security. See
 * docs/PROTOCOL.md for why RFCOMM over BLE.
 *
 * Framing: [length:4 big-endian][frame], length capped at
 * [MAX_FRAME_BYTES]. Handshake frames and transport frames share
 * the framing; phase is known from session state.
 *
 * Threading: all socket IO on a single background executor; events
 * delivered via [Listener] (UI layer posts to main thread).
 */
class BluetoothChat(
    private val context: Context,
    private val identity: Identity,
    private val displayName: () -> String,
    private val listener: Listener
) {
    interface Listener {
        fun onState(state: State, detail: String)
        fun onEstablished(
            session: SecureSession,
            deviceAddress: String,
            deviceName: String,
            qrVerified: Boolean
        )
        fun onMessage(type: Byte, payload: ByteArray)
        fun onClosed(reason: String)
    }

    enum class State {
        IDLE, LISTENING, DISCOVERING, CONNECTING, HANDSHAKING, CONNECTED
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var session: SecureSession? = null
    @Volatile private var output: DataOutputStream? = null
    private val sendLock = Any()
    private var discoveryReceiver: BroadcastReceiver? = null

    private fun adapter(): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
            ?.adapter

    fun bluetoothName(): String = try {
        @SuppressLint("MissingPermission")
        adapter()?.name ?: ""
    } catch (e: SecurityException) {
        ""
    }

    fun isBluetoothOn(): Boolean = adapter()?.isEnabled == true

    /** Host role: listen for one incoming secure RFCOMM connection. */
    @SuppressLint("MissingPermission")
    fun host() {
        stop()
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            listener.onClosed("Bluetooth is off")
            return
        }
        running.set(true)
        executor.execute {
            try {
                listener.onState(State.LISTENING, "Waiting for a peer to connect…")
                val server = adapter.listenUsingRfcommWithServiceRecord(
                    SERVICE_NAME, UUID.fromString(SERVICE_UUID)
                )
                serverSocket = server
                val accepted = server.accept()
                server.close()
                serverSocket = null
                runSession(
                    accepted,
                    SecureSession.responder(identity),
                    qrVerified = false
                )
            } catch (e: Exception) {
                if (running.get()) {
                    DebugLog.log("host failed: ${e.message}")
                    listener.onClosed("Host failed: ${e.message ?: "unknown error"}")
                }
            }
        }
    }

    /**
     * Join role from a scanned QR: find the host by Bluetooth name
     * (bonded devices first, then discovery), connect, and pin the
     * responder identity to the QR key.
     */
    @SuppressLint("MissingPermission")
    fun joinFromQr(qr: QrPayload) {
        stop()
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            listener.onClosed("Bluetooth is off")
            return
        }
        running.set(true)
        val bonded = try {
            adapter.bondedDevices?.firstOrNull {
                it.name.equals(qr.bluetoothName, ignoreCase = true)
            }
        } catch (e: SecurityException) {
            null
        }
        if (bonded != null) {
            connectTo(bonded, qr.publicKey, qrVerified = true)
            return
        }
        listener.onState(
            State.DISCOVERING,
            "Looking for “${qr.bluetoothName}” nearby…"
        )
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device: BluetoothDevice? =
                            if (android.os.Build.VERSION.SDK_INT >= 33) {
                                intent.getParcelableExtra(
                                    BluetoothDevice.EXTRA_DEVICE,
                                    BluetoothDevice::class.java
                                )
                            } else {
                                @Suppress("DEPRECATION")
                                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                            }
                        val name = try {
                            device?.name
                        } catch (e: SecurityException) {
                            null
                        }
                        if (device != null &&
                            name.equals(qr.bluetoothName, ignoreCase = true)
                        ) {
                            stopDiscovery()
                            connectTo(device, qr.publicKey, qrVerified = true)
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        if (running.get() && socket == null) {
                            stopDiscovery()
                            listener.onClosed(
                                "Could not find “${qr.bluetoothName}”. " +
                                    "Make sure the host phone is showing its " +
                                    "QR code, discoverable, and nearby."
                            )
                        }
                    }
                }
            }
        }
        discoveryReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        context.registerReceiver(receiver, filter)
        try {
            adapter.cancelDiscovery()
            if (!adapter.startDiscovery()) {
                stopDiscovery()
                listener.onClosed("Bluetooth discovery could not start")
            }
        } catch (e: SecurityException) {
            stopDiscovery()
            listener.onClosed("Bluetooth permission missing")
        }
    }

    /** Join a known/bonded device directly (no QR pin this time). */
    fun joinDevice(device: BluetoothDevice, expectedKey: ByteArray?) {
        stop()
        running.set(true)
        connectTo(device, expectedKey, qrVerified = false)
    }

    @SuppressLint("MissingPermission")
    private fun connectTo(
        device: BluetoothDevice,
        expectedKey: ByteArray?,
        qrVerified: Boolean
    ) {
        executor.execute {
            try {
                val name = try {
                    device.name ?: device.address
                } catch (e: SecurityException) {
                    device.address
                }
                listener.onState(State.CONNECTING, "Connecting to $name…")
                adapter()?.cancelDiscovery()
                val sock = device.createRfcommSocketToServiceRecord(
                    UUID.fromString(SERVICE_UUID)
                )
                socket = sock
                sock.connect()
                runSession(
                    sock,
                    SecureSession.initiator(identity, expectedKey),
                    qrVerified
                )
            } catch (e: Exception) {
                if (running.get()) {
                    DebugLog.log("connect failed: ${e.message}")
                    listener.onClosed(
                        "Connection failed: ${e.message ?: "unknown error"}. " +
                            "Both phones need Bluetooth on and in range; " +
                            "accept the pairing prompt if one appears."
                    )
                }
            }
        }
    }

    /**
     * Drive the Noise XX handshake over the socket, then loop
     * reading transport frames. Initiator writes first; strict
     * alternation until both sides split to transport ciphers.
     */
    private fun runSession(
        sock: BluetoothSocket,
        secureSession: SecureSession,
        qrVerified: Boolean
    ) {
        socket = sock
        session = secureSession
        val input = DataInputStream(sock.inputStream)
        val out = DataOutputStream(sock.outputStream)
        output = out
        val deviceAddress = sock.remoteDevice?.address ?: ""
        val deviceName = try {
            @SuppressLint("MissingPermission")
            sock.remoteDevice?.name ?: ""
        } catch (e: SecurityException) {
            ""
        }
        try {
            listener.onState(State.HANDSHAKING, "Verifying identity (Noise XX)…")
            val startedMs = System.currentTimeMillis()
            while (!secureSession.isEstablished) {
                if (System.currentTimeMillis() - startedMs > HANDSHAKE_TIMEOUT_MS) {
                    throw SecurityException("handshake timed out")
                }
                if (secureSession.isInitiator) {
                    writeFrame(out, secureSession.writeHandshake(displayName()))
                    if (!secureSession.isEstablished) {
                        secureSession.readHandshake(readFrame(input))
                    }
                } else {
                    secureSession.readHandshake(readFrame(input))
                    if (!secureSession.isEstablished) {
                        writeFrame(out, secureSession.writeHandshake(displayName()))
                    }
                }
            }
            listener.onState(State.CONNECTED, "Secure session established")
            listener.onEstablished(
                secureSession, deviceAddress, deviceName, qrVerified
            )
            val sessionStarted = System.currentTimeMillis()
            while (running.get()) {
                if (System.currentTimeMillis() - sessionStarted >
                    SESSION_MAX_MS
                ) {
                    listener.onClosed(
                        "Session expired (2 h cap) — reconnect for fresh keys"
                    )
                    break
                }
                val frame = readFrame(input)
                val message = secureSession.decrypt(frame)
                if (message.type == MsgType.BYE) {
                    listener.onClosed("Peer disconnected")
                    break
                }
                listener.onMessage(message.type, message.payload)
            }
        } catch (e: SecurityException) {
            DebugLog.log("security failure: ${e.message}")
            listener.onClosed("Security check failed: ${e.message}")
        } catch (e: IOException) {
            if (running.get()) {
                listener.onClosed("Connection lost")
            }
        } catch (e: Exception) {
            if (running.get()) {
                DebugLog.log("session failed: ${e.message}")
                listener.onClosed("Session failed: ${e.message ?: "unknown error"}")
            }
        } finally {
            closeSockets()
        }
    }

    /** Encrypt and send one transport message. Safe from any thread. */
    fun send(type: Byte, payload: ByteArray): Boolean {
        val secureSession = session ?: return false
        val out = output ?: return false
        if (!secureSession.isEstablished) return false
        return try {
            synchronized(sendLock) {
                writeFrame(out, secureSession.encrypt(type, payload))
            }
            true
        } catch (e: Exception) {
            DebugLog.log("send failed: ${e.message}")
            listener.onClosed("Send failed: ${e.message ?: "unknown error"}")
            false
        }
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        stopDiscovery()
        if (wasRunning) {
            // Best-effort authenticated goodbye before closing.
            runCatching { send(MsgType.BYE, ByteArray(0)) }
        }
        closeSockets()
        session?.destroy()
        session = null
        output = null
    }

    private fun closeSockets() {
        runCatching { serverSocket?.close() }
        runCatching { socket?.close() }
        serverSocket = null
        socket = null
    }

    private fun stopDiscovery() {
        discoveryReceiver?.let {
            runCatching { context.unregisterReceiver(it) }
        }
        discoveryReceiver = null
        runCatching {
            @SuppressLint("MissingPermission")
            adapter()?.cancelDiscovery()
        }
    }

    private fun writeFrame(out: DataOutputStream, frame: ByteArray) {
        require(frame.size in 1..MAX_FRAME_BYTES)
        out.writeInt(frame.size)
        out.write(frame)
        out.flush()
    }

    private fun readFrame(input: DataInputStream): ByteArray {
        val length = input.readInt()
        if (length !in 1..MAX_FRAME_BYTES) {
            throw SecurityException("bad frame length $length")
        }
        val frame = ByteArray(length)
        input.readFully(frame)
        return frame
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 30_000L
        const val SESSION_MAX_MS = 2 * 60 * 60 * 1000L
    }
}

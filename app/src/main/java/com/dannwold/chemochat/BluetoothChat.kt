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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
 *
 * Generation discipline (field fix 1.0.1): every host()/join/stop()
 * bumps [generation]. A task only reports events, and only closes
 * sockets, for its own generation and its own socket objects.
 * Before this, a stopped session's finally-block closed whatever
 * socket the fields pointed at — which could be the NEXT
 * connection the user just started ("send failed: socket closed"
 * on a fresh session), and stale tasks fired spurious onClosed
 * events over the new session.
 *
 * Host re-listen (field fix 1.0.1): the host accepts in a loop.
 * Before this it accepted exactly once; after any failed attempt
 * or disconnect the QR stayed on screen but nothing listened, so
 * every retry from the joiner died with Android's generic
 * "read failed, socket might closed or timeout, read ret: -1".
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
    private val watchdog: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor()
    private val generation = AtomicInteger(0)
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var session: SecureSession? = null
    @Volatile private var sessionGeneration = -1
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var peerDisplayName = ""
    private val closedNotified = AtomicBoolean(false)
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

    private fun isCurrent(gen: Int): Boolean = generation.get() == gen

    /** Report a terminal close at most once per generation. */
    private fun notifyClosed(gen: Int, reason: String) {
        if (!isCurrent(gen)) return
        if (closedNotified.compareAndSet(false, true)) {
            DebugLog.log("closed: $reason")
            listener.onState(State.IDLE, reason)
            listener.onClosed(reason)
        }
    }

    /** Host role: listen for incoming secure RFCOMM connections. */
    @SuppressLint("MissingPermission")
    fun host() {
        val gen = beginGeneration()
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            notifyClosed(
                gen,
                "Bluetooth is off. Next step: turn Bluetooth on, " +
                    "then tap Host again."
            )
            return
        }
        executor.execute {
            var firstListen = true
            while (isCurrent(gen)) {
                var server: BluetoothServerSocket? = null
                try {
                    listener.onState(
                        State.LISTENING,
                        if (firstListen) "Waiting for a peer to connect…"
                        else "Listening again — waiting for a peer…"
                    )
                    if (firstListen) DebugLog.log("host listening")
                    firstListen = false
                    server = adapter.listenUsingRfcommWithServiceRecord(
                        SERVICE_NAME, UUID.fromString(SERVICE_UUID)
                    )
                    if (!isCurrent(gen)) {
                        runCatching { server.close() }
                        break
                    }
                    serverSocket = server
                    val accepted = server.accept()
                    runCatching { server.close() }
                    if (serverSocket === server) serverSocket = null
                    if (!isCurrent(gen)) {
                        runCatching { accepted.close() }
                        break
                    }
                    DebugLog.log("host accepted a connection")
                    runSession(
                        gen, accepted,
                        SecureSession.responder(identity),
                        qrVerified = false
                    )
                    // Session ended (peer left, handshake failed,
                    // cap hit). If the user has not stopped hosting,
                    // loop and listen again instead of leaving a
                    // dead QR on screen.
                    if (isCurrent(gen)) {
                        closedNotified.set(false)
                        DebugLog.log("host re-listening")
                    }
                } catch (e: Exception) {
                    runCatching { server?.close() }
                    if (serverSocket === server) serverSocket = null
                    if (!isCurrent(gen)) break
                    DebugLog.log("host listen failed: ${e.message}")
                    // Brief backoff so a persistent adapter error
                    // cannot spin; then keep listening while the
                    // user is still on the Host screen.
                    listener.onState(
                        State.LISTENING,
                        "Listening hiccup (${e.message ?: "unknown"}) — retrying…"
                    )
                    if (!sleepInterruptibly(gen, RETRY_DELAY_MS)) break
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
        val gen = beginGeneration()
        val adapter = adapter()
        if (adapter == null || !adapter.isEnabled) {
            notifyClosed(
                gen,
                "Bluetooth is off. Next step: turn Bluetooth on, " +
                    "then scan again."
            )
            return
        }
        if (qr.bluetoothName.isBlank()) {
            notifyClosed(
                gen,
                "That QR code carries no Bluetooth name, so the " +
                    "host cannot be found. Next step: on the host " +
                    "phone, grant Bluetooth permission and show a " +
                    "fresh QR code."
            )
            return
        }
        val bonded = try {
            adapter.bondedDevices?.firstOrNull {
                it.name.equals(qr.bluetoothName, ignoreCase = true)
            }
        } catch (e: SecurityException) {
            null
        }
        if (bonded != null) {
            DebugLog.log("join: host found in bonded devices")
            connectTo(gen, bonded, qr.publicKey, qrVerified = true)
            return
        }
        listener.onState(
            State.DISCOVERING,
            "Looking for “${qr.bluetoothName}” nearby…"
        )
        DebugLog.log("join: discovering host by name")
        val found = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (!isCurrent(gen) || found.get()) return
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND,
                    BluetoothDevice.ACTION_NAME_CHANGED -> {
                        val device = deviceFrom(intent) ?: return
                        // ACTION_FOUND often arrives before the
                        // name is fetched; EXTRA_NAME carries it
                        // when the stack already knows it, and
                        // ACTION_NAME_CHANGED delivers it later.
                        val name = try {
                            intent.getStringExtra(BluetoothDevice.EXTRA_NAME)
                                ?: device.name
                        } catch (e: SecurityException) {
                            null
                        }
                        if (name.equals(qr.bluetoothName, ignoreCase = true) &&
                            found.compareAndSet(false, true)
                        ) {
                            stopDiscovery()
                            DebugLog.log("join: host discovered")
                            connectTo(gen, device, qr.publicKey, qrVerified = true)
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        if (isCurrent(gen) && !found.get()) {
                            stopDiscovery()
                            notifyClosed(
                                gen,
                                "Could not find “${qr.bluetoothName}”. " +
                                    "Next step: on the host phone tap " +
                                    "Host, accept the discoverable " +
                                    "prompt, keep both phones nearby, " +
                                    "then scan the QR again."
                            )
                        }
                    }
                }
            }
        }
        discoveryReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        context.registerReceiver(receiver, filter)
        try {
            adapter.cancelDiscovery()
            if (!adapter.startDiscovery()) {
                stopDiscovery()
                notifyClosed(
                    gen,
                    "Bluetooth discovery could not start. Next " +
                        "step: toggle Bluetooth off and on, then " +
                        "scan again."
                )
            }
        } catch (e: SecurityException) {
            stopDiscovery()
            notifyClosed(
                gen,
                "Bluetooth permission missing. Next step: grant " +
                    "Nearby devices permission, then scan again."
            )
        }
    }

    /** Join a known/bonded device directly (no QR pin this time). */
    fun joinDevice(
        device: BluetoothDevice,
        expectedKey: ByteArray?,
        maxAttempts: Int = ConnectionErrors.MAX_CONNECT_ATTEMPTS
    ) {
        val gen = beginGeneration()
        connectTo(gen, device, expectedKey, qrVerified = false, maxAttempts)
    }

    private fun deviceFrom(intent: Intent): BluetoothDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(
                BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
            )
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    /**
     * Connect with bond handling and retries. Secure RFCOMM needs
     * a bond; if none exists we start pairing explicitly and wait
     * for it (the user must accept the prompt) instead of letting
     * connect() fail opaquely. Transient RFCOMM failures
     * (read ret: -1) retry on a fresh socket.
     */
    @SuppressLint("MissingPermission")
    private fun connectTo(
        gen: Int,
        device: BluetoothDevice,
        expectedKey: ByteArray?,
        qrVerified: Boolean,
        maxAttempts: Int = ConnectionErrors.MAX_CONNECT_ATTEMPTS
    ) {
        executor.execute {
            val name = try {
                device.name ?: "peer"
            } catch (e: SecurityException) {
                "peer"
            }
            peerDisplayName = name
            var lastError: Exception? = null
            for (attempt in 1..maxAttempts) {
                if (!isCurrent(gen)) return@execute
                var sock: BluetoothSocket? = null
                try {
                    listener.onState(
                        State.CONNECTING,
                        if (attempt == 1) "Connecting to $name…"
                        else "Connecting to $name… (attempt $attempt)"
                    )
                    adapter()?.cancelDiscovery()
                    ensureBonded(gen, device, name)
                    if (!isCurrent(gen)) return@execute
                    sock = device.createRfcommSocketToServiceRecord(
                        UUID.fromString(SERVICE_UUID)
                    )
                    socket = sock
                    DebugLog.log(
                        "connect attempt $attempt bond=" +
                            bondStateName(device.bondState)
                    )
                    sock.connect()
                    if (!isCurrent(gen)) {
                        runCatching { sock.close() }
                        return@execute
                    }
                    runSession(
                        gen, sock,
                        SecureSession.initiator(identity, expectedKey),
                        qrVerified
                    )
                    return@execute
                } catch (e: Exception) {
                    lastError = e
                    runCatching { sock?.close() }
                    if (socket === sock) socket = null
                    if (!isCurrent(gen)) return@execute
                    DebugLog.log("connect attempt $attempt failed: ${e.message}")
                    if (!ConnectionErrors.isRetryableConnectFailure(e.message) ||
                        attempt == maxAttempts
                    ) {
                        break
                    }
                    if (!sleepInterruptibly(gen, if (maxAttempts > ConnectionErrors.MAX_CONNECT_ATTEMPTS) RESUME_RETRY_DELAY_MS else ConnectionErrors.RETRY_DELAY_MS)) {
                        return@execute
                    }
                }
            }
            val bonded = try {
                device.bondState == BluetoothDevice.BOND_BONDED
            } catch (e: SecurityException) {
                false
            }
            notifyClosed(
                gen,
                ConnectionErrors.connectFailure(lastError?.message, bonded, name)
            )
        }
    }

    /**
     * If the peer is not bonded, start pairing and wait for the
     * bond to complete (user accepts the system prompt). Throws
     * with a named next step on rejection/timeout. Already-bonded
     * peers return immediately.
     */
    @SuppressLint("MissingPermission")
    private fun ensureBonded(gen: Int, device: BluetoothDevice, name: String) {
        val state = try {
            device.bondState
        } catch (e: SecurityException) {
            throw IOException("Bluetooth permission missing")
        }
        if (state == BluetoothDevice.BOND_BONDED) return
        listener.onState(
            State.CONNECTING,
            "Pairing with $name — accept the pairing prompt…"
        )
        DebugLog.log("pairing started (was ${bondStateName(state)})")
        val latch = CountDownLatch(1)
        val result = AtomicInteger(BluetoothDevice.BOND_NONE)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val changed = deviceFrom(intent) ?: return
                if (changed.address != device.address) return
                val bondState = intent.getIntExtra(
                    BluetoothDevice.EXTRA_BOND_STATE,
                    BluetoothDevice.BOND_NONE
                )
                if (bondState == BluetoothDevice.BOND_BONDED ||
                    bondState == BluetoothDevice.BOND_NONE
                ) {
                    result.set(bondState)
                    latch.countDown()
                }
            }
        }
        context.registerReceiver(
            receiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        )
        try {
            if (state == BluetoothDevice.BOND_NONE) {
                if (!device.createBond()) {
                    throw IOException("pairing could not start")
                }
            }
            val finished = latch.await(BOND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!isCurrent(gen)) return
            if (!finished || result.get() != BluetoothDevice.BOND_BONDED) {
                throw IOException(
                    "pairing timed out or was rejected — accept " +
                        "the pairing prompt on both phones"
                )
            }
            DebugLog.log("pairing complete")
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    private fun bondStateName(state: Int): String = when (state) {
        BluetoothDevice.BOND_BONDED -> "bonded"
        BluetoothDevice.BOND_BONDING -> "bonding"
        else -> "none"
    }

    private fun sleepInterruptibly(gen: Int, ms: Long): Boolean {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) {
            if (!isCurrent(gen)) return false
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return isCurrent(gen)
    }

    /**
     * Drive the Noise XX handshake over the socket, then loop
     * reading transport frames. Initiator writes first; strict
     * alternation until both sides split to transport ciphers.
     * A watchdog closes the socket if the handshake stalls —
     * readFrame blocks, so a deadline check between reads alone
     * would never fire against a silent peer.
     */
    private fun runSession(
        gen: Int,
        sock: BluetoothSocket,
        secureSession: SecureSession,
        qrVerified: Boolean
    ) {
        socket = sock
        session = secureSession
        sessionGeneration = gen
        closedNotified.set(false)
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
        if (deviceName.isNotBlank()) peerDisplayName = deviceName
        val established = AtomicBoolean(false)
        val expired = AtomicBoolean(false)
        val handshakeWatchdog = watchdog.schedule({
            if (!established.get() && isCurrent(gen)) {
                DebugLog.log("handshake watchdog fired")
                runCatching { sock.close() }
            }
        }, HANDSHAKE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        try {
            listener.onState(State.HANDSHAKING, "Verifying identity (Noise XX)…")
            DebugLog.log("handshake started")
            while (!secureSession.isEstablished) {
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
            established.set(true)
            handshakeWatchdog.cancel(false)
            DebugLog.log("secure session established")
            listener.onState(State.CONNECTED, "Secure session established")
            listener.onEstablished(
                secureSession, deviceAddress, deviceName, qrVerified
            )
            // Hard session cap enforced by closing the socket;
            // the read loop alone would only notice on next frame.
            watchdog.schedule({
                if (isCurrent(gen) && socket === sock) {
                    expired.set(true)
                    runCatching { sock.close() }
                }
            }, SESSION_MAX_MS, TimeUnit.MILLISECONDS)
            while (isCurrent(gen)) {
                val frame = readFrame(input)
                val message = secureSession.decrypt(frame)
                if (message.type == MsgType.BYE) {
                    notifyClosed(
                        gen,
                        "Peer disconnected. Tap Reconnect to chat again."
                    )
                    break
                }
                listener.onMessage(message.type, message.payload)
            }
        } catch (e: SecurityException) {
            DebugLog.log("security failure: ${e.message}")
            notifyClosed(gen, ConnectionErrors.handshakeFailure(e.message))
        } catch (e: IOException) {
            if (isCurrent(gen)) {
                when {
                    expired.get() -> notifyClosed(
                        gen,
                        "Session expired (2 h cap) — tap Reconnect " +
                            "for fresh keys."
                    )
                    !established.get() -> notifyClosed(
                        gen,
                        ConnectionErrors.handshakeFailure(
                            "handshake timed out or peer went away"
                        )
                    )
                    else -> notifyClosed(
                        gen,
                        ConnectionErrors.connectionLost(peerDisplayName)
                    )
                }
            }
        } catch (e: Exception) {
            if (isCurrent(gen)) {
                DebugLog.log("session failed: ${e.message}")
                notifyClosed(
                    gen,
                    "Session failed: ${e.message ?: "unknown error"}. " +
                        "Tap Reconnect to try again."
                )
            }
        } finally {
            handshakeWatchdog.cancel(false)
            // Close only our own socket; never the next session's.
            runCatching { sock.close() }
            if (socket === sock) socket = null
            if (session === secureSession) {
                session = null
                output = null
            }
            secureSession.destroy()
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
            // One notification, then close the socket so the read
            // loop exits and state settles as disconnected —
            // instead of every further tap logging "send failed:
            // socket closed" against a zombie session.
            DebugLog.log("send failed: ${e.message}")
            val gen = sessionGeneration
            runCatching { socket?.close() }
            notifyClosed(
                gen,
                ConnectionErrors.connectionLost(peerDisplayName)
            )
            false
        }
    }

    /**
     * Start a fresh generation: invalidate any previous task,
     * close its sockets so blocking accept/read/connect unblock,
     * and return the new generation number.
     */
    private fun beginGeneration(): Int {
        val gen = generation.incrementAndGet()
        closedNotified.set(false)
        stopDiscovery()
        closeCurrentSockets()
        session?.destroy()
        session = null
        output = null
        return gen
    }

    fun stop() {
        val wasEstablished = session?.isEstablished == true
        generation.incrementAndGet()
        stopDiscovery()
        if (wasEstablished) {
            // Best-effort authenticated goodbye before closing.
            runCatching {
                val secureSession = session
                val out = output
                if (secureSession != null && out != null) {
                    synchronized(sendLock) {
                        writeFrame(
                            out, secureSession.encrypt(MsgType.BYE, ByteArray(0))
                        )
                    }
                }
            }
        }
        closeCurrentSockets()
        session?.destroy()
        session = null
        output = null
    }

    private fun closeCurrentSockets() {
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
        const val BOND_TIMEOUT_MS = 60_000L
        const val RETRY_DELAY_MS = 1_500L
        const val RESUME_RETRY_DELAY_MS = 3_000L
        const val SESSION_MAX_MS = 2 * 60 * 60 * 1000L
    }
}

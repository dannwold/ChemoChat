package com.dannwold.chemochat

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.max

private enum class Screen { HOME, HOST, SCAN, CHAT, MORE, INVITE }

private data class ChatLine(
    val mine: Boolean,
    val text: String? = null,
    val image: Bitmap? = null,
    val system: Boolean = false
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.log("ChemoChat started")
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ChemoChatApp()
                }
            }
        }
    }
}

@Composable
private fun ChemoChatApp() {
    val context = LocalContext.current
    val store = remember { IdentityStore(context) }
    val identity = remember { store.loadOrCreateIdentity() }
    var displayName by remember {
        mutableStateOf(store.displayName.ifBlank { "ChemoChat user" })
    }
    var screen by remember { mutableStateOf(Screen.HOME) }
    var status by remember { mutableStateOf("Not connected") }
    var peerName by remember { mutableStateOf("") }
    var peerKey by remember { mutableStateOf<ByteArray?>(null) }
    var peerAddress by remember { mutableStateOf("") }
    var peerBtName by remember { mutableStateOf("") }
    var peerQrVerified by remember { mutableStateOf(false) }
    var showSafety by remember { mutableStateOf(false) }
    var keyChangedOld by remember { mutableStateOf<IdentityStore.Peer?>(null) }
    var peers by remember { mutableStateOf(store.peers()) }
    val lines = remember { mutableStateListOf<ChatLine>() }
    val reassembler = remember { ImageChunks.Reassembler() }
    var pendingQr by remember { mutableStateOf<QrPayload?>(null) }
    var connected by remember { mutableStateOf(false) }
    var chatDraft by remember { mutableStateOf("") }
    var pasteCode by remember { mutableStateOf("") }

    fun refreshPeers() {
        peers = store.peers()
    }

    val chat = remember {
        BluetoothChat(
            context, identity, { displayName },
            object : BluetoothChat.Listener {
                override fun onState(
                    state: BluetoothChat.State, detail: String
                ) {
                    runOnMain { status = detail }
                }

                override fun onEstablished(
                    session: SecureSession,
                    deviceAddress: String,
                    deviceName: String,
                    qrVerified: Boolean
                ) {
                    val remoteKey = session.remotePublicKey ?: return
                    val remoteName = session.remoteDisplayName
                        ?.ifBlank { null } ?: deviceName.ifBlank { "Peer" }
                    runOnMain {
                        val known = store.peers()
                        val knownForAddress = known.firstOrNull {
                            it.bluetoothAddress == deviceAddress &&
                                deviceAddress.isNotBlank()
                        }
                        val trust = evaluatePeerTrust(
                            knownForAddress?.publicKey,
                            known.map { it.publicKey },
                            remoteKey
                        )
                        if (trust == PeerTrust.KEY_CHANGED &&
                            knownForAddress != null
                        ) {
                            // Hard block: same Bluetooth device, new
                            // identity key. Never silently re-pin.
                            keyChangedOld = knownForAddress
                            peerKey = remoteKey
                            status = "Blocked: peer identity key changed"
                            return@runOnMain
                        }
                        val now = System.currentTimeMillis()
                        val existing = known.firstOrNull {
                            it.publicKey.contentEquals(remoteKey)
                        }
                        store.rememberPeer(
                            IdentityStore.Peer(
                                publicKey = remoteKey,
                                displayName = remoteName,
                                bluetoothAddress = deviceAddress,
                                bluetoothName = deviceName,
                                qrVerified = qrVerified ||
                                    (existing?.qrVerified == true),
                                safetyVerified =
                                    existing?.safetyVerified == true,
                                firstSeenMs = existing?.firstSeenMs ?: now,
                                lastSeenMs = now
                            )
                        )
                        refreshPeers()
                        peerName = remoteName
                        peerKey = remoteKey
                        peerAddress = deviceAddress
                        peerBtName = deviceName
                        peerQrVerified = qrVerified
                        connected = true
                        status = "Secure session with $remoteName"
                        lines.add(
                            ChatLine(
                                mine = false, system = true,
                                text = "Connected to $remoteName · " +
                                    (if (qrVerified) "QR-verified identity"
                                    else "identity not QR-verified") +
                                    " · fingerprint " +
                                    fingerprintOf(remoteKey)
                            )
                        )
                        screen = Screen.CHAT
                        if (existing?.safetyVerified != true) {
                            showSafety = true
                        }
                    }
                }

                override fun onMessage(type: Byte, payload: ByteArray) {
                    runOnMain {
                        when (type) {
                            MsgType.TEXT -> lines.add(
                                ChatLine(
                                    mine = false,
                                    text = String(payload, Charsets.UTF_8)
                                )
                            )
                            MsgType.IMAGE_CHUNK -> {
                                val complete = runCatching {
                                    reassembler.offer(payload)
                                }.getOrNull()
                                if (complete != null) {
                                    val bitmap = BitmapFactory.decodeByteArray(
                                        complete, 0, complete.size
                                    )
                                    if (bitmap != null) {
                                        lines.add(
                                            ChatLine(mine = false, image = bitmap)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                override fun onClosed(reason: String) {
                    runOnMain {
                        connected = false
                        status = reason
                        if (screen == Screen.CHAT) {
                            lines.add(
                                ChatLine(mine = false, system = true, text = reason)
                            )
                        }
                    }
                }
            }
        )
    }

    // Key-change block: disconnect as soon as it is detected.
    LaunchedEffect(keyChangedOld) {
        if (keyChangedOld != null) chat.stop()
    }

    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val bluetoothEnableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val action = pendingAction
        pendingAction = null
        if (chat.isBluetoothOn() && action != null) action()
        else if (!chat.isBluetoothOn()) status =
            "Bluetooth is still off. Next step: turn it on, then retry."
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            pendingAction = null
            status = "Permission denied. Next step: grant Nearby " +
                "devices in Settings → Apps → ChemoChat → Permissions."
        } else {
            // Continue the tap that asked, instead of making the
            // user tap again.
            val action = pendingAction
            pendingAction = null
            if (action != null) {
                if (chat.isBluetoothOn()) action()
                else {
                    pendingAction = action
                    runCatching {
                        bluetoothEnableLauncher.launch(
                            Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                        )
                    }
                }
            }
            else status = "Permissions granted — host or join when ready"
        }
    }
    fun bluetoothPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasPermissions(perms: Array<String>): Boolean = perms.all {
        ContextCompat.checkSelfPermission(context, it) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun ensureBluetooth(onReady: () -> Unit) {
        val perms = bluetoothPermissions()
        if (!hasPermissions(perms)) {
            pendingAction = onReady
            permissionLauncher.launch(perms)
            status = "Grant Bluetooth permission to continue"
            return
        }
        if (!chat.isBluetoothOn()) {
            pendingAction = onReady
            status = "Turn Bluetooth on to continue"
            runCatching {
                bluetoothEnableLauncher.launch(
                    Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
                )
            }
            return
        }
        onReady()
    }

    /**
     * Resume chat with a known trusted peer: either side just
     * taps Resume. Roles are derived from the two identity keys
     * (lower key hosts/listens, higher key joins/connects), so
     * both phones agree without a QR scan or choosing who hosts.
     * The join side keeps trying for about a minute while the
     * peer taps Resume on their phone.
     */
    fun resumeChat(peer: IdentityStore.Peer) {
        ensureBluetooth {
            val name = peer.displayName.ifBlank { "peer" }
            if (ConnectionErrors.resumeHosts(identity.publicKey, peer.publicKey)) {
                status = "Resume: waiting for $name to tap Resume chat…"
                lines.add(ChatLine(mine = false, system = true,
                    text = "Waiting for $name to tap Resume chat on their phone…"))
                screen = Screen.CHAT
                peerName = name; peerKey = peer.publicKey
                peerAddress = peer.bluetoothAddress
                peerBtName = peer.bluetoothName
                chat.host()
            } else {
                val manager = context.getSystemService(
                    android.content.Context.BLUETOOTH_SERVICE
                ) as? android.bluetooth.BluetoothManager
                val device = runCatching {
                    manager?.adapter?.getRemoteDevice(peer.bluetoothAddress)
                }.getOrNull()
                if (device == null || peer.bluetoothAddress.isBlank()) {
                    status = "No Bluetooth address stored for $name — join by QR once to fix that"
                } else {
                    status = "Resume: connecting to $name… (they tap Resume too)"
                    lines.add(ChatLine(mine = false, system = true,
                        text = "Connecting to $name — they tap Resume chat on their phone too."))
                    screen = Screen.CHAT
                    peerName = name; peerKey = peer.publicKey
                    peerAddress = peer.bluetoothAddress
                    peerBtName = peer.bluetoothName
                    chat.joinDevice(
                        device, peer.publicKey,
                        ConnectionErrors.RESUME_CONNECT_ATTEMPTS
                    )
                }
            }
        }
    }

    val discoverableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { /* result ignored; listening starts regardless */ }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) screen = Screen.SCAN
        else status = "Camera permission denied — paste a pairing code instead"
    }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            Executors.newSingleThreadExecutor().execute {
                val jpeg = runCatching { loadAndCompressImage(context, uri) }
                    .getOrNull()
                runOnMain {
                    if (jpeg == null) {
                        status = "Could not read that image"
                    } else {
                        val transferId = (System.currentTimeMillis() and
                            0x7fffffff).toInt()
                        var ok = true
                        for (chunk in ImageChunks.split(transferId, jpeg)) {
                            if (!chat.send(MsgType.IMAGE_CHUNK, chunk)) {
                                ok = false; break
                            }
                        }
                        if (ok) {
                            val bitmap = BitmapFactory.decodeByteArray(
                                jpeg, 0, jpeg.size
                            )
                            lines.add(ChatLine(mine = true, image = bitmap))
                        }
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // Keep controls clear of the system navigation bar
            // (gesture pill / 3-button bar) and the keyboard in
            // portrait; without this the chat input row sits
            // underneath the bottom system controls.
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    "ChemoChat", fontSize = 26.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Offline · Bluetooth · Noise XX",
                    color = MaterialTheme.colorScheme.primary, fontSize = 13.sp
                )
            }
            TextButton(onClick = { screen = Screen.MORE }) { Text("More") }
        }
        Spacer(Modifier.height(8.dp))
        Card(modifier = Modifier.fillMaxWidth()) {
            Text(
                status, modifier = Modifier.padding(12.dp), fontSize = 14.sp
            )
        }
        Spacer(Modifier.height(12.dp))

        when (screen) {
            Screen.HOME -> Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = {
                        displayName = it.take(64)
                        store.displayName = displayName
                    },
                    label = { Text("Your display name") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Your identity", fontWeight = FontWeight.Bold)
                        Text(
                            "Fingerprint ${identity.fingerprint}",
                            fontFamily = FontFamily.Monospace, fontSize = 13.sp
                        )
                        Text(
                            "This keypair is your identity. It never " +
                                "leaves this phone; peers pin the public half.",
                            fontSize = 13.sp
                        )
                    }
                }
                Button(
                    onClick = {
                        ensureBluetooth {
                            screen = Screen.HOST
                            runCatching {
                                discoverableLauncher.launch(
                                    Intent(
                                        BluetoothAdapter
                                            .ACTION_REQUEST_DISCOVERABLE
                                    ).putExtra(
                                        BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
                                        300
                                    )
                                )
                            }
                            chat.host()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp)
                ) { Text("Host — show my QR code", fontSize = 17.sp) }
                Button(
                    onClick = {
                        ensureBluetooth {
                            if (ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.CAMERA
                                ) == PackageManager.PERMISSION_GRANTED
                            ) {
                                screen = Screen.SCAN
                            } else {
                                cameraPermissionLauncher.launch(
                                    Manifest.permission.CAMERA
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp)
                ) { Text("Join — scan their QR code", fontSize = 17.sp) }
                OutlinedButton(
                    onClick = { screen = Screen.INVITE },
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) { Text("Invite someone without the app", fontSize = 16.sp) }
                OutlinedTextField(
                    value = pasteCode,
                    onValueChange = { pasteCode = it },
                    label = { Text("…or paste a pairing code") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                OutlinedButton(
                    onClick = {
                        val qr = QrPayload.parse(pasteCode)
                        if (qr == null) {
                            status = "That pairing code is not valid ChemoChat v1"
                        } else {
                            ensureBluetooth { chat.joinFromQr(qr) }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Join with pasted code") }

                if (peers.isNotEmpty()) {
                    Text("Known peers", fontWeight = FontWeight.Bold)
                    peers.forEach { peer ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                Text(
                                    peer.displayName.ifBlank { "Peer" },
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    peer.fingerprint,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                                Text(
                                    when {
                                        peer.safetyVerified ->
                                            "Safety number verified"
                                        peer.qrVerified -> "QR-verified"
                                        else -> "Trust on first use — " +
                                            "compare safety numbers"
                                    },
                                    fontSize = 13.sp
                                )
                                Row(
                                    horizontalArrangement =
                                        Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(onClick = { resumeChat(peer) }) {
                                        Text("Resume chat")
                                    }
                                    TextButton(onClick = {
                                        store.forgetPeer(peer.publicKey)
                                        refreshPeers()
                                    }) { Text("Forget") }
                                }
                            }
                        }
                    }
                }
            }

            Screen.HOST -> {
                val qr = remember(displayName) {
                    QrPayload(
                        publicKey = identity.publicKey,
                        displayName = displayName,
                        bluetoothName = chat.bluetoothName(),
                        serviceUuid = SERVICE_UUID,
                        version = PROTOCOL_VERSION
                    )
                }
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "Have the other phone scan this",
                        fontWeight = FontWeight.Bold, fontSize = 18.sp
                    )
                    Image(
                        bitmap = remember(qr) { qrBitmap(qr.encode()) }
                            .asImageBitmap(),
                        contentDescription = "Pairing QR code",
                        modifier = Modifier.size(300.dp)
                            .background(Color.White)
                            .padding(8.dp)
                    )
                    Text(
                        "Bluetooth name: ${qr.bluetoothName.ifBlank { "(unknown — grant Bluetooth permission)" }}",
                        fontSize = 13.sp
                    )
                    Text(
                        "Fingerprint ${identity.fingerprint}",
                        fontFamily = FontFamily.Monospace, fontSize = 13.sp
                    )
                    Text(
                        "Accept the Bluetooth pairing prompt when it " +
                            "appears. The QR pins your identity key, so " +
                            "the other phone refuses impostors.",
                        fontSize = 13.sp
                    )
                    OutlinedButton(onClick = {
                        chat.stop()
                        screen = Screen.HOME
                        status = "Hosting stopped"
                    }) { Text("Stop hosting") }
                }
            }

            Screen.SCAN -> Column(
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    "Point at the host phone's QR code",
                    fontWeight = FontWeight.Bold, fontSize = 18.sp
                )
                QrScanner(modifier = Modifier.fillMaxWidth().height(380.dp)) { text ->
                    val qr = QrPayload.parse(text)
                    if (qr == null) {
                        status = "That QR code is not a ChemoChat pairing code"
                        screen = Screen.HOME
                    } else {
                        pendingQr = qr
                        screen = Screen.HOME
                        status = "Found ${qr.displayName.ifBlank { "host" }} — connecting…"
                        chat.joinFromQr(qr)
                    }
                }
                OutlinedButton(onClick = { screen = Screen.HOME }) {
                    Text("Cancel scan")
                }
            }

            Screen.CHAT -> ChatScreen(
                lines = lines,
                peerName = peerName,
                connected = connected,
                draft = chatDraft,
                onDraftChange = { chatDraft = it },
                onResume = {
                    val peer = store.peers().firstOrNull {
                        peerKey != null && it.publicKey.contentEquals(peerKey)
                    }
                    if (peer != null) resumeChat(peer)
                    else {
                        screen = Screen.HOME
                        status = "Pick a known peer to resume, or host/join"
                    }
                },
                onSendText = { text ->
                    if (chat.send(
                            MsgType.TEXT, text.toByteArray(Charsets.UTF_8)
                        )
                    ) {
                        lines.add(ChatLine(mine = true, text = text))
                        true
                    } else false
                },
                onSendImage = { imagePicker.launch("image/*") },
                onSafety = { showSafety = true },
                onDisconnect = {
                    connected = false
                    chat.stop()
                    screen = Screen.HOME
                    status = "Disconnected"
                }
            )

            Screen.INVITE -> InviteScreen(
                displayName = displayName,
                onHost = {
                    ensureBluetooth {
                        screen = Screen.HOST
                        runCatching {
                            discoverableLauncher.launch(
                                Intent(
                                    BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE
                                ).putExtra(
                                    BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION,
                                    300
                                )
                            )
                        }
                        chat.host()
                    }
                },
                onBack = { screen = Screen.HOME }
            )

            Screen.MORE -> MoreScreen(
                identity = identity,
                peers = peers,
                onBack = { screen = Screen.HOME }
            )
        }
    }

    if (showSafety && peerKey != null) {
        val number = safetyNumber(identity.publicKey, peerKey!!)
        AlertDialog(
            onDismissRequest = { showSafety = false },
            title = { Text("Safety number") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Compare this number with $peerName in person " +
                            "or over a channel you already trust. If " +
                            "both phones show the same number, nobody " +
                            "is impersonating either of you."
                    )
                    Text(
                        number, fontFamily = FontFamily.Monospace,
                        fontSize = 16.sp, fontWeight = FontWeight.Bold
                    )
                    Text(
                        if (peerQrVerified) {
                            "Identity was also pinned by the scanned QR code."
                        } else {
                            "Identity was trust-on-first-use — this " +
                                "comparison is what verifies it."
                        },
                        fontSize = 13.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    peerKey?.let { key ->
                        store.peers().firstOrNull {
                            it.publicKey.contentEquals(key)
                        }?.let { peer ->
                            store.rememberPeer(peer.copy(safetyVerified = true))
                            refreshPeers()
                        }
                    }
                    showSafety = false
                }) { Text("Numbers match — verified") }
            },
            dismissButton = {
                TextButton(onClick = { showSafety = false }) {
                    Text("Not yet")
                }
            }
        )
    }

    keyChangedOld?.let { old ->
        AlertDialog(
            onDismissRequest = { keyChangedOld = null },
            title = { Text("Identity key changed — blocked") },
            text = {
                Text(
                    "This Bluetooth device previously presented identity " +
                        "${old.fingerprint}, but now presents a different " +
                        "key. That can mean a reinstall — or an " +
                        "impersonator. The connection was refused. Only " +
                        "forget the old key if you have verified the " +
                        "change with the person directly."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    store.forgetPeer(old.publicKey)
                    refreshPeers()
                    keyChangedOld = null
                    screen = Screen.HOME
                    status = "Old key forgotten — reconnect to pin the new one"
                }) { Text("Forget old key") }
            },
            dismissButton = {
                TextButton(onClick = {
                    keyChangedOld = null
                    screen = Screen.HOME
                }) { Text("Keep blocking") }
            }
        )
    }
}

@Composable
private fun ChatScreen(
    lines: List<ChatLine>,
    peerName: String,
    connected: Boolean,
    draft: String,
    onDraftChange: (String) -> Unit,
    onResume: () -> Unit,
    onSendText: (String) -> Boolean,
    onSendImage: () -> Unit,
    onSafety: () -> Unit,
    onDisconnect: () -> Unit
) {
    val listState = rememberLazyListState()
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.animateScrollToItem(lines.size - 1)
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                peerName.ifBlank { "Chat" },
                fontWeight = FontWeight.Bold, fontSize = 18.sp
            )
            Row {
                TextButton(onClick = onSafety) { Text("Safety #") }
                TextButton(onClick = onDisconnect) { Text("Disconnect") }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(lines) { line ->
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = when {
                        line.system -> Alignment.Center
                        line.mine -> Alignment.CenterEnd
                        else -> Alignment.CenterStart
                    }
                ) {
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.widthIn(max = 300.dp)
                    ) {
                        Column(Modifier.padding(10.dp)) {
                            line.text?.let {
                                Text(
                                    it,
                                    fontSize = if (line.system) 12.sp else 16.sp
                                )
                            }
                            line.image?.let { bitmap ->
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "Shared image",
                                    contentScale = ContentScale.FillWidth,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }
        }
        if (!connected) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Not connected. Both phones tap Resume chat " +
                            "and you are back in — no QR needed.",
                        fontSize = 14.sp
                    )
                    Button(
                        onClick = onResume,
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) { Text("Resume chat", fontSize = 16.sp) }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            listOf("😀", "😂", "❤️", "👍", "🔥", "🖤", "🎉", "🤔").forEach { emoji ->
                Text(
                    emoji, fontSize = 22.sp,
                    modifier = Modifier.clickable { onDraftChange(draft + emoji) }
                        .padding(4.dp)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = onSendImage, enabled = connected) { Text("Image") }
            OutlinedTextField(
                value = draft,
                onValueChange = { onDraftChange(it.take(4000)) },
                label = { Text("Message") },
                modifier = Modifier.weight(1f),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    val text = draft.trim()
                    if (connected && text.isNotEmpty() && onSendText(text)) {
                        onDraftChange("")
                    }
                })
            )
            Button(
                onClick = {
                    val text = draft.trim()
                    if (text.isNotEmpty() && onSendText(text)) onDraftChange("")
                },
                enabled = connected && draft.isNotBlank()
            ) { Text("Send") }
        }
    }
}

@Composable
private fun MoreScreen(
    identity: Identity,
    peers: List<IdentityStore.Peer>,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var updateStatus by remember { mutableStateOf("") }
    var expandedVersion by remember { mutableStateOf<String?>(null) }
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack) { Text("← Back") }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("Security", fontWeight = FontWeight.Bold)
                Text(
                    "Noise XX (X25519 + ChaCha20-Poly1305) over secure " +
                        "RFCOMM. Forward-secret sessions, replay " +
                        "protection, QR-pinned identity, safety numbers, " +
                        "key-change blocking. No server; chat is offline. " +
                        "Full honest threat model: SECURITY.md in the repo.",
                    fontSize = 13.sp
                )
                Text(
                    "Your fingerprint ${identity.fingerprint}",
                    fontFamily = FontFamily.Monospace, fontSize = 12.sp
                )
                Text("${peers.size} known peer(s)", fontSize = 13.sp)
            }
        }
        Text("Version Ingredients", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        VERSION_INGREDIENTS.forEach { ingredient ->
            Card(
                modifier = Modifier.fillMaxWidth()
                    .clickable {
                        expandedVersion =
                            if (expandedVersion == ingredient.version) null
                            else ingredient.version
                    }
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text(
                        ingredient.version, fontWeight = FontWeight.Bold
                    )
                    if (expandedVersion == ingredient.version) {
                        Text("What: ${ingredient.what}", fontSize = 13.sp)
                        Spacer(Modifier.height(6.dp))
                        Text("Why: ${ingredient.why}", fontSize = 13.sp)
                    } else {
                        Text("Tap for what + why", fontSize = 12.sp)
                    }
                }
            }
        }
        OutlinedButton(
            onClick = {
                updateStatus = "Checking for updates…"
                Executors.newSingleThreadExecutor().execute {
                    val manifest = Updater.fetchManifest()
                    val installed = Updater.installedVersionCode(context)
                    runOnMain {
                        updateStatus = when {
                            manifest == null ->
                                "No update manifest found (not published yet, or offline)"
                            UpdateLogic.isNewer(manifest, installed) ->
                                "Update available: ${manifest.versionName} — " +
                                    manifest.notes
                            else -> "Up to date (installed code $installed)"
                        }
                    }
                    if (manifest != null &&
                        UpdateLogic.isNewer(manifest, installed)
                    ) {
                        val apk = Updater.downloadVerified(context, manifest)
                        runOnMain {
                            if (apk == null) {
                                updateStatus =
                                    "Update download failed SHA-256 check — refused"
                            } else if (!Updater.canInstall(context)) {
                                updateStatus = "Allow installs from " +
                                    "ChemoChat in Settings, then check again"
                                Updater.openInstallPermissionSettings(context)
                            } else {
                                Updater.launchInstaller(context, apk)
                            }
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Check for updates") }
        if (updateStatus.isNotEmpty()) Text(updateStatus, fontSize = 13.sp)
        OutlinedButton(
            onClick = {
                val text = "ChemoChat debug log\n" + DebugLog.dump()
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                runCatching {
                    context.startActivity(
                        Intent.createChooser(intent, "Share debug log")
                    )
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Share debug log") }
        Text(
            "Debug log contains connection events only — never message " +
                "contents or keys.",
            fontSize = 12.sp
        )
    }
}

private fun loadAndCompressImage(
    context: android.content.Context, uri: Uri
): ByteArray? {
    val original = context.contentResolver.openInputStream(uri)
        ?.use { BitmapFactory.decodeStream(it) } ?: return null
    val maxDim = 1600
    val scale = max(original.width, original.height).toFloat() / maxDim
    val bitmap = if (scale > 1f) {
        Bitmap.createScaledBitmap(
            original,
            (original.width / scale).toInt().coerceAtLeast(1),
            (original.height / scale).toInt().coerceAtLeast(1),
            true
        )
    } else original
    for (quality in listOf(85, 70, 55, 40)) {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        val bytes = out.toByteArray()
        if (bytes.size <= ImageChunks.MAX_IMAGE_BYTES) return bytes
    }
    return null
}

private fun runOnMain(block: () -> Unit) {
    android.os.Handler(android.os.Looper.getMainLooper()).post(block)
}

@Composable
private fun InviteScreen(
    displayName: String,
    onHost: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var apkUrl by remember { mutableStateOf<String?>(null) }
    var urlState by remember { mutableStateOf("Fetching the current download link…") }
    LaunchedEffect(Unit) {
        Executors.newSingleThreadExecutor().execute {
            val manifest = Updater.fetchManifest()
            runOnMain {
                if (manifest != null) {
                    apkUrl = manifest.apkUrl
                    urlState = "ChemoChat ${manifest.versionName} — " +
                        "they scan, download, install."
                } else {
                    urlState = "No internet here, so no download QR. " +
                        "Use Send APK file below — that works offline."
                }
            }
        }
    }
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack) { Text("← Back") }
        Text(
            "Invite someone without ChemoChat",
            fontWeight = FontWeight.Bold, fontSize = 20.sp
        )
        Text(
            "Step 1 — get the app on their phone. They scan this " +
                "with their normal camera:",
            fontSize = 14.sp
        )
        if (apkUrl != null) {
            Image(
                bitmap = remember(apkUrl) { qrBitmap(apkUrl!!) }
                    .asImageBitmap(),
                contentDescription = "ChemoChat download QR code",
                modifier = Modifier.size(280.dp)
                    .background(Color.White)
                    .padding(8.dp)
            )
        }
        Text(urlState, fontSize = 13.sp)
        Text(
            "Android may ask them to allow installs from their " +
                "browser — that is normal for an APK outside Play.",
            fontSize = 13.sp
        )
        OutlinedButton(
            onClick = { Invite.shareInviteText(context, apkUrl, displayName) },
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) { Text("Send invite link (share sheet)") }
        OutlinedButton(
            onClick = {
                Executors.newSingleThreadExecutor().execute {
                    val intent = Invite.apkShareIntent(context)
                    runOnMain {
                        if (intent == null) {
                            urlState = "Could not prepare the APK file — " +
                                "use the download QR above."
                        } else {
                            runCatching {
                                context.startActivity(
                                    Intent.createChooser(
                                        intent,
                                        "Send ChemoChat APK (Nearby / Bluetooth)"
                                    )
                                )
                            }
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp)
        ) { Text("Send APK file — works offline") }
        Text(
            "Step 2 — once installed, they tap Join and scan " +
                "your pairing QR. That pins your identity key, " +
                "so nobody can impersonate you later.",
            fontSize = 14.sp
        )
        Button(
            onClick = onHost,
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) { Text("They installed it — show my pairing QR", fontSize = 16.sp) }
    }
}

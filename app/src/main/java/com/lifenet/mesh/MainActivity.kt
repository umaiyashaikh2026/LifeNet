package com.lifenet.mesh

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import java.text.DateFormat
import java.util.Date
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * MILESTONE 1 (transport + auto-reconnect) + MILESTONE 2A (message envelope).
 *
 * Transport layer (advertise/discover/connect/send/receive raw bytes) is
 * UNCHANGED from the working 2-device version -- see the safe multi-hop
 * plan discussed before this milestone: all new logic lives in what we put
 * inside the payload bytes and what we do with them on receipt, never in
 * how Nearby Connections itself discovers/connects/transmits.
 *
 * MILESTONE 2A (envelope): messages are wrapped in a small envelope
 * (messageId/senderId/destinationId/ttl/text) instead of raw text. A
 * message that fails to parse as an envelope (e.g. sent by old code) falls
 * back to being displayed as plain legacy text, so this stays
 * interoperable with a device still running a pre-2a build.
 *
 * MILESTONE 2B (flood relay): every sent message is still a BROADCAST (no
 * destination-picker UI yet -- that's a later milestone), but broadcast
 * messages and messages addressed to someone else are now genuinely
 * relayed onward: on receipt, if the message hasn't been seen before, this
 * device (a) displays it if it's a broadcast or addressed to this device,
 * and (b) forwards it to every OTHER connected peer (not the one it
 * arrived from) if ttl remains, so a message can cross more than one hop.
 * Two safeguards make this safe to flood: a bounded "seen message IDs" set
 * prevents the same message being displayed/relayed twice (which would
 * otherwise loop forever in a mesh with cycles), and ttl is decremented on
 * every relay and the message is dropped once it reaches zero, so an
 * undeliverable message doesn't circulate indefinitely.
 *
 * MILESTONE 2D (adaptive relay): relayMessage() no longer floods to every
 * other neighbor. It scores each candidate next hop and forwards to the
 * single best one, mirroring the Python adaptive_routing.py design
 * (weighted sum of normalized factors). The origin's first send in
 * sendMessageToAllConnected() still fans out to all DIRECT neighbors (there
 * is no destination-picker UI yet); the adaptive choice applies to every
 * relay hop after that.
 *
 * Factors used, and what each really measures on Android:
 *  - battery: the neighbor's own battery %, reported by that neighbor in
 *    the envelope (hopBattery), refreshed on every hop it sends us.
 *  - link quality: fraction of payloads we sent to that neighbor whose
 *    transfer reported SUCCESS (tracked in onPayloadTransferUpdate). This
 *    is a practical stand-in, NOT a radio signal-strength measurement --
 *    Nearby Connections does not expose RSSI.
 *  - connectivity: the neighbor's own connected-peer count (hopPeerCount),
 *    normalized against MAX_EXPECTED_PEERS.
 * The Python version also uses distance-to-destination. That factor is
 * deliberately OMITTED here: no positions are exchanged and Nearby
 * Connections gives no distance, so any "distance" value would be made up.
 * Weights are renormalized over the three real factors.
 *
 * Trade-off to state honestly in the report: flooding (2b) is redundant
 * and fault tolerant but costs more traffic and battery; single-hop
 * adaptive relay is cheaper but has no redundancy, so if the chosen
 * neighbor fails to carry the message onward it can dead-end.
 *
 * Role assignment (device WITH internet advertises, device WITHOUT
 * internet discovers) and auto-reconnect-on-disconnect are unchanged from
 * before.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val SERVICE_ID = "com.lifenet.mesh.SERVICE_ID"
        private val STRATEGY = Strategy.P2P_CLUSTER
        private const val PERMISSION_REQUEST_CODE = 1001
        private const val RECONNECT_DELAY_MS = 3000L

        // --- Milestone 2a: message envelope ---
        // Version 2 adds two PER-HOP fields (hopBattery, hopPeerCount) that
        // whichever device is currently sending/relaying overwrites with its
        // own live values, so the receiving neighbor learns about its direct
        // neighbor's state. senderId stays the ORIGINAL author for display.
        private const val ENVELOPE_PREFIX = "LIFENET2"
        private const val ENVELOPE_FIELD_COUNT = 8 // prefix,msgId,sender,dest,ttl,hopBattery,hopPeerCount,text
        private const val BROADCAST_ID = "BROADCAST"
        private const val DEFAULT_TTL = 5

        // --- Milestone 2b: flood relay ---
        // Caps how many message IDs we remember, so a long-running session
        // doesn't grow this set unboundedly. Oldest entries are evicted
        // first once the cap is hit (see rememberMessageId()).
        private const val MAX_SEEN_IDS = 500

        // --- Milestone 2d: adaptive relay scoring ---
        // Analogous to config.ROUTING_WEIGHTS in the Python simulation, but
        // with the distance factor dropped (see class doc) and the remaining
        // weights renormalized to sum to 1.0. Tunable starting values, not
        // validated optima.
        private const val WEIGHT_BATTERY = 0.40
        private const val WEIGHT_LINK_QUALITY = 0.35
        private const val WEIGHT_CONNECTIVITY = 0.25

        // A neighbor with this many peers or more gets the maximum
        // connectivity score. Small because a phone-only test mesh is small.
        private const val MAX_EXPECTED_PEERS = 5
    }

    // --- Header ---
    private lateinit var deviceNameText: TextView
    private lateinit var statusDot: View
    private lateinit var statusPillText: TextView

    // --- Pages + navigation ---
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var chatPage: View
    private lateinit var networkPage: View
    private lateinit var debugPage: View
    private lateinit var welcomeOverlay: View

    // --- Chat ---
    private lateinit var searchBanner: View
    private lateinit var chatRecycler: RecyclerView
    private lateinit var emptyState: View
    private lateinit var quickChips: ChipGroup
    private lateinit var messageInput: EditText
    private lateinit var sendButton: View

    // --- Network ---
    private lateinit var valNode: TextView
    private lateinit var valBattery: TextView
    private lateinit var valInternet: TextView
    private lateinit var valMode: TextView
    private lateinit var statusText: TextView
    private lateinit var statSent: TextView
    private lateinit var statReceived: TextView
    private lateinit var statRelayed: TextView
    private lateinit var peersRecycler: RecyclerView
    private lateinit var peersEmpty: TextView
    private lateinit var lastRelayText: TextView
    private lateinit var advertiseButton: Button
    private lateinit var discoverButton: Button
    private lateinit var reconnectButton: Button

    // --- Debug ---
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView

    private val chatAdapter = ChatAdapter()
    private val peerAdapter = PeerAdapter()

    // What this device is currently doing, shown on the Network tab and header pill.
    private enum class Role { IDLE, ADVERTISING, DISCOVERING }
    private var role = Role.IDLE

    // Simple activity counters shown on the Network tab.
    private var sentCount = 0
    private var receivedCount = 0
    private var relayedCount = 0

    private var unreadCount = 0
    private var currentPageId = R.id.nav_chat

    // endpointId -> the peer's node name (e.g. "Node-AB12"), learned when it connects.
    private val peerNames = mutableMapOf<String, String>()

    private lateinit var connectionsClient: com.google.android.gms.nearby.connection.ConnectionsClient
    private lateinit var connectivityManager: ConnectivityManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Local "node id" for this device -- short random id, shown on screen so
    // you can tell devices apart during testing. Used as senderId in the
    // message envelope.
    private val localNodeId: String = "Node-" + UUID.randomUUID().toString().take(4).uppercase()

    // endpointId -> human-readable name, for every endpoint we're CONNECTED to
    // (not just discovered). Only connected endpoints can receive payloads.
    private val connectedEndpoints = mutableMapOf<String, String>()

    // True while a reconnect retry is already scheduled, so failures/drops
    // don't stack up multiple redundant retries on top of each other.
    private var reconnectPending = false

    // Milestone 2b: message IDs we've already displayed/relayed, so the
    // same message is never processed twice -- this is what prevents a
    // flood relay from looping forever in a mesh with cycles (e.g. A-B-C-A).
    // LinkedHashSet preserves insertion order so we can evict the oldest
    // entries once MAX_SEEN_IDS is exceeded.
    private val seenMessageIds = LinkedHashSet<String>()

    private fun rememberMessageId(id: String) {
        seenMessageIds.add(id)
        if (seenMessageIds.size > MAX_SEEN_IDS) {
            val oldest = seenMessageIds.iterator().next()
            seenMessageIds.remove(oldest)
        }
    }

    // ------------------------------------------------------------------
    // Milestone 2d: what we know about each DIRECT neighbor, used to pick
    // the best relay hop. Keyed by Nearby's endpointId.
    // ------------------------------------------------------------------
    private class NeighborInfo {
        // Optimistic defaults for a neighbor we haven't heard from yet, so a
        // brand-new connection isn't unfairly ranked last.
        var battery: Int = 100
        var peerCount: Int = 0
        var transferSuccesses: Int = 0
        var transferTotal: Int = 0

        /** Fraction of payloads sent to this neighbor that completed; 1.0 until we have data. */
        val linkQuality: Double
            get() = if (transferTotal == 0) 1.0 else transferSuccesses.toDouble() / transferTotal
    }

    private val neighborInfo = mutableMapOf<String, NeighborInfo>()

    // "endpointId:payloadId" for every payload we sent whose outcome hasn't
    // been reported yet. Lets onPayloadTransferUpdate ignore incoming ones.
    private val outgoingTransfers = mutableSetOf<String>()

    private fun infoFor(endpointId: String): NeighborInfo =
        neighborInfo.getOrPut(endpointId) { NeighborInfo() }

    /** This device's own battery percentage, or 100 if Android doesn't report one. */
    private fun getOwnBatteryPercent(): Int {
        val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100) / scale else 100
    }

    /**
     * Weighted score in [0, 1] for relaying through this neighbor. Same
     * shape as the Python adaptive_routing.routing_score(): each factor is
     * normalized to [0, 1], then combined with configurable weights.
     */
    private fun routingScore(endpointId: String): Double {
        val info = infoFor(endpointId)
        val batteryScore = (info.battery / 100.0).coerceIn(0.0, 1.0)
        val linkScore = info.linkQuality.coerceIn(0.0, 1.0)
        val connectivityScore = (info.peerCount.toDouble() / MAX_EXPECTED_PEERS).coerceIn(0.0, 1.0)
        return WEIGHT_BATTERY * batteryScore +
            WEIGHT_LINK_QUALITY * linkScore +
            WEIGHT_CONNECTIVITY * connectivityScore
    }

    /** The highest-scoring candidate, or null if there are none. Ties go to the first. */
    private fun selectBestNeighbor(candidates: List<String>): String? =
        candidates.maxByOrNull { routingScore(it) }

    // ------------------------------------------------------------------
    // Milestone 2a: message envelope data class + build/parse helpers
    // ------------------------------------------------------------------
    private data class MeshMessage(
        val messageId: String,
        val senderId: String,        // ORIGINAL author, used for display
        val destinationId: String,
        val ttl: Int,
        val hopBattery: Int,         // battery % of the device that just sent/relayed this
        val hopPeerCount: Int,       // that device's connected-peer count at send time
        val text: String,
    )

    /** Serializes a MeshMessage to the wire format sent via Payload.fromBytes(). */
    private fun buildEnvelope(message: MeshMessage): String {
        return listOf(
            ENVELOPE_PREFIX,
            message.messageId,
            message.senderId,
            message.destinationId,
            message.ttl.toString(),
            message.hopBattery.toString(),
            message.hopPeerCount.toString(),
            message.text,
        ).joinToString("|")
    }

    /**
     * Parses the wire format back into a MeshMessage, or null if the bytes
     * don't match our envelope format (e.g. a stray/legacy plain-text
     * payload) -- callers should fall back to treating it as raw text in
     * that case, not crash or silently drop it.
     *
     * limit=ENVELOPE_FIELD_COUNT on split() means the text field itself can
     * safely contain "|" characters without corrupting the parse -- only
     * the first 5 delimiters are treated as field separators.
     */
    private fun parseEnvelope(raw: String): MeshMessage? {
        val parts = raw.split("|", limit = ENVELOPE_FIELD_COUNT)
        if (parts.size != ENVELOPE_FIELD_COUNT || parts[0] != ENVELOPE_PREFIX) {
            return null
        }
        val ttl = parts[4].toIntOrNull() ?: return null
        val hopBattery = parts[5].toIntOrNull() ?: return null
        val hopPeerCount = parts[6].toIntOrNull() ?: return null
        return MeshMessage(
            messageId = parts[1],
            senderId = parts[2],
            destinationId = parts[3],
            ttl = ttl,
            hopBattery = hopBattery,
            hopPeerCount = hopPeerCount,
            text = parts[7],
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        setupChat()
        setupNetworkPage()
        setupDebugPage()
        bottomNav.setOnItemSelectedListener { item ->
            showPage(item.itemId)
            true
        }

        deviceNameText.text = getString(R.string.header_you_are, localNodeId)
        connectionsClient = Nearby.getConnectionsClient(this)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        registerNetworkCallback()

        // First run: explain the app, then ask for permissions. Later runs go straight in.
        val prefs = getSharedPreferences("lifenet", Context.MODE_PRIVATE)
        if (prefs.getBoolean("onboarded", false)) {
            welcomeOverlay.visibility = View.GONE
            requestRequiredPermissions()
        } else {
            findViewById<View>(R.id.welcomeStartButton).setOnClickListener {
                prefs.edit().putBoolean("onboarded", true).apply()
                welcomeOverlay.visibility = View.GONE
                requestRequiredPermissions()
            }
        }
        refreshUi()
    }

    /** Stops any current role before running a manually-triggered action, so
     *  manual taps don't end up running advertise+discover simultaneously
     *  by accident. */
    private fun manualOverride(action: () -> Unit) {
        stopAllRoles()
        action()
    }

    // ------------------------------------------------------------------
    // Permissions -- Nearby Connections needs different permissions
    // depending on Android version (12+ split Bluetooth permissions out
    // from location; 13+ adds NEARBY_WIFI_DEVICES).
    // ------------------------------------------------------------------
    private fun requiredPermissions(): Array<String> {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                arrayOf(
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.NEARBY_WIFI_DEVICES,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_WIFI_STATE,
                    Manifest.permission.CHANGE_WIFI_STATE,
                )
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                arrayOf(
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_WIFI_STATE,
                    Manifest.permission.CHANGE_WIFI_STATE,
                )
            }
            else -> {
                arrayOf(
                    Manifest.permission.BLUETOOTH,
                    Manifest.permission.BLUETOOTH_ADMIN,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_WIFI_STATE,
                    Manifest.permission.CHANGE_WIFI_STATE,
                )
            }
        }
    }

    private fun requestRequiredPermissions() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), PERMISSION_REQUEST_CODE)
        } else {
            log("All permissions already granted.")
            autoConnect()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val allGranted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (allGranted) {
                log("Permissions granted. Starting automatic connection...")
                autoConnect()
            } else {
                log("WARNING: some permissions were denied. Advertising/discovery will fail until granted (check phone Settings > Apps > LifeNet > Permissions).")
            }
        }
    }

    // ------------------------------------------------------------------
    // Automatic connectivity + role assignment
    // ------------------------------------------------------------------

    /**
     * True only if this device has a network with validated internet access
     * (not just "connected to some Wi-Fi with no internet"). Used to decide
     * whether this device should advertise (has internet -- acts as a
     * gateway peers can relay through) or discover (no internet -- looks
     * for a peer to connect to).
     */
    private fun hasInternetConnection(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * Stops advertising/discovery (does NOT drop existing connections) and
     * then picks a role automatically based on current internet status:
     * has internet -> advertise, no internet -> discover. Called on
     * startup, after a disconnect/failure retry, on manual Reconnect tap,
     * and from the network callback below.
     */
    private fun hasAllPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun autoConnect() {
        // The network callback can fire before the user has granted permissions
        // (first run, while the welcome screen is showing). Don't try to
        // advertise/discover until we are allowed to.
        if (!hasAllPermissions()) {
            log("Waiting for permissions before connecting.")
            return
        }
        stopAllRoles()
        if (hasInternetConnection()) {
            log("Internet detected -> advertising (acting as gateway candidate).")
            startAdvertising()
        } else {
            log("No internet detected -> discovering (looking for a peer/gateway).")
            startDiscovery()
        }
    }

    private fun stopAllRoles() {
        connectionsClient.stopAdvertising()
        connectionsClient.stopDiscovery()
        role = Role.IDLE
    }

    /**
     * Schedules a single autoConnect() retry after RECONNECT_DELAY_MS.
     * Guarded by reconnectPending so a burst of failures/disconnects (e.g.
     * several endpoints dropping at once) doesn't queue up multiple
     * redundant retries.
     */
    private fun scheduleReconnect(reason: String) {
        if (reconnectPending) return
        reconnectPending = true
        log("$reason -- retrying in ${RECONNECT_DELAY_MS / 1000}s...")
        mainHandler.postDelayed({
            reconnectPending = false
            // Only auto-retry if we still have no active connections --
            // don't interrupt a connection that recovered on its own via
            // another endpoint in the meantime.
            if (connectedEndpoints.isEmpty()) {
                autoConnect()
            }
        }, RECONNECT_DELAY_MS)
    }

    /**
     * Listens for Android connectivity changes (Wi-Fi/mobile data turning
     * on or off) and re-runs autoConnect() so the device's role adapts --
     * e.g. if a phone regains internet mid-session, it can switch from
     * discovering to advertising. Only acts when there's no active peer
     * connection, so it never disrupts an already-connected session.
     */
    private fun registerNetworkCallback() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (connectedEndpoints.isEmpty()) {
                    log("Network became available.")
                    mainHandler.post { autoConnect() }
                }
            }

            override fun onLost(network: Network) {
                if (connectedEndpoints.isEmpty()) {
                    log("Network lost.")
                    mainHandler.post { autoConnect() }
                }
            }
        }
        networkCallback = callback
        connectivityManager.registerNetworkCallback(request, callback)
    }

    // ------------------------------------------------------------------
    // Advertising (this device announces itself as available to connect to)
    // ------------------------------------------------------------------
    private fun startAdvertising() {
        val options = AdvertisingOptions.Builder().setStrategy(STRATEGY).build()
        connectionsClient
            .startAdvertising(localNodeId, SERVICE_ID, connectionLifecycleCallback, options)
            .addOnSuccessListener {
                role = Role.ADVERTISING
                setStatus("Advertising as $localNodeId")
                log("Advertising started.")
            }
            .addOnFailureListener { e ->
                role = Role.IDLE
                setStatus("Advertising failed")
                log("Advertising failed: ${e.message}")
                scheduleReconnect("Advertising failed")
            }
    }

    // ------------------------------------------------------------------
    // Discovery (this device looks for other advertising devices)
    // ------------------------------------------------------------------
    private fun startDiscovery() {
        val options = DiscoveryOptions.Builder().setStrategy(STRATEGY).build()
        connectionsClient
            .startDiscovery(SERVICE_ID, endpointDiscoveryCallback, options)
            .addOnSuccessListener {
                role = Role.DISCOVERING
                setStatus("Discovering for nearby phones")
                log("Discovery started.")
            }
            .addOnFailureListener { e ->
                role = Role.IDLE
                setStatus("Discovery failed")
                log("Discovery failed: ${e.message}")
                scheduleReconnect("Discovery failed")
            }
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            log("Found endpoint: ${info.endpointName} ($endpointId). Requesting connection...")
            connectionsClient.requestConnection(localNodeId, endpointId, connectionLifecycleCallback)
        }

        override fun onEndpointLost(endpointId: String) {
            log("Lost endpoint: $endpointId")
        }
    }

    // ------------------------------------------------------------------
    // Connection lifecycle (shared by both advertiser and discoverer sides)
    // ------------------------------------------------------------------
    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            // Auto-accept for this milestone. A production version might
            // show a confirmation dialog with info.authenticationDigits.
            peerNames[endpointId] = info.endpointName
            log("Connection initiated with ${info.endpointName} ($endpointId). Auto-accepting.")
            connectionsClient.acceptConnection(endpointId, payloadCallback)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            when (result.status.statusCode) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    connectedEndpoints[endpointId] = endpointId
                    setStatus("Connected to $endpointId")
                    log("CONNECTED to $endpointId")
                    addNote(getString(R.string.note_connected, peerNames[endpointId] ?: endpointId))
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> {
                    log("Connection rejected by $endpointId")
                    scheduleReconnect("Connection rejected")
                }
                else -> {
                    log("Connection failed with $endpointId: ${result.status.statusMessage}")
                    scheduleReconnect("Connection failed")
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            connectedEndpoints.remove(endpointId)
            neighborInfo.remove(endpointId)
            outgoingTransfers.removeAll { it.startsWith("$endpointId:") }
            log("Disconnected from $endpointId")
            addNote(getString(R.string.note_disconnected, peerNames[endpointId] ?: endpointId))
            peerNames.remove(endpointId)
            setStatus("Connected peers: ${connectedEndpoints.size}")
            if (connectedEndpoints.isEmpty()) {
                scheduleReconnect("Lost all peer connections")
            }
        }
    }

    // ------------------------------------------------------------------
    // Sending / receiving payloads (Milestone 2a: now envelope-wrapped)
    // ------------------------------------------------------------------
    private fun sendMessageToAllConnected() {
        val text = messageInput.text.toString().trim()
        if (text.isEmpty()) {
            log("Type a message first.")
            return
        }
        if (connectedEndpoints.isEmpty()) {
            log("No connected peers yet. Advertise on one phone and Discover on the other first.")
            addNote(getString(R.string.note_no_peers))
            return
        }

        // Milestone 2a: every message is still a BROADCAST (every connected
        // peer displays it) -- real addressing + forwarding is Milestone 2b.
        // The messageId/ttl fields are included now so the wire format is
        // stable, even though nothing reads them yet.
        val mesh = MeshMessage(
            messageId = UUID.randomUUID().toString().take(8),
            senderId = localNodeId,
            destinationId = BROADCAST_ID,
            ttl = DEFAULT_TTL,
            hopBattery = getOwnBatteryPercent(),
            hopPeerCount = connectedEndpoints.size,
            text = text,
        )
        val payload = Payload.fromBytes(buildEnvelope(mesh).toByteArray(StandardCharsets.UTF_8))

        // Remember our own message ID so that if a relay loop ever routes
        // this message back to us, we recognize it as a duplicate instead
        // of re-displaying and re-relaying it.
        rememberMessageId(mesh.messageId)

        for (endpointId in connectedEndpoints.keys) {
            sendTracked(endpointId, payload)
        }
        log("SENT [${mesh.messageId}] -> ${mesh.senderId}: ${mesh.text}")

        sentCount++
        val peerTotal = connectedEndpoints.size
        val timeLabel = timeNow()
        val meta = if (peerTotal == 1) {
            getString(R.string.meta_sent_one, timeLabel)
        } else {
            getString(R.string.meta_sent_many, timeLabel, peerTotal)
        }
        addChatItem(ChatItem.Message(sender = localNodeId, text = text, meta = meta, outgoing = true))
        refreshUi()
        messageInput.setText("")
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type != Payload.Type.BYTES) return
            val bytes = payload.asBytes() ?: return
            val raw = String(bytes, StandardCharsets.UTF_8)

            val mesh = parseEnvelope(raw)
            if (mesh == null) {
                // Not our envelope format -- fall back to showing it as
                // plain legacy text so we stay interoperable with an older
                // build during testing, rather than silently dropping it.
                // Not relayed: we don't know its ttl/destination.
                log("RECEIVED (legacy/unparsed) <- $raw")
                return
            }

            // Milestone 2d: the device that handed us this packet just told
            // us its live battery and peer count. Record that BEFORE the
            // duplicate check -- a duplicate's content is useless, but it is
            // still a fresh reading of that neighbor's state.
            val neighbor = infoFor(endpointId)
            neighbor.battery = mesh.hopBattery
            neighbor.peerCount = mesh.hopPeerCount

            // Milestone 2b: ignore anything we've already processed. This
            // is what makes flooding safe instead of looping forever.
            if (mesh.messageId in seenMessageIds) {
                log("Duplicate [${mesh.messageId}] from ${mesh.senderId} via $endpointId -- ignoring.")
                return
            }
            rememberMessageId(mesh.messageId)

            val isForMe = mesh.destinationId == localNodeId
            val isBroadcast = mesh.destinationId == BROADCAST_ID

            if (isForMe || isBroadcast) {
                log("RECEIVED [${mesh.messageId}] <- ${mesh.senderId}: ${mesh.text}")
                showIncoming(mesh)
            }

            // Relay onward if this device isn't the final destination --
            // that covers broadcasts (which should keep propagating to
            // reach devices beyond direct range) and messages addressed to
            // some other specific node. A message addressed directly to
            // US (isForMe && !isBroadcast) has arrived; no need to relay.
            if (isBroadcast || !isForMe) {
                relayMessage(mesh, arrivedFromEndpointId = endpointId)
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            // Milestone 2d: count finished transfers per neighbor. The
            // success ratio is our link-quality proxy. IN_PROGRESS and
            // CANCELED updates are ignored so they don't skew the ratio.
            // This callback also fires for payloads we RECEIVE, so only
            // count transfers we started (tracked in outgoingTransfers).
            val key = "$endpointId:${update.payloadId}"
            if (key !in outgoingTransfers) return
            when (update.status) {
                PayloadTransferUpdate.Status.SUCCESS -> {
                    outgoingTransfers.remove(key)
                    val info = infoFor(endpointId)
                    info.transferSuccesses++
                    info.transferTotal++
                }
                PayloadTransferUpdate.Status.FAILURE -> {
                    outgoingTransfers.remove(key)
                    infoFor(endpointId).transferTotal++
                }
                else -> Unit
            }
        }
    }

    /** Sends a payload and registers it so its outcome feeds the link-quality score. */
    private fun sendTracked(endpointId: String, payload: Payload) {
        outgoingTransfers.add("$endpointId:${payload.id}")
        connectionsClient.sendPayload(endpointId, payload)
    }

    /**
     * Milestone 2d: forwards a message to the SINGLE best-scoring connected
     * peer other than the one it arrived from (see routingScore()),
     * decrementing ttl first. Drops the message once ttl reaches zero, so an
     * undeliverable message doesn't circulate forever. This replaced the
     * Milestone 2b behavior of flooding to every other neighbor. Note the
     * trade-off: with one chosen path there is no redundancy, so a failure
     * on that path loses the message where flooding might have survived.
     */
    private fun relayMessage(mesh: MeshMessage, arrivedFromEndpointId: String) {
        if (mesh.ttl <= 0) {
            log("TTL expired for [${mesh.messageId}] -- not relaying further.")
            return
        }
        val candidates = connectedEndpoints.keys.filter { it != arrivedFromEndpointId }
        val best = selectBestNeighbor(candidates)
        if (best == null) {
            log("No other connected peers to relay [${mesh.messageId}] to.")
            return
        }

        // Overwrite the per-hop telemetry with OUR live values, so the next
        // device learns about us (its direct neighbor), not about the
        // previous hop. senderId is left untouched: it stays the original author.
        val relayed = mesh.copy(
            ttl = mesh.ttl - 1,
            hopBattery = getOwnBatteryPercent(),
            hopPeerCount = connectedEndpoints.size,
        )
        val payload = Payload.fromBytes(buildEnvelope(relayed).toByteArray(StandardCharsets.UTF_8))
        sendTracked(best, payload)

        val info = infoFor(best)
        log(
            "RELAYED [${relayed.messageId}] (ttl now ${relayed.ttl}) -> $best " +
                "score=${"%.2f".format(routingScore(best))} " +
                "(battery=${info.battery}%, link=${"%.2f".format(info.linkQuality)}, peers=${info.peerCount}) " +
                "[chosen from ${candidates.size} candidate(s)]"
        )

        relayedCount++
        val summary = getString(
            R.string.last_relay_format,
            relayed.senderId,
            peerNames[best] ?: best,
            "%.2f".format(routingScore(best)),
            candidates.size,
        )
        runOnUiThread { lastRelayText.text = summary }
        refreshUi()
    }

    // ------------------------------------------------------------------
    // UI helpers
    // ------------------------------------------------------------------
    private fun setStatus(status: String) {
        runOnUiThread { statusText.text = status }
        refreshUi()
    }

    private fun log(message: String) {
        runOnUiThread {
            logText.append("$message\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    // ------------------------------------------------------------------
    // Screen wiring
    // ------------------------------------------------------------------
    private fun bindViews() {
        deviceNameText = findViewById(R.id.deviceNameText)
        statusDot = findViewById(R.id.statusDot)
        statusPillText = findViewById(R.id.statusPillText)

        bottomNav = findViewById(R.id.bottomNav)
        chatPage = findViewById(R.id.chatPage)
        networkPage = findViewById(R.id.networkPage)
        debugPage = findViewById(R.id.debugPage)
        welcomeOverlay = findViewById(R.id.welcomeOverlay)

        searchBanner = findViewById(R.id.searchBanner)
        chatRecycler = findViewById(R.id.chatRecycler)
        emptyState = findViewById(R.id.emptyState)
        quickChips = findViewById(R.id.quickChips)
        messageInput = findViewById(R.id.messageInput)
        sendButton = findViewById(R.id.sendButton)

        valNode = findViewById(R.id.valNode)
        valBattery = findViewById(R.id.valBattery)
        valInternet = findViewById(R.id.valInternet)
        valMode = findViewById(R.id.valMode)
        statusText = findViewById(R.id.statusText)
        statSent = findViewById(R.id.statSent)
        statReceived = findViewById(R.id.statReceived)
        statRelayed = findViewById(R.id.statRelayed)
        peersRecycler = findViewById(R.id.peersRecycler)
        peersEmpty = findViewById(R.id.peersEmpty)
        lastRelayText = findViewById(R.id.lastRelayText)
        advertiseButton = findViewById(R.id.advertiseButton)
        discoverButton = findViewById(R.id.discoverButton)
        reconnectButton = findViewById(R.id.reconnectButton)

        logText = findViewById(R.id.logText)
        logScroll = findViewById(R.id.logScroll)
    }

    private fun setupChat() {
        chatRecycler.layoutManager = LinearLayoutManager(this)
        chatRecycler.adapter = chatAdapter
        sendButton.setOnClickListener { sendMessageToAllConnected() }

        // Quick phrases fill the message box so the user can edit before sending.
        for (i in 0 until quickChips.childCount) {
            val chip = quickChips.getChildAt(i) as? Chip ?: continue
            chip.setOnClickListener {
                messageInput.setText(chip.text)
                messageInput.setSelection(messageInput.text.length)
                messageInput.requestFocus()
            }
        }
        updateEmptyState()
    }

    private fun setupNetworkPage() {
        peersRecycler.layoutManager = LinearLayoutManager(this)
        peersRecycler.adapter = peerAdapter

        // Manual controls stay available as an override, but autoConnect()
        // handles startup and recovery on its own.
        advertiseButton.setOnClickListener { manualOverride { startAdvertising() } }
        discoverButton.setOnClickListener { manualOverride { startDiscovery() } }
        reconnectButton.setOnClickListener {
            log("Manual reconnect requested.")
            manualOverride { autoConnect() }
        }
    }

    private fun setupDebugPage() {
        findViewById<View>(R.id.copyLogButton).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("LifeNet log", logText.text))
            Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.clearLogButton).setOnClickListener { logText.text = "" }
    }

    private fun showPage(itemId: Int) {
        currentPageId = itemId
        chatPage.visibility = if (itemId == R.id.nav_chat) View.VISIBLE else View.GONE
        networkPage.visibility = if (itemId == R.id.nav_network) View.VISIBLE else View.GONE
        debugPage.visibility = if (itemId == R.id.nav_debug) View.VISIBLE else View.GONE
        if (itemId == R.id.nav_chat) {
            unreadCount = 0
            bottomNav.removeBadge(R.id.nav_chat)
            scrollChatToEnd()
        }
        refreshUi()
    }

    // ------------------------------------------------------------------
    // Chat helpers
    // ------------------------------------------------------------------
    private fun timeNow(): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())

    private fun addChatItem(item: ChatItem) {
        runOnUiThread {
            chatAdapter.add(item)
            updateEmptyState()
            scrollChatToEnd()
        }
    }

    private fun addNote(text: String) = addChatItem(ChatItem.Note(text))

    private fun updateEmptyState() {
        emptyState.visibility = if (chatAdapter.itemCount == 0) View.VISIBLE else View.GONE
    }

    private fun scrollChatToEnd() {
        if (chatAdapter.itemCount > 0) chatRecycler.scrollToPosition(chatAdapter.itemCount - 1)
    }

    /**
     * Shows a received message as a bubble. The relay count comes from how
     * much of the starting ttl has been used up: the origin sends with
     * DEFAULT_TTL, and each relay lowers it by one.
     */
    private fun showIncoming(mesh: MeshMessage) {
        receivedCount++
        val relays = (DEFAULT_TTL - mesh.ttl).coerceAtLeast(0)
        val timeLabel = timeNow()
        val meta = when (relays) {
            0 -> getString(R.string.meta_direct, timeLabel)
            1 -> getString(R.string.meta_relayed_one, timeLabel)
            else -> getString(R.string.meta_relayed_many, timeLabel, relays)
        }
        addChatItem(ChatItem.Message(sender = mesh.senderId, text = mesh.text, meta = meta, outgoing = false))
        runOnUiThread {
            if (currentPageId != R.id.nav_chat) {
                unreadCount++
                bottomNav.getOrCreateBadge(R.id.nav_chat).number = unreadCount
            }
        }
        refreshUi()
    }

    // ------------------------------------------------------------------
    // Live status: header pill, searching banner, Network tab
    // ------------------------------------------------------------------
    private fun refreshUi() {
        runOnUiThread {
            val peers = connectedEndpoints.size
            val (pillText, pillColor) = when {
                peers == 1 -> getString(R.string.pill_connected_one) to R.color.status_ok
                peers > 1 -> getString(R.string.pill_connected_many, peers) to R.color.status_ok
                role != Role.IDLE -> getString(R.string.pill_searching) to R.color.status_warn
                else -> getString(R.string.pill_idle) to R.color.status_bad
            }
            statusPillText.text = pillText
            statusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, pillColor))
            searchBanner.visibility = if (peers == 0) View.VISIBLE else View.GONE

            if (currentPageId == R.id.nav_network) refreshNetworkPage()
        }
    }

    private fun refreshNetworkPage() {
        valNode.text = localNodeId
        valBattery.text = "${getOwnBatteryPercent()}%"
        valInternet.text = getString(
            if (hasInternetConnection()) R.string.internet_yes else R.string.internet_no
        )
        valMode.text = getString(
            when (role) {
                Role.ADVERTISING -> R.string.mode_advertising
                Role.DISCOVERING -> R.string.mode_discovering
                Role.IDLE -> R.string.mode_idle
            }
        )
        statSent.text = sentCount.toString()
        statReceived.text = receivedCount.toString()
        statRelayed.text = relayedCount.toString()

        // Mark the phone the relay logic would prefer, but only when there is a real choice.
        val ids = connectedEndpoints.keys.toList()
        val best = if (ids.size > 1) selectBestNeighbor(ids) else null
        val rows = ids.map { id ->
            val info = infoFor(id)
            PeerRow(
                name = peerNames[id] ?: id,
                details = getString(
                    R.string.peer_details,
                    info.battery,
                    (info.linkQuality * 100).toInt(),
                    info.peerCount,
                ),
                score = "%.2f".format(routingScore(id)),
                preferred = id == best,
            )
        }
        peerAdapter.submit(rows)
        peersEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        networkCallback?.let {
            try {
                connectivityManager.unregisterNetworkCallback(it)
            } catch (e: IllegalArgumentException) {
                // Already unregistered -- safe to ignore.
            }
        }
        connectionsClient.stopAdvertising()
        connectionsClient.stopDiscovery()
        connectionsClient.stopAllEndpoints()
    }
}

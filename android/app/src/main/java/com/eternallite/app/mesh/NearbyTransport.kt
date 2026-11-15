package com.eternallite.app.mesh

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionOptions
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionType
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * MeshTransport over Google Nearby Connections (docs/05-android-app.md, "Nearby Connections setup").
 * The only class in the app that touches the Nearby API.
 *
 * Every node advertises and discovers at once with P2P_CLUSTER. Only the node with the smaller node_id
 * requests the connection; both sides accept in code unless the allowed-peers list excludes the peer.
 * Connection type is NON_DISRUPTIVE so Nearby never takes the Wi-Fi radio away from a gateway's internet.
 */
class NearbyTransport(
    context: Context,
    private val nodeId: String,
    private val role: () -> String,
    private val allowedPeers: () -> Set<String>,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) : MeshTransport {

    data class Name(val nodeId: String, val role: String)

    private val client = Nearby.getConnectionsClient(context)
    private val channel = Channel<TransportEvent>(Channel.UNLIMITED)
    override val events: Flow<TransportEvent> = channel.receiveAsFlow()

    private val _status = MutableStateFlow("Stopped")
    /** Human-readable state for the Relay screen, including the last Nearby error code. */
    val status: StateFlow<String> = _status

    private val found = ConcurrentHashMap<String, Name>()          // endpointId -> name, from discovery
    private val firstSeen = ConcurrentHashMap<String, Long>()
    private val initiated = ConcurrentHashMap<String, Name>()      // from onConnectionInitiated
    private val connected = ConcurrentHashMap<String, Name>()
    private val requesting = ConcurrentHashMap<String, Long>()     // endpointId -> time of request
    private var retryJob: Job? = null
    @Volatile private var running = false

    override suspend fun start() {
        if (running) return
        running = true
        val name = endpointName()
        val adv = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .setConnectionType(ConnectionType.NON_DISRUPTIVE)
            .build()
        val disc = DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()

        val advError = client.startAdvertising(name, Protocol.SERVICE_ID, lifecycle, adv).awaitError()
        val discError = client.startDiscovery(Protocol.SERVICE_ID, discovery, disc).awaitError()
        _status.value = when {
            advError == null && discError == null -> "Searching for nearby phones as $name"
            else -> "Nearby problem: " + listOfNotNull(advError?.let { "advertise $it" }, discError?.let { "discover $it" }).joinToString(", ")
        }
        log(_status.value)

        // Request connections to found peers; retried, because a request can fail when radios are busy.
        retryJob = scope.launch {
            while (isActive && running) {
                requestPending()
                delay(RETRY_MS)
            }
        }
    }

    override suspend fun stop() {
        if (!running) return
        running = false
        retryJob?.cancel()
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        for (id in connected.keys) channel.trySend(TransportEvent.PeerDisconnected(id))
        connected.clear(); found.clear(); firstSeen.clear(); initiated.clear(); requesting.clear()
        _status.value = "Relay off"
        log("Relay stopped")
    }

    override suspend fun send(peerId: String, bytes: ByteArray): Boolean {
        if (!connected.containsKey(peerId)) return false
        val error = client.sendPayload(peerId, Payload.fromBytes(bytes)).awaitError()
        if (error != null) log("Send to ${connected[peerId]?.nodeId ?: peerId} failed: $error")
        return error == null
    }

    /** Drops links to peers that the allowed-peers list no longer includes. */
    fun enforceAllowedPeers() {
        val allowed = allowedPeers()
        if (allowed.isEmpty()) return
        for ((id, n) in connected) {
            if (n.nodeId !in allowed) {
                log("Disconnecting ${n.nodeId}: not in allowed peers")
                client.disconnectFromEndpoint(id)
                connected.remove(id)
                channel.trySend(TransportEvent.PeerDisconnected(id))
            }
        }
    }

    private fun endpointName() = "EL|$nodeId|${role()}"

    private fun isAllowed(peerNodeId: String): Boolean {
        val allowed = allowedPeers()
        return allowed.isEmpty() || peerNodeId in allowed
    }

    private fun requestPending() {
        val now = clock()
        for ((endpointId, peer) in found) {
            if (connected.containsKey(endpointId) || initiated.containsKey(endpointId)) continue
            if (!isAllowed(peer.nodeId)) continue
            if (requesting[endpointId]?.let { now - it < REQUEST_TIMEOUT_MS } == true) continue
            // The smaller node_id dials. If the other side has not dialled us for a while (it may not
            // see us: discovery is not always symmetric), dial anyway so the link still forms.
            val seenFor = now - (firstSeen[endpointId] ?: now)
            if (nodeId > peer.nodeId && seenFor < FALLBACK_DIAL_MS) continue
            requesting[endpointId] = now
            log("Requesting connection to ${peer.nodeId}" + if (nodeId > peer.nodeId) " (fallback)" else "")
            val options = ConnectionOptions.Builder().setConnectionType(ConnectionType.NON_DISRUPTIVE).build()
            client.requestConnection(endpointName(), endpointId, lifecycle, options)
                .addOnFailureListener { e ->
                    requesting.remove(endpointId)
                    val code = codeOf(e)
                    if (code != ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT) {
                        log("Request to ${peer.nodeId} failed: ${describe(code)}")
                    }
                }
        }
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (info.serviceId != Protocol.SERVICE_ID) return
            val peer = parseName(info.endpointName) ?: return
            if (peer.nodeId == nodeId) return
            found[endpointId] = peer
            firstSeen.putIfAbsent(endpointId, clock())
            log("Found ${peer.nodeId} (${peer.role})" + if (!isAllowed(peer.nodeId)) ", not in allowed peers" else "")
            requestPending()
        }

        override fun onEndpointLost(endpointId: String) {
            found.remove(endpointId)?.let { log("Lost sight of ${it.nodeId}") }
            firstSeen.remove(endpointId)
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val peer = parseName(info.endpointName)
            if (peer == null || !isAllowed(peer.nodeId)) {
                log("Rejecting ${peer?.nodeId ?: info.endpointName}" + if (peer != null) ": not in allowed peers" else ": not an Eternal Lite phone")
                client.rejectConnection(endpointId)
                return
            }
            initiated[endpointId] = peer
            client.acceptConnection(endpointId, payloads)
                .addOnFailureListener { e -> log("Accept ${peer.nodeId} failed: ${describe(codeOf(e))}") }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            val peer = initiated.remove(endpointId)
            requesting.remove(endpointId)
            val code = result.status.statusCode
            if (code == ConnectionsStatusCodes.STATUS_OK && peer != null) {
                connected[endpointId] = peer
                channel.trySend(TransportEvent.PeerConnected(endpointId, peer.nodeId, peer.role))
            } else {
                log("Connection to ${peer?.nodeId ?: endpointId} not made: ${describe(code)}")
            }
        }

        override fun onDisconnected(endpointId: String) {
            if (connected.remove(endpointId) != null) channel.trySend(TransportEvent.PeerDisconnected(endpointId))
        }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            channel.trySend(TransportEvent.FrameReceived(endpointId, bytes))
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {}
    }

    companion object {
        private const val RETRY_MS = 3_000L
        private const val REQUEST_TIMEOUT_MS = 15_000L
        /** Long enough that the smaller node's own retries (every 3 s) get through first; seen to collide at 12 s. */
        private const val FALLBACK_DIAL_MS = 30_000L

        /** "EL|<node_id>|<role>", or null for anything else. */
        fun parseName(name: String): Name? {
            val parts = name.split("|")
            if (parts.size != 3 || parts[0] != "EL" || parts[1].isEmpty()) return null
            return Name(parts[1], parts[2])
        }

        private fun codeOf(e: Exception): Int = (e as? ApiException)?.statusCode ?: -1

        /** Status codes in words, so a log line from a real phone says what went wrong. */
        fun describe(code: Int): String {
            val name = when (code) {
                ConnectionsStatusCodes.STATUS_OK -> "OK"
                ConnectionsStatusCodes.STATUS_ERROR -> "general error"
                ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING -> "already advertising"
                ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING -> "already discovering"
                ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT -> "already connected"
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED -> "rejected"
                ConnectionsStatusCodes.STATUS_ENDPOINT_IO_ERROR -> "radio I/O error, will retry"
                ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN -> "peer gone"
                // STATUS_BLUETOOTH_ERROR and STATUS_RADIO_ERROR share code 8007.
                ConnectionsStatusCodes.STATUS_RADIO_ERROR -> "radio error (Bluetooth/Wi-Fi busy or off), will retry"
                ConnectionsStatusCodes.STATUS_OUT_OF_ORDER_API_CALL -> "out of order call"
                ConnectionsStatusCodes.MISSING_PERMISSION_ACCESS_COARSE_LOCATION,
                ConnectionsStatusCodes.MISSING_PERMISSION_ACCESS_FINE_LOCATION -> "location permission missing"
                ConnectionsStatusCodes.MISSING_PERMISSION_BLUETOOTH_SCAN,
                ConnectionsStatusCodes.MISSING_PERMISSION_BLUETOOTH_ADVERTISE,
                ConnectionsStatusCodes.MISSING_PERMISSION_BLUETOOTH_CONNECT -> "Bluetooth permission missing"
                ConnectionsStatusCodes.MISSING_PERMISSION_NEARBY_WIFI_DEVICES -> "Nearby devices permission missing"
                else -> ConnectionsStatusCodes.getStatusCodeString(code)
            }
            return "$name ($code)"
        }
    }

    /** Waits for a Play services Task; returns null on success, or a description of the failure. */
    private suspend fun <T> Task<T>.awaitError(): String? = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { if (cont.isActive) cont.resume(null) }
        addOnFailureListener { e -> if (cont.isActive) cont.resume(describe(codeOf(e))) }
    }
}

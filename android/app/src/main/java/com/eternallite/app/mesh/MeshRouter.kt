package com.eternallite.app.mesh

import com.eternallite.app.crypto.B64
import com.eternallite.app.data.AckHeader
import com.eternallite.app.data.StockSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Checks server signatures. Implemented with SignatureVerifier and the stored server key. */
interface ServerVerifier {
    suspend fun verifyAck(packet: Packet): AckHeader?
    suspend fun verifyStock(packet: Packet): StockSnapshot?
}

/** What the rest of the app hears from the router. Every method has a no-op default. */
interface MeshListener {
    /** A peer's ORDER was stored. If this node is online it should upload now. */
    suspend fun onOrderStored(packet: Packet) {}

    /** A genuine ACK was stored. The listener opens it if the order is this node's own. */
    suspend fun onAck(packet: Packet, header: AckHeader) {}

    /** A newer stock snapshot was accepted. Apply it to the local catalog. */
    suspend fun onStock(snapshot: StockSnapshot) {}

    /** This node's own ORDER was sent to a peer. */
    suspend fun onOwnOrderHandedOver(orderId: String, peerNodeId: String) {}

    suspend fun isOwnOrder(orderId: String): Boolean = false
}

data class PeerInfo(val peerId: String, val nodeId: String, val role: String)

data class MeshLogEntry(val at: Long, val text: String)

data class MeshStats(
    val received: Int = 0,
    val forwarded: Int = 0,
    val dropped: Int = 0,
    val uploaded: Int = 0,
)

/**
 * All mesh routing rules from docs/03-protocol.md ("Mesh link protocol", "Routing rules").
 * Pure Kotlin: no Android or Nearby classes, so the JVM tests run it exactly as the phone does.
 *
 * Events are handled one at a time under a lock. Frames are sent after the lock is released,
 * so two routers wired to each other can never deadlock.
 */
class MeshRouter(
    val nodeId: String,
    @Volatile var role: String,
    private val store: PacketStore,
    private val verifier: ServerVerifier,
    private val listener: MeshListener,
    private val clock: () -> Long,
) {
    private class Peer(val peerId: String, var nodeId: String, var role: String) {
        val known = HashSet<String>()
        var helloReceived = false
    }

    private class Outgoing(val peer: Peer, val bytes: ByteArray, val ownOrderId: String?)

    private val mutex = Mutex()
    private val peers = LinkedHashMap<String, Peer>()
    @Volatile private var transport: MeshTransport? = null
    private val tamperArmed = MutableStateFlow(false)
    /** Debug: true while the one-shot tamper is armed. */
    val tamperArmedFlow: StateFlow<Boolean> = tamperArmed.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerInfo>>(emptyList())
    val connectedPeers: StateFlow<List<PeerInfo>> = _peers.asStateFlow()

    private val _log = MutableStateFlow<List<MeshLogEntry>>(emptyList())
    val log: StateFlow<List<MeshLogEntry>> = _log.asStateFlow()

    private val _stats = MutableStateFlow(MeshStats())
    val stats: StateFlow<MeshStats> = _stats.asStateFlow()

    /** Debug: flip one byte of the next relayed (not own) ORDER, in the copy sent to peers only. */
    var tamperNextRelayedOrder: Boolean
        get() = tamperArmed.value
        set(value) {
            tamperArmed.value = value
            if (value) log("Tamper armed: the next relayed order will be corrupted")
        }

    /** Handles transport events until the transport's flow ends or the caller is cancelled. */
    suspend fun run(transport: MeshTransport) {
        this.transport = transport
        try {
            transport.events.collect { handle(it) }
        } finally {
            mutex.withLock {
                peers.clear()
                publishPeers()
            }
            if (this.transport === transport) this.transport = null
        }
    }

    suspend fun handle(event: TransportEvent) {
        val out = mutableListOf<Outgoing>()
        mutex.withLock {
            when (event) {
                is TransportEvent.PeerConnected -> onConnected(event, out)
                is TransportEvent.PeerDisconnected -> peers.remove(event.peerId)?.let {
                    log("Disconnected from ${it.nodeId}")
                    publishPeers()
                }
                is TransportEvent.FrameReceived -> onFrame(event, out)
            }
        }
        flush(out)
    }

    /** A new own ORDER: into the seen set and the store, then offered to every peer. */
    suspend fun originate(packet: Packet) {
        val out = mutableListOf<Outgoing>()
        mutex.withLock {
            val now = clock()
            store.markSeen(packet.key, now)
            store.put(StoredPacket(packet, now, isOwn = true))
            log("Created ${short(packet.key)}")
            forward(packet, isOwn = true, out)
        }
        flush(out)
    }

    /**
     * Packets that came back from the backend (upload response or stock poll). Same handling as a
     * received packet, without the hop decrement, then the own node_id is appended to the trace.
     * Always processed even if seen: every effect is idempotent, and a missed own ACK must not be skipped.
     */
    suspend fun ingestFromServer(packets: List<Packet>) {
        val out = mutableListOf<Outgoing>()
        mutex.withLock {
            val now = clock()
            for (p in packets) {
                if (p.v != Protocol.VERSION || p.type !in TYPES || p.expiresAt <= now) continue
                // The stock poll returns the same snapshot every 10 s until something changes: skip it quietly.
                if (p.type == Protocol.TYPE_STOCK && store.get(p.key) != null) continue
                // ACK and STOCK keys enter the seen set in accept(), once the signature has verified.
                if (p.type == Protocol.TYPE_ORDER) store.markSeen(p.key, now)
                accept(appendTrace(p), fromServer = true, out)
            }
        }
        flush(out)
    }

    /** Expiry timer (every 30 s): drop expired packets and old seen keys. */
    suspend fun sweep() {
        val now = clock()
        val removed = store.deleteExpired(now)
        store.purgeSeen(now - Protocol.SEEN_RETENTION_MS)
        if (removed > 0) log("Expired $removed packet(s)")
    }

    /** Adds a line to the event log (used by the transport, so link problems show in one place). */
    fun note(text: String) = log(text)

    fun noteUploaded(count: Int) {
        if (count > 0) _stats.update { it.copy(uploaded = it.uploaded + count) }
    }

    // --- link protocol ---

    private suspend fun onConnected(event: TransportEvent.PeerConnected, out: MutableList<Outgoing>) {
        // A reconnect from the same node under a new handle replaces the old entry.
        peers.values.filter { it.nodeId == event.nodeId && it.peerId != event.peerId }.forEach { peers.remove(it.peerId) }
        val peer = Peer(event.peerId, event.nodeId, event.role)
        peers[event.peerId] = peer
        publishPeers()
        log("Connected to ${event.nodeId} (${event.role})")
        val now = clock()
        val have = store.all().filter { it.packet.expiresAt > now }.map { it.key }
        out += Outgoing(peer, Frame.hello(nodeId, role, have), null)
    }

    private suspend fun onFrame(event: TransportEvent.FrameReceived, out: MutableList<Outgoing>) {
        val peer = peers[event.peerId] ?: return
        when (val frame = Frame.parse(event.bytes)) {
            null -> drop("Unreadable frame from ${peer.nodeId}")
            is Frame.Hello -> {
                peer.helloReceived = true
                peer.nodeId = frame.nodeId
                if (frame.role.isNotEmpty()) peer.role = frame.role
                peer.known += frame.have
                publishPeers()
                val now = clock()
                for (held in store.all()) {
                    if (held.key in peer.known || !sendable(held.packet, now)) continue
                    out += outgoing(peer, held.packet, held.isOwn)
                }
            }
            is Frame.PacketFrame -> receive(peer, frame.packetJson, out)
        }
    }

    // --- routing rules: on receiving a packet from a peer ---

    private suspend fun receive(from: Peer, json: String, out: MutableList<Outgoing>) {
        val now = clock()
        if (json.toByteArray(Charsets.UTF_8).size > Protocol.MAX_PACKET_BYTES) return drop("Too large, from ${from.nodeId}")
        val packet = try {
            Packet.fromJson(json)
        } catch (e: Exception) {
            return drop("Malformed packet from ${from.nodeId}")
        }
        // An ORDER cannot be checked by a relay, so its sender is recorded as having it straight away.
        // For ACK and STOCK that happens below, only once the key is known to be genuine.
        val isOrder = packet.type == Protocol.TYPE_ORDER
        if (isOrder) from.known += packet.key
        if (packet.v != Protocol.VERSION) return drop("Wrong version ${short(packet.key)}")
        if (packet.type !in TYPES) return drop("Unknown type ${packet.type}")
        if (packet.expiresAt <= now) return drop("Expired ${short(packet.key)}")
        if (store.isSeen(packet.key)) {
            from.known += packet.key
            return drop("Duplicate ${short(packet.key)}", counted = false)
        }
        // Rule 2. ACK and STOCK keys are recorded in accept(), only after the server signature verifies:
        // otherwise a forged packet would make this node drop the genuine one as a duplicate.
        if (isOrder) store.markSeen(packet.key, now)

        val hops = packet.hopsLeft - 1
        if (hops < 0) return drop("Hop limit ${short(packet.key)}")
        _stats.update { it.copy(received = it.received + 1) }
        log("Received ${short(packet.key)} from ${from.nodeId}")
        accept(appendTrace(packet.copy(hopsLeft = hops)), fromServer = false, out)
        if (!isOrder && store.isSeen(packet.key)) from.known += packet.key // the signature verified
    }

    /** Rule 5, by type. Shared by peer packets and server responses. */
    private suspend fun accept(packet: Packet, fromServer: Boolean, out: MutableList<Outgoing>) {
        val now = clock()
        when (packet.type) {
            Protocol.TYPE_ORDER -> {
                if (store.get(ackKey(packet.id)) != null) return drop("Already answered ${short(packet.key)}", counted = false)
                if (!store.put(StoredPacket(packet, now, isOwn = false))) return drop("Store full ${short(packet.key)}")
                forward(packet, isOwn = false, out)
                listener.onOrderStored(packet)
            }
            Protocol.TYPE_ACK -> {
                val header = verifier.verifyAck(packet) ?: return drop("Forged or damaged ACK ${short(packet.key)}")
                store.markSeen(packet.key, now)
                store.delete(orderKey(packet.id))
                val own = listener.isOwnOrder(packet.id)
                store.put(StoredPacket(packet, now, isOwn = own))
                if (fromServer) log("Server answered ${short(packet.key)}")
                forward(packet, isOwn = own, out)
                listener.onAck(packet, header)
            }
            Protocol.TYPE_STOCK -> {
                val snapshot = verifier.verifyStock(packet) ?: return drop("Forged or damaged STOCK ${short(packet.key)}")
                store.markSeen(packet.key, now)
                val held = store.all().mapNotNull { s -> parseStockId(s.packet)?.let { s to it } }
                    .filter { it.second.storeId == snapshot.storeId }
                if (held.any { !snapshot.isNewerThan(it.second.seq, it.second.issuedAt) }) {
                    return drop("Older stock ${short(packet.key)}", counted = !fromServer)
                }
                held.forEach { store.delete(it.first.key) }
                store.put(StoredPacket(packet, now, isOwn = false))
                log("Stock update ${snapshot.storeId} #${snapshot.seq}, ${snapshot.unavailableItemIds.size} unavailable")
                forward(packet, isOwn = false, out)
                listener.onStock(snapshot)
            }
        }
    }

    // --- forwarding rules ---

    /** Offer a newly stored packet to every connected peer that is not known to have it. */
    private fun forward(packet: Packet, isOwn: Boolean, out: MutableList<Outgoing>) {
        if (!sendable(packet, clock())) return
        val targets = peers.values.filter { it.helloReceived && packet.key !in it.known }
        if (targets.isEmpty()) return
        val wire = if (packet.type == Protocol.TYPE_ORDER && !isOwn && tamperArmed.compareAndSet(true, false)) {
            log("TAMPERED copy of ${short(packet.key)} sent")
            tamper(packet)
        } else packet
        for (peer in targets) out += outgoing(peer, wire, isOwn)
    }

    private fun outgoing(peer: Peer, packet: Packet, isOwn: Boolean): Outgoing {
        peer.known += packet.key
        val ownOrderId = if (isOwn && packet.type == Protocol.TYPE_ORDER) packet.id else null
        return Outgoing(peer, Frame.packet(packet.toJson()), ownOrderId)
    }

    private fun sendable(packet: Packet, now: Long) = packet.expiresAt > now && packet.hopsLeft > 0

    private suspend fun flush(out: List<Outgoing>) {
        val t = transport ?: return
        for (o in out) {
            val ok = try {
                t.send(o.peer.peerId, o.bytes)
            } catch (e: Exception) {
                false
            }
            if (!ok) {
                // Not delivered: forget that the peer has the packet, so the next HELLO resends it.
                mutex.withLock { peers[o.peer.peerId]?.let { p -> Frame.parse(o.bytes).keyOrNull()?.let { p.known -= it } } }
                continue
            }
            if (Frame.parse(o.bytes) is Frame.PacketFrame) {
                _stats.update { it.copy(forwarded = it.forwarded + 1) }
                o.ownOrderId?.let { listener.onOwnOrderHandedOver(it, o.peer.nodeId) }
            }
        }
    }

    // --- helpers ---

    private fun appendTrace(p: Packet): Packet =
        if (p.trace.size < Protocol.MAX_TRACE) p.copy(trace = p.trace + nodeId) else p

    private fun drop(reason: String, counted: Boolean = true) {
        if (counted) _stats.update { it.copy(dropped = it.dropped + 1) }
        log("Dropped: $reason")
    }

    private fun log(text: String) {
        _log.update { (listOf(MeshLogEntry(clock(), text)) + it).take(LOG_SIZE) }
    }

    private fun publishPeers() {
        _peers.value = peers.values.map { PeerInfo(it.peerId, it.nodeId, it.role) }
    }

    private fun Frame?.keyOrNull(): String? =
        (this as? Frame.PacketFrame)?.let { runCatching { Packet.fromJson(it.packetJson).key }.getOrNull() }

    companion object {
        private val TYPES = setOf(Protocol.TYPE_ORDER, Protocol.TYPE_ACK, Protocol.TYPE_STOCK)
        private const val LOG_SIZE = 200

        fun orderKey(id: String) = "${Protocol.TYPE_ORDER}:$id"
        fun ackKey(id: String) = "${Protocol.TYPE_ACK}:$id"

        /** "<store_id>:<seq>:<issued_at>" from a STOCK envelope id. Only trusted for packets already verified. */
        data class StockId(val storeId: String, val seq: Int, val issuedAt: Long)

        fun parseStockId(p: Packet): StockId? {
            if (p.type != Protocol.TYPE_STOCK) return null
            val parts = p.id.split(":")
            if (parts.size < 3) return null
            val issued = parts[parts.size - 1].toLongOrNull() ?: return null
            val seq = parts[parts.size - 2].toIntOrNull() ?: return null
            return StockId(parts.dropLast(2).joinToString(":"), seq, issued)
        }

        /** Flip one byte in the middle of the decoded payload and re-encode. Same packet key. */
        fun tamper(p: Packet): Packet {
            val bytes = B64.decode(p.payload) ?: return p.copy(payload = p.payload.reversed())
            if (bytes.isEmpty()) return p
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x01).toByte()
            return p.copy(payload = B64.encode(bytes))
        }

        private fun short(key: String): String {
            val i = key.indexOf(':')
            return if (i < 0) key else key.substring(0, i) + " " + key.substring(i + 1).take(8)
        }
    }
}

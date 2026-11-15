package com.eternallite.app

import com.eternallite.app.data.AckHeader
import com.eternallite.app.data.StockSnapshot
import com.eternallite.app.mesh.Eviction
import com.eternallite.app.mesh.MeshListener
import com.eternallite.app.mesh.MeshRouter
import com.eternallite.app.mesh.MeshTransport
import com.eternallite.app.mesh.Packet
import com.eternallite.app.mesh.PacketStore
import com.eternallite.app.mesh.Protocol
import com.eternallite.app.mesh.StoredPacket
import com.eternallite.app.mesh.TransportEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Test clock: starts at a fixed real-looking time, moved by hand. */
class TestClock(start: Long = 1_794_478_800_000L) {
    private val t = AtomicLong(start)
    val now: () -> Long = { t.get() }
    fun advance(ms: Long) { t.addAndGet(ms) }
}

/** PacketStore in memory, with the same eviction rule as the Room one. */
class InMemoryPacketStore : PacketStore {
    val packets = ConcurrentHashMap<String, StoredPacket>()
    val seen = ConcurrentHashMap<String, Long>()

    override suspend fun get(key: String) = packets[key]
    override suspend fun all() = packets.values.toList()

    private val lock = Any()

    override suspend fun put(packet: StoredPacket): Boolean = synchronized(lock) {
        if (!packets.containsKey(packet.key) && packets.size >= Protocol.MAX_STORED_PACKETS) {
            val victim = Eviction.victim(packets.values) ?: return@synchronized false
            packets.remove(victim)
        }
        packets[packet.key] = packet
        true
    }

    override suspend fun delete(key: String) { packets.remove(key) }
    override suspend fun markUploadRejected(key: String) { packets.computeIfPresent(key) { _, p -> p.copy(uploadRejected = true) } }
    override suspend fun deleteExpired(now: Long): Int {
        val dead = packets.filterValues { it.packet.expiresAt < now }.keys
        dead.forEach { packets.remove(it) }
        return dead.size
    }

    override suspend fun isSeen(key: String) = seen.containsKey(key)
    override suspend fun markSeen(key: String, now: Long) { seen.putIfAbsent(key, now) }
    override suspend fun purgeSeen(olderThan: Long) { seen.entries.removeIf { it.value < olderThan } }
}

/**
 * An in-memory "radio". Links are explicit, like the demo's allowed-peers list.
 * Peer ids are node ids. Frames are delivered through channels, never by direct calls.
 */
class FakeNetwork {
    private val transports = ConcurrentHashMap<String, FakeTransport>()
    private val links = Collections.synchronizedSet(HashSet<Set<String>>())
    val framesSent = AtomicLong()

    inner class FakeTransport(val nodeId: String, val role: String) : MeshTransport {
        val channel = Channel<TransportEvent>(Channel.UNLIMITED)
        override val events: Flow<TransportEvent> = channel.receiveAsFlow()
        override suspend fun start() {}
        override suspend fun stop() {}
        override suspend fun send(peerId: String, bytes: ByteArray): Boolean {
            if (setOf(nodeId, peerId) !in links) return false
            val peer = transports[peerId] ?: return false
            framesSent.incrementAndGet()
            return peer.channel.trySend(TransportEvent.FrameReceived(nodeId, bytes)).isSuccess
        }
    }

    fun transport(nodeId: String, role: String) = FakeTransport(nodeId, role).also { transports[nodeId] = it }

    fun link(a: String, b: String) {
        links += setOf(a, b)
        val ta = transports.getValue(a)
        val tb = transports.getValue(b)
        ta.channel.trySend(TransportEvent.PeerConnected(b, b, tb.role))
        tb.channel.trySend(TransportEvent.PeerConnected(a, a, ta.role))
    }

    fun unlink(a: String, b: String) {
        links -= setOf(a, b)
        transports[a]?.channel?.trySend(TransportEvent.PeerDisconnected(b))
        transports[b]?.channel?.trySend(TransportEvent.PeerDisconnected(a))
    }

    /** Push raw bytes at a node as if [from] sent them (for malformed-frame tests). */
    fun inject(to: String, from: String, bytes: ByteArray) {
        transports.getValue(to).channel.trySend(TransportEvent.FrameReceived(from, bytes))
    }
}

/** Records what the router tells the app. */
class RecordingListener(private val ownIds: MutableSet<String> = Collections.synchronizedSet(HashSet())) : MeshListener {
    val ordersStored = Collections.synchronizedList(ArrayList<String>())
    val acks = Collections.synchronizedList(ArrayList<String>())
    val stock = Collections.synchronizedList(ArrayList<StockSnapshot>())
    val handedOver = Collections.synchronizedList(ArrayList<Pair<String, String>>())
    var onOrder: suspend (Packet) -> Unit = {}
    var onAckHook: suspend (Packet, AckHeader) -> Unit = { _, _ -> }

    fun own(id: String) { ownIds += id }
    override suspend fun onOrderStored(packet: Packet) { ordersStored += packet.id; onOrder(packet) }
    override suspend fun onAck(packet: Packet, header: AckHeader) { acks += header.orderId; onAckHook(packet, header) }
    override suspend fun onStock(snapshot: StockSnapshot) { stock += snapshot }
    override suspend fun onOwnOrderHandedOver(orderId: String, peerNodeId: String) { handedOver += orderId to peerNodeId }
    override suspend fun isOwnOrder(orderId: String) = orderId in ownIds
}

/** Polls until [check] holds, or fails after [timeoutMs]. Mesh delivery is asynchronous. */
fun eventually(timeoutMs: Long = 5_000, what: String = "condition", check: suspend () -> Boolean) = runBlocking {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (check()) return@runBlocking
        delay(20)
    }
    throw AssertionError("Timed out waiting for: $what")
}

/** Lets in-flight frames settle, for asserting that something did NOT happen. */
fun settle(ms: Long = 300) = runBlocking { delay(ms) }

/** Owns the coroutines that run each router's event loop. */
class MeshHarness : AutoCloseable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    fun run(router: MeshRouter, transport: MeshTransport) { scope.launch { router.run(transport) } }
    override fun close() = scope.cancel()
}

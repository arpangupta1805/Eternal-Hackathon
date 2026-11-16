package com.eternallite.app

import com.eternallite.app.crypto.B64
import com.eternallite.app.crypto.SignatureVerifier
import com.eternallite.app.data.AckHeader
import com.eternallite.app.data.StockSnapshot
import com.eternallite.app.mesh.Frame
import com.eternallite.app.mesh.MeshRouter
import com.eternallite.app.mesh.Packet
import com.eternallite.app.mesh.Protocol
import com.eternallite.app.mesh.ServerVerifier
import com.eternallite.app.mesh.StoredPacket
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import kotlin.random.Random

/**
 * The M4 acceptance tests (docs/06-build-plan.md): four routers in a line A-B-C-D over an
 * in-memory radio, with real Ed25519 server signatures. No phone, no backend.
 */
class MeshRouterTest {
    private val sodium = testSodium
    private val server = sodium.signKeypair()
    private val impostor = sodium.signKeypair()
    private val clock = TestClock()
    private val net = FakeNetwork()
    private val harness = MeshHarness()

    private val verifier = object : ServerVerifier {
        private val v = SignatureVerifier(sodium)
        override suspend fun verifyAck(packet: Packet) = v.verifyAck(packet, server.pk)
        override suspend fun verifyStock(packet: Packet) = v.verifyStock(packet, server.pk)
    }

    inner class Node(val id: String, role: String) {
        val store = InMemoryPacketStore()
        val listener = RecordingListener()
        val router = MeshRouter(id, role, store, verifier, listener, clock.now)
        init { harness.run(router, net.transport(id, role)) }
        fun has(key: String) = store.packets.containsKey(key)
        fun packet(key: String) = store.packets[key]?.packet
    }

    @After fun tearDown() = harness.close()

    private fun line(): List<Node> {
        val nodes = listOf(Node("aaaa0001", "CUSTOMER"), Node("bbbb0002", "RIDER"), Node("cccc0003", "STORE"), Node("dddd0004", "CUSTOMER"))
        net.link(nodes[0].id, nodes[1].id)
        net.link(nodes[1].id, nodes[2].id)
        net.link(nodes[2].id, nodes[3].id)
        return nodes
    }

    // --- packet makers ---

    private fun order(origin: String, id: String = UUID.randomUUID().toString(), hops: Int = Protocol.INITIAL_HOPS, ttl: Long = Protocol.ORDER_VALIDITY_MS) =
        Packet(type = Protocol.TYPE_ORDER, id = id, expiresAt = clock.now() + ttl, hopsLeft = hops, trace = listOf(origin), payload = B64.encode(Random.nextBytes(300)))

    private fun ack(orderId: String, signer: ByteArray = server.sk, headerOrderId: String = orderId): Packet {
        val issued = clock.now()
        val header = Protocol.json.encodeToString(AckHeader.serializer(), AckHeader(headerOrderId, issued, B64.encode(Random.nextBytes(80))))
        val signed = sodium.sign(header.toByteArray(), signer)
        return Packet(type = Protocol.TYPE_ACK, id = orderId, expiresAt = issued + Protocol.ACK_VALIDITY_MS, hopsLeft = Protocol.INITIAL_HOPS, trace = emptyList(), payload = B64.encode(signed))
    }

    private fun stock(seq: Int, issuedAt: Long, unavailable: List<String>, store: String = "store_blinkit_01", signer: ByteArray = server.sk): Packet {
        val snap = StockSnapshot(store, seq, issuedAt, true, unavailable)
        val signed = sodium.sign(Protocol.json.encodeToString(StockSnapshot.serializer(), snap).toByteArray(), signer)
        return Packet(type = Protocol.TYPE_STOCK, id = snap.packetId, expiresAt = issuedAt + Protocol.STOCK_VALIDITY_MS, hopsLeft = Protocol.INITIAL_HOPS, trace = emptyList(), payload = B64.encode(signed))
    }

    // --- tests ---

    @Test
    fun orderFloodsAtoD_ackFloodsBack_ordersDeletedOnAck() = runBlocking {
        val (a, b, c, d) = line()
        val o = order(a.id)
        a.listener.own(o.id)
        a.router.originate(o)

        eventually(what = "order reaches D") { d.has(o.key) }
        val atD = d.packet(o.key)!!
        assertEquals("trace is the path, 3 hops", listOf(a.id, b.id, c.id, d.id), atD.trace)
        assertEquals("hops_left decremented once per hop", Protocol.INITIAL_HOPS - 3, atD.hopsLeft)
        assertTrue("relays were told an order arrived", b.listener.ordersStored.contains(o.id) && d.listener.ordersStored.contains(o.id))
        eventually(what = "A records the hand-over to B") { a.listener.handedOver.contains(o.id to b.id) }

        // D is the gateway: the server's ACK comes back in the upload response.
        d.router.ingestFromServer(listOf(ack(o.id)))

        eventually(what = "ACK reaches A") { a.listener.acks.contains(o.id) }
        eventually(what = "every node deletes the order") { listOf(a, b, c, d).none { it.has(o.key) } }
        listOf(a, b, c, d).forEach { assertTrue("${it.id} keeps the ACK as a tombstone", it.has("ACK:${o.id}")) }
        assertTrue("A keeps the ACK for its own order as own (never evicted)", a.store.packets["ACK:${o.id}"]!!.isOwn)
        assertEquals("ACK trace runs back from the gateway", listOf(d.id, c.id, b.id, a.id), a.packet("ACK:${o.id}")!!.trace)
    }

    @Test
    fun duplicateCopiesAreDropped() = runBlocking {
        // Diamond: A reaches D through both B and C.
        val a = Node("aaaa0001", "CUSTOMER"); val b = Node("bbbb0002", "RIDER")
        val c = Node("cccc0003", "STORE"); val d = Node("dddd0004", "CUSTOMER")
        net.link(a.id, b.id); net.link(a.id, c.id); net.link(b.id, d.id); net.link(c.id, d.id)
        settle()
        val o = order(a.id)
        a.router.originate(o)
        eventually(what = "order reaches D") { d.has(o.key) }
        settle()
        assertEquals("D stores and reports the order once", 1, d.listener.ordersStored.count { it == o.id })
        assertTrue("D's copy came by one path", d.packet(o.key)!!.trace.size == 3)

        d.router.ingestFromServer(listOf(ack(o.id)))
        eventually(what = "ACK reaches A") { a.listener.acks.contains(o.id) }
        settle()
        assertEquals("A handles the ACK once", 1, a.listener.acks.count { it == o.id })
    }

    @Test
    fun hopLimitStopsForwardingButKeepsThePacket() = runBlocking {
        val (a, b, c, d) = line()
        settle()
        val o = order(a.id, hops = 2)
        a.router.originate(o)
        eventually(what = "C gets it") { c.has(o.key) }
        assertEquals(0, c.packet(o.key)!!.hopsLeft)
        settle()
        assertFalse("C must not forward a packet with hops_left 0", d.has(o.key))
        assertTrue(b.has(o.key))
    }

    @Test
    fun expiredPacketsAreNotForwardedOrAcceptedAndAreSwept() = runBlocking {
        val a = Node("aaaa0001", "CUSTOMER"); val b = Node("bbbb0002", "RIDER")
        val o = order(a.id, ttl = 1_000)
        a.router.originate(o)
        clock.advance(2_000)
        net.link(a.id, b.id)
        settle()
        assertFalse("expired packet is not offered in HELLO exchange", b.has(o.key))

        // A peer that sends an expired packet anyway is ignored.
        net.inject(b.id, a.id, Frame.packet(o.toJson()))
        settle()
        assertFalse(b.has(o.key))

        a.router.sweep()
        assertFalse("expiry timer deletes it", a.has(o.key))
    }

    @Test
    fun forgedAckIsIgnoredAndOrdersSurvive() = runBlocking {
        val (a, b, c, d) = line()
        val o = order(a.id)
        a.listener.own(o.id)
        a.router.originate(o)
        eventually(what = "order reaches D") { d.has(o.key) }

        d.router.ingestFromServer(listOf(ack(o.id, signer = impostor.sk)))            // wrong key
        d.router.ingestFromServer(listOf(ack(o.id, headerOrderId = UUID.randomUUID().toString()))) // signed for another order
        net.inject(b.id, a.id, Frame.packet(ack(o.id, signer = impostor.sk).copy(id = o.id).toJson()))
        settle()

        listOf(a, b, c, d).forEach {
            assertTrue("${it.id} still holds the order", it.has(o.key))
            assertFalse("${it.id} stored no ACK", it.has("ACK:${o.id}"))
        }
        assertTrue(a.listener.acks.isEmpty())
    }

    @Test
    fun forgedAckOrStockSentFirstDoesNotBlockTheGenuineOne() = runBlocking {
        val a = Node("aaaa0001", "CUSTOMER"); val b = Node("bbbb0002", "RIDER")
        net.link(a.id, b.id)
        val o = order(a.id)
        a.listener.own(o.id)
        a.router.originate(o)
        eventually(what = "order reaches B") { b.has(o.key) }

        // A forged ACK with the genuine ACK's key arrives at A first.
        net.inject(a.id, b.id, Frame.packet(ack(o.id, signer = impostor.sk).toJson()))
        settle()
        assertTrue("forged ACK ignored", a.listener.acks.isEmpty() && a.has(o.key))

        b.router.ingestFromServer(listOf(ack(o.id)))
        eventually(what = "genuine ACK still accepted by A") { a.listener.acks.contains(o.id) }
        assertFalse("A deletes the order on the genuine ACK", a.has(o.key))

        // Same for STOCK: a forged snapshot with the genuine packet's id must not shadow it.
        val t = clock.now()
        val genuine = stock(4, t, listOf("itm_milk_500"))
        net.inject(a.id, b.id, Frame.packet(stock(4, t, emptyList(), signer = impostor.sk).toJson()))
        settle()
        assertTrue("forged STOCK ignored", a.listener.stock.isEmpty())

        b.router.ingestFromServer(listOf(genuine))
        eventually(what = "genuine STOCK still accepted by A") { a.listener.stock.any { it.seq == 4 } }
        assertEquals(listOf("itm_milk_500"), a.listener.stock.single { it.seq == 4 }.unavailableItemIds)
    }

    @Test
    fun newerStockReplacesOlder_olderIsIgnored_reissueFloods() = runBlocking {
        val (a, _, _, d) = line()
        settle()
        val t0 = clock.now()
        d.router.ingestFromServer(listOf(stock(2, t0, listOf("itm_bread_brown"))))
        eventually(what = "seq 2 reaches A") { a.listener.stock.any { it.seq == 2 } }

        d.router.ingestFromServer(listOf(stock(1, t0 + 5, emptyList())))  // older seq, later time: still older
        settle()
        assertTrue("older seq ignored everywhere", a.listener.stock.none { it.seq == 1 })

        clock.advance(10 * 60 * 1000L)
        val reissue = stock(2, clock.now(), listOf("itm_bread_brown"))
        d.router.ingestFromServer(listOf(reissue))
        eventually(what = "re-issue reaches A") { a.has(reissue.key) }
        assertEquals("A holds only the newest snapshot for the store", 1, a.store.packets.values.count { it.packet.type == "STOCK" })

        val forged = stock(3, clock.now(), emptyList(), signer = impostor.sk)
        d.router.ingestFromServer(listOf(forged))
        settle()
        assertTrue("forged stock ignored", a.listener.stock.none { it.seq == 3 } && !d.has(forged.key))
    }

    @Test
    fun tamperCorruptsOnlyTheForwardedCopyOnce() = runBlocking {
        val (a, b, _, d) = line()
        settle()
        b.router.tamperNextRelayedOrder = true
        val o = order(a.id)
        a.router.originate(o)
        eventually(what = "order reaches D") { d.has(o.key) }
        assertNotEquals("D got a corrupted payload", o.payload, d.packet(o.key)!!.payload)
        assertEquals("A's own copy is intact", o.payload, a.packet(o.key)!!.payload)
        assertEquals("B's stored copy is intact", o.payload, b.packet(o.key)!!.payload)
        assertFalse("one-shot", b.router.tamperNextRelayedOrder)

        val o2 = order(a.id)
        a.router.originate(o2)
        eventually(what = "second order reaches D") { d.has(o2.key) }
        assertEquals("next order is not tampered", o2.payload, d.packet(o2.key)!!.payload)
    }

    @Test
    fun lateJoinerCatchesUpThroughHello_andOrderDroppedWhenAckHeld() = runBlocking {
        val a = Node("aaaa0001", "CUSTOMER"); val b = Node("bbbb0002", "RIDER"); val c = Node("cccc0003", "STORE")
        val o = order(a.id)
        a.listener.own(o.id)
        a.router.originate(o)                     // nobody around: stays queued
        settle()
        assertTrue(a.listener.handedOver.isEmpty())

        net.link(a.id, b.id)                      // a relay walks by
        eventually(what = "B picks it up") { b.has(o.key) }
        eventually(what = "A records the hand-over") { a.listener.handedOver.contains(o.id to b.id) }

        // C already has the server's answer, then meets B. B learns the ACK; C never stores the order.
        c.router.ingestFromServer(listOf(ack(o.id)))
        net.link(b.id, c.id)
        eventually(what = "ACK reaches A via B") { a.listener.acks.contains(o.id) }
        settle()
        assertFalse("C never stores an order it already has an ACK for", c.has(o.key))
        assertFalse(b.has(o.key))
    }

    @Test
    fun garbageFromPeersIsIgnored() = runBlocking {
        val a = Node("aaaa0001", "CUSTOMER"); val b = Node("bbbb0002", "RIDER")
        net.link(a.id, b.id)
        settle()
        net.inject(b.id, a.id, "not json".toByteArray())
        net.inject(b.id, a.id, """{"t":"PACKET","packet":{"v":2,"type":"ORDER","id":"x","expires_at":9999999999999,"hops_left":8,"trace":[],"payload":""}}""".toByteArray())
        net.inject(b.id, a.id, """{"t":"PACKET","packet":{"v":1,"type":"SPAM","id":"x","expires_at":9999999999999,"hops_left":8,"trace":[],"payload":""}}""".toByteArray())
        net.inject(b.id, a.id, Frame.packet(order(a.id).copy(payload = "A".repeat(Protocol.MAX_PACKET_BYTES)).toJson()))
        settle()
        assertTrue("nothing stored", b.store.packets.isEmpty())
        assertTrue(b.router.stats.value.dropped >= 4)

        val o = order(a.id)
        a.router.originate(o)
        eventually(what = "link still works") { b.has(o.key) }
    }

    @Test
    fun fullStoreEvictsSoonestExpiringButNeverOwn() = runBlocking {
        val store = InMemoryPacketStore()
        val own = order("aaaa0001", ttl = 1)
        store.put(StoredPacket(own, 0, isOwn = true))
        repeat(Protocol.MAX_STORED_PACKETS - 1) { store.put(StoredPacket(order("x", ttl = 60_000L + it), 0, isOwn = false)) }
        val soonest = store.packets.values.filter { !it.isOwn }.minBy { it.packet.expiresAt }.key
        assertTrue(store.put(StoredPacket(order("y"), 0, isOwn = false)))
        assertEquals(Protocol.MAX_STORED_PACKETS, store.packets.size)
        assertNotNull("own packet kept although it expires first", store.packets[own.key])
        assertNull("soonest-expiring relay packet evicted", store.packets[soonest])
    }
}

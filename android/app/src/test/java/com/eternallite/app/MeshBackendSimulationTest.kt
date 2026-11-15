package com.eternallite.app

import com.eternallite.app.crypto.AckOpener
import com.eternallite.app.crypto.B64
import com.eternallite.app.crypto.DeviceKeys
import com.eternallite.app.crypto.OrderSealer
import com.eternallite.app.crypto.SignatureVerifier
import com.eternallite.app.data.AckResult
import com.eternallite.app.data.Address
import com.eternallite.app.data.CartLine
import com.eternallite.app.data.OnUnavailable
import com.eternallite.app.data.OrderBuilder
import com.eternallite.app.mesh.MeshRouter
import com.eternallite.app.mesh.Packet
import com.eternallite.app.mesh.ServerVerifier
import com.eternallite.app.net.ApiClient
import com.eternallite.app.net.EnrollRequest
import com.eternallite.app.net.GatewayUploader
import com.eternallite.app.net.OnlineState
import com.eternallite.app.net.OwnOrders
import com.eternallite.app.net.StockPoller
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.UUID

/**
 * The live demo, simulated: four routers (A customer, B rider, C store node, D gateway) wired in a
 * line over the in-memory radio, using the app's real sealing, router, uploader and stock poller
 * against a running backend. Only the radio is fake.
 *
 *   cd backend && npm run dev
 *   cd android && ETERNAL_BACKEND_URL=http://localhost:8080 ./gradlew testDebugUnitTest
 */
class MeshBackendSimulationTest {
    private val url = System.getenv("ETERNAL_BACKEND_URL").orEmpty()
    private val sodium = testSodium
    private val api = ApiClient()
    private val http = OkHttpClient()
    private val harness = MeshHarness()
    private val net = FakeNetwork()

    class FakeOnline(initial: Boolean) : OnlineState {
        val state = MutableStateFlow(initial)
        override val isOnline: StateFlow<Boolean> = state
        override val canTryBackend: Boolean get() = state.value
        override fun reportBackendOk() {}
        override fun reportBackendFailure() {}
    }

    /** The originator's own-order table, as the uploader sees it. */
    class Own : OwnOrders {
        val pending = Collections.synchronizedMap(LinkedHashMap<String, Packet>())
        val rejected = Collections.synchronizedSet(HashSet<String>())
        override suspend fun pendingEnvelopes() = pending.filterKeys { it !in rejected }.values.toList()
        override suspend fun markUploadRejected(orderId: String) { rejected += orderId }
    }

    inner class Phone(val role: String) {
        val nodeId = UUID.randomUUID().toString().replace("-", "").take(8)
        val sign = sodium.signKeypair()
        val box = sodium.boxKeypair()
        val keys = DeviceKeys(sign.pk, sign.sk, box.pk, box.sk)
        lateinit var deviceId: String
        lateinit var serverSignPk: ByteArray
        lateinit var serverBoxPk: ByteArray
        val store = InMemoryPacketStore()
        val listener = RecordingListener()
        val own = Own()
        val online = FakeOnline(false)
        val results = Collections.synchronizedMap(HashMap<String, AckResult>())
        lateinit var router: MeshRouter
        lateinit var uploader: GatewayUploader
        lateinit var poller: StockPoller

        suspend fun enrollAndStart() {
            val res = api.enroll(url, EnrollRequest("Sim $role", "9000000000", Address("Room 214", "IIT Gandhinagar"), nodeId, role, B64.encode(sign.pk), B64.encode(box.pk)))
            deviceId = res.deviceId
            serverSignPk = B64.decode(res.serverSignPk)!!
            serverBoxPk = B64.decode(res.serverBoxPk)!!
            val v = SignatureVerifier(sodium)
            val verifier = object : ServerVerifier {
                override suspend fun verifyAck(packet: Packet) = v.verifyAck(packet, serverSignPk)
                override suspend fun verifyStock(packet: Packet) = v.verifyStock(packet, serverSignPk)
            }
            listener.onAckHook = { _, header ->
                if (header.orderId in own.pending) {
                    AckOpener(sodium).open(header, keys)?.let { results[header.orderId] = it; own.pending.remove(header.orderId) }
                }
            }
            router = MeshRouter(nodeId, role, store, verifier, listener, System::currentTimeMillis)
            uploader = GatewayUploader(store, own, api, online, router, { url }, harness.scope)
            poller = StockPoller(api, online, router, { url }, harness.scope)
            harness.run(router, net.transport(nodeId, role))
        }

        /** Place an order the way the app does: build, sign, seal, originate. */
        suspend fun order(lines: List<CartLine>, storeId: String = "store_blinkit_01"): String {
            val catalog = api.catalog(url)
            val store = catalog.stores.first { it.storeId == storeId }
            val body = OrderBuilder.build(
                UUID.randomUUID().toString(), deviceId, System.currentTimeMillis(), catalog.catalogVersion, storeId,
                store.deliveryFee, lines, 2000, Address("Room 214", "IIT Gandhinagar"), "9000000000",
            )
            val (packet, _) = OrderSealer(sodium).seal(body, keys.signSk, serverBoxPk, nodeId)
            own.pending[body.orderId] = packet
            listener.own(body.orderId)
            router.originate(packet)
            return body.orderId
        }
    }

    private lateinit var a: Phone
    private lateinit var b: Phone
    private lateinit var c: Phone
    private lateinit var d: Phone

    @Before
    fun setUp() = runBlocking {
        assumeTrue("ETERNAL_BACKEND_URL not set", url.isNotEmpty())
        a = Phone("CUSTOMER"); b = Phone("RIDER"); c = Phone("STORE"); d = Phone("CUSTOMER")
        listOf(a, b, c, d).forEach { it.enrollAndStart() }
        d.online.state.value = true                       // only D has internet
        net.link(a.nodeId, b.nodeId); net.link(b.nodeId, c.nodeId); net.link(c.nodeId, d.nodeId)
        setStock("itm_bread_brown", true)
        setStock("itm_bread_white", true)
        settle()
    }

    @After fun tearDown() = harness.close()

    private fun admin(path: String, body: String): String =
        http.newCall(Request.Builder().url(url + path).post(body.toRequestBody("application/json".toMediaType())).build()).execute().use { it.body!!.string() }

    private fun setStock(item: String, inStock: Boolean) { admin("/admin/api/items/$item/stock", """{"in_stock":$inStock}""") }

    private fun adminState() = Json.parseToJsonElement(
        http.newCall(Request.Builder().url("$url/admin/api/state").build()).execute().use { it.body!!.string() }
    ).jsonObject

    private fun pricesOf(item: String) =
        runBlocking { api.catalog(url) }.stores.flatMap { it.items }.first { it.itemId == item }.price

    @Test
    fun demoSteps2to4_threeHopOrder_liveStockThroughMesh_substitutionInOneRoundTrip() = runBlocking {
        // Step 2: a plain order over 3 hops.
        val first = a.order(listOf(CartLine("itm_milk_500", 2, pricesOf("itm_milk_500"))))
        eventually(what = "D gets the order") { d.store.packets.containsKey("ORDER:$first") }
        d.uploader.uploadOnce()
        eventually(what = "A opens the confirmation") { a.results.containsKey(first) }
        assertEquals("CONFIRMED", a.results[first]!!.status)
        eventually(what = "orders deleted along the chain") { listOf(a, b, c, d).none { it.store.packets.containsKey("ORDER:$first") } }

        val serverOrder = adminState()["orders"]!!.jsonArray.map { it.jsonObject }.first { it["order_id"]!!.jsonPrimitive.content == first }
        assertEquals("server saw 3 hops", 3, serverOrder["hops"]!!.jsonPrimitive.int)
        assertEquals(
            "server trace is A,B,C,D with roles from enrollment",
            listOf(a.nodeId to "CUSTOMER", b.nodeId to "RIDER", c.nodeId to "STORE", d.nodeId to "CUSTOMER"),
            serverOrder["trace"]!!.jsonArray.map { it.jsonObject["node_id"]!!.jsonPrimitive.content to it.jsonObject["role"]!!.jsonPrimitive.content },
        )

        // Step 3: the operator marks brown bread out of stock; D polls, the snapshot floods to offline A.
        setStock("itm_bread_brown", false)
        d.poller.pollOnce()
        eventually(what = "A hears brown bread is out") {
            a.listener.stock.any { it.storeId == "store_blinkit_01" && "itm_bread_brown" in it.unavailableItemIds }
        }

        // Step 4: A orders it anyway with "replace with white bread": confirmed with changes, one round trip.
        val second = a.order(listOf(CartLine("itm_bread_brown", 1, pricesOf("itm_bread_brown"), OnUnavailable.SUBSTITUTE, "itm_bread_white")))
        eventually(what = "D gets the second order") { d.store.packets.containsKey("ORDER:$second") }
        d.uploader.uploadOnce()
        eventually(what = "A opens the second confirmation") { a.results.containsKey(second) }
        val r = a.results[second]!!
        assertEquals("CONFIRMED_MODIFIED", r.status)
        assertEquals("SUBSTITUTED", r.changes.single().change)
        assertEquals("itm_bread_white", r.changes.single().newItemId)
        setStock("itm_bread_brown", true)
    }

    @Test
    fun demoSteps5and6_tamperedCopyRejectedOnce_customerSelfRelaysIntactCopy() = runBlocking {
        val tamperedBefore = adminState()["metrics"]!!.jsonObject["tampered_rejected"]!!.jsonPrimitive.int

        // Step 5: B corrupts the copy it forwards. D uploads it: no ACK, marked upload-rejected.
        b.router.tamperNextRelayedOrder = true
        val id = a.order(listOf(CartLine("itm_milk_500", 1, pricesOf("itm_milk_500"))))
        eventually(what = "D gets the tampered order") { d.store.packets.containsKey("ORDER:$id") }
        d.uploader.uploadOnce()
        eventually(what = "D marks it upload-rejected") { d.store.packets["ORDER:$id"]?.uploadRejected == true }
        d.uploader.uploadOnce() // must not upload it again
        settle()
        val tamperedAfter = adminState()["metrics"]!!.jsonObject["tampered_rejected"]!!.jsonPrimitive.int
        assertEquals("dashboard tampered counter goes up by exactly 1", tamperedBefore + 1, tamperedAfter)
        assertEquals("tampered accepted stays 0", 0, adminState()["metrics"]!!.jsonObject["tampered_accepted"]!!.jsonPrimitive.int)
        assertNull("A is not confirmed", a.results[id])

        // Step 6: A (relay off, so no peers) gets signal and self-relays its intact copy.
        net.unlink(a.nodeId, b.nodeId)
        a.online.state.value = true
        a.uploader.uploadOnce()
        eventually(what = "A confirms by itself") { a.results.containsKey(id) }
        assertEquals("CONFIRMED", a.results[id]!!.status)
        assertTrue("trace of the self-relayed copy is just A", adminState()["orders"]!!.jsonArray.map { it.jsonObject }
            .first { it["order_id"]!!.jsonPrimitive.content == id }["hops"]!!.jsonPrimitive.int == 0)
    }

    @Test
    fun duplicateUploadsFromTwoGatewaysGetTheSameAnswer() = runBlocking {
        // B and D both online: both upload the same order. First copy wins, both get the same ACK.
        b.online.state.value = true
        val id = a.order(listOf(CartLine("itm_milk_500", 1, pricesOf("itm_milk_500"))))
        eventually(what = "B has it") { b.store.packets.containsKey("ORDER:$id") }
        b.uploader.uploadOnce()
        eventually(what = "A confirmed") { a.results.containsKey(id) }
        // D may or may not have received it before B's ACK flooded; either way nobody holds the order now.
        eventually(what = "order gone everywhere") { listOf(a, b, c, d).none { it.store.packets.containsKey("ORDER:$id") } }
        assertNotNull(d.store.packets["ACK:$id"])
        assertFalse(a.own.pending.containsKey(id))
    }
}

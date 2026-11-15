package com.eternallite.app

import android.app.Application
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import com.eternallite.app.crypto.AckOpener
import com.eternallite.app.data.AckHeader
import com.eternallite.app.data.RoomPacketStore
import com.eternallite.app.data.StockSnapshot
import com.eternallite.app.mesh.MeshListener
import com.eternallite.app.mesh.MeshRouter
import com.eternallite.app.mesh.Packet
import com.eternallite.app.mesh.ServerVerifier
import com.eternallite.app.net.DebugLine
import com.eternallite.app.net.DebugReport
import com.eternallite.app.net.StockPoller
import kotlinx.coroutines.flow.MutableStateFlow
import com.eternallite.app.crypto.B64
import com.eternallite.app.crypto.DeviceKeyStore
import com.eternallite.app.crypto.LazySodiumOps
import com.eternallite.app.crypto.OrderSealer
import com.eternallite.app.crypto.SignatureVerifier
import com.eternallite.app.crypto.Sodium
import com.eternallite.app.data.Address
import com.eternallite.app.data.AppDatabase
import com.eternallite.app.data.CartRepository
import com.eternallite.app.data.CatalogRepository
import com.eternallite.app.data.OrderRepository
import com.eternallite.app.data.Settings
import com.eternallite.app.mesh.Protocol
import com.eternallite.app.net.ApiClient
import com.eternallite.app.net.ConnectivityMonitor
import com.eternallite.app.net.EnrollRequest
import com.eternallite.app.net.GatewayUploader
import com.eternallite.app.net.NetworkException
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.security.SecureRandom

class EternalLiteApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.start()
    }
}

/** Manual dependency wiring. One instance for the whole process. */
class AppContainer(context: Context) {
    val clock: () -> Long = { System.currentTimeMillis() }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val sodium: Sodium by lazy { LazySodiumOps(LazySodiumAndroid(SodiumAndroid())) }
    private val db = AppDatabase.open(context)
    private val api = ApiClient()

    val settings = Settings(db.settingDao())
    private val keyStore = DeviceKeyStore(settings, sodium)
    val catalog = CatalogRepository(db, api, settings, clock)
    val cart = CartRepository(db)
    val orders = OrderRepository(db, settings, keyStore, OrderSealer(sodium), clock)
    val connectivity = ConnectivityMonitor(context, settings.forceOffline, scope)
    val packets = RoomPacketStore(db)
    val packetList = db.packetDao().allFlow()

    /** 8 random hex characters, generated once per install, before anything else needs it. */
    val nodeId: String = runBlocking {
        settings.get(Settings.NODE_ID) ?: newNodeId().also { settings.set(Settings.NODE_ID, it) }
    }

    private val verifier = SignatureVerifier(sodium)
    private val opener = AckOpener(sodium)

    private val serverVerifier: ServerVerifier = object : ServerVerifier {
        override suspend fun verifyAck(packet: Packet): AckHeader? = serverSignPk()?.let { verifier.verifyAck(packet, it) }
        override suspend fun verifyStock(packet: Packet): StockSnapshot? = serverSignPk()?.let { verifier.verifyStock(packet, it) }
    }

    private val listener: MeshListener = object : MeshListener {
        override suspend fun onOrderStored(packet: Packet) {
            uploader.kick()
        }
        override suspend fun onAck(packet: Packet, header: AckHeader) {
            if (orders.isOwn(header.orderId)) {
                orders.applyAck(header, opener)
                notifier?.invoke(header.orderId)
            }
        }
        override suspend fun onStock(snapshot: StockSnapshot) {
            catalog.applyStock(snapshot)
        }
        override suspend fun onOwnOrderHandedOver(orderId: String, peerNodeId: String) {
            orders.markHandedTo(orderId, peerNodeId)
        }
        override suspend fun isOwnOrder(orderId: String): Boolean = orders.isOwn(orderId)
    }

    val router: MeshRouter = MeshRouter(nodeId, "CUSTOMER", packets, serverVerifier, listener, clock)
    private val serverUrl: suspend () -> String? = { settings.get(Settings.SERVER_URL) }
    val uploader: GatewayUploader = GatewayUploader(packets, orders, api, connectivity, router, serverUrl, scope)
    private val poller = StockPoller(api, connectivity, router, serverUrl, scope)

    /** What the Nearby link is doing, in words, for the Relay screen and the notification. */
    val transportStatus = MutableStateFlow("Relay not started")

    private val appContext = context.applicationContext

    /** Battery percentage when the relay last started, for the rough battery figure (docs/06, M8). */
    @Volatile var relayStartBattery: Int? = null
        private set
    @Volatile var relayStartedAt: Long? = null
        private set

    fun batteryPercent(): Int? = runCatching {
        (appContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
    }.getOrNull()

    fun relayStarted() {
        relayStartBattery = batteryPercent()
        relayStartedAt = clock()
    }

    /** Set by MeshService: shows a notification when one of our orders is answered. */
    @Volatile var notifier: ((orderId: String) -> Unit)? = null

    private var started = false

    fun start() {
        if (started) return
        started = true
        uploader.start()
        poller.start()

        // Keep the router's role label (sent in HELLO) in step with the settings.
        scope.launch { settings.flow(Settings.ROLE).collect { router.role = it ?: "CUSTOMER" } }

        // Refresh the full catalog whenever the node becomes online.
        scope.launch {
            connectivity.isOnline.collect { online ->
                if (online && settings.get(Settings.DEVICE_ID) != null) {
                    try {
                        catalog.refresh()
                    } catch (e: NetworkException) {
                        connectivity.reportBackendFailure()
                    } catch (e: Exception) {
                        // Wrong URL or a server error: keep the cached menu.
                    }
                }
            }
        }

        // Diagnostics: while online, send the mesh event log to the backend (read on the laptop).
        scope.launch {
            var sentUpTo = 0L
            while (true) {
                delay(DEBUG_REPORT_MS)
                // Sent whenever the phone really has internet, even with debug force-offline on.
                if (!connectivity.systemHasInternet) continue
                val url = settings.get(Settings.SERVER_URL) ?: continue
                val lines = router.log.value.filter { it.at > sentUpTo }.sortedBy { it.at }
                val stats = router.stats.value
                val report = DebugReport(
                    nodeId = nodeId,
                    deviceId = settings.get(Settings.DEVICE_ID),
                    role = router.role,
                    battery = batteryPercent(),
                    status = transportStatus.value,
                    peers = router.connectedPeers.value.map { "${it.nodeId} (${it.role})" },
                    packets = runCatching { packets.all().size }.getOrDefault(-1),
                    stats = mapOf("received" to stats.received, "forwarded" to stats.forwarded, "dropped" to stats.dropped, "uploaded" to stats.uploaded),
                    lines = lines.map { DebugLine(it.at, it.text) },
                    model = "${Build.MANUFACTURER} ${Build.MODEL}",
                    androidSdk = Build.VERSION.SDK_INT,
                )
                runCatching { api.debugReport(url, report) }.onSuccess { lines.lastOrNull()?.let { sentUpTo = it.at } }
            }
        }

        // Expiry timer, plus a safety-net upload round.
        scope.launch {
            while (true) {
                delay(Protocol.EXPIRY_SWEEP_MS)
                runCatching { router.sweep() }
                runCatching { orders.expirySweep() }
                uploader.kick()
            }
        }
    }

    /** The single path for placing an order: seal and store, hand to the mesh, upload if online. */
    suspend fun placeOrder(tolerancePaise: Int): String {
        val placed = orders.placeOrder(tolerancePaise)
        router.originate(placed.packet)
        uploader.kick()
        return placed.orderId
    }

    private suspend fun serverSignPk(): ByteArray? = settings.get(Settings.SERVER_SIGN_PK)?.let(B64::decode)

    /**
     * First-time setup. Needs internet once: generates keys and node_id, enrolls, downloads the catalog.
     * Throws NetworkException when the server cannot be reached.
     */
    suspend fun enroll(serverUrl: String, name: String, phone: String, address: Address, role: String) {
        val url = serverUrl.trim().trimEnd('/')
        val keys = keyStore.getOrCreate()
        val response = api.enroll(
            url,
            EnrollRequest(name.trim(), phone.trim(), address, nodeId, role, B64.encode(keys.signPk), B64.encode(keys.boxPk)),
        )
        settings.set(Settings.SERVER_URL, url)
        settings.set(Settings.DEVICE_ID, response.deviceId)
        settings.set(Settings.SERVER_SIGN_PK, response.serverSignPk)
        settings.set(Settings.SERVER_BOX_PK, response.serverBoxPk)
        settings.set(Settings.NAME, name.trim())
        settings.set(Settings.PHONE, phone.trim())
        settings.set(Settings.ROLE, role)
        settings.set(Settings.ADDRESS_JSON, Protocol.json.encodeToString(Address.serializer(), address))
        catalog.refresh()
        connectivity.reportBackendOk()
        settings.set(Settings.ENROLLED, "1")
    }

    suspend fun isEnrolled(): Boolean = settings.enrolled.first()

    private companion object {
        const val DEBUG_REPORT_MS = 15_000L
    }

    /** 8 random lowercase hex characters, generated once per install. */
    private fun newNodeId(): String {
        val bytes = ByteArray(4)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

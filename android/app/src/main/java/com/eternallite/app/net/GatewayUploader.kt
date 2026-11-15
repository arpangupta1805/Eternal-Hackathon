package com.eternallite.app.net

import com.eternallite.app.mesh.MeshRouter
import com.eternallite.app.mesh.Packet
import com.eternallite.app.mesh.PacketStore
import com.eternallite.app.mesh.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** "Online" as defined in docs/03-protocol.md. ConnectivityMonitor on the phone, a fake in tests. */
interface OnlineState {
    val isOnline: StateFlow<Boolean>

    /** The system has validated internet and force-offline is off (the backend may still be failing). */
    val canTryBackend: Boolean
    fun reportBackendOk()
    fun reportBackendFailure()
}

/** The user's own orders as the uploader needs them. */
interface OwnOrders {
    /** Sealed envelopes of own orders still waiting for an ACK, including UNCONFIRMED ones. */
    suspend fun pendingEnvelopes(): List<Packet>
    suspend fun markUploadRejected(orderId: String)
}

/**
 * Gateway behaviour: whenever this node is online it uploads every ORDER it holds,
 * plus the user's own orders that still have no answer. The self-relay queue is this same code.
 * Server responses go through the router, so the ACKs flood back into the mesh.
 */
class GatewayUploader(
    private val store: PacketStore,
    private val ownOrders: OwnOrders,
    private val api: ApiClient,
    private val online: OnlineState,
    private val router: MeshRouter,
    private val serverUrl: suspend () -> String?,
    private val scope: CoroutineScope,
) {
    private val trigger = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        // Upload the moment the node becomes online. Do not wait for a timer.
        scope.launch { online.isOnline.collect { if (it) kick() } }
        scope.launch {
            for (unused in trigger) {
                try {
                    uploadOnce()
                } catch (e: Exception) {
                    // Never let one bad round stop the uploader.
                }
            }
        }
    }

    /** Ask for an upload round now. Safe to call from anywhere, any number of times. */
    fun kick() {
        trigger.trySend(Unit)
    }

    /** One upload round. Public for tests. */
    suspend fun uploadOnce() {
        if (!online.isOnline.value) return
        val url = serverUrl() ?: return

        val byId = LinkedHashMap<String, Packet>()
        for (s in store.all()) {
            if (s.packet.type == Protocol.TYPE_ORDER && !s.uploadRejected) byId[s.packet.id] = s.packet
        }
        // Own orders are kept outside the packet store too, so they can be re-sent after the packet expired.
        for (p in ownOrders.pendingEnvelopes()) byId.getOrPut(p.id) { p }
        if (byId.isEmpty()) return

        val response = try {
            api.uploadPackets(url, router.nodeId, byId.values.toList()).also { online.reportBackendOk() }
        } catch (e: NetworkException) {
            online.reportBackendFailure() // the stock poll brings the node back online
            return
        } catch (e: HttpException) {
            return // the server answered but not with 200: nothing is marked, retried next round
        }

        val answered = response.filter { it.type == Protocol.TYPE_ACK }.map { it.id }.toSet()
        router.ingestFromServer(response)
        router.noteUploaded(byId.size)

        // HTTP 200 with no ACK for an order means the server dropped it. Never upload that copy again.
        for (id in byId.keys) {
            if (id in answered) continue
            store.markUploadRejected(MeshRouter.orderKey(id))
            ownOrders.markUploadRejected(id)
        }
    }
}

/**
 * Polls GET /v1/mesh/stock every STOCK_POLL_MS whenever the system has internet and force-offline
 * is off, even if the last backend call failed. That makes it the retry probe too: its first success
 * marks the node online again (docs/03-protocol.md, "Retry probe").
 */
class StockPoller(
    private val api: ApiClient,
    private val online: OnlineState,
    private val router: MeshRouter,
    private val serverUrl: suspend () -> String?,
    private val scope: CoroutineScope,
) {
    fun start() {
        scope.launch {
            while (isActive) {
                pollOnce()
                delay(Protocol.STOCK_POLL_MS)
            }
        }
    }

    suspend fun pollOnce() {
        if (!online.canTryBackend) return
        val url = serverUrl() ?: return
        try {
            val packets = api.stock(url)
            online.reportBackendOk()
            router.ingestFromServer(packets)
        } catch (e: NetworkException) {
            online.reportBackendFailure()
        } catch (e: Exception) {
            // Wrong URL or a server error: try again next round.
        }
    }
}

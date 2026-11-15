package com.eternallite.app.mesh

import kotlinx.coroutines.flow.Flow

/**
 * The only thing MeshRouter knows about radios (docs/05-android-app.md, "Key design rule").
 * NearbyTransport implements it on phones; tests use an in-memory fake. A future BLE GATT
 * transport for ESP32 nodes would be one more implementation.
 */
interface MeshTransport {
    val events: Flow<TransportEvent>
    suspend fun start()
    suspend fun stop()

    /** Sends one frame. Returns false if the peer is gone or the send failed. */
    suspend fun send(peerId: String, bytes: ByteArray): Boolean
}

sealed interface TransportEvent {
    /** A link is up. [peerId] is the transport's handle; [nodeId] and [role] come from the endpoint name. */
    data class PeerConnected(val peerId: String, val nodeId: String, val role: String) : TransportEvent
    data class PeerDisconnected(val peerId: String) : TransportEvent
    class FrameReceived(val peerId: String, val bytes: ByteArray) : TransportEvent
}

package com.eternallite.app.mesh

/** One packet this node carries. */
data class StoredPacket(
    val packet: Packet,
    val receivedAt: Long,
    /** The node's own order, or the ACK for one. Never evicted. */
    val isOwn: Boolean,
    /** Uploaded once with HTTP 200 but no ACK came back: never upload this copy again. */
    val uploadRejected: Boolean = false,
) {
    val key: String get() = packet.key
}

/**
 * The packet store and seen set (docs/03-protocol.md, routing rules and storage limit).
 * Room on the phone, in memory in tests. Must be safe to call from any coroutine.
 */
interface PacketStore {
    suspend fun get(key: String): StoredPacket?
    suspend fun all(): List<StoredPacket>

    /**
     * Inserts or replaces. When the store is full, evicts the packet that expires soonest,
     * never an own packet. Returns false if nothing could be evicted to make room.
     */
    suspend fun put(packet: StoredPacket): Boolean
    suspend fun delete(key: String)
    suspend fun markUploadRejected(key: String)
    suspend fun deleteExpired(now: Long): Int

    suspend fun isSeen(key: String): Boolean
    suspend fun markSeen(key: String, now: Long)
    suspend fun purgeSeen(olderThan: Long)
}

/** Shared eviction rule so both implementations behave the same. */
object Eviction {
    /** The key to evict to make room, or null if every packet is own. */
    fun victim(packets: Collection<StoredPacket>): String? =
        packets.filter { !it.isOwn }.minByOrNull { it.packet.expiresAt }?.key
}

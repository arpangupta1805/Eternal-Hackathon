package com.eternallite.app.data

import androidx.room.withTransaction
import com.eternallite.app.mesh.Packet
import com.eternallite.app.mesh.PacketStore
import com.eternallite.app.mesh.Protocol
import com.eternallite.app.mesh.StoredPacket

/** PacketStore on Room: the `packets` and `seen_keys` tables. */
class RoomPacketStore(private val db: AppDatabase) : PacketStore {
    private val packets = db.packetDao()
    private val seen = db.seenDao()

    override suspend fun get(key: String): StoredPacket? = packets.get(key)?.toStored()

    override suspend fun all(): List<StoredPacket> = packets.all().mapNotNull { it.toStored() }

    override suspend fun put(packet: StoredPacket): Boolean = db.withTransaction {
        if (packets.get(packet.key) == null && packets.countNow() >= Protocol.MAX_STORED_PACKETS) {
            val victim = packets.evictionVictim() ?: return@withTransaction false
            packets.delete(victim)
        }
        val p = packet.packet
        packets.upsert(
            PacketEntity(
                key = p.key, type = p.type, id = p.id, envelopeJson = p.toJson(), expiresAt = p.expiresAt,
                hopsLeft = p.hopsLeft, receivedAt = packet.receivedAt, isOwn = packet.isOwn, uploadRejected = packet.uploadRejected,
            )
        )
        true
    }

    override suspend fun delete(key: String) = packets.delete(key)
    override suspend fun markUploadRejected(key: String) = packets.markUploadRejected(key)
    override suspend fun deleteExpired(now: Long): Int = packets.deleteExpired(now)

    override suspend fun isSeen(key: String): Boolean = seen.count(key) > 0
    override suspend fun markSeen(key: String, now: Long) = seen.insert(SeenKeyEntity(key, now))
    override suspend fun purgeSeen(olderThan: Long) = seen.purge(olderThan)

    private fun PacketEntity.toStored(): StoredPacket? =
        runCatching { StoredPacket(Packet.fromJson(envelopeJson), receivedAt, isOwn, uploadRejected) }.getOrNull()
}

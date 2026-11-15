package com.eternallite.app.mesh

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Link frames exchanged between two connected nodes (docs/03-protocol.md, "Mesh link protocol"). */
sealed interface Frame {
    data class Hello(val nodeId: String, val role: String, val have: List<String>) : Frame

    /** [packetJson] is the envelope exactly as received, so its size can be checked before parsing. */
    class PacketFrame(val packetJson: String) : Frame

    companion object {
        fun hello(nodeId: String, role: String, have: List<String>): ByteArray =
            buildJsonObject {
                put("t", "HELLO")
                put("node_id", nodeId)
                put("role", role)
                putJsonArray("have") { have.forEach { add(JsonPrimitive(it)) } }
            }.toString().toByteArray(Charsets.UTF_8)

        /** `{"t":"PACKET","packet":<envelope>}` with the envelope text embedded unchanged. */
        fun packet(envelopeJson: String): ByteArray =
            "{\"t\":\"PACKET\",\"packet\":$envelopeJson}".toByteArray(Charsets.UTF_8)

        /** Returns null for anything that is not a well-formed frame. */
        fun parse(bytes: ByteArray): Frame? {
            val obj = try {
                Protocol.json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
            } catch (e: Exception) {
                null
            } ?: return null
            return try {
                parseObject(obj)
            } catch (e: Exception) {
                null
            }
        }

        private fun parseObject(obj: JsonObject): Frame? {
            return when (obj["t"]?.jsonPrimitive?.contentOrNull) {
                "HELLO" -> Hello(
                    nodeId = obj.str("node_id") ?: return null,
                    role = obj.str("role") ?: "",
                    have = obj["have"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                )
                "PACKET" -> (obj["packet"] as? JsonObject)?.let { PacketFrame(it.toString()) }
                else -> null
            }
        }

        private fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
    }
}

package com.briannadoubt.scope.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class RelationType(val label: String, val directional: Boolean) {
    @SerialName("blocks") Blocks("Blocks", true),
    @SerialName("blocked_by") BlockedBy("Blocks", true),
    @SerialName("relates_to") RelatesTo("Relates to", false),
    @SerialName("duplicates") Duplicates("Duplicates", true),
    @SerialName("duplicate_of") DuplicateOf("Duplicates", true),
}

/** The other ticket, and how this one relates to it. The type is null if this app doesn't know it. */
@Serializable
data class TicketRelation(
    val type: RelationType? = null,
    @SerialName("to_ticket_id") val toTicketId: String,
)

data class RelationEdge(val from: String, val to: String, val type: RelationType) {
    companion object {
        /**
         * The hub stores every relation from both ends. Keep the forward half of a
         * directional link, and one of the two `relates_to` halves, so each link is
         * drawn once.
         */
        fun dedupe(relationsByTicket: Map<String, List<TicketRelation>>): List<RelationEdge> {
            val edges = LinkedHashMap<String, RelationEdge>()
            for ((from, relations) in relationsByTicket) for (relation in relations) {
                val to = relation.toTicketId
                val type = relation.type
                if (from == to || type == null) continue
                if (type == RelationType.BlockedBy || type == RelationType.DuplicateOf) continue
                val ends = if (type.directional) listOf(from, to) else listOf(from, to).sorted()
                edges.putIfAbsent("$type $ends", RelationEdge(from, to, type))
            }
            return edges.values.toList()
        }
    }
}

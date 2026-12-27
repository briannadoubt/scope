@file:UseSerializers(InstantSerializer::class)

package com.briannadoubt.scope.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import java.time.Instant

@Serializable
enum class TicketPriority(val label: String) {
    @SerialName("low") Low("Low"),
    @SerialName("medium") Medium("Medium"),
    @SerialName("high") High("High"),
    @SerialName("urgent") Urgent("Urgent"),
}

@Serializable
enum class TicketType(val label: String) {
    @SerialName("story") Story("Story"),
    @SerialName("bug") Bug("Bug"),
    @SerialName("epic") Epic("Epic"),
}

/** A status is the id of one of the workspace's own columns, so it is not an enum. */
fun statusName(id: String): String = when (id) {
    "todo" -> "To Do"
    else -> id.split('_').filter { it.isNotEmpty() }
        .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }
}

@Serializable
data class Ticket(
    val id: String,
    val title: String,
    val type: TicketType = TicketType.Story,
    val status: String,
    val priority: TicketPriority = TicketPriority.Medium,
    val description: String? = null,
    @SerialName("parent_id") val parentId: String? = null,
    val assignee: String? = null,
    val labels: List<String> = emptyList(),
    val number: Int? = null,
    /** Order within a column. Null until the ticket is first reordered. */
    val rank: Double? = null,
    /** The number it was made with, if another ticket had that number first. */
    @SerialName("former_id") val formerId: String? = null,
    @SerialName("created_at") val createdAt: Instant,
    @SerialName("updated_at") val updatedAt: Instant,
) {
    /** The hub orders a column by `COALESCE(rank, number)`. */
    val sortKey: Double get() = rank ?: (number ?: 0).toDouble()
}

@Serializable
data class BoardColumn(
    val id: String,
    val label: String,
    val color: String = "",
    val kind: String = "open",
    val order: Double = 0.0,
) {
    companion object {
        val defaults = listOf(
            BoardColumn("backlog", "Backlog", "#64748b", "open", 10.0),
            BoardColumn("todo", "Todo", "#2563eb", "open", 20.0),
            BoardColumn("in_progress", "In Progress", "#7c3aed", "open", 30.0),
            BoardColumn("in_review", "In Review", "#ca8a04", "open", 40.0),
            BoardColumn("done", "Done", "#16a34a", "done", 50.0),
        )
    }
}

@Serializable
data class BoardResponse(
    val columns: List<BoardColumn> = emptyList(),
    val buckets: Map<String, List<Ticket>> = emptyMap(),
) {
    val visibleColumns: List<BoardColumn>
        get() = columns.ifEmpty { BoardColumn.defaults }.sortedWith(compareBy({ it.order }, { it.id }))

    val allTickets: List<Ticket> get() = buckets.values.flatten()
}

fun List<Ticket>.inColumn(status: String): List<Ticket> =
    filter { it.status == status }.sortedWith(compareBy({ it.sortKey }, { it.number ?: 0 }))

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class CreateTicket(
    val title: String,
    @EncodeDefault val type: TicketType = TicketType.Story,
    @EncodeDefault val status: String = "backlog",
    @EncodeDefault val priority: TicketPriority = TicketPriority.Medium,
    val description: String? = null,
    @SerialName("parent_id") val parentId: String? = null,
)

/**
 * Only the fields that are set are sent. There is no `type`: the hub doesn't let
 * a ticket change type.
 */
@Serializable
data class TicketUpdate(
    val title: String? = null,
    val status: String? = null,
    val priority: TicketPriority? = null,
    val description: String? = null,
    val assignee: String? = null,
    @SerialName("parent_id") val parentId: String? = null,
)

@Serializable
data class HistoryEntry(
    val id: Long,
    @SerialName("ticket_id") val ticketId: String,
    @SerialName("ticket_title") val ticketTitle: String? = null,
    val field: String,
    @SerialName("old_value") val oldValue: String? = null,
    @SerialName("new_value") val newValue: String? = null,
    @SerialName("changed_by") val changedBy: String? = null,
    @SerialName("changed_at") val changedAt: Instant,
)

@Serializable
data class HistoryResponse(val entries: List<HistoryEntry> = emptyList())

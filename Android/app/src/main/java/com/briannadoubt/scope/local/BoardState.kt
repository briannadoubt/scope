package com.briannadoubt.scope.local

import com.briannadoubt.scope.model.BoardColumn
import com.briannadoubt.scope.model.HistoryEntry
import com.briannadoubt.scope.model.RelationType
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.model.TicketPriority
import com.briannadoubt.scope.model.TicketType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.Normalizer
import java.time.Instant

/**
 * A board worked out from its changes, by the same rules as `src/replay.js` in the
 * command line. `test/convergence` holds the boards both have to build.
 */
class BoardState(events: List<BoardEvent>) {
    data class Comment(val author: String?, val body: String, val createdAt: String)

    data class Relation(val from: String, val type: RelationType, val to: String)

    val key: String
    val name: String
    val description: String
    val overview: String
    val columns: List<BoardColumn>

    /** By number. */
    val tickets: List<Ticket>
    val comments: Map<String, List<Comment>>
    val relations: Set<Relation>

    /** Newest first. */
    val history: List<HistoryEntry>
    val nextNumber: Int

    /** The ids tickets have in the board's changes, which stay the same when a ticket is given a new number. */
    val permanentIds: Map<String, String>
    private val claims: Map<String, List<Claim>>

    init {
        val replay = Replay(events.committed().inBoardOrder())
        key = replay.key
        name = replay.name
        description = replay.description
        overview = replay.overview
        columns = replay.columns
        nextNumber = replay.nextNumber
        // Deleting a ticket takes everything about it along, and leaves the
        // tickets of a deleted epic without one.
        val titles = replay.tickets.values.associate { it.id to it.title }
        tickets = replay.tickets.values.sortedBy { it.number }
            .map { if (it.parentId == null || it.parentId in titles) it else it.copy(parentId = null) }
        permanentIds = replay.tickets.entries.associate { (permanent, ticket) -> ticket.id to permanent }
        comments = replay.comments.filterKeys { it in titles }
        relations = replay.relations.filterTo(mutableSetOf()) { it.from in titles && it.to in titles }
        claims = replay.claims.values.filter { it.ticket in titles }.groupBy { it.ticket }
        history = replay.changes.mapIndexedNotNull { index, change ->
            val title = titles[change.ticket] ?: return@mapIndexedNotNull null
            HistoryEntry(index + 1L, change.ticket, title, change.field, change.old, change.new, change.by, change.at)
        }.asReversed()
    }

    /**
     * The agent working on a ticket. When two claimed it while apart, the earlier
     * claim stands, and any made while it was still held doesn't count.
     */
    fun holder(ticket: String, now: String): String? {
        val standing = mutableListOf<Claim>()
        for (claim in claims[ticket].orEmpty().sortedWith(compareBy({ it.claimedAt }, { it.id }))) {
            if (standing.isEmpty() || claim.claimedAt >= standing.last().end) standing += claim
        }
        return standing.filter { it.releasedAt == null && it.expiresAt > now }.minByOrNull { it.id }?.agent
    }

    /** Tickets holding every word of the query, best match first. */
    fun search(query: String): List<Ticket> {
        val words = query.split(Regex("\\s+")).map { it.removePrefix("@").folded() }.filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val ref = query.trim().uppercase()
        fun isNumbered(id: String?) = id != null && (id == ref || id.substringAfterLast('-') == ref)
        fun rank(ticket: Ticket): Int? {
            if (isNumbered(ticket.id)) return 0
            if (isNumbered(ticket.formerId)) return 1
            val title = ticket.title.folded()
            if (words.all { it in title }) return 2
            val text = (
                listOfNotNull(
                    ticket.id, ticket.title, ticket.description, ticket.assignee,
                    ticketTypes[ticket.type], ticket.status, priorities[ticket.priority],
                ) + ticket.labels + comments[ticket.id].orEmpty().map { it.body }
                ).map { it.folded() }
            return if (words.all { word -> text.any { word in it } }) 3 else null
        }
        // Tickets are by number already, and sorting keeps that order within a rank.
        return tickets.mapNotNull { ticket -> rank(ticket)?.let { it to ticket } }.sortedBy { it.first }.map { it.second }
    }
}

private val marks = Regex("\\p{Mn}+")

/** Without capitals and accents, so that "cafe" finds "Café". */
private fun String.folded() = Normalizer.normalize(this, Normalizer.Form.NFD).replace(marks, "").lowercase()

private data class Claim(
    val id: String,
    val ticket: String,
    val agent: String,
    val claimedAt: String,
    val expiresAt: String,
    val releasedAt: String? = null,
) {
    /** An expired claim can be closed much later, so its end is the earlier of the two. */
    val end: String get() = minOf(releasedAt ?: expiresAt, expiresAt)
}

private class Replay(private val events: List<BoardEvent>) {
    var key = ""
    var name = ""
    var description = ""
    var overview = ""
    var columns = BoardColumn.defaults
    var nextNumber = 1

    // These are all by permanent id.
    private val numbers = mutableMapOf<String, Number>()
    val tickets = mutableMapOf<String, Ticket>()
    private val links = mutableMapOf<String, Pair<String?, String?>>()
    val claims = mutableMapOf<String, Claim>()

    // And these by ticket number, like the screens.
    val comments = mutableMapOf<String, MutableList<BoardState.Comment>>()
    val relations = mutableSetOf<BoardState.Relation>()
    val changes = mutableListOf<Change>()

    class Number(val id: String, val former: String?, val number: Int)

    class Change(val ticket: String, val field: String, val old: String?, val new: String?, val by: String, val at: Instant)

    init {
        assignNumbers()
        events.forEach(::replay)
    }

    /** The first ticket made with a number keeps it. A later one gets the next free number. */
    private fun assignNumbers() {
        val newKey = events.lastOrNull { it.kind == "workspace.rekey" }?.payload?.get("to").string
        val used = mutableSetOf<Int>()
        var highest = 0
        for (event in events) {
            if (event.kind != "ticket.create") continue
            val permanent = event.payload["ticketId"].string ?: continue
            val wanted = event.payload["number"].number?.toInt() ?: continue
            val key = newKey ?: event.payload["keyPrefix"].string ?: continue
            val number = if (wanted in used) highest + 1 else wanted
            used += number
            highest = maxOf(highest, number)
            numbers[permanent] = Number("$key-$number", if (number == wanted) null else "$key-$wanted", number)
        }
        nextNumber = highest + 1
    }

    private fun ticketId(permanent: JsonElement?): String? = permanent.string?.let { numbers[it]?.id }

    private fun replay(event: BoardEvent) {
        val payload = event.payload
        val permanent = payload["ticketId"].string
        val ticket = ticketId(payload["ticketId"])

        when (event.kind) {
            "workspace.init", "workspace.set" -> {
                payload["key"].string?.let { key = it }
                payload["name"].string?.let { name = it }
                payload["description"].string?.let { description = it }
                payload["overview"].string?.let { overview = it }
                (payload["columns"] as? JsonArray)?.let(::columnsIn)?.let { columns = it }
            }

            "workspace.rekey" -> payload["to"].string?.let { key = it }

            "ticket.create" -> {
                val number = numbers[permanent ?: return] ?: return
                if (permanent in tickets) return
                tickets[permanent] = Ticket(
                    id = number.id,
                    title = payload["title"].string.orEmpty(),
                    type = ticketTypes.find(payload["ticketType"].string) ?: TicketType.Story,
                    status = payload["status"].string ?: "backlog",
                    priority = priorities.find(payload["priority"].string) ?: TicketPriority.Medium,
                    description = payload["description"].string.orEmpty(),
                    parentId = ticketId(payload["parentId"]),
                    assignee = payload["assignee"].string,
                    labels = payload["labels"].strings.orEmpty(),
                    number = number.number,
                    formerId = number.former,
                    createdAt = event.date,
                    updatedAt = event.date,
                )
                links[permanent] = payload["branch"].string to payload["prUrl"].string
            }

            "ticket.set_field" -> set(payload["field"].string ?: return, permanent ?: return, payload["value"] ?: return, event)

            "ticket.delete" -> permanent?.let(tickets::remove)

            "comment.add" -> {
                val body = payload["body"].string ?: return
                comments.getOrPut(ticket ?: return) { mutableListOf() } +=
                    BoardState.Comment(payload["author"].string?.let(event::attributed), body, event.ts)
            }

            "relation.add", "relation.remove" -> {
                val from = ticketId(payload["fromId"]) ?: return
                val to = ticketId(payload["toId"]) ?: return
                val type = relationTypes.find(payload["type"].string) ?: return
                val both = setOf(BoardState.Relation(from, type, to), BoardState.Relation(to, type.inverse, from))
                if (event.kind == "relation.add") relations += both else relations -= both
            }

            "agent.lease.claim" -> {
                val id = payload["leaseId"].string ?: return
                claims[id] = Claim(
                    id, ticket ?: return, payload["agent"].string ?: return,
                    claimedAt = payload["claimedAt"].string ?: event.ts, expiresAt = payload["expiresAt"].string ?: return,
                )
            }
            "agent.lease.renew" -> {
                val expiresAt = payload["expiresAt"].string ?: return
                change(payload["leaseId"].string) { it.copy(expiresAt = expiresAt) }
            }
            "agent.lease.release" ->
                change(payload["leaseId"].string) { it.copy(releasedAt = payload["releasedAt"].string ?: event.ts) }

            // The app doesn't show agents' plans, messages and files.
            else -> Unit
        }
    }

    private fun change(claim: String?, make: (Claim) -> Claim) {
        claims[claim ?: return] = make(claims[claim] ?: return)
    }

    private fun set(field: String, permanent: String, value: JsonElement, event: BoardEvent) {
        // An edit of a deleted ticket changes nothing.
        val was = tickets[permanent] ?: return
        val now: Ticket
        val old: String?
        val new: String?
        when (field) {
            "title" -> { now = was.copy(title = value.string ?: was.title); old = was.title; new = now.title }
            "description" -> { now = was.copy(description = value.string); old = was.description; new = now.description }
            "status" -> { now = was.copy(status = value.string ?: was.status); old = was.status; new = now.status }
            "priority" -> {
                now = was.copy(priority = priorities.find(value.string) ?: was.priority)
                old = priorities[was.priority]
                new = priorities[now.priority]
            }
            "parentId" -> { now = was.copy(parentId = ticketId(value)); old = was.parentId; new = now.parentId }
            "assignee" -> { now = was.copy(assignee = value.string); old = was.assignee; new = now.assignee }
            "labels" -> { now = was.copy(labels = value.strings.orEmpty()); old = was.labels.json; new = now.labels.json }
            "branch" -> {
                now = was
                old = links[permanent]?.first
                new = value.string
                links[permanent] = new to links[permanent]?.second
            }
            "prUrl" -> {
                now = was
                old = links[permanent]?.second
                new = value.string
                links[permanent] = links[permanent]?.first to new
            }
            "rank" -> {
                // Dragging within a column is not worth a line in the history.
                tickets[permanent] = was.copy(rank = value.number, updatedAt = event.date)
                return
            }
            else -> return
        }
        tickets[permanent] = now.copy(updatedAt = event.date)
        changes += Change(now.id, hubNames[field] ?: field, old, new, event.attributed(event.actor), event.date)
    }

    private companion object {
        /** The names the hub's history uses, where they differ. */
        val hubNames = mapOf("parentId" to "parent_id", "prUrl" to "pr_url")
    }
}

private val List<String>.json: String get() = JsonArray(map(::JsonPrimitive)).toString()

private val RelationType.inverse: RelationType
    get() = when (this) {
        RelationType.Blocks -> RelationType.BlockedBy
        RelationType.BlockedBy -> RelationType.Blocks
        RelationType.RelatesTo -> RelationType.RelatesTo
        RelationType.Duplicates -> RelationType.DuplicateOf
        RelationType.DuplicateOf -> RelationType.Duplicates
    }

private val hexColor = Regex("#[0-9a-fA-F]{6}")

/** The columns a change sets, or null if they aren't a valid set. */
private fun columnsIn(values: JsonArray): List<BoardColumn>? {
    val columns = values.mapIndexed { index, value ->
        val column = value as? JsonObject ?: return null
        val id = column["id"].string ?: return null
        BoardColumn(
            id = id,
            label = column["label"].string?.trim()?.ifEmpty { null } ?: return null,
            color = column["color"].string?.takeIf(hexColor::matches)
                ?: BoardColumn.defaults.firstOrNull { it.id == id }?.color ?: "#64748b",
            kind = column["kind"].string ?: "open",
            order = column["order"].number ?: ((index + 1) * 10.0),
        )
    }
    if (columns.isEmpty() || columns.distinctBy { it.id }.size < columns.size) return null
    return columns.sortedWith(compareBy({ it.order }, { it.id }))
}

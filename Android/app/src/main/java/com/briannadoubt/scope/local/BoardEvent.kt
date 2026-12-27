package com.briannadoubt.scope.local

import com.briannadoubt.scope.model.RelationType
import com.briannadoubt.scope.model.TicketPriority
import com.briannadoubt.scope.model.TicketType
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.enums.EnumEntries

/**
 * One change to a board, in the format every version of Scope writes
 * (`docs/event-log-format.md`). A board is nothing but its changes, replayed in order.
 */
class BoardEvent(
    val v: Long,
    val id: String,
    val ts: String,
    val actor: String,
    val kind: String,
    val payload: JsonObject,
    /** What the change sorts by. Changes from before stamps existed have none. */
    val hlc: String?,
    val model: String?,
    val transactionId: String?,
    val transactionIndex: Long?,
) {
    val isFromNewerVersion: Boolean get() = v > FORMAT_VERSION || kind !in kinds

    val date: Instant by lazy { dateOrNull ?: Instant.EPOCH }
    val stamp: String by lazy { hlc ?: Stamp.text(dateOrNull?.toEpochMilli() ?: 0, 0) }
    private val dateOrNull get() = runCatching { OffsetDateTime.parse(ts).toInstant() }.getOrNull()

    /** Who made the change, naming the model when an agent made it for them. */
    fun attributed(person: String): String = model?.let { "$it on behalf of $person" } ?: person

    companion object {
        const val FORMAT_VERSION = 3

        /**
         * Every kind of change this version understands. A board holding any other
         * was changed by a newer Scope, and showing it anyway would show it wrong.
         */
        val kinds = setOf(
            "transaction.commit", "workspace.init", "workspace.set", "workspace.rekey",
            "ticket.create", "ticket.set_field", "ticket.delete", "comment.add",
            "artifact.put", "artifact.remove", "relation.add", "relation.remove",
            "agent.contract.set", "agent.lease.claim", "agent.lease.renew", "agent.lease.release",
            "agent.resources.set", "agent.attempt.start", "agent.attempt.finish", "agent.discovery.add",
            "agent.plan.revise", "agent.conflict.resolve", "agent.register", "agent.heartbeat",
            "agent.message.send", "agent.message.ack",
        )

        private val optionalTexts = listOf("hlc", "baseRevision", "requestId", "requestCommand", "model", "transactionId")

        /** Null if the fields aren't those of a change. */
        fun from(fields: JsonObject): BoardEvent? {
            if (optionalTexts.any { name -> fields[name].let { it != null && it != JsonNull && it.string == null } }) return null
            return BoardEvent(
                v = fields["v"].whole ?: return null,
                id = fields["id"].string ?: return null,
                ts = fields["ts"].string ?: return null,
                actor = fields["actor"].string ?: return null,
                kind = fields["kind"].string ?: return null,
                payload = fields["payload"] as? JsonObject ?: return null,
                hlc = fields["hlc"].string,
                model = fields["model"].string,
                transactionId = fields["transactionId"].string,
                transactionIndex = fields["transactionIndex"].whole,
            )
        }
    }
}

// Order

object Stamp {
    /**
     * Always later than [previous], even if this device's clock is behind, so an
     * edit beats everything its author could already see.
     */
    fun next(previous: String?, now: Long): String {
        val parts = previous?.split('-')?.mapNotNull { it.toLongOrNull() }
        if (parts?.size != 2 || parts[0] < now) return text(now, 0)
        val (time, count) = parts
        return when {
            count < 999_999 -> text(time, count + 1)
            time < 9_999_999_999_999 -> text(time + 1, 0)
            else -> previous
        }
    }

    fun text(milliseconds: Long, count: Long) = milliseconds.toString().padStart(13, '0') + "-" + count.toString().padStart(6, '0')
}

/** In the one order every device uses: stamp, then recorded time, then id. */
fun List<BoardEvent>.inBoardOrder() = sortedWith(compareBy({ it.stamp }, { it.ts }, { it.id }))

/** Without the changes of any group that hasn't fully arrived. */
fun List<BoardEvent>.committed(): List<BoardEvent> {
    val members = mutableMapOf<String, MutableMap<String, Long?>>()
    val commits = mutableMapOf<String, List<String>>()
    for (event in this) {
        if (event.kind == "transaction.commit") {
            commits[event.payload["transactionId"].string ?: continue] = event.payload["eventIds"].strings ?: continue
        } else if (event.transactionId != null) {
            members.getOrPut(event.transactionId) { mutableMapOf() }[event.id] = event.transactionIndex
        }
    }
    val complete = commits.filter { (group, ids) ->
        val found = members[group]
        found?.size == ids.size && ids.withIndex().all { (index, id) -> found[id] == index.toLong() }
    }.keys
    return filter { event ->
        val group = if (event.kind == "transaction.commit") event.payload["transactionId"].string else event.transactionId
        group == null || group in complete
    }
}

// Ids and dates

object Ulid {
    private const val LETTERS = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val random = SecureRandom()

    fun make(milliseconds: Long): String = buildString {
        for (place in 9 downTo 0) append(LETTERS[(milliseconds shr (5 * place) and 31).toInt()])
        repeat(16) { append(LETTERS[random.nextInt(32)]) }
    }
}

private val isoDate = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

/** `2026-12-01T10:00:00.000Z`, the form Scope writes. */
fun isoText(milliseconds: Long): String = isoDate.format(Instant.ofEpochMilli(milliseconds))

// Payloads differ by kind, so their fields are read one by one.

val JsonElement?.string: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
val JsonElement?.whole: Long? get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
val JsonElement?.number: Double? get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
val JsonElement?.strings: List<String>? get() = (this as? JsonArray)?.mapNotNull { it.string }

/** The names the format uses for the values of an enum. */
class Names<T : Enum<T>>(serializer: KSerializer<T>, entries: EnumEntries<T>) {
    private val names = entries.map { serializer.descriptor.getElementName(it.ordinal) }
    private val values = names.zip(entries).toMap()
    operator fun get(value: T): String = names[value.ordinal]
    fun find(name: String?): T? = values[name]
}

val ticketTypes = Names(TicketType.serializer(), TicketType.entries)
val priorities = Names(TicketPriority.serializer(), TicketPriority.entries)
val relationTypes = Names(RelationType.serializer(), RelationType.entries)

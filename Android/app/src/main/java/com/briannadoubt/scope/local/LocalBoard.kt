package com.briannadoubt.scope.local

import android.os.Build
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.model.TicketType
import com.briannadoubt.scope.model.TicketUpdate
import com.briannadoubt.scope.model.Workspace
import com.briannadoubt.scope.store.KeyValues
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Where one board is kept. [locked] is somewhere that is never backed up. */
class BoardFolder(val board: File, val locked: File) {
    val id: String get() = board.name
    val changes = File(board, "changes.jsonl")
}

object Device {
    /**
     * What this is, such as Pixel 10. The history of a board on this device says who
     * made a change, and with no account that is all there is to say.
     */
    val kind: String = Build.MODEL?.trim().orEmpty().ifEmpty { "Android" }

    /** Where the name is remembered. Set once, when the app starts. */
    @Volatile
    var settings: KeyValues? = null

    /** What the person's other devices call this one. */
    var name: String
        get() = settings?.get("deviceName") ?: kind
        set(value) = settings?.set("deviceName", value.trim().take(60).wellFormed().ifEmpty { null }) ?: Unit
}

/**
 * A board kept on this device, as a file with one change per line. The file is
 * only ever added to. Reading [state] is safe on any thread, but only one may make changes.
 */
class LocalBoard private constructor(
    val folder: BoardFolder,
    /** Whether other devices have this board too, so its first change may come from them. */
    private val isShared: Boolean,
    private var hasStarted: Boolean,
    private val now: () -> Long,
) {
    val id: String get() = folder.id
    private val events = mutableListOf<BoardEvent>()

    /** The version kept of every change in the file, also of those only a newer app can read. */
    private val kept = mutableMapOf<String, String>()

    /**
     * Where the last whole line ends. Anything after it was cut off while being
     * written, so it was never shown as saved.
     */
    private var end = 0L

    @Volatile
    var state = BoardState(emptyList())
        private set

    @Volatile
    private var unreadable: BoardException? = null

    /** Why this board can't be shown or changed, if it can't. */
    val problem: BoardException?
        get() = unreadable ?: if (hasStarted) null else if (isShared) BoardException.Waiting() else BoardException.Damaged()

    /** Whether its file can be read in full, so nothing is sent or missed by mistake. */
    val canBeShared: Boolean get() = problem !is BoardException.Damaged

    companion object {
        /** Null when nothing was ever saved, because starting the board was cut short. */
        fun open(folder: BoardFolder, now: () -> Long = System::currentTimeMillis): LocalBoard? {
            val isShared = LockedStore.isSetUp(folder.locked)
            val board = LocalBoard(folder, isShared, hasStarted = false, now)
            val contents = try {
                folder.changes.readBytes()
            } catch (_: IOException) {
                // It may be fine a moment later, so nothing may be written over it.
                board.unreadable = BoardException.Damaged()
                return board
            }
            board.end = contents.lastIndexOf(NEW_LINE) + 1L
            if (board.end == 0L && !isShared) return null
            contents.lines(board.end).forEach { board.take(it.textOrNull()) }
            board.state = BoardState(board.events)
            return board
        }

        fun start(name: String, key: String, folder: BoardFolder, now: () -> Long = System::currentTimeMillis): LocalBoard {
            folder.board.mkdirs()
            if (!folder.changes.createNewFile()) throw IOException("There is a board here already")
            // Nothing is wrong with it: its first change is the next line.
            return LocalBoard(folder, isShared = false, hasStarted = true, now).apply {
                record(listOf("workspace.init" to mapOf("key" to JsonPrimitive(key), "name" to JsonPrimitive(name))))
            }
        }

        /** A board that is on another device already. It fills in as changes arrive. */
        fun join(folder: BoardFolder, now: () -> Long = System::currentTimeMillis): LocalBoard {
            folder.board.mkdirs()
            folder.changes.writeBytes(ByteArray(0))
            return LocalBoard(folder, isShared = true, hasStarted = false, now)
        }

        private const val NEW_LINE = '\n'.code.toByte()

        /** The lines that aren't empty, up to [end]. */
        private fun ByteArray.lines(end: Long): List<ByteArray> {
            val lines = mutableListOf<ByteArray>()
            var start = 0
            for (at in 0 until end.toInt()) if (this[at] == NEW_LINE) {
                if (at > start) lines += copyOfRange(start, at)
                start = at + 1
            }
            return lines
        }

        private fun isNewer(fields: JsonObject?) = fields?.get("v").whole.let { it != null && it > BoardEvent.FORMAT_VERSION }
    }

    /**
     * Reads one line of the file, or notes why it can't be read. If a change has two
     * versions, every device keeps the same one.
     */
    private fun take(line: String?) {
        val fields = line?.let(LockedJson::line)
        LockedJson.changeId(fields)?.let { id ->
            val hash = hash(line!!)
            val old = kept[id]
            if (old != null) {
                if (hash >= old) return
                events.removeAll { it.id == id }
            }
            kept[id] = hash
        }
        val event = fields?.let(BoardEvent::from)
        if (event != null) {
            if (event.isFromNewerVersion) unreadable = BoardException.NewerVersion()
            if (event.kind == "workspace.init") hasStarted = true
            events += event
        } else if (unreadable == null) {
            unreadable = if (isNewer(fields)) BoardException.NewerVersion() else BoardException.Damaged()
        }
    }

    val workspace: Workspace
        get() = state.run {
            Workspace(
                id = id, label = name.ifEmpty { "Board" }, key = key, name = name,
                description = description, overview = overview, kind = Workspace.ON_THIS_DEVICE,
            )
        }

    // Changes

    fun createTicket(new: CreateTicket): Ticket {
        val title = new.title.trim().ifEmpty { throw BoardException.NoTitle() }
        val number = state.nextNumber
        record(
            listOf(
                "ticket.create" to mapOf(
                    "ticketId" to JsonPrimitive(Ulid.make(now())),
                    "number" to JsonPrimitive(number),
                    "keyPrefix" to JsonPrimitive(state.key),
                    "ticketType" to JsonPrimitive(ticketTypes[new.type]),
                    "title" to JsonPrimitive(title),
                    "description" to JsonPrimitive(new.description.orEmpty()),
                    "status" to JsonPrimitive(new.status),
                    "priority" to JsonPrimitive(priorities[new.priority]),
                    "parentId" to JsonPrimitive(new.parentId?.let(::epic)),
                    "branch" to JsonNull, "prUrl" to JsonNull, "assignee" to JsonNull, "labels" to JsonArray(emptyList()),
                ),
            ),
        )
        return state.tickets.first { it.number == number }
    }

    fun updateTicket(id: String, update: TicketUpdate) {
        val ticket = state.tickets.firstOrNull { it.id == id } ?: throw BoardException.NotFound(id)
        val permanent = JsonPrimitive(state.permanentIds.getValue(id))
        val fields = mutableListOf<Pair<String, String?>>()
        update.title?.trim()?.takeIf { it != ticket.title }?.let { fields += "title" to it.ifEmpty { throw BoardException.NoTitle() } }
        update.status?.takeIf { it != ticket.status }?.let { fields += "status" to it }
        update.priority?.takeIf { it != ticket.priority }?.let { fields += "priority" to priorities[it] }
        update.description?.takeIf { it != ticket.description.orEmpty() }?.let { fields += "description" to it }
        update.assignee?.takeIf { it != ticket.assignee.orEmpty() }?.let { fields += "assignee" to it.ifEmpty { null } }
        update.parentId?.takeIf { it != ticket.parentId }?.let {
            val parent = epic(it)
            if (isInside(it, id)) throw BoardException.InsideItself(id)
            fields += "parentId" to parent
        }
        record(
            fields.map { (field, value) ->
                "ticket.set_field" to mapOf("ticketId" to permanent, "field" to JsonPrimitive(field), "value" to JsonPrimitive(value))
            },
        )
    }

    fun deleteTicket(id: String) {
        val permanent = state.permanentIds[id] ?: throw BoardException.NotFound(id)
        record(listOf("ticket.delete" to mapOf("ticketId" to JsonPrimitive(permanent))))
    }

    fun rename(name: String) = record(listOf("workspace.set" to mapOf("name" to JsonPrimitive(name))))

    /** Whether a ticket is [epic], or in it at any depth. */
    private fun isInside(id: String, epic: String): Boolean {
        val parents = state.tickets.associate { it.id to it.parentId }
        val seen = mutableSetOf<String>()
        var next: String? = id
        while (next != null && seen.add(next)) {
            if (next == epic) return true
            next = parents[next]
        }
        return false
    }

    /** The permanent id of an epic. */
    private fun epic(id: String): String {
        val ticket = state.tickets.firstOrNull { it.id == id } ?: throw BoardException.NotFound(id)
        if (ticket.type != TicketType.Epic) throw BoardException.NotAnEpic(id)
        return state.permanentIds.getValue(id)
    }

    // Saving

    /**
     * Saves changes to the file, then shows them. Several made at once are saved as
     * a group, which counts only once all of it is there.
     */
    private fun record(changes: List<Pair<String, Map<String, JsonElement>>>) {
        problem?.let { throw it }
        if (changes.isEmpty()) return
        val time = now()
        var latest = events.maxOfOrNull { it.stamp }

        fun line(id: String, kind: String, payload: Map<String, JsonElement>, group: Map<String, JsonElement> = emptyMap()): String {
            val stamp = Stamp.next(latest, time).also { latest = it }
            val fields = mapOf(
                "v" to JsonPrimitive(BoardEvent.FORMAT_VERSION), "id" to JsonPrimitive(id), "ts" to JsonPrimitive(isoText(time)),
                "actor" to JsonPrimitive(Device.kind), "kind" to JsonPrimitive(kind), "payload" to JsonObject(payload),
                "hlc" to JsonPrimitive(stamp),
            )
            return JsonObject(fields + group).toString().wellFormed()
        }

        val ids = changes.map { Ulid.make(time) }
        val group = JsonPrimitive(Ulid.make(time)).takeIf { changes.size > 1 }
        val lines = changes.zip(ids).mapIndexed { index, (change, id) ->
            val place = group?.let { mapOf("transactionId" to it, "transactionIndex" to JsonPrimitive(index)) }.orEmpty()
            line(id, change.first, change.second, place)
        }.toMutableList()
        if (group != null) {
            lines += line(
                Ulid.make(time), "transaction.commit",
                mapOf("transactionId" to group, "eventIds" to JsonArray(ids.map(::JsonPrimitive))),
            )
        }
        if (lines.any { it.toByteArray().size > LockedBoard.LONGEST_CHANGE }) throw BoardException.TooLong()
        save(lines)
    }

    /** Every change as it is written in the file, for sending to other devices. */
    fun lines(): List<String> {
        (unreadable as? BoardException.Damaged)?.let { throw it }
        // Only what was shown as saved.
        return folder.changes.readBytes().lines(end).mapNotNull { it.textOrNull() }
    }

    /**
     * Adds changes from other devices, exactly as they were written, and skips what is
     * here already. Returns how many this version of Scope can't make sense of.
     */
    fun merge(changes: Map<String, String>): Int {
        val new = changes.toSortedMap().filter { (id, line) -> kept[id].let { it == null || hash(line) < it } }.values
        val (clear, unclear) = new.partition { line ->
            val fields = LockedJson.line(line)
            isNewer(fields) || fields?.let(BoardEvent::from) != null
        }
        if (clear.isNotEmpty()) save(clear)
        return unclear.size
    }

    private fun save(new: List<String>) {
        (unreadable as? BoardException.Damaged)?.let { throw it }
        val bytes = new.joinToString("") { it + "\n" }.toByteArray()
        FileChannel.open(folder.changes.toPath(), StandardOpenOption.WRITE).use { file ->
            file.truncate(end)
            file.position(end)
            val rest = ByteBuffer.wrap(bytes)
            while (rest.hasRemaining()) file.write(rest)
            file.force(true)
        }
        end += bytes.size
        new.forEach(::take)
        state = BoardState(events)
    }
}

/**
 * The boards kept on this device. [locked] is somewhere that is never backed up.
 * [all] can be read on any thread, but only one may change boards.
 */
class LocalBoards(private val root: File, private val locked: File) {
    @Volatile
    var all: List<LocalBoard> = emptyList()
        private set

    fun folder(id: String) = BoardFolder(File(root, id), File(locked, id))

    fun open(): List<LocalBoard> {
        all = root.list().orEmpty().map(::folder).filter { it.changes.exists() }.mapNotNull { LocalBoard.open(it) }
        return all
    }

    fun start(name: String, key: String): LocalBoard =
        LocalBoard.start(name, key, folder("ws_" + UUID.randomUUID().toString().replace("-", "").take(20))).also(::add)

    /** One that came from another device. */
    fun add(board: LocalBoard) {
        all = all + board
    }

    fun delete(board: LocalBoard) {
        val isGone = board.folder.locked.deleteRecursively() and board.folder.board.deleteRecursively()
        if (!isGone) throw BoardException.NotDeleted()
        all = all - board
    }

    companion object {
        /** The letters before each ticket's number, worked out from the board's name. */
        fun key(name: String): String {
            val words = name.uppercase().split(' ').map { word -> word.filter { it in 'A'..'Z' || it in '0'..'9' } }.filter { it.isNotEmpty() }
            val letters = if (words.size > 1) words.joinToString("") { it.take(1) } else words.firstOrNull().orEmpty()
            val key = letters.dropWhile { it.isDigit() }.take(5)
            return if (key.length < 2) (key + "XX").take(2) else key
        }

        fun isValid(key: String): Boolean = Regex("[A-Z][A-Z0-9]{1,9}").matches(key)
    }
}

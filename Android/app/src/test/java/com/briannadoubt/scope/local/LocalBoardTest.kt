package com.briannadoubt.scope.local

import com.briannadoubt.scope.boardFolder
import com.briannadoubt.scope.boardsIn
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.TicketPriority
import com.briannadoubt.scope.model.TicketType
import com.briannadoubt.scope.model.TicketUpdate
import com.briannadoubt.scope.sharedExamples
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The boards every version of Scope must build from the same changes, shared with
 * the command line and the iOS app (`test/convergence`).
 */
class ConvergenceTest {
    @Serializable
    private data class Example(val about: String, val now: String, val events: List<JsonObject>, val board: Board)

    @Serializable
    private data class Board(val tickets: List<Row>, val relations: List<List<String>>)

    @Serializable
    private data class Row(
        val id: String, @SerialName("former_id") val formerId: String?, val title: String, val status: String,
        val priority: String, val labels: List<String>, val parent: String?, val comments: List<String>,
        @SerialName("held_by") val heldBy: String?,
    )

    @Test
    fun theSameBoardInAnyOrder() {
        val files = sharedExamples("convergence")
        assertTrue("${files.size} files", files.size >= 8)
        for (file in files) {
            val example = Json.decodeFromString<Example>(file.readText())
            // As lines of a file, which is how the app reads them.
            val events = example.events.map { BoardEvent.from(LockedJson.line(it.toString())!!)!! }
            repeat(40) {
                val state = BoardState(events.shuffled())
                val tickets = state.tickets.map { ticket ->
                    Row(
                        ticket.id, ticket.formerId, ticket.title, ticket.status, priorities[ticket.priority], ticket.labels, ticket.parentId,
                        state.comments[ticket.id].orEmpty().map { it.body }, state.holder(ticket.id, example.now),
                    )
                }
                val relations = state.relations.map { listOf(it.from, relationTypes[it.type], it.to) }.sortedBy { it.joinToString(",") }
                assertEquals(file.name, example.board, Board(tickets, relations))
            }
        }
    }

    @Test
    fun stampsAlwaysMoveForward() {
        assertEquals("1787443200000-000000", Stamp.next(null, 1_787_443_200_000))
        assertEquals("1787443200000-000005", Stamp.next("1787443200000-000004", 1_787_443_200_000))
        assertEquals("1787443200009-000005", Stamp.next("1787443200009-000004", 1_787_443_200_000))
        assertEquals("1787443200001-000000", Stamp.next("1787443200000-999999", 1_787_443_200_000))
        assertEquals("1787443200001-000000", Stamp.next("1787443200000-000004", 1_787_443_200_001))
    }

    @Test
    fun datesAreWrittenAsTheCommandLineDoes() {
        assertEquals("2026-12-27T09:08:07.120Z", isoText(1_798_362_487_120))
        assertEquals("1970-01-01T00:00:00.001Z", isoText(1))
        assertEquals("01ARYZ6S41", Ulid.make(1_469_918_176_385).take(10))
    }
}

class LocalBoardTest {
    @get:Rule val folder = TemporaryFolder()
    private val boards by lazy { boardsIn(folder.root) }

    private fun reopen() = boards.open().single()

    private fun ticket(title: String, type: TicketType = TicketType.Story, parent: String? = null) =
        CreateTicket(title, type, "todo", parentId = parent)

    @Test
    fun everythingIsThereAfterReopening() {
        val board = boards.start("Kitchen Remodel", "KR")
        val epic = board.createTicket(ticket("Cabinets", TicketType.Epic))
        val story = board.createTicket(ticket("Pick a color", parent = epic.id))
        val other = board.createTicket(ticket("Call the plumber"))
        board.updateTicket(story.id, TicketUpdate("Pick a paint", "done", TicketPriority.High, "Matte", "ana"))
        board.updateTicket(story.id, TicketUpdate(assignee = ""))
        board.deleteTicket(other.id)
        board.rename("Kitchen")

        val again = reopen()
        assertNull(again.problem)
        assertEquals(board.workspace, again.workspace)
        assertEquals("Kitchen", again.workspace.displayName)
        assertEquals(board.state.tickets, again.state.tickets)
        assertEquals(listOf("KR-1", "KR-2"), again.state.tickets.map { it.id })
        val saved = again.state.tickets.last()
        assertEquals(listOf("Pick a paint", "done", TicketPriority.High, "Matte", null, "KR-1"),
            listOf(saved.title, saved.status, saved.priority, saved.description, saved.assignee, saved.parentId))
        assertEquals(6, again.state.history.size)
        assertEquals("assignee", again.state.history.first().field)
        assertEquals("A deleted ticket's number is not given out again", "KR-4", again.createTicket(ticket("New")).id)
    }

    @Test
    fun anEditThatChangesNothingIsNotSaved() {
        val board = boards.start("Board", "BO")
        val made = board.createTicket(ticket("One"))
        val before = board.folder.changes.readBytes()
        board.updateTicket(made.id, TicketUpdate("One", "todo", description = "", assignee = ""))
        assertArrayEquals(before, board.folder.changes.readBytes())
    }

    @Test
    fun aBoardWithAFastClockCanStillBeEdited() {
        var time = 1_800_000_000_000
        val board = LocalBoard.start("Clock", "CL", boardFolder(folder.root, "ws_clock")) { time }
        val made = board.createTicket(ticket("One"))
        board.updateTicket(made.id, TicketUpdate("Two"))
        time -= 86_400_000
        board.updateTicket(made.id, TicketUpdate("Three"))
        assertEquals("Three", board.state.tickets.single().title)
    }

    /** The app can be closed at any moment, also halfway through saving. */
    @Test
    fun aChangeCutOffWhileSavingIsLeftOutAndTheRestIsKept() {
        val board = boards.start("Board", "BO")
        val made = board.createTicket(ticket("One"))
        val file = board.folder.changes
        val whole = file.readBytes()
        board.updateTicket(made.id, TicketUpdate("Two", "done"))
        val full = file.readBytes()
        for (length in whole.size until full.size step 7) {
            file.writeBytes(full.copyOf(length))
            val again = reopen()
            assertNull(again.problem)
            assertEquals("One" to "todo", again.state.tickets.single().run { title to status })
            again.updateTicket(made.id, TicketUpdate("After"))
            assertEquals("After", reopen().state.tickets.single().title)
        }
    }

    @Test
    fun aBoardThatWasNeverSavedIsNotShown() {
        val file = boards.start("Board", "BO").folder.changes
        file.writeBytes(file.readBytes().copyOf(20))
        assertTrue(boards.open().isEmpty())
    }

    @Test
    fun aFileThisVersionCannotReadIsLeftAlone() {
        val id = "01KDFX00000000000000000009"
        val lines = mapOf(
            """{"v":3,"id":"$id","ts":"2030-01-01T00:00:00.000Z","actor":"a","kind":"ticket.teleport","payload":{}}""" to true,
            """{"v":4,"id":"$id","new":true}""" to true,
            "not a change" to false,
        )
        for ((line, isNewer) in lines) {
            val board = boards.start("Board", "BO")
            val made = board.createTicket(ticket("One"))
            board.folder.changes.appendText(line + "\n")
            val contents = board.folder.changes.readBytes()

            val again = reopen()
            assertEquals("Board", again.workspace.displayName)
            assertEquals(if (isNewer) BoardException.NewerVersion::class else BoardException.Damaged::class, again.problem!!::class)
            assertThrows(BoardException::class.java) { again.updateTicket(made.id, TicketUpdate("Two")) }
            assertArrayEquals(contents, again.folder.changes.readBytes())
            boards.delete(again)
        }
    }

    @Test
    fun aFileThatCantBeReadIsNeverWrittenOver() {
        val file = boards.start("Board", "BO").folder.changes
        val before = file.readBytes()
        assertTrue(file.setReadable(false))
        val board = reopen()
        assertTrue(board.problem is BoardException.Damaged)
        assertThrows(BoardException.Damaged::class.java) { board.merge(mapOf("x" to """{"v":4,"id":"x"}""")) }
        assertThrows(BoardException.Damaged::class.java) { board.lines() }
        assertTrue(file.setReadable(true))
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun aFileThatDisappearedIsNotStartedAgainHalfway() {
        val board = boards.start("Board", "BO")
        assertTrue(board.folder.changes.delete())
        assertThrows(java.io.IOException::class.java) { board.createTicket(ticket("One")) }
        assertTrue(!board.folder.changes.exists() && board.state.tickets.isEmpty())
    }

    @Test
    fun halfAnEmojiIsWrittenAsAMark() {
        val board = boards.start("Board", "BO")
        assertEquals("a\uFFFDb😀", board.createTicket(ticket("a\uD83Db😀")).title)
        assertEquals("a\uFFFDb😀", reopen().state.tickets.single().title)
    }

    @Test
    fun mistakesAreRefused() {
        val board = boards.start("Board", "BO")
        val epic = board.createTicket(ticket("Epic", TicketType.Epic))
        val inner = board.createTicket(ticket("Inner", TicketType.Epic, epic.id))
        val story = board.createTicket(ticket("Story"))
        assertThrows(BoardException.NoTitle::class.java) { board.createTicket(ticket("  ")) }
        assertThrows(BoardException.InsideItself::class.java) { board.updateTicket(epic.id, TicketUpdate(parentId = inner.id)) }
        assertThrows(BoardException.NotAnEpic::class.java) { board.updateTicket(epic.id, TicketUpdate(parentId = story.id)) }
        assertThrows(BoardException.NotFound::class.java) { board.deleteTicket("BO-99") }
    }

    @Test
    fun searchLooksEverywhereAndPutsTheNumberFirst() {
        val board = boards.start("Board", "BO")
        for (title in listOf("Paint the café wall", "Order tiles", "Ask about BO-1")) board.createTicket(ticket(title))
        board.updateTicket("BO-2", TicketUpdate(description = "Matte paint", assignee = "ana"))
        fun found(query: String) = board.state.search(query).map { it.id }
        assertEquals(listOf("BO-1", "BO-3"), found("bo-1"))
        assertEquals(listOf("BO-2"), found("2"))
        assertEquals(listOf("BO-1", "BO-2"), found("paint"))
        assertEquals(listOf("BO-1"), found("CAFE wall"))
        assertEquals(listOf("BO-2"), found("@ana"))
        assertEquals(emptyList<String>(), found("tiles nowhere"))
        assertEquals(emptyList<String>(), found("  "))
    }

    @Test
    fun keysComeFromTheName() {
        val keys = mapOf("Kitchen Remodel" to "KR", "Groceries" to "GROCE", "a" to "AX", "2026 plans" to "PX", "計画" to "XX", "Scope" to "SCOPE")
        for ((name, key) in keys) {
            assertEquals(key, LocalBoards.key(name))
            assertTrue(LocalBoards.isValid(key))
        }
    }
}

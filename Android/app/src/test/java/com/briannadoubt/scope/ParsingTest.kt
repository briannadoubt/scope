package com.briannadoubt.scope

import com.briannadoubt.scope.model.BoardResponse
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.HistoryResponse
import com.briannadoubt.scope.model.HubJson
import com.briannadoubt.scope.model.HubMeta
import com.briannadoubt.scope.model.RelationEdge
import com.briannadoubt.scope.model.RelationType
import com.briannadoubt.scope.model.TicketPriority
import com.briannadoubt.scope.model.TicketRelation
import com.briannadoubt.scope.model.TicketUpdate
import com.briannadoubt.scope.model.inColumn
import com.briannadoubt.scope.model.statusName
import com.briannadoubt.scope.net.HubException
import com.briannadoubt.scope.net.HubInfo
import com.briannadoubt.scope.net.isUnreachable
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ParsingTest {
    private fun ticket(id: String, extra: String) =
        """{"id":"$id","title":"T","type":"story","status":"todo","labels":["a"],"created_at":"2026-01-01T00:00:00.000Z","updated_at":"2026-01-01T00:00:00Z","execution":{"x":1},$extra}"""

    @Test
    fun boardUsesItsOwnColumnsInOrderAndSortsByRankThenNumber() {
        val board = HubJson.decodeFromString<BoardResponse>(
            """{"columns":[{"id":"todo","label":"Next","color":"#111111","kind":"open","order":20},
                {"id":"idea","label":"Ideas","color":"#222222","kind":"open","order":10}],
                "terminal_columns":[{"id":"cancelled","label":"No","color":"#0","kind":"cancelled","order":60}],
                "buckets":{"todo":[${ticket("A-1", "\"priority\":\"high\",\"number\":1,\"rank\":null")},
                ${ticket("A-2", "\"priority\":\"low\",\"number\":2,\"rank\":0.5")}]}}""",
        )
        assertEquals(listOf("Ideas", "Next"), board.visibleColumns.map { it.label })
        assertEquals(listOf("A-2", "A-1"), board.allTickets.inColumn("todo").map { it.id })
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), board.allTickets.first().createdAt)
        assertEquals(board.allTickets.first().createdAt, board.allTickets.first().updatedAt)
    }

    @Test
    fun aValueThisAppDoesNotKnowDoesNotStopTheBoardFromOpening() {
        val board = HubJson.decodeFromString<BoardResponse>("""{"buckets":{"x":[${ticket("A-1", "\"priority\":\"whenever\"")}]}}""")
        assertEquals(TicketPriority.Medium, board.allTickets.single().priority)
        assertEquals(5, board.visibleColumns.size)
        assertEquals("Waiting On Legal", statusName("waiting_on_legal"))
    }

    @Test
    fun onlyChangedFieldsAreSent() {
        assertEquals("""{"status":"done"}""", HubJson.encodeToString(TicketUpdate(status = "done")))
        assertEquals("""{"description":""}""", HubJson.encodeToString(TicketUpdate(description = "")))
        assertEquals(
            """{"title":"New","type":"story","status":"backlog","priority":"medium"}""",
            HubJson.encodeToString(CreateTicket("New")),
        )
    }

    @Test
    fun history() {
        val entry = HubJson.decodeFromString<HistoryResponse>(
            """{"entries":[{"id":7,"ticket_id":"A-1","ticket_title":null,"field":"status","old_value":"todo","new_value":"done","changed_by":"bri","changed_at":"2026-01-01T00:00:00.000Z"}],"limit":1,"before":null}""",
        ).entries.single()
        assertEquals("todo" to "done", entry.oldValue to entry.newValue)
        assertNull(entry.ticketTitle)
    }

    @Test
    fun eachRelationIsDrawnOnce() {
        fun relation(json: String) = HubJson.decodeFromString<TicketRelation>(json)
        val edges = RelationEdge.dedupe(
            mapOf(
                "A" to listOf(relation("""{"type":"blocks","to_ticket_id":"B"}"""), relation("""{"type":"relates_to","to_ticket_id":"C"}""")),
                "B" to listOf(relation("""{"type":"blocked_by","to_ticket_id":"A"}"""), relation("""{"type":"invented","to_ticket_id":"A"}""")),
                "C" to listOf(relation("""{"type":"relates_to","to_ticket_id":"A"}"""), relation("""{"type":"blocks","to_ticket_id":"C"}""")),
            ),
        )
        assertEquals(listOf(RelationEdge("A", "B", RelationType.Blocks), RelationEdge("A", "C", RelationType.RelatesTo)), edges)
    }

    @Test
    fun olderTwoWaySync() {
        assertNull(HubJson.decodeFromString<HubMeta>("""{"version":"1","hosted":false,"remote":null,"remoteLink":null}""").remoteSyncDescription)
        val bound = HubJson.decodeFromString<HubMeta>(
            """{"version":"1","hosted":false,"remote":{"url":"https://a.test","project":"t","connected":true,"role":"owner","projectName":"Scope"}}""",
        )
        assertEquals("Syncing to Scope", bound.remoteSyncDescription)
    }

    @Test
    fun hubErrors() {
        assertEquals("No such ticket", HubException.BadStatus(400, """{"error":"No such ticket"}""").message)
        assertEquals("The hub answered with an error (HTTP 500).", HubException.BadStatus(500, "<html>").message)
        assertTrue(HubException.BadStatus(502, """{"error":"x","code":"HUB_UNREACHABLE"}""").isUnreachable)
        assertFalse(HubException.BadStatus(502, """{"error":"x"}""").isUnreachable)
    }

    @Test
    fun announcedHubs() {
        val txt = mapOf("host" to "10.0.0.8", "port" to "4321", "scheme" to "https", "auth" to "bearer, mtls", "ca_fp" to "ab")
        val hub = HubInfo.from("scope", txt, "10.0.0.9", 1)!!
        assertEquals("https://10.0.0.8:4321/", hub.baseUrl.toString())
        assertTrue(hub.canPair)
        val plain = HubInfo.from("scope", mapOf("auth" to "bearer"), "10.0.0.9", 80)!!
        assertEquals("10.0.0.9:80", plain.id)
        assertFalse(plain.canPair)
        assertNull(HubInfo.from("scope", emptyMap(), null, 80))
        assertNull(HubInfo.from("scope", txt + ("host" to "not a host"), null, 80))
        assertNull(HubInfo.from("scope", txt + ("port" to "99999"), null, 80))
    }
}

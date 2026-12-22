package com.briannadoubt.scope

import com.briannadoubt.scope.model.TicketPriority
import com.briannadoubt.scope.model.TicketUpdate
import com.briannadoubt.scope.ui.connect.hubAddress
import com.briannadoubt.scope.ui.ticket.Draft
import com.briannadoubt.scope.ui.ticket.OpenTicket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormsTest {
    private val start = Draft("Gate", "todo", TicketPriority.Low, "sam", "Old")

    @Test fun `only real changes are sent`() {
        assertEquals(TicketUpdate(), start.copy(title = " Gate ").changesFrom(start))
        assertEquals(TicketUpdate(status = "done"), start.copy(status = "done").changesFrom(start))
        // Emptying a field is a change, and must reach the hub as an empty text.
        assertEquals(TicketUpdate(assignee = "", description = ""), start.copy(assignee = "", description = "").changesFrom(start))
    }

    @Test fun `unsaved edits hold the ticket open until they are dropped`() {
        val open = OpenTicket("A-1")
        open.hasEdits = true
        open.show("A-2")
        assertEquals("A-1", open.id)
        assertTrue(open.isAsking)
        open.keepEditing()
        assertFalse(open.isAsking)
        open.show(null)
        open.discard()
        assertNull(open.id)
        open.show("A-2")
        assertEquals("A-2", open.id)
    }

    @Test fun `a bare host means https`() {
        assertEquals("https://scope-hub.fly.dev/", hubAddress(" scope-hub.fly.dev/ ").toString())
        assertEquals("http://192.168.1.5:4321/", hubAddress("http://192.168.1.5:4321").toString())
        assertNull(hubAddress(""))
        assertNull(hubAddress("two words"))
        assertNull(hubAddress("ftp://example.com"))
    }
}

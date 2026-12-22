package com.briannadoubt.scope

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.model.TicketType
import com.briannadoubt.scope.ui.graph.GraphLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class GraphLayoutTest {
    private fun ticket(id: Int, parent: Int? = null, type: TicketType = TicketType.Story) = Ticket(
        id = "T-$id", title = "T", type = type, status = "todo", parentId = parent?.let { "T-$it" },
        createdAt = Instant.ofEpochSecond(id.toLong()), updatedAt = Instant.EPOCH,
    )

    private val family = listOf(ticket(9), ticket(1, type = TicketType.Epic)) + (2..8).map { ticket(it, 1) } + ticket(10, 2)

    private fun GraphLayout.boxes() = nodes.map {
        Rect(it.center.x - GraphLayout.NODE_WIDTH / 2, it.center.y - GraphLayout.NODE_HEIGHT / 2, it.center.x + GraphLayout.NODE_WIDTH / 2, it.center.y + GraphLayout.NODE_HEIGHT / 2)
    }

    @Test
    fun nothingOverlapsAndEverythingFitsAtAnyWidth() {
        for (width in listOf(100f, 393f, 800f, 1300f)) {
            val layout = GraphLayout.build(family, width)
            val boxes = layout.boxes()
            assertEquals(family.size, boxes.size)
            for (a in boxes.indices) for (b in 0 until a) assertFalse("$width", boxes[a].overlaps(boxes[b]))
            assertTrue(boxes.all { it.left >= 0 && it.top >= 0 && it.right <= layout.size.width && it.bottom <= layout.size.height })
            assertEquals("epics come first", "T-1", layout.nodes.first().ticket.id)
            assertEquals(8, layout.parentEdges.size)
        }
    }

    @Test
    fun collapsingHidesDescendantsAndKeepsTheCount() {
        val layout = GraphLayout.build(family, 393f, setOf("T-1"))
        assertEquals(listOf("T-1", "T-9"), layout.nodes.map { it.ticket.id })
        assertEquals(7, layout.nodes.first().childCount)
        assertTrue(layout.parentEdges.isEmpty())
    }

    @Test
    fun parentsThatPointAtEachOtherStillShow() {
        val layout = GraphLayout.build(listOf(ticket(1, 2), ticket(2, 1)), 393f)
        assertEquals(setOf("T-1", "T-2"), layout.positions.keys)
        assertEquals(1, GraphLayout.build(listOf(ticket(1, 2), ticket(2, 1)), 393f, setOf("T-1")).nodes.size)
    }

    @Test
    fun aMissingParentMakesARoot() {
        assertEquals(1, GraphLayout.build(listOf(ticket(1, 99)), 393f).clusters.size)
        assertEquals(Size(1f, 1f), GraphLayout.build(emptyList(), 393f).size)
    }
}

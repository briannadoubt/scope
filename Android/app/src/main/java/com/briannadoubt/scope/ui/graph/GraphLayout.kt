package com.briannadoubt.scope.ui.graph

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.model.TicketType

/**
 * Places tickets for the graph, in dp. Matches the iOS app.
 *
 * Each epic or parentless ticket makes a cluster with its descendants: it sits on
 * top, with its children in one to three columns below. Collapsed tickets hide their
 * children. Clusters fill rows from left to right. Relations don't affect positions.
 */
data class GraphLayout(
    val nodes: List<Node> = emptyList(),
    val parentEdges: List<Pair<String, String>> = emptyList(),
    val clusters: List<Cluster> = emptyList(),
    val size: Size = Size(1f, 1f),
) {
    data class Node(val ticket: Ticket, val center: Offset, val childCount: Int)
    data class Cluster(val ticket: Ticket, val rect: Rect)

    val positions: Map<String, Offset> = nodes.associate { it.ticket.id to it.center }

    companion object {
        const val NODE_WIDTH = 210f
        const val NODE_HEIGHT = 78f
        private const val PARENT_GAP = 30f
        private const val CHILD_GAP = 14f
        private const val COLUMN_GAP = 18f
        private const val CLUSTER_PADDING = 16f
        private const val CLUSTER_GAP = 22f
        private const val ROW_GAP = 26f
        private const val PADDING = 24f

        private val order = compareBy<Ticket>(
            { when (it.type) { TicketType.Epic -> 0; TicketType.Story -> 1; TicketType.Bug -> 2 } },
            { it.createdAt },
            { it.id },
        )

        private class Block(val nodes: List<Node>, val width: Float, val height: Float)

        fun build(tickets: List<Ticket>, availableWidth: Float, collapsed: Set<String> = emptySet()): GraphLayout {
            if (tickets.isEmpty()) return GraphLayout()
            val available = maxOf(availableWidth - PADDING * 2, NODE_WIDTH)
            val ids = tickets.mapTo(HashSet()) { it.id }
            val children = tickets.filter { it.parentId in ids }.groupBy { it.parentId!! }
                .mapValues { (_, list) -> list.sortedWith(order) }

            // Guards against tickets that are each other's parent.
            val visited = HashSet<String>()

            fun hide(ticket: Ticket) {
                if (visited.add(ticket.id)) children[ticket.id].orEmpty().forEach(::hide)
            }

            fun columnsFor(count: Int): Int {
                val byWidth = if (available >= 1100) 3 else if (available >= 680) 2 else 1
                val byCount = if (count > 12) 3 else if (count > 6) 2 else 1
                return minOf(byWidth, byCount)
            }

            fun block(ticket: Ticket): Block {
                visited += ticket.id
                val all = children[ticket.id].orEmpty()
                val kids = all.filter { it.id !in visited }
                if (kids.isEmpty() || ticket.id in collapsed) {
                    kids.forEach(::hide)
                    return Block(listOf(Node(ticket, Offset(NODE_WIDTH / 2, NODE_HEIGHT / 2), all.size)), NODE_WIDTH, NODE_HEIGHT)
                }
                val blocks = kids.map(::block)
                val columnWidth = blocks.maxOf { it.width }
                val heights = FloatArray(columnsFor(blocks.size))
                val childrenWidth = heights.size * columnWidth + (heights.size - 1) * COLUMN_GAP
                val top = NODE_HEIGHT + PARENT_GAP
                val nodes = mutableListOf(Node(ticket, Offset(childrenWidth / 2, NODE_HEIGHT / 2), all.size))
                for (child in blocks) {
                    val column = heights.indices.minBy { heights[it] }
                    val offset = Offset(
                        column * (columnWidth + COLUMN_GAP) + (columnWidth - child.width) / 2,
                        top + heights[column],
                    )
                    child.nodes.mapTo(nodes) { it.copy(center = it.center + offset) }
                    heights[column] += child.height + CHILD_GAP
                }
                return Block(nodes, childrenWidth, top + heights.max() - CHILD_GAP)
            }

            val blocks = tickets.filter { it.parentId !in ids }.sortedWith(order).mapTo(mutableListOf(), ::block)
            for (ticket in tickets) if (ticket.id !in visited) blocks += block(ticket)

            val nodes = mutableListOf<Node>()
            val clusters = mutableListOf<Cluster>()
            var x = PADDING
            var y = PADDING
            var rowHeight = 0f
            var right = PADDING
            for (item in blocks) {
                val box = Size(item.width + CLUSTER_PADDING * 2, item.height + CLUSTER_PADDING * 2)
                if (x > PADDING && x + box.width > PADDING + available) {
                    y += rowHeight + ROW_GAP
                    x = PADDING
                    rowHeight = 0f
                }
                val origin = Offset(x, y)
                clusters += Cluster(item.nodes[0].ticket, Rect(origin, box))
                item.nodes.mapTo(nodes) { it.copy(center = it.center + origin + Offset(CLUSTER_PADDING, CLUSTER_PADDING)) }
                right = maxOf(right, x + box.width)
                x += box.width + CLUSTER_GAP
                rowHeight = maxOf(rowHeight, box.height)
            }

            val placed = nodes.mapTo(HashSet()) { it.ticket.id }
            val edges = nodes.flatMap { node ->
                children[node.ticket.id].orEmpty().filter { it.id in placed }.map { node.ticket.id to it.id }
            }
            return GraphLayout(nodes, edges, clusters, Size(right + PADDING, y + rowHeight + PADDING))
        }

        /** A hue from 0 to 360 that stays the same for a ticket, so each epic keeps its tint. */
        fun hue(id: String): Float {
            var hash = 0u
            id.codePoints().forEach { hash = hash * 31u + it.toUInt() }
            return (hash % 360u).toFloat()
        }
    }
}

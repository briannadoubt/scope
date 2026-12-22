@file:OptIn(ExperimentalMaterial3Api::class)

package com.briannadoubt.scope.ui.graph

import androidx.compose.animation.core.animate
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollable2DState
import androidx.compose.foundation.gestures.scrollable2D
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.FitScreen
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.briannadoubt.scope.model.RelationEdge
import com.briannadoubt.scope.model.RelationType
import com.briannadoubt.scope.model.TicketType
import com.briannadoubt.scope.model.Workspace
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.store.KeyValues
import com.briannadoubt.scope.ui.BoardMenu
import com.briannadoubt.scope.ui.EmptyState
import com.briannadoubt.scope.ui.Loading
import com.briannadoubt.scope.ui.Tag
import com.briannadoubt.scope.ui.color
import com.briannadoubt.scope.ui.columnColor
import com.briannadoubt.scope.ui.icon
import com.briannadoubt.scope.ui.readable
import com.briannadoubt.scope.ui.ticket.TicketPanes
import com.briannadoubt.scope.ui.ticket.OpenTicket
import com.briannadoubt.scope.ui.ticket.statusLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

@Composable
fun GraphScreen(store: AppStore, open: OpenTicket, preferences: KeyValues, onSwitch: (Workspace) -> Unit) {
    TicketPanes(store, open) {
        Scaffold(topBar = { TopAppBar({ BoardMenu(store, onSwitch) }) }) { padding ->
            val modifier = Modifier.padding(padding)
            val error = store.error
            when {
                store.tickets.isNotEmpty() -> key(store.selected?.id) { Graph(store, open, preferences, modifier) }
                error != null && store.savedCopyDate == null -> EmptyState(Icons.Outlined.ErrorOutline, "Can't open this board", error, modifier)
                store.isLoading || store.selected != null && !store.isBoardShown -> Loading(modifier)
                else -> EmptyState(
                    Icons.Outlined.AccountTree, "No tickets",
                    "Tickets and the links between them will appear here.", modifier,
                )
            }
        }
    }
}

private const val COLLAPSED = "graphCollapsedIDs"

/** What part of the graph is on screen. [offset] is where the graph's corner is, in pixels. */
@Stable
private class Viewport(private val density: Float) {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    var window = Size.Zero
        set(value) { field = value; place(offset) }
    var content by mutableStateOf(Size.Zero)

    /** Moves, stopping at the graph's edges. Returns how far it went. */
    fun pan(by: Offset): Offset {
        val before = offset
        place(offset + by)
        return offset - before
    }

    fun zoom(to: Float, around: Offset) {
        val next = to.coerceIn(MIN, MAX)
        val corner = around - (around - offset) * (next / scale)
        scale = next
        place(corner)
    }

    private fun place(at: Offset) {
        // Room for the controls to be scrolled clear of the last ticket.
        val extra = 96 * density
        val least = Offset(
            minOf(0f, window.width - content.width * density * scale - extra),
            minOf(0f, window.height - content.height * density * scale - extra),
        )
        offset = Offset(at.x.coerceIn(least.x, 0f), at.y.coerceIn(least.y, 0f))
    }

    /** The visible part of the graph in its own units, with a margin so tickets don't pop in. */
    fun visible(window: Size): Rect {
        val unit = density * scale
        return Rect(-offset / unit, Size(window.width / unit, window.height / unit)).inflate(200f)
    }

    companion object {
        const val MIN = 0.4f
        const val MAX = 2.5f
    }
}

@Composable
private fun Graph(store: AppStore, open: OpenTicket, preferences: KeyValues, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    var collapsed by remember { mutableStateOf(preferences[COLLAPSED].orEmpty().split(',').filter { it.isNotEmpty() }.toSet()) }
    var spotlight by remember { mutableStateOf<String?>(null) }
    val relations = remember(store.relations) { RelationEdge.dedupe(store.relations) }
    val ids = remember(store.tickets) { store.tickets.map { it.id }.toSet() }
    LaunchedEffect(ids, store.relationsVersion, store.isOnline) {
        // Links that couldn't be loaded are asked for again, for as long as the graph is open.
        while (store.isOnline && !store.loadRelations()) delay(15_000)
    }

    BoxWithConstraints(modifier.fillMaxSize().clipToBounds()) {
        val density = LocalDensity.current.density
        val window = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val layout = remember(store.tickets, maxWidth, collapsed) { GraphLayout.build(store.tickets, maxWidth.value, collapsed) }
        val view = remember(density) { Viewport(density) }
        SideEffect { view.content = layout.size; view.window = window }
        val links = remember(relations, layout) { relations.filter { it.from in layout.positions && it.to in layout.positions } }
        val connected = remember(spotlight, links, layout) {
            spotlight?.let { id ->
                (links.map { it.from to it.to } + layout.parentEdges).filter { it.first == id || it.second == id }
                    .flatMap { listOf(it.first, it.second) }.toSet() + id
            }
        }
        // Big boards have hundreds of tickets, so only the ones on screen are drawn.
        val nodes by remember(layout, window, view) {
            derivedStateOf {
                val visible = view.visible(window)
                layout.nodes.filter { visible.contains(it.center) || visible.overlaps(it.bounds) }
            }
        }

        val pan = rememberScrollable2DState { view.pan(it) }

        Box(
            Modifier.fillMaxSize()
                .pinch(view)
                .scrollable2D(pan)
                .pointerInput(Unit) { detectTapGestures { spotlight = null } },
        ) {
            GraphLines(layout, links, spotlight, view)
            Box(
                Modifier.graphicsLayer {
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = view.scale
                    scaleY = view.scale
                    translationX = view.offset.x
                    translationY = view.offset.y
                },
            ) {
                nodes.forEach { node ->
                    key(node.ticket.id) {
                        NodeCard(
                            store, node, node.ticket.id in collapsed,
                            isLit = connected == null || node.ticket.id in connected,
                            isSelected = spotlight == node.ticket.id,
                            onToggle = {
                                val id = node.ticket.id
                                collapsed = if (id in collapsed) collapsed - id else collapsed + id
                                preferences[COLLAPSED] = collapsed.sorted().joinToString(",")
                                spotlight = null
                            },
                            onClick = { if (spotlight == node.ticket.id) open.show(node.ticket.id) else spotlight = node.ticket.id },
                        )
                    }
                }
            }
        }

        fun zoomTo(target: Float) {
            scope.launch {
                val middle = Offset(window.width / 2, window.height / 2)
                animate(view.scale, target.coerceIn(Viewport.MIN, Viewport.MAX)) { value, _ -> view.zoom(value, middle) }
            }
        }
        Controls(
            view.scale, ::zoomTo, layout.parentEdges.isNotEmpty(), links.map { it.type }.toSet(),
            Modifier.align(Alignment.BottomEnd).padding(16.dp),
        )
    }
}

private val GraphLayout.Node.bounds
    get() = Rect(
        center - Offset(GraphLayout.NODE_WIDTH / 2, GraphLayout.NODE_HEIGHT / 2),
        Size(GraphLayout.NODE_WIDTH, GraphLayout.NODE_HEIGHT),
    )

/** Takes every touch with two or more fingers before the panning, or a ticket, can see it. */
private fun Modifier.pinch(view: Viewport) = pointerInput(view) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.changes.count { it.pressed && it.previousPressed } >= 2) {
                view.pan(event.calculatePan())
                view.zoom(view.scale * event.calculateZoom(), event.calculateCentroid())
                event.changes.forEach { it.consume() }
            }
        } while (event.changes.any { it.pressed })
    }
}

private fun tint(id: String) = Color.hsv(GraphLayout.hue(id), 0.55f, 0.72f)

@Composable
private fun GraphLines(layout: GraphLayout, links: List<RelationEdge>, spotlight: String?, view: Viewport) {
    val line = MaterialTheme.colorScheme.onSurfaceVariant
    val linkColors = RelationType.entries.associateWith { it.color.readable() }
    // Drawn in dp units; the scale below turns them into pixels.
    Canvas(Modifier.fillMaxSize()) {
        translate(view.offset.x, view.offset.y) {
            scale(view.scale * density, Offset.Zero) {
                for (cluster in layout.clusters) if (cluster.ticket.type == TicketType.Epic) {
                    val color = tint(cluster.ticket.id)
                    drawRoundRect(color.copy(alpha = 0.10f), cluster.rect.topLeft, cluster.rect.size, CornerRadius(18f))
                    drawRoundRect(color.copy(alpha = 0.40f), cluster.rect.topLeft, cluster.rect.size, CornerRadius(18f), Stroke(1f))
                }
                fun isLit(from: String, to: String) = spotlight == null || from == spotlight || to == spotlight
                for ((from, to) in layout.parentEdges) {
                    val start = layout.positions.getValue(from) + Offset(0f, GraphLayout.NODE_HEIGHT / 2)
                    val end = layout.positions.getValue(to) - Offset(0f, GraphLayout.NODE_HEIGHT / 2)
                    val middle = (start.y + end.y) / 2
                    val path = Path().apply {
                        moveTo(start.x, start.y)
                        cubicTo(start.x, middle, end.x, middle, end.x, end.y)
                    }
                    drawPath(path, line.copy(alpha = if (isLit(from, to)) 0.55f else 0.07f), style = Stroke(1.6f))
                }
                for (link in links) {
                    val color = linkColors.getValue(link.type).copy(alpha = if (isLit(link.from, link.to)) 0.9f else 0.06f)
                    drawLink(layout.positions.getValue(link.from), layout.positions.getValue(link.to), color, link.type.directional)
                }
            }
        }
    }
}

/** A bowed, dashed line between two tickets, with an arrowhead if the link has a direction. */
private fun DrawScope.drawLink(from: Offset, to: Offset, color: Color, arrow: Boolean) {
    val between = to - from
    val length = maxOf(between.getDistance(), 1f)
    val bow = (length * 0.12f).coerceIn(18f, 70f)
    val control = (from + to) / 2f + Offset(-between.y, between.x) / length * bow
    val path = Path().apply {
        moveTo(from.x, from.y)
        quadraticTo(control.x, control.y, to.x, to.y)
    }
    drawPath(path, color, style = Stroke(1.6f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))))
    if (!arrow) return
    val exit = to - control
    val direction = exit / maxOf(hypot(exit.x, exit.y), 0.001f)
    // Where the line meets the edge of the ticket, whichever side that is.
    val inset = minOf(
        GraphLayout.NODE_WIDTH / 2 / maxOf(abs(direction.x), 0.001f),
        GraphLayout.NODE_HEIGHT / 2 / maxOf(abs(direction.y), 0.001f),
    )
    val tip = to - direction * (inset + 4)
    val angle = atan2(direction.y, direction.x)
    fun wing(turn: Float) = tip - Offset(cos(angle + turn), sin(angle + turn)) * 8f
    val spread = (PI / 7).toFloat()
    val left = wing(-spread)
    val right = wing(spread)
    drawPath(Path().apply { moveTo(left.x, left.y); lineTo(tip.x, tip.y); lineTo(right.x, right.y) }, color, style = Stroke(1.8f))
}

@Composable
private fun NodeCard(
    store: AppStore,
    node: GraphLayout.Node,
    isCollapsed: Boolean,
    isLit: Boolean,
    isSelected: Boolean,
    onToggle: () -> Unit,
    onClick: () -> Unit,
) {
    val ticket = node.ticket
    val colors = MaterialTheme.colorScheme
    val isEpic = ticket.type == TicketType.Epic
    val corner = node.bounds.topLeft
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = Modifier.offset(corner.x.dp, corner.y.dp).size(GraphLayout.NODE_WIDTH.dp, GraphLayout.NODE_HEIGHT.dp)
            .alpha(if (isLit) 1f else 0.22f).semantics { selected = isSelected },
        onClick = onClick,
        shape = shape,
        color = colors.surfaceContainerHigh,
        border = when {
            isSelected -> BorderStroke(2.dp, colors.primary)
            isEpic -> BorderStroke(1.5.dp, tint(ticket.id).copy(alpha = 0.7f))
            else -> BorderStroke(1.dp, colors.outlineVariant)
        },
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (node.childCount > 0) ExactTouchArea {
                    Box(Modifier.size(32.dp, 26.dp).clickable(onClick = onToggle), Alignment.Center) {
                        Icon(
                            if (isCollapsed) Icons.Outlined.ChevronRight else Icons.Outlined.ExpandMore,
                            if (isCollapsed) "Show the tickets inside" else "Hide the tickets inside",
                            Modifier.size(20.dp), colors.onSurfaceVariant,
                        )
                    }
                }
                Icon(ticket.type.icon, ticket.type.label, Modifier.size(15.dp), ticket.type.color.readable())
                Text(ticket.id, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                if (isEpic && node.childCount > 0) Tag("${node.childCount}", color = ticket.type.color)
                val status = store.columns.firstOrNull { it.id == ticket.status }
                Box(
                    Modifier.size(9.dp).background(columnColor(status?.color.orEmpty()), CircleShape)
                        .semantics { this[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription] = listOf(store.statusLabel(ticket.status)) },
                )
            }
            Text(ticket.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Android widens small touch areas to 48 dp. Here that would cover the start of the ticket's title. */
@Composable
private fun ExactTouchArea(content: @Composable () -> Unit) {
    val base = LocalViewConfiguration.current
    val exact = remember(base) {
        object : ViewConfiguration by base {
            override val minimumTouchTargetSize = DpSize.Zero
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides exact, content = content)
}

@Composable
private fun Controls(scale: Float, onZoom: (Float) -> Unit, hasParents: Boolean, types: Set<RelationType>, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier, RoundedCornerShape(16.dp), colors.surfaceContainerHighest, shadowElevation = 3.dp) {
        Column(Modifier.width(IntrinsicSize.Max)) {
            Row {
                IconButton({ onZoom(scale - 0.2f) }, enabled = scale > Viewport.MIN + 0.001f) { Icon(Icons.Outlined.Remove, "Zoom out") }
                IconButton({ onZoom(1f) }, enabled = scale !in 0.999f..1.001f) { Icon(Icons.Outlined.FitScreen, "Actual size") }
                IconButton({ onZoom(scale + 0.2f) }, enabled = scale < Viewport.MAX - 0.001f) { Icon(Icons.Outlined.Add, "Zoom in") }
            }
            if (hasParents || types.isNotEmpty()) {
                HorizontalDivider(color = colors.outlineVariant)
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (hasParents) LegendRow("Epic → ticket", colors.onSurfaceVariant, dashed = false)
                    listOf(RelationType.Blocks, RelationType.RelatesTo, RelationType.Duplicates).filter { it in types }
                        .forEach { LegendRow(it.label, it.color.readable(), dashed = true) }
                }
            }
        }
    }
}

@Composable
private fun LegendRow(label: String, color: Color, dashed: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(22.dp, 2.dp).clearAndSetSemantics { }) {
            val dashes = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null
            drawLine(color, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), size.height, pathEffect = dashes)
        }
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

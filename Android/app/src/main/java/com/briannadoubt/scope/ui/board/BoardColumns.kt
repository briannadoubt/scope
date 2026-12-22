package com.briannadoubt.scope.ui.board

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import com.briannadoubt.scope.model.BoardColumn
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.model.inColumn
import com.briannadoubt.scope.net.userMessage
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.ui.TicketTags
import com.briannadoubt.scope.ui.columnColor
import com.briannadoubt.scope.ui.ticket.OpenTicket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** The card being held: first its menu opens, then moving the finger picks it up. All positions are in the root's pixels. */
@Stable
private class CardDrag {
    var menuFor by mutableStateOf<String?>(null)
    var ticket by mutableStateOf<Ticket?>(null)
    var finger by mutableStateOf(Offset.Zero)

    /** Where on the card the finger went down, so the card doesn't jump to it. */
    var grip = Offset.Zero
    val columns = mutableStateMapOf<String, Rect>()

    val target: String? by derivedStateOf {
        if (ticket == null) null else columns.entries.firstOrNull { finger.x >= it.value.left && finger.x < it.value.right }?.key
    }

    fun end() {
        ticket = null
    }
}

@Composable
fun BoardColumns(store: AppStore, open: OpenTicket, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val drag = remember { CardDrag() }
    var problem by remember { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()
    var area by remember { mutableStateOf(Rect.Zero) }
    val edge = with(LocalDensity.current) { 56.dp.toPx() }

    fun move(id: String, status: String) {
        scope.launch {
            try {
                store.moveTicket(id, status)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                problem = e.userMessage
            }
        }
    }

    // Holding a card at the side of the screen brings the next column in.
    LaunchedEffect(drag.ticket != null) {
        while (drag.ticket != null) {
            withFrameNanos { }
            val push = when {
                drag.finger.x > area.right - edge -> drag.finger.x - (area.right - edge)
                drag.finger.x < area.left + edge -> drag.finger.x - (area.left + edge)
                else -> 0f
            }
            if (push != 0f) scroll.scrollBy((push / edge).coerceIn(-1f, 1f) * edge / 5)
        }
    }

    BoxWithConstraints(modifier.fillMaxSize().onGloballyPositioned { area = it.boundsInRoot() }) {
        // A phone shows the edge of the next column, so it is clear there is one.
        val width = min(300.dp, maxWidth - 48.dp)
        val density = LocalDensity.current
        // Opening a ticket beside the board takes some of its room. Keep the ticket's column in sight.
        LaunchedEffect(open.id, constraints.maxWidth) {
            val status = store.tickets.firstOrNull { it.id == open.id }?.status ?: return@LaunchedEffect
            val index = store.columns.indexOfFirst { it.id == status }.takeIf { it >= 0 } ?: return@LaunchedEffect
            with(density) {
                val left = ((width + 12.dp) * index).roundToPx()
                val right = left + (width + 32.dp).roundToPx() - constraints.maxWidth
                if (scroll.value > left) scroll.animateScrollTo(left) else if (scroll.value < right) scroll.animateScrollTo(right)
            }
        }
        Row(
            Modifier.fillMaxHeight().horizontalScroll(scroll).padding(horizontal = 16.dp).padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            for (column in store.columns) {
                val tickets = remember(store.tickets, column.id) { store.tickets.inColumn(column.id) }
                ColumnView(store, open, drag, column, tickets, Modifier.width(width), ::move)
            }
        }
        drag.ticket?.let { ticket ->
            val at = drag.finger - drag.grip - area.topLeft
            CardFace(
                ticket,
                Modifier.offset { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }.width(width - 16.dp),
                lifted = true,
            )
        }
    }

    problem?.let {
        AlertDialog(
            onDismissRequest = { problem = null },
            title = { Text("Couldn't move the ticket") },
            text = { Text(it) },
            confirmButton = { TextButton({ problem = null }) { Text("OK") } },
        )
    }
}

@Composable
private fun ColumnView(
    store: AppStore,
    open: OpenTicket,
    drag: CardDrag,
    column: BoardColumn,
    tickets: List<Ticket>,
    modifier: Modifier,
    onMove: (String, String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val isTarget = drag.target == column.id && drag.ticket?.status != column.id
    val shape = RoundedCornerShape(16.dp)
    DisposableEffect(column.id) { onDispose { drag.columns.remove(column.id) } }
    Column(
        modifier.fillMaxHeight().clip(shape)
            .background(if (isTarget) colors.primaryContainer else colors.surfaceContainer)
            .border(2.dp, if (isTarget) colors.primary else Color.Transparent, shape)
            .onGloballyPositioned { drag.columns[column.id] = it.boundsInRoot() },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp).semantics(mergeDescendants = true) { heading() },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(10.dp).background(columnColor(column.color), CircleShape))
            Text(column.label, Modifier.weight(1f, fill = false), fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${tickets.size}", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (tickets.isEmpty()) item {
                Text(
                    "No tickets", Modifier.padding(horizontal = 6.dp, vertical = 12.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                )
            }
            items(tickets, key = { it.id }) { TicketCard(store, open, drag, it, onMove) }
        }
    }
}

@Composable
private fun TicketCard(store: AppStore, open: OpenTicket, drag: CardDrag, ticket: Ticket, onMove: (String, String) -> Unit) {
    val haptics = LocalHapticFeedback.current
    val current by rememberUpdatedState(ticket)
    var place by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val others = store.columns.filter { it.id != ticket.status }
    val canMove = store.canEdit && others.isNotEmpty()

    // A live update can take away the card that is being held.
    DisposableEffect(ticket.id) {
        onDispose { if (drag.ticket?.id == ticket.id) drag.end() }
    }

    val holding = if (!canMove) Modifier else Modifier.pointerInput(ticket.id) {
        var pull = Offset.Zero
        detectDragGesturesAfterLongPress(
            onDragStart = { at ->
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                pull = Offset.Zero
                drag.grip = at
                drag.menuFor = current.id
            },
            onDrag = { change, amount ->
                pull += amount
                if (drag.ticket == null && pull.getDistance() > viewConfiguration.touchSlop) {
                    drag.menuFor = null
                    drag.ticket = current
                }
                if (drag.ticket != null) place?.takeIf { it.isAttached }?.let { drag.finger = it.positionInRoot() + change.position }
            },
            onDragEnd = {
                val target = drag.target
                val moved = drag.ticket
                drag.end()
                if (moved != null && target != null) onMove(moved.id, target)
            },
            onDragCancel = drag::end,
        )
    }

    Box(Modifier.onGloballyPositioned { place = it }) {
        CardFace(
            ticket,
            Modifier.fillMaxWidth().alpha(if (drag.ticket?.id == ticket.id) 0.35f else 1f)
                .clip(CardShape)
                .clickable { open.show(ticket.id) }
                .then(holding)
                .semantics {
                    if (canMove) customActions = others.map { column ->
                        CustomAccessibilityAction("Move to ${column.label}") { onMove(ticket.id, column.id); true }
                    }
                },
            isOpen = open.id == ticket.id,
        )
        DropdownMenu(drag.menuFor == ticket.id && canMove, { drag.menuFor = null }) {
            Text(
                "Move to", Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            others.forEach { column ->
                DropdownMenuItem(
                    text = { Text(column.label) },
                    leadingIcon = { Box(Modifier.size(10.dp).background(columnColor(column.color), CircleShape)) },
                    onClick = { drag.menuFor = null; onMove(ticket.id, column.id) },
                )
            }
        }
    }
}

private val CardShape = RoundedCornerShape(12.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardFace(ticket: Ticket, modifier: Modifier = Modifier, isOpen: Boolean = false, lifted: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier, CardShape, color = if (lifted) colors.surfaceContainerHighest else colors.surfaceBright,
        shadowElevation = if (lifted) 12.dp else 0.dp,
        border = androidx.compose.foundation.BorderStroke(if (isOpen) 2.dp else 1.dp, if (isOpen) colors.primary else colors.outlineVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ticket.title, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TicketTags(ticket)
            }
        }
    }
}

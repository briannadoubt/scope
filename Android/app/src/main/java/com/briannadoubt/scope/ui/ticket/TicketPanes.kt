@file:OptIn(ExperimentalMaterial3AdaptiveApi::class, ExperimentalMaterial3Api::class)

package com.briannadoubt.scope.ui.ticket

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffold
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.layout.ThreePaneScaffoldValue
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirectiveWithTwoPanesOnMediumWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.briannadoubt.scope.model.HubJson
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.ui.EmptyState
import com.briannadoubt.scope.ui.Loading
import kotlinx.serialization.Serializable

/**
 * The ticket open in one tab, with its unsaved edits. Held above the tabs and panes, so
 * edits survive whichever of them is rebuilt when the device rotates, folds or resizes.
 */
@Stable
class OpenTicket private constructor(saved: Saved) {
    constructor() : this(Saved())

    @Serializable
    private data class Saved(val id: String? = null, val board: String? = null, val start: Draft? = null, val draft: Draft? = null)

    var id by mutableStateOf(saved.id)
        private set
    private var board = saved.board

    /** How the ticket looked when editing began, and what the form holds. Null when not editing. */
    var start by mutableStateOf(saved.start)
        private set
    var draft by mutableStateOf(saved.draft)
    val hasEdits get() = draft != null && draft != start
    private var waiting by mutableStateOf<Pair<String?, Unit>?>(null)
    val isAsking get() = waiting != null

    /** Opens another ticket, or none. Asks first if that would lose edits. */
    fun show(next: String?) {
        if (next == id) return
        if (hasEdits) waiting = next to Unit else go(next)
    }

    private fun go(next: String?) {
        stopEditing()
        id = next
        waiting = null
    }

    fun discard() = go(waiting?.first)

    fun keepEditing() {
        waiting = null
    }

    fun close() = go(null)

    fun edit(ticket: Ticket) {
        start = Draft(ticket)
        draft = start
    }

    fun stopEditing() {
        start = null
        draft = null
    }

    /** A ticket belongs to its board. Null means that no board is open yet, as during a launch. */
    fun follow(next: String?) {
        if (next == null || next == board) return
        if (board != null) close()
        board = next
    }

    companion object {
        val saver = Saver<OpenTicket, String>(
            save = { HubJson.encodeToString(Saved(it.id, it.board, it.start, it.draft)) },
            restore = { text -> runCatching { OpenTicket(HubJson.decodeFromString<Saved>(text)) }.getOrElse { OpenTicket() } },
        )
    }
}

/**
 * Shows [main] alone until a ticket is open. Then the ticket sits beside it when there
 * is room, on either side of a hinge if there is one, and covers it on a phone.
 */
@Composable
fun TicketPanes(store: AppStore, open: OpenTicket, main: @Composable () -> Unit) {
    val id = open.id
    val full = calculatePaneScaffoldDirectiveWithTwoPanesOnMediumWidth(currentWindowAdaptiveInfo())
    // Tickets go beside the board, never under it. The board alone may cross a hinge.
    val directive = full.copy(maxVerticalPartitions = 1, excludedBounds = if (id == null) emptyList() else full.excludedBounds)
    val beside = directive.maxHorizontalPartitions > 1
    val shown = PaneAdaptedValue.Expanded
    val hidden = PaneAdaptedValue.Hidden

    BackHandler(id != null) { open.show(null) }
    ListDetailPaneScaffold(
        directive = directive,
        value = ThreePaneScaffoldValue(
            primary = if (id != null) shown else hidden,
            secondary = if (id == null || beside) shown else hidden,
            tertiary = hidden,
        ),
        listPane = { AnimatedPane(Modifier.preferredWidth(0.56f)) { main() } },
        detailPane = {
            AnimatedPane { if (id != null) key(id) { OpenTicketPane(store, open, id, beside) } }
        },
    )
    if (open.isAsking) DiscardDialog(open::keepEditing, open::discard)
}

@Composable
fun DiscardDialog(onKeep: () -> Unit, onDiscard: () -> Unit) = AlertDialog(
    onDismissRequest = onKeep,
    title = { Text("Discard your changes?") },
    text = { Text("This ticket has changes you haven't saved.") },
    confirmButton = { TextButton(onDiscard) { Text("Discard") } },
    dismissButton = { TextButton(onKeep) { Text("Keep editing") } },
)

@Composable
private fun OpenTicketPane(store: AppStore, open: OpenTicket, id: String, beside: Boolean) {
    var ticket by remember { mutableStateOf<Ticket?>(null) }
    val current = store.tickets.firstOrNull { it.id == id }
    LaunchedEffect(current, store.isBoardShown, store.isLoading) {
        if (current != null) ticket = current
        // The whole board is here and the ticket isn't on it: someone deleted it.
        else if (store.isBoardShown && !store.isLoading) open.close()
    }
    val shown = current ?: ticket
    if (shown != null) TicketDetail(store, open, shown, beside)
    else Scaffold(topBar = { TopAppBar({ Text(id) }, navigationIcon = { CloseTicketButton(open, beside) }) }) { padding ->
        val error = store.error
        if (error == null) Loading(Modifier.padding(padding))
        else EmptyState(Icons.Outlined.ErrorOutline, "Can't open this ticket", error, Modifier.padding(padding))
    }
}

@Composable
fun CloseTicketButton(open: OpenTicket, beside: Boolean) = IconButton({ open.show(null) }) {
    if (beside) Icon(Icons.Outlined.Close, "Close ticket") else Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
}

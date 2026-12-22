@file:OptIn(ExperimentalMaterial3AdaptiveApi::class)

package com.briannadoubt.scope.ui.ticket

import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.store.AppStore

/** Which ticket is open next to, or on top of, a board or graph. */
@Stable
class OpenTicket(id: String? = null) {
    var id by mutableStateOf(id)
        private set

    /** Set while the open ticket has edits that aren't saved. */
    var hasEdits by mutableStateOf(false)
    private var waiting by mutableStateOf<Pair<String?, Unit>?>(null)
    val isAsking get() = waiting != null

    /** Opens another ticket, or none. Asks first if that would lose edits. */
    fun show(next: String?) {
        if (next == id) return
        if (hasEdits) waiting = next to Unit else id = next
    }

    fun discard() {
        hasEdits = false
        waiting?.let { id = it.first }
        waiting = null
    }

    fun keepEditing() {
        waiting = null
    }

    companion object {
        val saver = Saver<OpenTicket, String>(save = { it.id.orEmpty() }, restore = { OpenTicket(it.ifEmpty { null }) })
    }
}

@Composable
fun rememberOpenTicket(store: AppStore): OpenTicket =
    rememberSaveable(store.selected?.id, saver = OpenTicket.saver) { OpenTicket() }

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
    if (open.isAsking) AlertDialog(
        onDismissRequest = open::keepEditing,
        title = { Text("Discard your changes?") },
        text = { Text("This ticket has changes you haven't saved.") },
        confirmButton = { TextButton(open::discard) { Text("Discard") } },
        dismissButton = { TextButton(open::keepEditing) { Text("Keep editing") } },
    )
}

@Composable
private fun OpenTicketPane(store: AppStore, open: OpenTicket, id: String, beside: Boolean) {
    var ticket by androidx.compose.runtime.remember { mutableStateOf<Ticket?>(null) }
    val current = store.tickets.firstOrNull { it.id == id }
    LaunchedEffect(current, store.tickets.isEmpty()) {
        if (current != null) ticket = current
        else if (store.tickets.isNotEmpty() || ticket != null && !store.isLoading) {
            // Someone deleted it.
            open.hasEdits = false
            open.show(null)
        }
    }
    (current ?: ticket)?.let { TicketDetail(store, open, it, beside) }
}

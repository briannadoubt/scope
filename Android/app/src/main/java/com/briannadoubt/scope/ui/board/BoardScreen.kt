@file:OptIn(ExperimentalMaterial3Api::class)

package com.briannadoubt.scope.ui.board

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.model.Workspace
import com.briannadoubt.scope.net.userMessage
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.ui.BoardMenu
import com.briannadoubt.scope.ui.EmptyState
import com.briannadoubt.scope.ui.Loading
import com.briannadoubt.scope.ui.Tag
import com.briannadoubt.scope.ui.TicketTags
import com.briannadoubt.scope.ui.ticket.NewTicketDialog
import com.briannadoubt.scope.ui.ticket.OpenTicket
import com.briannadoubt.scope.ui.ticket.TicketPanes
import com.briannadoubt.scope.ui.ticket.statusLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun BoardScreen(store: AppStore, open: OpenTicket, onSwitch: (Workspace) -> Unit) {
    TicketPanes(store, open) { Board(store, open, onSwitch) }
}

@Composable
private fun Board(store: AppStore, open: OpenTicket, onSwitch: (Workspace) -> Unit) {
    var isCreating by rememberSaveable { mutableStateOf(false) }
    // Null while the search field is closed. Another board starts without a search.
    var query by rememberSaveable(store.selected?.id) { mutableStateOf<String?>(null) }
    val search = query

    BackHandler(search != null && open.id == null) { query = null }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { if (search == null) BoardMenu(store, onSwitch) else SearchField(search) { query = it } },
                navigationIcon = {
                    if (search != null) IconButton({ query = null }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close search") }
                },
                actions = {
                    if (search == null) {
                        IconButton({ query = "" }, enabled = store.selected != null) { Icon(Icons.Outlined.Search, "Search") }
                        IconButton({ isCreating = true }, enabled = store.canEdit) { Icon(Icons.Outlined.Add, "New ticket") }
                    }
                },
            )
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        val board = store.selected
        val error = store.error
        when {
            !search.isNullOrBlank() -> SearchResults(store, search, open, modifier)
            board == null && error == null && !store.hasLoadedWorkspaces -> Loading(modifier)
            board == null -> EmptyState(Icons.Outlined.Dashboard, "No board to show", error ?: "This hub has no boards yet. Run “scope init” in a project to make one.", modifier) {
                Button({ store.task("boards").run { store.loadWorkspaces() } }, enabled = !store.task("boards").isRunning) { Text("Try again") }
            }
            store.tickets.isNotEmpty() -> BoardColumns(store, open, modifier)
            // A saved copy with nothing in it is still an empty board.
            error != null && store.savedCopyDate == null -> CantOpen(store, error, modifier)
            store.isLoading || !store.isBoardShown -> Loading(modifier)
            else -> EmptyBoard(board, store.canEdit, modifier) { isCreating = true }
        }
    }
    if (isCreating) NewTicketDialog(store) { isCreating = false }
}

@Composable
private fun CantOpen(store: AppStore, error: String, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    EmptyState(Icons.Outlined.ErrorOutline, "Can't open this board", error, modifier) {
        // Reading the same file again gives the same answer.
        if (store.selected?.isOnThisDevice == true) return@EmptyState
        Button({ scope.launch { store.loadTickets() } }, enabled = !store.isLoading) { Text("Try again") }
    }
}

@Composable
private fun EmptyBoard(board: Workspace, canEdit: Boolean, modifier: Modifier, onCreate: () -> Unit) {
    // Agents work through a hub, so a board of this device's own is planned by hand.
    if (board.isOnThisDevice) {
        EmptyState(
            Icons.Outlined.Layers, "Add your first ticket",
            "Everything you add is kept on this device, and works without a connection.", modifier,
        ) { Button(onCreate, Modifier.fillMaxWidth(), enabled = canEdit) { Text("Add a ticket") } }
        return
    }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var isCopied by remember { mutableStateOf(false) }
    EmptyState(
        Icons.Outlined.AutoAwesome, "Plan your first epic",
        "Ask your coding agent to fill this board, or add a ticket yourself.", modifier,
    ) {
        Button(
            onClick = {
                scope.launch {
                    clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Scope prompt", starterPrompt(board))))
                    isCopied = true
                    delay(2_000)
                    isCopied = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (isCopied) "Prompt copied" else "Plan with your agent") }
        OutlinedButton(onCreate, Modifier.fillMaxWidth(), enabled = canEdit) { Text("Add a ticket manually") }
    }
}

internal fun starterPrompt(board: Workspace): String {
    val key = board.key?.takeIf { it.isNotEmpty() }?.let { " (workspace key `$it`)" }.orEmpty()
    return """
        Plan an epic for ${board.displayName}$key using the Scope CLI.

        - Create an epic that captures the next meaningful body of work.
        - Break it down into stories (and bugs, where relevant) underneath it.
        - Use `scope ticket create … -t epic|story|bug --parent <epic>` and link related tickets with `scope link add`.
        - When you're done, show me the resulting board with `scope --json ticket list`.
    """.trimIndent()
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (query.isEmpty()) focus.requestFocus() }
    TextField(
        query, onChange, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge,
        placeholder = { Text("Search tickets, comments, @assignee…", maxLines = 1) },
        trailingIcon = { if (query.isNotEmpty()) IconButton({ onChange("") }) { Icon(Icons.Outlined.Close, "Clear") } },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchResults(store: AppStore, query: String, open: OpenTicket, modifier: Modifier) {
    var results by remember { mutableStateOf<List<Ticket>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var isSearching by remember { mutableStateOf(true) }
    // Searching again after a change keeps the results current.
    LaunchedEffect(query.trim(), store.tickets, store.isOnline) {
        isSearching = true
        delay(250)
        try {
            results = store.search(query)
            problem = null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            problem = e.userMessage
            results = null
        }
        isSearching = false
    }
    val found = results
    Box(modifier.fillMaxSize().imePadding(), Alignment.TopCenter) {
        when {
            problem != null -> EmptyState(Icons.Outlined.ErrorOutline, "Can't search right now", problem.orEmpty())
            found == null -> Unit
            found.isEmpty() && !isSearching ->
                EmptyState(Icons.Outlined.Search, "No results", "Nothing on this board matches “${query.trim()}”.")
            else -> LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                items(found, key = { it.id }) { ticket ->
                    Column(
                        Modifier.fillMaxWidth().clickable { open.show(ticket.id) }.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(ticket.title, fontWeight = FontWeight.Medium, maxLines = 2)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            Tag(ticket.id, mono = true)
                            TicketTags(ticket)
                            Tag(store.statusLabel(ticket.status))
                            ticket.assignee?.takeIf { it.isNotBlank() }?.let { Tag("@$it") }
                            ticket.labels.forEach { Tag(it) }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                if (found.size >= 50) item {
                    Text(
                        "Showing the first 50 matches. Refine your search to narrow it.", Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (isSearching) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

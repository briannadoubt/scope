@file:OptIn(ExperimentalMaterial3Api::class)

package com.briannadoubt.scope.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briannadoubt.scope.BuildConfig
import com.briannadoubt.scope.model.HistoryEntry
import com.briannadoubt.scope.model.Workspace
import com.briannadoubt.scope.net.userMessage
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.ui.devices.BoardMailbox
import com.briannadoubt.scope.ui.devices.DevicesSection
import com.briannadoubt.scope.ui.markdown.Markdown
import kotlinx.coroutines.CancellationException

@Composable
fun OverviewScreen(store: AppStore, onSwitch: (Workspace) -> Unit) {
    LaunchedEffect(Unit) { store.loadWorkspaces() }
    Scaffold(topBar = { TopAppBar({ BoardMenu(store, onSwitch) }) }) { padding ->
        val board = store.selected
        if (board == null) {
            EmptyState(Icons.Outlined.Folder, "No board selected", "Choose a board from the menu above.", Modifier.padding(padding))
            return@Scaffold
        }
        Page(Modifier.padding(padding)) {
            Section("Board") {
                board.key?.takeIf { it.isNotEmpty() }?.let { Fact("Key", it) }
                Fact("Name", board.displayName)
                Fact("Kept", if (board.isOnThisDevice) "On this device" else if (store.isOnlineBoard(board)) "Online" else "On the hub's computer")
                board.role?.let { role -> Fact("Your role", role.replaceFirstChar { it.uppercase() }) }
                board.scopeDir?.let { Fact("Folder", it) }
            }
            board.description?.takeIf { it.isNotBlank() }?.let { Section("Description") { Text(it) } }
            board.overview?.takeIf { it.isNotBlank() }?.let { Section("Overview") { Markdown(it) } }
            if (board.isOnThisDevice) {
                BoardMailbox(store, board)
                DeviceBoardActions(store, board)
            }
        }
    }
}

@Composable
private fun DeviceBoardActions(store: AppStore, board: Workspace) {
    val task = store.task("board ${board.id}")
    // The new name while it is being typed.
    var name by rememberSaveable { mutableStateOf<String?>(null) }
    var isDeleting by rememberSaveable { mutableStateOf(false) }
    task.problem?.let { ErrorNote(it, task::clear) }
    OutlinedButton({ name = board.displayName }, Modifier.fillMaxWidth(), enabled = store.canEdit && !task.isRunning) { Text("Rename board") }
    OutlinedButton(
        { isDeleting = true }, Modifier.fillMaxWidth(), enabled = !task.isRunning,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) { Text("Delete board") }
    Text(
        if (store.devices.isOn) "This board is on all your devices." else "This board is only on this device, and Android’s backups leave it out.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    name?.let { typed ->
        AlertDialog(
            onDismissRequest = { name = null },
            title = { Text("Rename board") },
            text = { OutlinedTextField(typed, { name = it }, label = { Text("Name") }, singleLine = true) },
            confirmButton = {
                TextButton({ name = null; task.run { store.renameBoard(typed.trim()) } }, enabled = typed.isNotBlank()) { Text("Rename") }
            },
            dismissButton = { TextButton({ name = null }) { Text("Cancel") } },
        )
    }
    if (isDeleting) AlertDialog(
        onDismissRequest = { isDeleting = false },
        title = { Text("Delete “${board.displayName}”?") },
        text = {
            val place = if (store.devices.isOn) "all your devices" else "this device"
            Text("Its tickets and history are deleted from $place. This can’t be undone.")
        },
        confirmButton = {
            TextButton({ isDeleting = false; task.run { store.deleteBoard() } }) {
                Text("Delete board", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton({ isDeleting = false }) { Text("Cancel") } },
    )
}

@Composable
fun HistoryScreen(store: AppStore, onSwitch: (Workspace) -> Unit) {
    var entries by remember(store.selected?.id) { mutableStateOf<List<HistoryEntry>?>(null) }
    var problem by remember(store.selected?.id) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(store.selected?.id, store.tickets, attempt) {
        if (store.selected == null) return@LaunchedEffect
        try {
            entries = store.loadHistory().entries
            problem = null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            problem = e.userMessage
        }
    }
    Scaffold(topBar = { TopAppBar({ BoardMenu(store, onSwitch) }) }) { padding ->
        val modifier = Modifier.padding(padding)
        val list = entries
        val message = problem
        when {
            store.selected == null -> EmptyState(Icons.Outlined.History, "No board selected", "Choose a board to see its history.", modifier)
            list.isNullOrEmpty() && message != null -> EmptyState(Icons.Outlined.WifiOff, "Can't load the history", message, modifier) {
                Button({ attempt++ }) { Text("Try again") }
            }
            list == null -> Loading(modifier)
            list.isEmpty() -> EmptyState(Icons.Outlined.History, "No history", "Changes to this board will show up here.", modifier)
            else -> Box(modifier.fillMaxSize(), Alignment.TopCenter) {
                LazyColumn(Modifier.widthIn(max = 720.dp), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                    items(list, key = { it.id }) { entry ->
                        HistoryRow(entry)
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(entry: HistoryEntry) {
    val small = MaterialTheme.typography.bodySmall
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                entry.ticketTitle ?: entry.ticketId, Modifier.weight(1f), fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(DateUtils.getRelativeTimeSpanString(entry.changedAt.toEpochMilli()).toString(), style = small, color = quiet)
        }
        Text(
            "${entry.field}: ${entry.oldValue ?: "—"} → ${entry.newValue ?: "—"}",
            style = MaterialTheme.typography.bodyMedium, color = quiet, maxLines = 4, overflow = TextOverflow.Ellipsis,
        )
        entry.changedBy?.let { Text("by $it", style = small, color = quiet) }
    }
}

@Composable
fun SettingsScreen(store: AppStore, hasEdits: Boolean, onSwitch: (Workspace) -> Unit, onConnect: () -> Unit) {
    var leaving by remember { mutableStateOf(false) }
    Scaffold(topBar = { TopAppBar({ Text("Settings") }) }) { padding ->
        Page(Modifier.padding(padding)) {
            DevicesSection(store)
            val hub = store.client
            Section("Hub") {
                if (hub == null) {
                    OutlinedButton(onConnect, Modifier.fillMaxWidth()) { Text("Connect to a hub") }
                    return@Section
                }
                Fact("Address", hub.baseUrl.toString().trimEnd('/'))
                Fact("Status", if (store.isOnline) "Connected" else "Offline")
                store.hubMeta?.version?.takeIf { it.isNotEmpty() }?.let { Fact("Hub version", it) }
                store.hubMeta?.remoteSyncDescription?.let { Fact("Remote task sync", it) }
            }
            if (store.allBoards.isNotEmpty()) Section("Board") {
                Choice("Open board", store.selected, store.allBoards, { it?.displayName ?: "None" }) { it?.let(onSwitch) }
            }
            if (hub != null) OutlinedButton({ leaving = true }, Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text("Disconnect")
            }
            Text("Scope ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (leaving) AlertDialog(
        onDismissRequest = { leaving = false },
        title = { Text("Disconnect from this hub?") },
        text = {
            val edits = if (hasEdits) " Your unsaved changes to a ticket will be lost." else ""
            Text("This removes the saved key and the copies of the hub’s boards from this device. Nothing on the hub changes.$edits")
        },
        confirmButton = { TextButton({ leaving = false; store.disconnect() }) { Text("Disconnect") } },
        dismissButton = { TextButton({ leaving = false }) { Text("Cancel") } },
    )
}

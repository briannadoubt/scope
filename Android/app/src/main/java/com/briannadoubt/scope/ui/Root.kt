@file:OptIn(ExperimentalMaterial3Api::class)

package com.briannadoubt.scope.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material.icons.outlined.ViewKanban
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.briannadoubt.scope.model.Workspace
import com.briannadoubt.scope.net.Pairing
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.store.KeyValues
import com.briannadoubt.scope.ui.board.BoardScreen
import com.briannadoubt.scope.ui.connect.ConnectScreen
import com.briannadoubt.scope.ui.connect.StartBoardDialog
import com.briannadoubt.scope.ui.connect.WelcomeScreen
import com.briannadoubt.scope.ui.devices.AddDeviceDialog
import com.briannadoubt.scope.ui.devices.OwnerCheck
import com.briannadoubt.scope.ui.graph.GraphScreen
import com.briannadoubt.scope.ui.ticket.DiscardDialog
import com.briannadoubt.scope.ui.ticket.OpenTicket

private enum class Tab(val label: String, val icon: ImageVector) {
    Board("Board", Icons.Outlined.ViewKanban),
    Graph("Graph", Icons.Outlined.AccountTree),
    Overview("Overview", Icons.Outlined.Description),
    History("History", Icons.Outlined.History),
    Settings("Settings", Icons.Outlined.Settings),
}

@Composable
fun ScopeRoot(store: AppStore, pairing: Pairing, preferences: KeyValues) {
    var isConnecting by rememberSaveable { mutableStateOf(false) }
    // Keeps the open tab and ticket while another screen is on top.
    val saved = rememberSaveableStateHolder()
    val connect = { isConnecting = true }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when {
            !store.isReady -> Unit
            isConnecting -> ConnectScreen(store, pairing) { isConnecting = false }
            store.client == null && store.boardsOnThisDevice.isEmpty() -> WelcomeScreen(store, connect)
            else -> saved.SaveableStateProvider("tabs") { Tabs(store, preferences, connect) }
        }
        store.adding?.let { AddDeviceDialog(it, store::stopAdding) }
        OwnerCheck(store.owner)
    }
}

@Composable
private fun Tabs(store: AppStore, preferences: KeyValues, onConnect: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(Tab.Board) }
    val saved = rememberSaveableStateHolder()
    val offline = store.offlineMessage()
    // Held here, so that switching boards knows about edits in a tab that isn't on screen.
    val onBoard = rememberSaveable(saver = OpenTicket.saver) { OpenTicket() }
    val onGraph = rememberSaveable(saver = OpenTicket.saver) { OpenTicket() }
    val hasEdits = onBoard.hasEdits || onGraph.hasEdits
    // What would close a ticket with unsaved edits, until the user agrees.
    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    val leave = { next: () -> Unit -> if (hasEdits) leaving = next else next() }
    val onSwitch = { board: Workspace -> if (board.id != store.selected?.id) leave { store.open(board) } }
    LaunchedEffect(store.selected?.id) {
        onBoard.follow(store.selected?.id)
        onGraph.follow(store.selected?.id)
    }
    Column(Modifier.fillMaxSize()) {
        // The banner takes its own space, so it never covers a title.
        AnimatedVisibility(offline != null, enter = expandVertically(), exit = shrinkVertically()) {
            OfflineBanner(remember { mutableStateOf("") }.apply { offline?.let { value = it } }.value)
        }
        val insets = if (offline != null) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier
        Box(Modifier.weight(1f).then(insets)) {
            // A phone on its side has little height to spare, so its tabs go beside the board.
            val height = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
            val layoutType =
                if (height < 480.dp) NavigationSuiteType.NavigationRail
                else NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())
            NavigationSuiteScaffold(
                layoutType = layoutType,
                navigationSuiteItems = {
                    Tab.entries.forEach { item ->
                        item(
                            selected = tab == item, onClick = { tab = item },
                            icon = { Icon(item.icon, null) }, label = { Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                },
            ) {
                saved.SaveableStateProvider(tab) {
                    when (tab) {
                        Tab.Board -> BoardScreen(store, onBoard, onSwitch)
                        Tab.Graph -> GraphScreen(store, onGraph, preferences, onSwitch)
                        Tab.Overview -> OverviewScreen(store, onSwitch)
                        Tab.History -> HistoryScreen(store, onSwitch)
                        Tab.Settings -> SettingsScreen(store, hasEdits, onSwitch) { leave(onConnect) }
                    }
                }
            }
        }
    }
    leaving?.let { next ->
        DiscardDialog(onKeep = { leaving = null }) {
            onBoard.stopEditing()
            onGraph.stopEditing()
            leaving = null
            next()
        }
    }
}

private fun AppStore.offlineMessage(): String? {
    val saved = savedCopyDate
    return when {
        selected?.isOnThisDevice == true || client == null -> null
        isOnline -> error?.takeIf { saved != null }
        saved == null -> "Offline. Reconnecting…"
        else -> "Offline. Read-only copy from ${saved.shortText()}."
    }
}

@Composable
private fun OfflineBanner(message: String) {
    // The banner is dark in both themes, so the clock above it has to be light.
    val view = LocalView.current
    val isDark = isSystemInDarkTheme()
    DisposableEffect(isDark) {
        val bars = view.context.findActivity()?.window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.isAppearanceLightStatusBars = false
        onDispose { bars?.isAppearanceLightStatusBars = !isDark }
    }
    Row(
        Modifier.fillMaxWidth().background(Color(0xFF9A4A00)).windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.WifiOff, null, Modifier.size(18.dp), Color.White)
        Text(message, color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}

private tailrec fun Context.findActivity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.findActivity()

/** Shows which board is open and where it is kept, and switches between boards. */
@Composable
fun BoardMenu(store: AppStore, onSwitch: (Workspace) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var isStarting by rememberSaveable { mutableStateOf(false) }
    val board = store.selected
    Box {
        TextButton({ open = true }, Modifier.semantics { contentDescription = "Switch board" }) {
            if (board != null) {
                BoardPlaceIcon(store, board)
                board.key?.takeIf { it.isNotEmpty() }?.let { Tag(it, Modifier.padding(start = 8.dp), mono = true) }
            }
            Text(
                board?.displayName ?: "Choose a board", Modifier.padding(horizontal = 8.dp).weight(1f, fill = false),
                style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Icon(Icons.Outlined.UnfoldMore, null, Modifier.size(18.dp))
        }
        DropdownMenu(open, { open = false }, Modifier.selectableGroup()) {
            val (online, local) = store.workspaces.partition(store::isOnlineBoard)
            listOf("On this device" to store.boardsOnThisDevice, "Online" to online, "On the hub's computer" to local).filter { it.second.isNotEmpty() }.forEach { (title, boards) ->
                Text(
                    title, Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                boards.forEach { item ->
                    DropdownMenuItem(
                        text = { Text(item.displayName) },
                        leadingIcon = { BoardPlaceIcon(store, item) },
                        trailingIcon = { if (item.id == board?.id) Icon(Icons.Outlined.Check, "Open now") },
                        onClick = { open = false; onSwitch(item) },
                    )
                }
            }
            if (store.allBoards.isNotEmpty()) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            DropdownMenuItem(
                text = { Text("New board") },
                leadingIcon = { Icon(Icons.Outlined.Add, null, Modifier.size(18.dp)) },
                onClick = { open = false; isStarting = true },
            )
        }
    }
    if (isStarting) StartBoardDialog(store, onSwitch) { isStarting = false }
}

@Composable
private fun BoardPlaceIcon(store: AppStore, board: Workspace) {
    val (icon, text) = when {
        board.isOnThisDevice -> Icons.Outlined.Smartphone to "Board on this device"
        store.isOnlineBoard(board) -> Icons.Outlined.Cloud to "Online board"
        else -> Icons.Outlined.Computer to "Board on the hub's computer"
    }
    Icon(icon, text, Modifier.size(18.dp))
}

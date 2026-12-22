package com.briannadoubt.scope.store

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.briannadoubt.scope.model.BoardColumn
import com.briannadoubt.scope.model.BoardResponse
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.HistoryResponse
import com.briannadoubt.scope.model.HubJson
import com.briannadoubt.scope.model.HubMeta
import com.briannadoubt.scope.model.RelationEdge
import com.briannadoubt.scope.model.Ticket
import com.briannadoubt.scope.model.TicketRelation
import com.briannadoubt.scope.model.TicketUpdate
import com.briannadoubt.scope.model.Workspace
import com.briannadoubt.scope.net.HubClient
import com.briannadoubt.scope.net.HubEvent
import com.briannadoubt.scope.net.HubException
import com.briannadoubt.scope.net.HubInfo
import com.briannadoubt.scope.net.HubTrust
import com.briannadoubt.scope.net.IdentityStore
import com.briannadoubt.scope.net.events
import com.briannadoubt.scope.net.isUnreachable
import com.briannadoubt.scope.net.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.Instant

/** Everything the screens show, and every change they can make. Used from the main thread. */
@Stable
class AppStore(
    private val connections: ConnectionStore,
    private val cache: BoardCache,
    private val identities: IdentityStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** False until the saved connection has been looked for, so the connect screen doesn't flash. */
    var isReady by mutableStateOf(false)
        private set
    var client by mutableStateOf<HubClient?>(null)
        private set
    var hubMeta by mutableStateOf<HubMeta?>(null)
        private set
    var workspaces by mutableStateOf<List<Workspace>>(emptyList())
        private set
    var selected by mutableStateOf<Workspace?>(null)
        private set
    var tickets by mutableStateOf<List<Ticket>>(emptyList())
        private set
    var columns by mutableStateOf(BoardColumn.defaults)
        private set
    var isLoading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** When the board on screen was saved, if it is a saved copy and not live. */
    var savedCopyDate by mutableStateOf<Instant?>(null)
        private set

    /** Goes up when relations may have changed. They aren't part of the ticket list. */
    var relationsVersion by mutableIntStateOf(0)
        private set

    /** Whether the device has a network. Set by whoever watches the network. */
    var hasNetwork by mutableStateOf(true)

    /** False after the hub, or an online board behind it, failed to answer. */
    private var hubAnswers by mutableStateOf(true)
    private var newestLoad = 0
    private var shownLoad = 0

    val isOnline: Boolean get() = hasNetwork && hubAnswers

    /** A saved copy and a viewer's board can't be changed. */
    val canEdit: Boolean get() = selected != null && isOnline && savedCopyDate == null && selected?.role != "viewer"

    /** Whether a board is kept online, not on the computer running the hub. */
    fun isOnlineBoard(workspace: Workspace): Boolean = hubMeta?.hosted == true || workspace.kind == "online"

    // Connection

    suspend fun restore() {
        try {
            val saved = withContext(io) { connections.load() } ?: return
            install(makeClient(saved, null))
            isReady = true
            loadHubMeta()
            loadWorkspaces(saved.workspaceId)
        } catch (e: HubException) {
            error = e.userMessage
        } finally {
            isReady = true
        }
    }

    /** Connects and remembers the hub, or throws and leaves everything as it was. */
    suspend fun connect(connection: SavedConnection, fingerprint: String? = null) {
        val candidate = makeClient(connection, fingerprint)
        val (meta, boards) = try {
            candidate.getText("api/meta") to candidate.getText("api/workspaces")
        } catch (e: HubException.BadStatus) {
            throw if (e.code != 401) e else HubException.Rejected(
                if (connection.pairedHubId != null) "The hub no longer accepts this device. Pair it again."
                else "The hub didn't accept that API key.",
            )
        }
        val decodedMeta = HubJson.decodeFromString<HubMeta>(meta)
        val decodedBoards = HubJson.decodeFromString<List<Workspace>>(boards)
        install(candidate)
        hubMeta = decodedMeta
        withContext(io) {
            connections.save(connection)
            cache.save(meta, "api/meta", candidate.cacheKey)
            cache.save(boards, "api/workspaces", candidate.cacheKey)
        }
        show(decodedBoards, connection.workspaceId)
    }

    fun disconnect() {
        client = null
        reset()
        hubMeta = null
        cache.clear()
        connections.clear()
    }

    private suspend fun makeClient(connection: SavedConnection, fingerprint: String?): HubClient {
        val url = connection.baseUrl.toHttpUrlOrNull() ?: throw HubException.Pairing("That isn't a hub address.")
        return withContext(io) {
            val identity = connection.pairedHubId?.let {
                identities.load(it) ?: throw HubException.Rejected("This device isn't paired with that hub any more.")
            }
            HubClient(url, connection.token?.trim()?.takeIf { it.isNotEmpty() }, HubTrust.httpClient(url, fingerprint, identity))
        }
    }

    private fun install(newClient: HubClient) {
        reset()
        client = newClient
    }

    private fun reset() {
        hubAnswers = true
        savedCopyDate = null
        workspaces = emptyList()
        selected = null
        tickets = emptyList()
        columns = BoardColumn.defaults
        error = null
        shownLoad = newestLoad
    }

    // Live updates

    /** Keeps the selected board up to date for as long as it is running. */
    suspend fun live() {
        var hadNetwork = true
        snapshotFlow { Triple(client, selected?.id, hasNetwork) }.collectLatest { (hub, board, network) ->
            if (hub == null) return@collectLatest
            if (network && !hadNetwork || board == null) {
                loadHubMeta()
                loadWorkspaces()
            }
            hadNetwork = network
            if (board == null) return@collectLatest
            loadTickets()
            coroutineScope {
                // Many events can arrive during one load. Take them together.
                val pending = mutableSetOf<HubEvent>()
                val wake = Channel<Unit>(Channel.CONFLATED)
                launch {
                    for (signal in wake) {
                        val events = pending.toSet()
                        pending.clear()
                        apply(events)
                    }
                }
                hub.events(board).collect {
                    pending += it
                    wake.trySend(Unit)
                }
            }
        }
    }

    internal suspend fun apply(events: Set<HubEvent>) {
        if (HubEvent.WorkspacesChanged in events) loadWorkspaces()
        // After a drop, a failed load is what shows the board as offline.
        if (events.any { it != HubEvent.RelationsChanged }) loadTickets()
        // A synced change doesn't say what it was, so relations may have changed too.
        if (events.any { it != HubEvent.Disconnected && it != HubEvent.WorkspacesChanged }) relationsVersion++
    }

    // Boards

    suspend fun loadHubMeta() {
        val hub = client ?: return
        try {
            val meta = loadAndSave<HubMeta>("api/meta", hub)
            if (hub === client) hubMeta = meta
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val copy = saved<HubMeta>("api/meta", hub)?.first
            if (hub !== client) return
            if (hubMeta == null) hubMeta = copy
            report(e)
        }
    }

    suspend fun loadWorkspaces(preferred: String? = null) {
        val hub = client ?: return
        try {
            val list = loadAndSave<List<Workspace>>("api/workspaces", hub)
            if (hub === client) show(list, preferred)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val copy = saved<List<Workspace>>("api/workspaces", hub)?.first
            if (hub !== client) return
            if (workspaces.isEmpty() && copy != null) show(copy, preferred)
            report(e)
        }
    }

    private suspend fun show(list: List<Workspace>, preferred: String?) {
        workspaces = list
        val current = list.firstOrNull { it.id == selected?.id }
        if (current != null) selected = current
        else select(list.firstOrNull { it.id == preferred } ?: list.firstOrNull())
    }

    suspend fun select(workspace: Workspace?) {
        if (workspace?.id == selected?.id) return
        val hub = client
        selected = workspace
        // Never leave the previous board's tickets under the new board's name.
        tickets = emptyList()
        columns = BoardColumn.defaults
        savedCopyDate = null
        error = null
        shownLoad = ++newestLoad
        withContext(io) { connections.updateWorkspace(workspace?.id) }
        if (hub != null && workspace != null) showSavedBoard(hub, workspace, shownLoad)
    }

    suspend fun loadTickets() {
        val hub = client ?: return
        val board = selected ?: return
        val load = ++newestLoad
        isLoading = true
        try {
            val response = loadAndSave<BoardResponse>("api/board", hub, board.id)
            if (load < shownLoad || hub !== client || board.id != selected?.id) return
            shownLoad = load
            columns = response.visibleColumns
            tickets = response.allTickets
            savedCopyDate = null
            hubAnswers = true
            error = null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (load < shownLoad || hub !== client || board.id != selected?.id) return
            if (savedCopyDate == null) showSavedBoard(hub, board, load)
            report(e)
        } finally {
            if (load == newestLoad) isLoading = false
        }
    }

    private suspend fun showSavedBoard(hub: HubClient, board: Workspace, load: Int) {
        val (copy, date) = saved<BoardResponse>("api/board ${board.id}", hub) ?: return
        if (hub !== client || board.id != selected?.id || load < shownLoad) return
        columns = copy.visibleColumns
        tickets = copy.allTickets
        savedCopyDate = date
    }

    private val HubClient.cacheKey get() = baseUrl.toString()

    private suspend inline fun <reified T> loadAndSave(path: String, hub: HubClient, board: String? = null): T {
        val text = hub.getText(path, board)
        return withContext(io) {
            val value = HubJson.decodeFromString<T>(text)
            // Signing out while this loaded must not leave a copy behind.
            if (hub === client) cache.save(text, listOfNotNull(path, board).joinToString(" "), hub.cacheKey)
            value
        }
    }

    private suspend inline fun <reified T> saved(name: String, hub: HubClient): Pair<T, Instant>? = withContext(io) {
        cache.load(name, hub.cacheKey)?.let { copy ->
            runCatching { HubJson.decodeFromString<T>(copy.text) }.getOrNull()?.let { it to copy.savedAt }
        }
    }

    /** Being unreachable is a state with its own banner. Anything else is an error. */
    private fun report(e: Exception) {
        if (e.isUnreachable) hubAnswers = false
        error = e.userMessage
    }

    // Tickets

    /**
     * Searches every ticket field and comment on the hub, best match first. A saved
     * copy is searched here instead, by what it holds.
     */
    suspend fun search(text: String): List<Ticket> {
        val query = text.trim()
        val hub = client
        if (query.isEmpty() || hub == null) return emptyList()
        if (!isOnline || savedCopyDate != null) {
            return tickets.filter { ticket ->
                listOfNotNull(ticket.id, ticket.title, ticket.description, ticket.assignee).any { it.contains(query, ignoreCase = true) }
            }
        }
        return hub.get("api/tickets/search", selected?.id, mapOf("q" to query))
    }

    suspend fun createTicket(create: CreateTicket): Ticket {
        val (hub, board) = writable()
        val ticket: Ticket = hub.send("POST", "api/tickets", board, create)
        if (board == selected?.id && tickets.none { it.id == ticket.id }) tickets = tickets + ticket
        return ticket
    }

    suspend fun updateTicket(id: String, update: TicketUpdate) {
        val (hub, board) = writable()
        val ticket: Ticket = hub.send("PATCH", "api/tickets/$id", board, update)
        if (board == selected?.id) tickets = tickets.map { if (it.id == id) ticket else it }
    }

    /** Moves a card to another column. Ignores one that is already there or isn't on this board. */
    suspend fun moveTicket(id: String, status: String) {
        val ticket = tickets.firstOrNull { it.id == id } ?: return
        if (ticket.status != status) updateTicket(id, TicketUpdate(status = status))
    }

    suspend fun deleteTicket(id: String) {
        val (hub, board) = writable()
        hub.delete("api/tickets/$id", board)
        if (board == selected?.id) tickets = tickets.filter { it.id != id }
    }

    /** Fails at once when a change can't be made, instead of waiting for a timeout. */
    private fun writable(): Pair<HubClient, String> {
        val hub = client
        val board = selected
        if (hub == null || board == null || !isOnline || savedCopyDate != null) throw HubException.Offline()
        if (!canEdit) throw HubException.ReadOnly()
        return hub to board.id
    }

    suspend fun loadHistory(): HistoryResponse {
        val hub = client ?: throw HubException.Offline()
        return hub.get("api/history", selected?.id)
    }

    /**
     * The hub lists relations one ticket at a time. A ticket whose request fails adds
     * no links instead of failing the whole graph.
     */
    suspend fun loadRelations(ids: List<String>): List<RelationEdge> {
        val hub = client ?: return emptyList()
        val board = selected?.id
        val slots = Semaphore(6)
        val found = coroutineScope {
            ids.map { id ->
                async {
                    slots.withPermit {
                        try {
                            id to hub.get<List<TicketRelation>>("api/tickets/$id/relations", board)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            id to emptyList()
                        }
                    }
                }
            }.awaitAll()
        }
        return RelationEdge.dedupe(found.toMap())
    }

    // Pairing

    fun isPaired(hub: HubInfo): Boolean = identities.isPaired(hub.id)

    suspend fun connectPaired(hub: HubInfo) =
        connect(SavedConnection(hub.baseUrl.toString(), pairedHubId = hub.id))

    suspend fun forgetPairing(hub: HubInfo) = withContext(io) { identities.delete(hub.id) }
}

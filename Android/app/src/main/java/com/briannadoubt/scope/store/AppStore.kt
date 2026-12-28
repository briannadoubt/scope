package com.briannadoubt.scope.store

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.briannadoubt.scope.local.BoardException
import com.briannadoubt.scope.local.DeviceSync
import com.briannadoubt.scope.local.LocalBoard
import com.briannadoubt.scope.local.MeetingCode
import com.briannadoubt.scope.model.BoardColumn
import com.briannadoubt.scope.model.BoardResponse
import com.briannadoubt.scope.model.CreateTicket
import com.briannadoubt.scope.model.HistoryResponse
import com.briannadoubt.scope.model.HubJson
import com.briannadoubt.scope.model.HubMeta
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
import com.briannadoubt.scope.net.Pacer
import com.briannadoubt.scope.net.events
import com.briannadoubt.scope.net.isUnreachable
import com.briannadoubt.scope.net.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.time.Instant

/** Everything the screens show, and every change they can make. Used from the main thread. */
@Stable
class AppStore(
    private val connections: ConnectionStore,
    private val cache: BoardCache,
    private val identities: IdentityStore,
    /** Has the boards on this device, and keeps them the same as on the person's others. */
    val devices: DeviceSync,
    private val settings: KeyValues,
    /** Outlives the screens, so what the user asked for isn't cut off by rotating. */
    private val background: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val retryMillis: Long = 2_000,
) {
    /** False until the saved connection has been looked for, so the connect screen doesn't flash. */
    var isReady by mutableStateOf(false)
        private set
    var client by mutableStateOf<HubClient?>(null)
        private set
    var hubMeta by mutableStateOf<HubMeta?>(null)
        private set

    /** The hub's boards. */
    var workspaces by mutableStateOf<List<Workspace>>(emptyList())
        private set
    /** Tells a hub with no boards from one whose boards haven't loaded. */
    var hasLoadedWorkspaces by mutableStateOf(false)
        private set

    /** The boards kept on this device, by name. */
    var boardsOnThisDevice by mutableStateOf<List<Workspace>>(emptyList())
        private set
    private val boardsHere get() = devices.boards.all
    val allBoards: List<Workspace> get() = boardsOnThisDevice + workspaces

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

    /** What went wrong with the hub last, also while a board on this device is on screen. */
    var hubProblem by mutableStateOf<String?>(null)
        private set

    /** When the board on screen was saved, if it is a saved copy and not live. */
    var savedCopyDate by mutableStateOf<Instant?>(null)
        private set

    /** Whether [tickets] are this board's, live or saved, and not just empty because nothing has loaded. */
    var isBoardShown by mutableStateOf(false)
        private set

    /** What each ticket links to, as far as it has been loaded. See [loadRelations]. */
    var relations by mutableStateOf<Map<String, List<TicketRelation>>>(emptyMap())
        private set

    /** Goes up when relations may have changed. They aren't part of the ticket list. */
    var relationsVersion by mutableIntStateOf(0)
        private set

    /** Whether the device has a network. Set by whoever watches the network. */
    var hasNetwork by mutableStateOf(true)

    /** False after the hub, or an online board behind it, failed to answer. */
    private var hubAnswers by mutableStateOf(true)

    /** The last load failed in a way that may pass, so [live] tries again. */
    private var needsReload by mutableStateOf(false)

    /** The hub turned this device away. Asking again changes nothing. */
    private var isRefused = false
    private var preferredBoard: String? = null
    private val tasks = mutableMapOf<String, Task>()
    private var staleRelations = emptySet<String>()
    private var refreshing = emptySet<String>()
    private var refreshedAt: Long? = null
    private val pacer = Pacer()
    private var newestLoad = 0
    private var shownLoad = 0

    val isOnline: Boolean get() = hasNetwork && hubAnswers

    /** A saved copy and a viewer's board can't be changed. A board on this device needs no hub. */
    val canEdit: Boolean
        get() = if (selected?.isOnThisDevice == true) isBoardShown
        else selected != null && isOnline && savedCopyDate == null && selected?.role != "viewer"

    /** Whether a board is kept online, not on the computer running the hub. */
    fun isOnlineBoard(workspace: Workspace): Boolean =
        !workspace.isOnThisDevice && (hubMeta?.hosted == true || workspace.kind == "online")

    /** The one task with this name. A rebuilt screen asks for it again and finds it as it was. */
    fun task(name: String): Task = tasks.getOrPut(name) { Task(background) }

    // The person's devices

    val owner = Owner()

    /** A device being added to the person's own, or this one to theirs. */
    var adding by mutableStateOf<AddingDevice?>(null)
        private set

    init {
        devices.openBoard = { selected?.takeIf { it.isOnThisDevice }?.id }
        devices.onBoardsChanged = { background.launch { boardsChanged() } }
    }

    fun addDevice(letsIn: Boolean) {
        adding?.stop()
        // The new device is usually the one in the hand, so it scans.
        adding = AddingDevice(letsIn, devices, background, owner::check, { hasNetwork }).apply { if (letsIn) show() }
    }

    /** With a code the system's camera read, which says who has the boards. */
    fun addDevice(code: MeetingCode) {
        background.launch {
            // The link may have started the app, and then the boards aren't open yet.
            snapshotFlow { isReady }.first { it }
            addDevice(letsIn = code.role == MeetingCode.Role.WantsIn)
            adding?.answer(code)
        }
    }

    fun stopAdding() {
        adding?.stop()
        adding = null
    }

    /** Keeps the boards on this device up with the others for as long as this runs. */
    suspend fun keepUp() {
        devices.start(background)
        try {
            awaitCancellation()
        } finally {
            devices.pause(background)
        }
    }

    /** Another device changed something, or this one just sent what it had. */
    private suspend fun boardsChanged() {
        if (boardsHere.map { it.workspace }.toSet() != boardsOnThisDevice.toSet()) listLocalBoards()
        val board = selected
        when {
            // It was deleted on another device.
            board?.isOnThisDevice == true && localBoard == null -> select(allBoards.firstOrNull())
            // The first board just came from another device. Wait until it has a name.
            board == null -> boardsHere.firstOrNull { it.problem == null }?.let { show(it.workspace) }
            else -> showLocalBoard()
        }
    }

    // Boards on this device

    /** The board on screen, if it is kept on this device. */
    private val localBoard: LocalBoard?
        get() = selected?.takeIf { it.isOnThisDevice }?.let { board -> boardsHere.firstOrNull { it.id == board.id } }

    /** Opens the boards kept on this device, and shows the one that was open last. */
    private suspend fun openLocalBoards() {
        withContext(devices.work) { devices.boards.open() }
        listLocalBoards()
        devices.open()
        val last = settings[LAST_BOARD]
        boardsOnThisDevice.firstOrNull { it.id == last }?.let(::show)
    }

    private fun listLocalBoards() {
        boardsOnThisDevice = boardsHere.map { it.workspace }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
    }

    /** Makes a board on this device. It doesn't need a hub, and isn't on screen until it is opened. */
    suspend fun startBoard(name: String, key: String): Workspace {
        val board = saving { devices.boards.start(name, key) }
        devices.wake()
        listLocalBoards()
        return board.workspace
    }

    suspend fun renameBoard(name: String) {
        edit(localBoard ?: return) { rename(name) }
        listLocalBoards()
    }

    /** Deletes the board on screen, which must be on this device, here and on the person's other devices. */
    suspend fun deleteBoard() {
        val board = localBoard ?: return
        saving {
            devices.deleteElsewhere(board.id)
            devices.boards.delete(board)
        }
        listLocalBoards()
        if (selected?.id == board.id) select(allBoards.firstOrNull())
    }

    /** One change at a time. They are saved before they are shown. */
    private suspend fun <T> edit(board: LocalBoard, change: LocalBoard.() -> T): T = try {
        saving { board.change() }
    } finally {
        // It may have been saved even if nobody is waiting for it any more.
        showLocalBoard()
        // The other devices should hear about it, too.
        devices.wake()
    }

    private suspend fun <T> saving(work: () -> T): T = withContext(devices.work) {
        try {
            work()
        } catch (_: IOException) {
            throw BoardException.NotSaved()
        }
    }

    /** Shows the selected board as it is now, if it is on this device. Returns whether it is. */
    private fun showLocalBoard(): Boolean {
        val board = localBoard ?: return false
        val state = board.state
        val problem = board.problem
        selected = board.workspace
        error = problem?.message
        columns = state.columns.filter { it.kind != "cancelled" }.ifEmpty { BoardColumn.defaults }
        tickets = if (problem == null) state.tickets else emptyList()
        relations = state.relations.groupBy { it.from }.mapValues { (_, all) -> all.map { TicketRelation(it.type, it.to) } }
        isBoardShown = problem == null
        return true
    }

    // Connection

    suspend fun restore() {
        try {
            openLocalBoards()
            val saved = withContext(io) { connections.load() } ?: return
            install(makeClient(saved), saved.workspaceId)
            isReady = true
            loadHubMeta()
            loadWorkspaces()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // Never crash here: it would happen again at every launch.
            reportHub(e)
        } finally {
            if (client == null && selected == null) boardsOnThisDevice.firstOrNull()?.let(::show)
            isReady = true
        }
    }

    /** Connects and remembers the hub, or throws and leaves everything as it was. */
    suspend fun connect(connection: SavedConnection) {
        val candidate = makeClient(connection)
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
        // A local hub reached for the first time has to show the same authority from now on.
        val authority = connection.caFingerprint ?: HubTrust.firstSeenAuthority(candidate.http)
        val remembered = connection.copy(caFingerprint = authority)
        install(if (remembered == connection) candidate else makeClient(remembered), connection.workspaceId)
        hubMeta = decodedMeta
        hubProblem = null
        withContext(io) {
            connections.save(remembered)
            cache.save(meta, "api/meta", candidate.cacheKey)
            cache.save(boards, "api/workspaces", candidate.cacheKey)
        }
        // Someone who connects wants to see that hub's boards.
        if (localBoard != null) select(preferred(decodedBoards) ?: selected)
        show(decodedBoards)
    }

    fun disconnect() {
        tasks.values.forEach(Task::cancel)
        tasks.clear()
        client = null
        hubProblem = null
        reset()
        if (selected == null) boardsOnThisDevice.firstOrNull()?.let(::show)
        hubMeta = null
        cache.clear()
        connections.clear()
    }

    private suspend fun makeClient(connection: SavedConnection): HubClient {
        val url = connection.baseUrl.toHttpUrlOrNull() ?: throw HubException.Pairing("That isn't a hub address.")
        return withContext(io) {
            val identity = connection.pairedHubId?.let {
                identities.load(it) ?: throw HubException.Rejected("This device isn't paired with that hub any more.")
            }
            HubClient(url, connection.token?.trim()?.takeIf { it.isNotEmpty() }, HubTrust.httpClient(url, connection.caFingerprint, identity))
        }
    }

    private fun install(newClient: HubClient, board: String?) {
        reset()
        preferredBoard = board
        client = newClient
    }

    private fun reset() {
        hubAnswers = true
        isRefused = false
        preferredBoard = null
        workspaces = emptyList()
        hasLoadedWorkspaces = false
        // A board on this device has nothing to do with the hub, so it stays on screen.
        if (localBoard == null) {
            selected = null
            clearBoard()
        }
    }

    private fun clearBoard(): Int {
        tickets = emptyList()
        columns = BoardColumn.defaults
        isBoardShown = false
        isLoading = false
        savedCopyDate = null
        needsReload = false
        error = null
        relations = emptyMap()
        staleRelations = emptySet()
        refreshing = emptySet()
        refreshedAt = null
        shownLoad = ++newestLoad
        return shownLoad
    }

    // Live updates

    /** Keeps the selected board up to date for as long as it is running. */
    suspend fun live() {
        var hadNetwork = true
        snapshotFlow { Triple(client, selected?.id, hasNetwork) }.collectLatest { (hub, board, network) ->
            if (hub == null) return@collectLatest
            val isBack = network && !hadNetwork
            hadNetwork = network
            if (localBoard != null) {
                // Nothing else changes this board. The hub's are only listed next to it.
                waiting(longest = 30_000) {
                    loadHubMeta()
                    loadWorkspaces()
                    !isRefused
                }
                return@collectLatest
            }
            if (board == null) {
                // The hub may be starting, or about to get its first board. Choosing one ends this.
                waiting(longest = 15_000) {
                    loadHubMeta()
                    loadWorkspaces()
                    !isRefused
                }
                return@collectLatest
            }
            if (isBack) {
                loadHubMeta()
                loadWorkspaces()
            }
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
                // The event stream can be fine while a load fails, so nothing else would try again.
                launch {
                    snapshotFlow { needsReload }.collectLatest { needed ->
                        if (needed) {
                            delay(retryMillis)
                            waiting(longest = 30_000) { loadTickets(); true }
                        }
                    }
                }
                hub.events(board).collect {
                    pending += it
                    wake.trySend(Unit)
                }
            }
        }
    }

    /** Repeats [work] with growing pauses while it returns true, until it is cancelled. */
    private suspend fun waiting(longest: Long, work: suspend () -> Boolean) {
        var wait = retryMillis
        while (work()) {
            delay(wait)
            wait = (wait * 2).coerceAtMost(longest)
        }
    }

    internal suspend fun apply(events: Set<HubEvent>) {
        if (HubEvent.WorkspacesChanged in events) loadWorkspaces()
        // After a drop, a failed load is what shows the board as offline.
        if (events.any { it != HubEvent.RelationsChanged }) loadTickets()
        // A synced change doesn't say what it was, so relations may have changed too.
        if (events.any { it != HubEvent.Disconnected && it != HubEvent.WorkspacesChanged }) {
            staleRelations = relations.keys
            relationsVersion++
        }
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
            reportAside(e)
        }
    }

    suspend fun loadWorkspaces() {
        val hub = client ?: return
        try {
            val list = loadAndSave<List<Workspace>>("api/workspaces", hub)
            if (hub !== client) return
            hubProblem = null
            if (selected == null || localBoard != null) hubAnswers = true
            if (selected == null) error = null
            show(list)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val copy = saved<List<Workspace>>("api/workspaces", hub)?.first
            if (hub !== client) return
            if (workspaces.isEmpty() && copy != null) show(copy)
            reportAside(e)
        }
    }

    private suspend fun show(list: List<Workspace>) {
        workspaces = list
        hasLoadedWorkspaces = true
        if (localBoard != null) return
        val current = list.firstOrNull { it.id == selected?.id }
        if (current != null) selected = current
        else select(preferred(list) ?: boardsOnThisDevice.firstOrNull())
    }

    private fun preferred(list: List<Workspace>) = list.firstOrNull { it.id == preferredBoard } ?: list.firstOrNull()

    /** Switches boards for the user, and remembers it even if the screen is rebuilt meanwhile. */
    fun open(workspace: Workspace) {
        background.launch { select(workspace) }
    }

    suspend fun select(workspace: Workspace?) {
        if (workspace?.id == selected?.id) return
        val hub = client
        val load = show(workspace)
        if (workspace?.isOnThisDevice == true) return
        if (workspace != null) preferredBoard = workspace.id
        withContext(io) { connections.updateWorkspace(workspace?.id) }
        if (hub != null && workspace != null) showSavedBoard(hub, workspace, load)
    }

    private fun show(workspace: Workspace?): Int {
        selected = workspace
        // Never leave the previous board's tickets under the new board's name.
        val load = clearBoard()
        settings[LAST_BOARD] = workspace?.takeIf { it.isOnThisDevice }?.id
        showLocalBoard()
        return load
    }

    suspend fun loadTickets() {
        if (showLocalBoard()) return
        val hub = client ?: return
        val board = selected ?: return
        val load = ++newestLoad
        isLoading = true
        try {
            val response = asking(hub, board) { loadAndSave<BoardResponse>("api/board", hub, board.id) }
            if (load < shownLoad || hub !== client || board.id != selected?.id) return
            shownLoad = load
            columns = response.visibleColumns
            tickets = response.allTickets
            isBoardShown = true
            savedCopyDate = null
            hubAnswers = true
            isRefused = false
            needsReload = false
            error = null
            hubProblem = null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (load < shownLoad || hub !== client || board.id != selected?.id) return
            // The board on screen is still good, and changes to it still reach the hub.
            val isPassing = e is HubException.BadStatus && e.isPassing && !e.isUnreachable
            if (isPassing && isBoardShown && savedCopyDate == null) {
                needsReload = true
                return
            }
            if (savedCopyDate == null) showSavedBoard(hub, board, load)
            // A newer load may have finished while the copy was read.
            if (load < shownLoad || hub !== client || board.id != selected?.id) return
            report(e)
            needsReload = !isRefused
        } finally {
            if (load == newestLoad) isLoading = false
        }
    }

    private suspend fun showSavedBoard(hub: HubClient, board: Workspace, load: Int) {
        val (copy, date) = saved<BoardResponse>("api/board ${board.id}", hub) ?: return
        if (hub !== client || board.id != selected?.id || load < shownLoad) return
        columns = copy.visibleColumns
        tickets = copy.allTickets
        isBoardShown = true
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
        isRefused = e is HubException.BadStatus && e.code == 401 && !e.isBoardSignedOut
        reportHub(e)
    }

    /** The hub's troubles are nothing to a board on this device. */
    private fun reportHub(e: Exception) {
        hubProblem = e.userMessage
        if (localBoard == null) error = hubProblem
    }

    /**
     * For a request beside the open board. It says nothing certain about the board, so
     * ask for that itself. Loading it is also what notices when the hub is back.
     */
    private suspend fun reportAside(e: Exception) {
        if (selected == null || localBoard != null) report(e) else if (e.isUnreachable) loadTickets()
    }

    /**
     * A hub on a computer passes on the online hub's 401 as it came. If the hub itself
     * still accepts this device, it is the computer that has to sign in.
     */
    private suspend inline fun <T> asking(hub: HubClient, board: Workspace?, work: () -> T): T = try {
        work()
    } catch (e: HubException.BadStatus) {
        val isPassedOn = e.code == 401 && !e.isBoardSignedOut && board?.kind == "online" && hubAccepts(hub)
        throw if (isPassedOn) HubException.BoardSignedOut() else e
    }

    private suspend fun hubAccepts(hub: HubClient): Boolean = try {
        hub.getText("api/meta")
        true
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        false
    }

    // Tickets

    /**
     * Searches every ticket field and comment on the hub, best match first. A saved
     * copy is searched here instead, by what it holds.
     */
    suspend fun search(text: String): List<Ticket> {
        val query = text.trim()
        localBoard?.let { board -> return withContext(io) { board.state.search(query).take(50) } }
        val hub = client
        if (query.isEmpty() || hub == null) return emptyList()
        if (!isOnline || savedCopyDate != null) {
            return tickets.filter { ticket ->
                listOfNotNull(ticket.id, ticket.title, ticket.description, ticket.assignee).any { it.contains(query, ignoreCase = true) }
            }
        }
        val board = selected
        return asking(hub, board) { hub.get("api/tickets/search", board?.id, mapOf("q" to query)) }
    }

    suspend fun createTicket(create: CreateTicket): Ticket {
        localBoard?.let { return edit(it) { createTicket(create) } }
        val (hub, board) = writable()
        val ticket: Ticket = asking(hub, board) { hub.send("POST", "api/tickets", board.id, create) }
        if (board.id == selected?.id && tickets.none { it.id == ticket.id }) tickets = tickets + ticket
        return ticket
    }

    suspend fun updateTicket(id: String, update: TicketUpdate) {
        localBoard?.let { return edit(it) { updateTicket(id, update) } }
        val (hub, board) = writable()
        val ticket: Ticket = asking(hub, board) { hub.send("PATCH", "api/tickets/$id", board.id, update) }
        if (board.id == selected?.id) tickets = tickets.map { if (it.id == id) ticket else it }
    }

    /** Moves a card to another column. Ignores one that is already there or isn't on this board. */
    suspend fun moveTicket(id: String, status: String) {
        val ticket = tickets.firstOrNull { it.id == id } ?: return
        if (ticket.status != status) updateTicket(id, TicketUpdate(status = status))
    }

    suspend fun deleteTicket(id: String) {
        localBoard?.let { return edit(it) { deleteTicket(id) } }
        val (hub, board) = writable()
        asking(hub, board) { hub.delete("api/tickets/$id", board.id) }
        if (board.id == selected?.id) tickets = tickets.filter { it.id != id }
    }

    /** Fails at once when a change can't be made, instead of waiting for a timeout. */
    private fun writable(): Pair<HubClient, Workspace> {
        val hub = client
        val board = selected
        if (hub == null || board == null || !isOnline || savedCopyDate != null) throw HubException.Offline()
        if (!canEdit) throw HubException.ReadOnly()
        return hub to board
    }

    suspend fun loadHistory(): HistoryResponse {
        localBoard?.let { return HistoryResponse(it.state.history.take(200)) }
        val hub = client ?: throw HubException.Offline()
        val board = selected
        return asking(hub, board) { hub.get("api/history", board?.id) }
    }

    /**
     * Brings [relations] up to date for the tickets on the board. The hub lists them one
     * ticket at a time, so this asks only for what is new or may have changed, and keeps
     * what it has when a request fails. Returns false if some are still missing.
     */
    suspend fun loadRelations(): Boolean {
        // They came with the tickets.
        if (localBoard != null) return true
        val hub = client ?: return true
        val board = selected ?: return true
        val isLimited = isOnlineBoard(board)
        val ids = tickets.map { it.id }.toSet()
        val isComplete = fetchRelations(hub, board, ids - relations.keys, isLimited)
        // An online hub only says that something changed. Checking every ticket each time would use up its limit.
        if (refreshing.isEmpty() && staleRelations.isNotEmpty()) {
            val since = refreshedAt?.let { (System.nanoTime() - it) / 1_000_000 }
            if (isLimited && since != null) delay(REFRESH_MILLIS - since)
            refreshing = staleRelations
            staleRelations = emptySet()
            refreshedAt = System.nanoTime()
        }
        // Being cancelled halfway leaves the rest in the set for next time.
        return fetchRelations(hub, board, refreshing intersect ids, isLimited).also { if (it) refreshing = emptySet() } && isComplete
    }

    private suspend fun fetchRelations(hub: HubClient, board: Workspace, ids: Set<String>, isLimited: Boolean): Boolean {
        val slots = Semaphore(if (isLimited) 3 else 6)
        return coroutineScope {
            ids.map { id ->
                async {
                    slots.withPermit {
                        val found = relationsOf(id, hub, board, isLimited)
                        if (found != null && hub === client && board.id == selected?.id) {
                            relations = relations + (id to found)
                            refreshing = refreshing - id
                        }
                        found != null
                    }
                }
            }.awaitAll().all { it }
        }
    }

    private suspend fun relationsOf(id: String, hub: HubClient, board: Workspace, isLimited: Boolean): List<TicketRelation>? {
        repeat(3) {
            if (isLimited) pacer.take()
            try {
                return hub.get("api/tickets/$id/relations", board.id)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // A ticket deleted a moment ago has no links.
                if (e is HubException.BadStatus && e.code == 404) return emptyList()
                if (e !is HubException.BadStatus || e.code != 429) return null
                delay((e.retryAfterSeconds ?: 2).coerceIn(1, 30) * 1_000)
            }
        }
        return null
    }

    // Pairing

    fun isPaired(hub: HubInfo): Boolean = identities.isPaired(hub.id)

    suspend fun connectPaired(hub: HubInfo) =
        connect(SavedConnection(hub.baseUrl.toString(), pairedHubId = hub.id))

    suspend fun forgetPairing(hub: HubInfo) = withContext(io) { identities.delete(hub.id) }

    private companion object {
        const val REFRESH_MILLIS = 60_000L
        const val LAST_BOARD = "lastBoardOnThisDevice"
    }
}

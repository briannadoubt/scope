import Foundation

@Observable
@MainActor
final class AppStore {
    @ObservationIgnored private let connectionStore: RemoteConnectionProfileStoring
    @ObservationIgnored private let cache: BoardCache
    @ObservationIgnored private let localBoards: LocalBoards
    @ObservationIgnored private let settings: UserDefaults
    /// Keeps the boards on this device the same as on the person's others.
    let devices: DeviceSync

    /// Told about the saved hub, or `nil` once it is forgotten, so the iPhone can
    /// pass it to Apple Watch.
    @ObservationIgnored var onSavedConnectionChange: ((SavedHubConnection?) -> Void)?

    var client: HubClient?
    var hubMeta: HubMeta?
    /// The hub's boards.
    var workspaces: [Workspace] = []
    /// The boards kept on this device, by name.
    fileprivate var boardsHere: [LocalBoard] = []
    /// Changes with every edit of a board on this device: `LocalBoard` isn't observed.
    private(set) var boardsOnThisDevice: [Workspace] = []
    var allBoards: [Workspace] { boardsOnThisDevice + workspaces }

    private var _selectedWorkspace: Workspace? = nil
    var selectedWorkspace: Workspace? {
        get { _selectedWorkspace }
        set {
            guard newValue?.id != _selectedWorkspace?.id else { return }
            _selectedWorkspace = newValue
            settings.set(newValue?.isOnThisDevice == true ? newValue?.id : nil, forKey: Self.lastBoardKey)
            if showLocalBoard() { return }
            client?.workspaceId = newValue?.id
            rememberSelectedWorkspace(newValue?.id)
            // Never leave the previous board's tickets under the new board's name.
            if !showSavedBoard() {
                tickets = []
                boardColumns = BoardColumn.defaults.filter { $0.kind != "cancelled" }
            }
            Task { await loadTickets() }
        }
    }

    var tickets: [Ticket] = []
    var boardColumns: [BoardColumn] = BoardColumn.defaults.filter { $0.kind != "cancelled" }
    var isLoading: Bool = false
    var error: String? = nil
    /// What went wrong with the hub last, also while a board on this device is on screen.
    private(set) var hubProblem: String?

    /// Bumped whenever the hub reports a relation add/remove over SSE. Relation
    /// changes don't alter the ticket list, so views that draw relations (the
    /// flow graph) observe this to know when to re-fetch edges.
    var relationsVersion: Int = 0

    // MARK: - Connectivity (SCP-93)
    //
    // The monitor is started lazily on first connect — there's no point
    // running NWPathMonitor on the ConnectionView before the user has even
    // picked a hub, and tests instantiate AppStore() without networking.
    let netMonitor = NetworkPathMonitor()

    /// `false` after the hub, or an online board behind it, failed to answer.
    /// The next successful load sets it back.
    private var hubAnswers = true

    /// When the board on screen was saved, if it is a saved copy and not live.
    private(set) var savedCopyDate: Date?

    /// Whether the board can be loaded. Surfaced for the offline banner and
    /// gates writes in the methods below so they fail fast instead of
    /// timing out on URLSession.
    var isOnline: Bool { netMonitor.isOnline && hubAnswers }

    /// Whether tickets can be changed. A saved copy and a viewer's board can't be.
    var canEdit: Bool {
        if let localBoard { return localBoard.problem == nil }
        return selectedWorkspace != nil && isOnline && savedCopyDate == nil && selectedWorkspace?.role != "viewer"
    }

    /// Whether a board is kept online, not on the computer running the hub.
    func isOnlineBoard(_ workspace: Workspace) -> Bool {
        !workspace.isOnThisDevice && (hubMeta?.hosted == true || workspace.kind == "online")
    }

    // MARK: - Connection

    init(
        connectionStore: RemoteConnectionProfileStoring = RemoteConnectionProfileStore(),
        cache: BoardCache = BoardCache(),
        localBoards: LocalBoards = LocalBoards(),
        settings: UserDefaults = .standard,
        devices: DeviceSync? = nil
    ) {
        self.localBoards = localBoards
        self.devices = devices ?? DeviceSync(localBoards: localBoards)
        self.settings = settings
        self.connectionStore = connectionStore
        self.cache = cache
        self.devices.keeper = self
    }

    // MARK: - Boards on this device

    private static let lastBoardKey = "lastBoardOnThisDevice"

    /// The board on screen, if it is kept on this device.
    private var localBoard: LocalBoard? {
        guard let selected = _selectedWorkspace, selected.isOnThisDevice else { return nil }
        return boardsHere.first { $0.id == selected.id }
    }

    /// Opens the boards kept on this device, and shows the one that was open last.
    func openLocalBoards() {
        guard LocalBoards.areAvailable else { return }
        boardsHere = localBoards.open()
        listLocalBoards()
        devices.open()
        let last = settings.string(forKey: Self.lastBoardKey)
        if let board = boardsOnThisDevice.first(where: { $0.id == last }) { selectedWorkspace = board }
    }

    func startBoard(named name: String, key: String) throws {
        let board = try localBoards.start(name, key: key)
        boardsHere.append(board)
        listLocalBoards()
        selectedWorkspace = board.workspace
        devices.wake()
    }

    func renameBoard(to name: String) throws {
        try localBoard?.rename(to: name)
        listLocalBoards()
        showOwnEdit()
    }

    /// Deletes the board on screen, which must be on this device, here and on the
    /// person's other devices.
    func deleteBoard() throws {
        guard let localBoard else { return }
        try devices.delete(localBoard.id)
        try localBoards.delete(localBoard)
        boardsHere.removeAll { $0 === localBoard }
        listLocalBoards()
        selectedWorkspace = allBoards.first
    }

    private func listLocalBoards() {
        let list = boardsHere.map(\.workspace)
            .sorted { $0.displayName.localizedStandardCompare($1.displayName) == .orderedAscending }
        // Views are only drawn again for news, since syncing asks often.
        if list != boardsOnThisDevice { boardsOnThisDevice = list }
    }

    /// The other devices should hear about it, too.
    private func showOwnEdit() {
        showLocalBoard()
        devices.wake()
    }

    /// Shows the selected board if it is on this device. Returns whether it is.
    @discardableResult
    private func showLocalBoard() -> Bool {
        guard let localBoard else { return false }
        let columns = localBoard.state.columns.filter { $0.kind != "cancelled" }
        let current = localBoard.problem == nil ? localBoard.state.tickets : []
        if _selectedWorkspace != localBoard.workspace { _selectedWorkspace = localBoard.workspace }
        savedCopyDate = nil
        isLoading = false
        error = localBoard.problem?.localizedDescription
        if boardColumns != columns { boardColumns = columns }
        if tickets != current { tickets = current }
        return true
    }

    // MARK: - The hub

    func restoreSavedConnection(session: URLSession? = nil, startNetworkMonitor: Bool = true) async {
        do {
            guard let saved = try connectionStore.load() else {
                if _selectedWorkspace == nil { selectedWorkspace = boardsOnThisDevice.first }
                return
            }
            onSavedConnectionChange?(saved)
            await connect(
                to: saved.baseURL,
                token: saved.token,
                session: session,
                remember: false,
                preferredWorkspaceId: saved.workspaceId,
                keepsBoardOnScreen: localBoard != nil,
                startNetworkMonitor: startNetworkMonitor
            )
        } catch {
            self.error = error.localizedDescription
        }
    }

    func connect(
        to url: URL,
        token: String? = nil,
        caFingerprint: String? = nil,
        session: URLSession? = nil,
        remember: Bool = false,
        preferredWorkspaceId: String? = nil,
        keepsBoardOnScreen: Bool = false,
        startNetworkMonitor: Bool = true
    ) async {
        error = nil
        hubProblem = nil
        let cleanToken = token.flatMap { value in
            let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? nil : trimmed
        }
        let hub = HubClient(
            baseURL: url,
            workspaceId: nil,
            token: cleanToken,
            caFingerprint: caFingerprint,
            session: session
        )
        client = hub
        hubAnswers = true
        workspaces = []
        // A board on this device stays on screen until the hub's are here.
        if localBoard == nil { clearBoard() }
        // Start watching the network path now that we actually have a hub
        // to talk to. The transition handler refreshes state when we come
        // back online so any writes that happened on the hub during the
        // outage don't sit stale on screen until the next manual refresh.
        netMonitor.onTransition = { [weak self] online in
            guard let self, online else { return }
            Task {
                await self.loadHubMeta()
                await self.loadWorkspaces()
                await self.loadTickets()
            }
        }
        if startNetworkMonitor {
            netMonitor.start()
        }
        await loadHubMeta()
        await loadWorkspaces(preferredWorkspaceId: keepsBoardOnScreen ? nil : preferredWorkspaceId)
        if !keepsBoardOnScreen, localBoard != nil, let first = workspaces.first { selectedWorkspace = first }

        if remember, hubProblem == nil {
            do {
                let connection = SavedHubConnection(
                    baseURL: url,
                    token: cleanToken,
                    workspaceId: localBoard == nil ? selectedWorkspace?.id : nil
                )
                try connectionStore.save(connection)
                onSavedConnectionChange?(connection)
            } catch {
                self.error = error.localizedDescription
            }
        }
    }

    func disconnect(clearSavedConnection: Bool = true) {
        if clearSavedConnection { onSavedConnectionChange?(nil) }
        client = nil
        hubMeta = nil
        hubAnswers = true
        cache.clear()
        workspaces = []
        if localBoard == nil {
            clearBoard()
            selectedWorkspace = boardsOnThisDevice.first
        }
        if clearSavedConnection {
            do {
                try connectionStore.clear()
            } catch {
                self.error = error.localizedDescription
            }
        }
    }

    private func clearBoard() {
        savedCopyDate = nil
        _selectedWorkspace = nil
        tickets = []
        boardColumns = BoardColumn.defaults.filter { $0.kind != "cancelled" }
    }

    func loadHubMeta() async {
        guard let client else { return }
        do {
            hubMeta = try await loadAndSave("/api/meta", from: client)
        } catch {
            hubMeta = saved("/api/meta", from: client)?.value
            report(error)
        }
    }

    // MARK: - Workspaces

    func loadWorkspaces(preferredWorkspaceId: String? = nil) async {
        guard let client else { return }
        isLoading = true
        defer { isLoading = false }
        do {
            show(try await loadAndSave("/api/workspaces", from: client), preferredWorkspaceId: preferredWorkspaceId)
        } catch {
            if workspaces.isEmpty, let list: [Workspace] = saved("/api/workspaces", from: client)?.value {
                show(list, preferredWorkspaceId: preferredWorkspaceId)
            }
            report(error)
        }
    }

    private func show(_ list: [Workspace], preferredWorkspaceId: String?) {
        workspaces = list
        if let preferredWorkspaceId,
           let preferred = list.first(where: { $0.id == preferredWorkspaceId }) {
            selectedWorkspace = preferred
        } else if let current = selectedWorkspace,
           let refreshed = list.first(where: { $0.id == current.id }) {
            _selectedWorkspace = refreshed
        } else if selectedWorkspace == nil, let first = list.first {
            selectedWorkspace = first
        }
    }

    // MARK: - Saved copies

    private func loadAndSave<T: Decodable>(_ path: String, from client: HubClient) async throws -> T {
        let data = try await client.getData(path)
        let value = try HubClient.decoder.decode(T.self, from: data)
        cache.save(data, path, for: client.baseURL)
        return value
    }

    private func saved<T: Decodable>(_ name: String, from client: HubClient) -> (value: T, savedAt: Date)? {
        guard let copy = cache.load(name, for: client.baseURL),
              let value = try? HubClient.decoder.decode(T.self, from: copy.data) else { return nil }
        return (value, copy.savedAt)
    }

    private func boardCopyName(_ workspace: Workspace) -> String { "/api/board \(workspace.id)" }

    /// Show the last loaded copy of the selected board, if there is one.
    @discardableResult
    private func showSavedBoard() -> Bool {
        guard let client, let selectedWorkspace,
              let copy: (value: BoardResponse, savedAt: Date) = saved(boardCopyName(selectedWorkspace), from: client)
        else { return false }
        boardColumns = copy.value.visibleColumns
        tickets = copy.value.allTickets
        savedCopyDate = copy.savedAt
        return true
    }

    /// Being unreachable is a state with its own banner. Anything else is an error.
    private func report(_ error: Error) {
        let unreachable = (error as? URLError).map { $0.code != .cancelled && $0.code != .serverCertificateUntrusted }
            ?? (error as? HubClientError)?.isBoardUnreachable ?? false
        if unreachable { hubAnswers = false }
        hubProblem = error.localizedDescription
        // The hub's troubles are nothing to a board on this device.
        guard localBoard == nil else { return }
        self.error = error.localizedDescription
    }

    private func rememberSelectedWorkspace(_ workspaceId: String?) {
        do {
            try connectionStore.updateWorkspaceId(workspaceId)
        } catch {
            self.error = error.localizedDescription
        }
    }

    // MARK: - Tickets

    func loadTickets() async {
        if showLocalBoard() { return }
        guard let client, let workspace = selectedWorkspace else { return }
        isLoading = true
        defer { isLoading = false }
        do {
            // Workspace ID is injected automatically by HubClient.url(for:).
            let data = try await client.getData("/api/board")
            let board = try HubClient.decoder.decode(BoardResponse.self, from: data)
            cache.save(data, boardCopyName(workspace), for: client.baseURL)
            // The user may have moved to another board or hub while this loaded.
            guard client === self.client, workspace.id == selectedWorkspace?.id else { return }
            boardColumns = board.visibleColumns
            tickets = board.allTickets
            savedCopyDate = nil
            hubAnswers = true
            error = nil
            hubProblem = nil
        } catch is CancellationError {
        } catch let error as URLError where error.code == .cancelled {
        } catch {
            guard client === self.client, workspace.id == selectedWorkspace?.id else { return }
            if savedCopyDate == nil { showSavedBoard() }
            report(error)
        }
    }

    /// Full-text search across every ticket field and comment bodies, ranked
    /// by relevance on the hub (FTS5). Returns [] for an empty query. A genuine
    /// failure (offline, auth, 5xx) surfaces via `error` so it's not mistaken
    /// for "no matches"; a cancelled request (the debounce superseding this one
    /// on the next keystroke) is silent. The workspace is injected by
    /// `HubClient.url(for:)`.
    func search(_ query: String) async -> [Ticket] {
        if let localBoard { return localBoard.state.search(query) }
        guard let client else { return [] }
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return [] }
        guard isOnline, savedCopyDate == nil else {
            return tickets.filter { ticket in
                [ticket.id, ticket.title, ticket.description ?? "", ticket.assignee ?? ""]
                    .contains { $0.localizedCaseInsensitiveContains(q) }
            }
        }
        do {
            return try await client.get("/api/tickets/search", query: [URLQueryItem(name: "q", value: q)])
        } catch is CancellationError {
            return []
        } catch let urlError as URLError where urlError.code == .cancelled {
            return []
        } catch {
            self.error = error.localizedDescription
            return []
        }
    }

    func updateTicket(_ id: String, update: TicketUpdate) async throws {
        if let localBoard {
            try localBoard.updateTicket(id, update)
            showOwnEdit()
            return
        }
        guard let client else { return }
        // Fail-fast on offline so the user sees the real reason instead of
        // a long URLSession timeout. The SSE reconnect path will refresh us
        // when we're back online.
        guard isOnline, savedCopyDate == nil else { throw HubClientError.offline }
        let bodyData = try update.jsonData()
        let updated: Ticket = try await client.patchRaw("/api/tickets/\(id)", bodyData: bodyData)
        if let idx = tickets.firstIndex(where: { $0.id == id }) {
            tickets[idx] = updated
        }
    }

    /// Move a card to another column. Ignores a card that is already there, and
    /// anything dropped on the board that isn't one of its tickets.
    func moveTicket(_ id: Ticket.ID, to status: TicketStatus) async throws {
        guard let ticket = tickets.first(where: { $0.id == id }), ticket.status != status else { return }
        try await updateTicket(id, update: TicketUpdate(status: status))
    }

    func createTicket(_ create: CreateTicket) async throws -> Ticket {
        if let localBoard {
            let ticket = try localBoard.createTicket(create)
            showOwnEdit()
            return ticket
        }
        guard let client else {
            throw HubClientError.noData
        }
        guard isOnline, savedCopyDate == nil else { throw HubClientError.offline }
        let ticket: Ticket = try await client.post("/api/tickets", body: create)
        tickets.append(ticket)
        return ticket
    }

    func deleteTicket(_ id: String) async throws {
        if let localBoard {
            try localBoard.deleteTicket(id)
            showOwnEdit()
            return
        }
        guard let client else { return }
        guard isOnline, savedCopyDate == nil else { throw HubClientError.offline }
        try await client.delete("/api/tickets/\(id)")
        tickets.removeAll { $0.id == id }
    }

    // MARK: - Relations (SCP — flow graph)

    /// Fetches cross-ticket relations for the given ticket ids concurrently and
    /// returns a deduped set of directed edges for the flow graph.
    ///
    /// There's no bulk relations endpoint, so this fans out one request per
    /// ticket. It's best-effort: a ticket whose request fails simply contributes
    /// no edges rather than failing the whole load.
    func loadRelationEdges(for ids: [String]) async -> [RelationEdge] {
        if let localBoard {
            let relations = Dictionary(grouping: localBoard.state.relations, by: \.from)
            return RelationEdge.dedupe(from: relations.mapValues {
                $0.map { TicketRelation(type: $0.type, toTicketId: $0.to, title: nil, status: nil) }
            })
        }
        guard let client else { return [] }
        var relationsByTicket: [String: [TicketRelation]] = [:]
        // Fetch sequentially. The previous withTaskGroup fan-out captured the
        // non-Sendable `HubClient` into N concurrent @Sendable tasks — a Swift-6
        // strict-concurrency violation and a real concurrent-use-of-one-client
        // data race (SCP-104). Serializing removes both; relation fan-out per
        // ticket is small, so the latency cost is negligible. (To restore
        // concurrency later, make HubClient Sendable / an actor first.)
        for id in ids {
            let relations: [TicketRelation] =
                (try? await client.get("/api/tickets/\(id)/relations")) ?? []
            if !relations.isEmpty { relationsByTicket[id] = relations }
        }
        return RelationEdge.dedupe(from: relationsByTicket)
    }

    func loadHistory(before: String? = nil) async throws -> HistoryResponse {
        if let localBoard { return HistoryResponse(entries: Array(localBoard.state.history.prefix(200)), limit: 200, before: nil) }
        guard let client else { throw HubClientError.noData }
        var path = "/api/history"
        if let before {
            path += "?before=\(before)"
        }
        return try await client.get(path)
    }
}

// MARK: - The person's other devices

extension AppStore: BoardKeeper {
    var boardsToSync: [LocalBoard] { boardsHere }
    var openBoardId: String? { localBoard?.id }

    func boardArrived(_ board: LocalBoard) {
        boardsHere.append(board)
        listLocalBoards()
    }

    func boardWasDeleted(_ id: String) {
        guard let board = boardsHere.first(where: { $0.id == id }) else { return }
        let wasOnScreen = localBoard === board
        try? localBoards.delete(board)
        boardsHere.removeAll { $0 === board }
        listLocalBoards()
        if wasOnScreen { selectedWorkspace = allBoards.first }
    }

    func boardsChanged() {
        listLocalBoards()
        if localBoard != nil {
            showLocalBoard()
        } else if _selectedWorkspace == nil {
            // The first board just came from another device. Wait until it has a name.
            selectedWorkspace = boardsHere.first { $0.problem == nil }?.workspace
        }
    }
}

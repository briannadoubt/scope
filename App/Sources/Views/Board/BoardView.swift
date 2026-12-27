import SwiftUI

// MARK: - BoardView

struct BoardView<Picker: View>: View {

    @Environment(AppStore.self) private var store

    @State private var eventStream: EventStream?
    @State private var showNewTicketSheet: Bool = false
    @Binding var selectedTicket: Ticket?
    /// Whether the window is wide. The board's own part of it may not be.
    let isWide: Bool
    @ViewBuilder let picker: Picker
    @State private var moveError: String?

    // MARK: Search
    @State private var searchText: String = ""
    @State private var searchResults: [Ticket] = []
    @State private var isSearching: Bool = false

    private var trimmedSearch: String {
        searchText.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var workspace: Workspace? { store.selectedWorkspace }

    private var navigationTitle: String {
        guard let ws = workspace else { return "Board" }
        // In a wide window the board picker beside the title shows the key.
        if !isWide, let key = ws.key, !key.isEmpty {
            return "\(key) · \(ws.displayName)"
        }
        return ws.displayName
    }

    var body: some View {
        Group {
            if workspace == nil {
                ContentUnavailableView(
                    "No Workspace Selected",
                    systemImage: "square.3.layers.3d",
                    description: Text("Select a workspace from the menu.")
                )
            } else if !trimmedSearch.isEmpty {
                searchResults_view
            } else if store.isLoading && store.tickets.isEmpty {
                ProgressView("Loading…")
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if store.tickets.isEmpty, let problem = store.error {
                ContentUnavailableView {
                    Label("Can't Open This Board", systemImage: workspace?.isOnThisDevice == true ? "exclamationmark.triangle" : "wifi.exclamationmark")
                } description: {
                    Text(problem)
                } actions: {
                    Button("Try Again") { Task { await store.loadTickets() } }
                }
            } else if store.tickets.isEmpty {
                BoardEmptyStateView(workspace: workspace, canAdd: store.canEdit) {
                    showNewTicketSheet = true
                }
            } else {
                boardContent
            }
        }
        .navigationTitle(navigationTitle)
        #if !os(tvOS)
        // On Apple TV search is a tab of its own: its keyboard takes half the screen.
        .searchable(
            text: $searchText,
            placement: .board,
            prompt: "Search tickets, comments, @assignee…"
        )
        #endif
        .task(id: searchText) { await runSearch() }
        .toolbar {
            BoardToolbarItems(isWide: isWide) {
                Button("New", systemImage: "plus") {
                    showNewTicketSheet = true
                }
                .disabled(!store.canEdit)
            } picker: {
                picker
            }
        }
        .sheet(isPresented: $showNewTicketSheet) {
            NewTicketView()
                .sheetSize()
        }
        .task(id: workspace?.id) {
            guard workspace != nil else { return }
            await store.loadTickets()
            startEventStream()
        }
        .onChange(of: workspace?.id) {
            // Search state is keyed on searchText, not workspace, so without
            // this a switch would leave the previous workspace's results (and
            // query) on screen. Reset so the board shows the new workspace.
            searchText = ""
            searchResults = []
            isSearching = false
        }
        .onChange(of: store.tickets) {
            // Keep visible results in step with live SSE updates: drop any that
            // were deleted on the hub and refresh fields (status/title/…) of the
            // rest from the canonical list. (Newly-matching tickets need a fresh
            // query — handled on the next keystroke.)
            guard !trimmedSearch.isEmpty, !searchResults.isEmpty else { return }
            let byId = Dictionary(store.tickets.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
            searchResults = searchResults.compactMap { byId[$0.id] }
        }
        .onDisappear {
            eventStream?.disconnect()
        }
    }

    // MARK: - Board content

    /// Tickets in a column, in the user-defined order. Sorts by fractional rank
    /// (falling back to display number), matching the hub's board ordering
    /// `COALESCE(rank, number)` so web and iOS agree (SCP-243). Extracted from
    /// `body` to keep the SwiftUI view expression cheap to type-check.
    private func tickets(in status: TicketStatus) -> [Ticket] {
        store.tickets
            .filter { $0.status == status }
            .sorted {
                $0.sortKey != $1.sortKey
                    ? $0.sortKey < $1.sortKey
                    : ($0.number ?? 0) < ($1.number ?? 0)
            }
    }

    private var boardContent: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            LazyHStack(alignment: .top, spacing: 16) {
                ForEach(store.boardColumns) { column in
                    ColumnView(
                        column: column,
                        tickets: tickets(in: column.status),
                        columns: store.boardColumns,
                        selectedId: selectedTicket?.id
                    ) { ticket in
                        selectedTicket = ticket
                    } onMove: { id, status in
                        move(id, to: status)
                    }
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        #if !os(macOS)
        // On the Mac this would draw columns under the sidebar.
        .scrollClipDisabled()
        #endif
        .alert("Couldn't Move the Ticket", isPresented: .init(
            get: { moveError != nil },
            set: { if !$0 { moveError = nil } }
        )) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(moveError ?? "")
        }
    }

    private func move(_ id: Ticket.ID, to status: TicketStatus) {
        Task {
            do { try await store.moveTicket(id, to: status) }
            catch { moveError = error.localizedDescription }
        }
    }

    // MARK: - Search

    @ViewBuilder
    private var searchResults_view: some View {
        if isSearching && searchResults.isEmpty {
            ProgressView()
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if searchResults.isEmpty {
            ContentUnavailableView.search(text: trimmedSearch)
        } else {
            List {
                ForEach(searchResults) { ticket in
                    Button {
                        selectedTicket = ticket
                    } label: {
                        SearchResultRow(ticket: ticket)
                    }
                    .buttonStyle(.plain)
                }
                // Surface the server-side cap so a >50-match query doesn't look complete.
                if searchResults.count >= Self.searchPageSize {
                    Text("Showing the first \(Self.searchPageSize) matches — refine your search to narrow.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .center)
                        #if !os(tvOS)
                        .listRowSeparator(.hidden)
                        #endif
                }
            }
            .listStyle(.plain)
        }
    }

    /// Server default page size for search; mirrored here to flag truncation.
    private static var searchPageSize: Int { 50 }

    /// Debounced search. `.task(id: searchText)` cancels and restarts this on
    /// every keystroke, so the sleep below throttles requests to the hub while
    /// the user is still typing; only the final pause actually fires.
    private func runSearch() async {
        let q = trimmedSearch
        guard !q.isEmpty else {
            searchResults = []
            isSearching = false
            return
        }
        // Flip the spinner on *before* the debounce so the first keystroke
        // shows a loading state instead of a brief "No Results" flash.
        isSearching = true
        try? await Task.sleep(for: .milliseconds(250))
        if Task.isCancelled { return }
        let results = await store.search(q)
        // Cancellation alone doesn't serialize responses, and store.search()
        // swallows the cancellation error — so also confirm the query is still
        // current before publishing, lest a slow older response clobber a newer.
        if Task.isCancelled || q != trimmedSearch { return }
        searchResults = results
        isSearching = false
    }

    // MARK: - Event stream

    private func startEventStream() {
        eventStream?.disconnect()
        // Nothing else changes a board on this device.
        guard let client = store.client, workspace?.isOnThisDevice != true else { return }

        let stream = client.makeEventStream()
        let storeRef = store
        stream.onEvent = { event in
            switch event {
            // After a drop, a failed load is what shows the board as offline.
            case .connected, .disconnected, .ticketsChanged:
                Task { await storeRef.loadTickets() }
            case .workspacesChanged:
                Task {
                    await storeRef.loadWorkspaces()
                    await storeRef.loadTickets()
                }
            case .relationsChanged:
                break // the board doesn't draw relations
            }
        }
        eventStream = stream
        stream.connect(workspaceId: client.workspaceId)
    }
}

private extension SearchFieldPlacement {
    static var board: SearchFieldPlacement {
        #if os(iOS) || os(visionOS)
        .navigationBarDrawer(displayMode: .automatic)
        #else
        .automatic
        #endif
    }
}

/// The New button and the board picker. iPad's tab bar and an open inspector
/// leave little room, so in a wide window both are pinned to the end of the
/// bar, where they can't be hidden in a menu.
private struct BoardToolbarItems<New: View, Picker: View>: ToolbarContent {
    let isWide: Bool
    @ViewBuilder let new: New
    @ViewBuilder let picker: Picker

    var body: some ToolbarContent {
        #if os(iOS)
        if #available(iOS 27, *), isWide {
            // One item, because the bar keeps only the first pinned one.
            ToolbarItem(placement: .topBarPinnedTrailing) {
                HStack(spacing: 12) {
                    new.labelStyle(.iconOnly)
                    picker
                }
            }
        } else {
            separate
        }
        #else
        separate
        #endif
    }

    @ToolbarContentBuilder
    private var separate: some ToolbarContent {
        ToolbarItem(placement: .leadingBar) { picker }
        ToolbarItem(placement: .trailingBar) { new }
    }
}

/// The board picker alone, for the other tabs.
struct BoardPickerItem<Picker: View>: ToolbarContent {
    let isWide: Bool
    @ViewBuilder let picker: Picker

    var body: some ToolbarContent {
        #if os(iOS)
        if #available(iOS 27, *), isWide {
            ToolbarItem(placement: .topBarPinnedTrailing) { picker }
        } else {
            ToolbarItem(placement: .leadingBar) { picker }
        }
        #else
        ToolbarItem(placement: .leadingBar) { picker }
        #endif
    }
}

#if os(tvOS)
struct TVSearchView: View {
    @Environment(AppStore.self) private var store
    @State private var text = ""
    @State private var results: [Ticket] = []

    var body: some View {
        NavigationStack {
            List(results) { ticket in
                NavigationLink {
                    TicketDetailView(ticket: ticket)
                } label: {
                    SearchResultRow(ticket: ticket)
                }
            }
            .searchable(text: $text, prompt: "Search tickets, comments, @assignee…")
            .task(id: text) {
                try? await Task.sleep(for: .milliseconds(250))
                guard !Task.isCancelled else { return }
                let found = await store.search(text)
                if !Task.isCancelled { results = found }
            }
        }
    }
}
#endif

// MARK: - BoardScreen

/// The board, with the open ticket beside it where there's room and in a sheet
/// where there isn't.
struct BoardScreen<Leading: View>: View {
    @ViewBuilder let leading: Leading

    @Environment(AppStore.self) private var store
    @Environment(\.horizontalSizeClass) private var width
    @State private var selectedTicket: Ticket?
    @State private var showsInspector = false
    /// Kept here because the ticket's view is rebuilt when the window is
    /// resized or the phone is folded.
    @State private var edits = TicketEdits()

    private var isWide: Bool {
        #if os(tvOS)
        false
        #else
        width == .regular
        #endif
    }

    /// The card to highlight. Setting it opens the inspector, also for the
    /// ticket that was open last.
    private var selection: Binding<Ticket?> {
        Binding(
            get: { showsInspector ? selectedTicket : nil },
            set: {
                // A new ticket starts with its own unsaved edits, not the last one's.
                if $0?.id != selectedTicket?.id { edits = TicketEdits() }
                selectedTicket = $0
                showsInspector = $0 != nil
            }
        )
    }

    var body: some View {
        SideBySide(isPresented: $showsInspector) {
            BoardView(selectedTicket: selection, isWide: isWide) { leading }
                .toolbar {
                    #if !os(tvOS)
                    if isWide, !showsInspector {
                        ToolbarItem(placement: .trailingBar) {
                            Button("Show Inspector", systemImage: "sidebar.trailing") {
                                showsInspector = true
                            }
                        }
                    }
                    #endif
                }
        } inspector: {
            NavigationStack {
                if let ticket = selectedTicket {
                    TicketDetailView(ticket: ticket, edits: edits, isInspector: isWide) {
                        showsInspector = false
                    }
                        .id(ticket.id)
                } else {
                    NoSelectionView { showsInspector = false }
                }
            }
        }
        .onChange(of: isWide) {
            // An inspector with nothing in it would become an empty sheet.
            if !isWide, selectedTicket == nil { showsInspector = false }
        }
        .onChange(of: store.selectedWorkspace?.id) { selection.wrappedValue = nil }
        #if DEBUG
        // Launch hook: open a ticket without a tap (see `ScopeApp`).
        .onChange(of: store.tickets) { old, new in
            guard old.isEmpty, let id = ProcessInfo.processInfo.environment["UITEST_TICKET"] else { return }
            selection.wrappedValue = new.first { $0.id == id }
        }
        #endif
    }
}

/// What an open inspector shows before a ticket is chosen.
private struct NoSelectionView: View {
    let hide: () -> Void
    @Environment(\.inspectorHasOwnHeader) private var hasOwnHeader

    var body: some View {
        ContentUnavailableView(
            "No Ticket Selected",
            systemImage: "rectangle.trailinghalf.inset.filled",
            description: Text("Select a ticket to see its details.")
        )
        #if !os(tvOS)
        .safeAreaInset(edge: .top) {
            if hasOwnHeader {
                InspectorHeader(title: "") { hideButton } trailing: { EmptyView() }
            }
        }
        .toolbar {
            if !hasOwnHeader {
                ToolbarItem(placement: .cancellationAction) { hideButton }
            }
        }
        #endif
    }

    private var hideButton: some View {
        Button("Hide Inspector", systemImage: "sidebar.trailing", action: hide)
            .labelStyle(.iconOnly)
    }
}

// MARK: - SearchResultRow

/// One row in the search results list. Surfaces the fields a query can match —
/// key, type, priority, status, assignee, labels — so it's obvious why a ticket
/// came back. Tapping the row opens the full TicketDetailView.
private struct SearchResultRow: View {
    let ticket: Ticket

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                TicketBadges(ticket: ticket)

                Spacer(minLength: 4)

                Text(ticket.id)
                    .font(.caption.monospaced())
                    .foregroundStyle(.secondary)
            }

            Text(ticket.title)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(.primary)
                .lineLimit(2)
                .fixedSize(horizontal: false, vertical: true)

            HStack(spacing: 8) {
                Text(ticket.status.displayName)
                    .font(.caption2)
                    .foregroundStyle(.secondary)

                if let assignee = ticket.assignee, !assignee.isEmpty {
                    Text("@\(assignee)")
                        .font(.caption2)
                        .foregroundStyle(.blue)
                }

                ForEach(ticket.labels, id: \.self) { label in
                    Text(label)
                        .font(.caption2)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(.quaternary, in: Capsule())
                        .foregroundStyle(.secondary)
                }
            }
        }
        .padding(.vertical, 4)
        .contentShape(Rectangle())
    }
}

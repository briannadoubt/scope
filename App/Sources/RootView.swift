import SwiftUI

struct RootView: View {
    @Environment(AppStore.self) private var store
    @State private var scanned: MeetingCode?
    #if !os(tvOS)
    @State private var welcomeRequest: DevicesRequest?
    #endif

    /// DEBUG launch hook: jump straight to the graph (see `ScopeApp`).
    private static var forcedGraphView: Bool {
        #if DEBUG
        return ProcessInfo.processInfo.environment["UITEST_VIEW"] == "graph"
        #else
        return false
        #endif
    }

    var body: some View {
        // The offline banner (SCP-93) is here so that every screen has it. It is
        // stacked above them because an inset would be drawn over their title bars.
        VStack(spacing: 0) {
            OfflineBanner()
            screen
        }
        .animation(.spring(response: 0.34, dampingFraction: 0.85), value: store.isOnline)
        #if !os(tvOS)
        // The system's camera opens Scope with the code it read.
        .onOpenURL { scanned = MeetingCode($0) }
        .sheet(item: $scanned) { AddDeviceView(letsIn: $0.role == .wantsIn, sync: store.devices, scanned: $0).sheetSize() }
        .devicesRequests(store.devices, $welcomeRequest)
        #endif
    }

    @ViewBuilder
    private var screen: some View {
        if store.client == nil, store.boardsOnThisDevice.isEmpty {
            #if os(tvOS)
            ConnectionView()
            #else
            WelcomeView(request: $welcomeRequest)
            #endif
        } else if Self.forcedGraphView {
            // DEBUG launch hook (UITEST_VIEW=graph): jump straight to the
            // graph full-screen so headless tooling can screenshot it.
            NavigationStack { FlowGraphView() }
        } else {
            MainTabView()
        }
    }
}

// MARK: - Main tab container

private struct MainTabView: View {
    @Environment(AppStore.self) private var store
    @Environment(\.horizontalSizeClass) private var width
    @State private var isStartingBoard = false
    @AppStorage(RecoverySection.skipsKey) private var skipsRecoveryCode = false

    /// Boards on this device that nobody could bring back.
    private var needsRecoveryCode: Bool {
        !skipsRecoveryCode && !store.boardsOnThisDevice.isEmpty && !store.devices.hasRecoveryCode
    }

    var body: some View {
        TabView {
            Tab("Board", systemImage: "square.3.layers.3d") {
                BoardScreen { workspaceMenu }
            }
            #if os(tvOS)
            Tab("Search", systemImage: "magnifyingglass") { TVSearchView() }
            #endif
            Tab("Graph", systemImage: "point.3.connected.trianglepath.dotted") {
                NavigationStack {
                    FlowGraphView()
                        .toolbar {
                            BoardPickerItem(isWide: width == .regular) { workspaceMenu }
                        }
                }
            }
            Tab("Overview", systemImage: "doc.text") {
                NavigationStack { WorkspaceOverviewView() }
            }
            Tab("History", systemImage: "clock") {
                NavigationStack { HistoryView() }
            }
            Tab("Settings", systemImage: "gear") {
                NavigationStack { SettingsView() }
            }
            #if !os(tvOS)
            .badge(needsRecoveryCode ? 1 : 0)
            #endif
        }
        .tabViewStyle(.sidebarAdaptable)
        #if !os(tvOS)
        .sheet(isPresented: $isStartingBoard) { StartBoardView().sheetSize() }
        #endif
    }

    @ViewBuilder
    private var workspaceMenu: some View {
        Menu {
            boardSection("On this \(Device.kind)", store.boardsOnThisDevice)
            boardSection("Online", store.workspaces.filter(store.isOnlineBoard))
            boardSection("On the hub's computer", store.workspaces.filter { !store.isOnlineBoard($0) })
            #if !os(tvOS)
            Divider()
            Button("New Board", systemImage: "plus") { isStartingBoard = true }
            #endif
        } label: {
            HStack(spacing: 6) {
                if let key = store.selectedWorkspace?.key, !key.isEmpty {
                    Text(key)
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(.quaternary, in: Capsule())
                }
                if !hasRoomOnlyForKey {
                    Text(store.selectedWorkspace?.displayName ?? "Workspace")
                }
                Image(systemName: "chevron.up.chevron.down")
                    .font(.caption2)
            }
        }
        .accessibilityLabel("Board: \(store.selectedWorkspace?.displayName ?? "none")")
    }

    private var hasRoomOnlyForKey: Bool {
        #if os(iOS)
        width == .regular && store.selectedWorkspace?.key?.isEmpty == false
        #else
        false
        #endif
    }

    @ViewBuilder
    private func boardSection(_ title: LocalizedStringKey, _ boards: [Workspace]) -> some View {
        if !boards.isEmpty {
            Section(title) {
                ForEach(boards) { ws in
                    Button {
                        store.selectedWorkspace = ws
                    } label: {
                        if store.selectedWorkspace?.id == ws.id {
                            Label(ws.displayName, systemImage: "checkmark")
                        } else {
                            Text(ws.displayName)
                        }
                    }
                }
            }
        }
    }
}

// MARK: - Workspace overview

struct WorkspaceOverviewView: View {
    @Environment(AppStore.self) private var store
    @State private var showSwitcher = false
    @State private var isRenaming = false
    @State private var newName = ""
    @State private var isDeleting = false
    @State private var problem: String?

    var body: some View {
        Group {
            if let ws = store.selectedWorkspace {
                Form {
                    Section {
                        Button {
                            showSwitcher = true
                        } label: {
                            Label("Switch workspace", systemImage: "arrow.left.arrow.right")
                        }
                    }

                    Section("Identifier") {
                        if let key = ws.key, !key.isEmpty {
                            metadataRow(label: "Key", value: key)
                        }
                        metadataRow(label: "Name", value: ws.displayName)
                        metadataRow(label: "Kept", value: place(of: ws))
                        if let role = ws.role {
                            metadataRow(label: "Your role", value: role.capitalized)
                        }
                        if let folder = ws.scopeDir {
                            metadataRow(label: "Folder", value: folder)
                        }
                    }

                    if let desc = ws.description, !desc.isEmpty {
                        Section("Description") {
                            Text(desc)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }

                    if let overview = ws.overview, !overview.isEmpty {
                        Section("Overview") {
                            // Render as markdown when possible; fall back to plain text.
                            if let attributed = try? AttributedString(
                                markdown: overview,
                                options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace)
                            ) {
                                Text(attributed)
                                    .fixedSize(horizontal: false, vertical: true)
                            } else {
                                Text(overview)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                    }

                    #if !os(tvOS)
                    if ws.isOnThisDevice { BoardMailboxSection(sync: store.devices, board: ws.id) }
                    #endif

                    if ws.isOnThisDevice {
                        #if !os(tvOS)
                        if let board = store.localBoard {
                            Section {
                                let file = BoardFile(board: board, name: ws.displayName)
                                ShareLink("Export Board", item: file, preview: SharePreview(file.fileName))
                            } footer: {
                                Text("A document with every ticket and comment that opens without Scope. It isn't locked.")
                            }
                        }
                        #endif
                        Section {
                            Button("Rename Board") {
                                newName = ws.displayName
                                isRenaming = true
                            }
                            .disabled(!store.canEdit)
                            Button("Delete Board", role: .destructive) { isDeleting = true }
                        } footer: {
                            Text(store.devices.isOn
                                ? "This board is on all your devices."
                                : "This board is only on this \(Device.kind). It is included in your device's backups.")
                        }
                    }
                }
                .navigationTitle("Overview")
                .alert("Rename Board", isPresented: $isRenaming) {
                    TextField("Name", text: $newName)
                    Button("Cancel", role: .cancel) {}
                    Button("Rename") {
                        let name = newName.trimmingCharacters(in: .whitespacesAndNewlines)
                        if !name.isEmpty { attempt { try store.renameBoard(to: name) } }
                    }
                }
                .alert("Delete “\(ws.displayName)”?", isPresented: $isDeleting) {
                    Button("Cancel", role: .cancel) {}
                    Button("Delete Board", role: .destructive) { attempt { try store.deleteBoard() } }
                } message: {
                    Text(store.devices.isOn
                        ? "Its tickets and history are deleted from all your devices. This can't be undone."
                        : "Its tickets and history are deleted from this \(Device.kind). This can't be undone.")
                }
                .alert("Couldn't Change the Board", isPresented: .init(
                    get: { problem != nil }, set: { if !$0 { problem = nil } }
                )) {
                    Button("OK", role: .cancel) {}
                } message: {
                    Text(problem ?? "")
                }
                .confirmationDialog(
                    "Switch Workspace",
                    isPresented: $showSwitcher,
                    titleVisibility: .visible
                ) {
                    ForEach(store.allBoards) { other in
                        Button(other.displayName) {
                            store.selectedWorkspace = other
                        }
                    }
                    Button("Cancel", role: .cancel) {}
                }
            } else {
                ContentUnavailableView(
                    "No Workspace Selected",
                    systemImage: "folder",
                    description: Text("Select a workspace from the menu.")
                )
                .navigationTitle("Overview")
            }
        }
        .task { await store.loadWorkspaces() }
    }

    private func place(of board: Workspace) -> String {
        if board.isOnThisDevice { return "On this \(Device.kind)" }
        return store.isOnlineBoard(board) ? "Online" : "On the hub's computer"
    }

    private func attempt(_ change: () throws -> Void) {
        do { try change() } catch { problem = error.localizedDescription }
    }

    private func metadataRow(label: String, value: String) -> some View {
        HStack {
            Text(label).foregroundStyle(.secondary)
            Spacer()
            Text(value)
                .multilineTextAlignment(.trailing)
        }
    }
}

// MARK: - History

struct HistoryView: View {
    @Environment(AppStore.self) private var store
    @State private var entries: [HistoryEntry] = []
    @State private var isLoading = false
    @State private var errorMessage: String?

    var body: some View {
        Group {
            if let ws = store.selectedWorkspace {
                List(entries) { entry in
                    HistoryEntryRow(entry: entry)
                }
                .navigationTitle("History")
                .overlay {
                    if entries.isEmpty && !isLoading {
                        ContentUnavailableView(
                            "No History",
                            systemImage: "clock",
                            description: Text("No changes recorded yet for \(ws.displayName).")
                        )
                    }
                }
                .task(id: ws.id) {
                    await fetchHistory()
                }
            } else {
                ContentUnavailableView(
                    "No Workspace Selected",
                    systemImage: "clock",
                    description: Text("Select a workspace to view its history.")
                )
                .navigationTitle("History")
            }
        }
    }

    private func fetchHistory() async {
        isLoading = true
        defer { isLoading = false }
        do {
            let response = try await store.loadHistory()
            entries = response.entries
        } catch {
            errorMessage = error.localizedDescription
        }
    }
}

private struct HistoryEntryRow: View {
    let entry: HistoryEntry

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(entry.ticketTitle ?? entry.ticketId)
                    .font(.headline)
                    .lineLimit(1)
                Spacer()
                Text(entry.changedAt, style: .relative)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Text("\(entry.field): \(entry.oldValue ?? "—") → \(entry.newValue ?? "—")")
                .font(.subheadline)
                .foregroundStyle(.secondary)
            if let who = entry.changedBy {
                Text("by \(who)")
                    .font(.caption2)
                    .foregroundStyle(.tertiary)
            }
        }
        .padding(.vertical, 2)
    }
}

struct SettingsView: View {
    @Environment(AppStore.self) private var store
    @State private var isConnecting = false
    #if !os(tvOS)
    @State private var devicesRequest: DevicesRequest?
    #endif

    var body: some View {
        Form {
            #if !os(tvOS)
            DevicesSection(sync: store.devices, request: $devicesRequest)
            RecoverySection(sync: store.devices, hasBoards: !store.boardsOnThisDevice.isEmpty, request: $devicesRequest)
            #endif
            Section("Hub") {
                if let url = store.client?.baseURL {
                    LabeledContent("URL", value: url.absoluteString)
                    LabeledContent("Status", value: store.isOnline ? "Connected" : "Offline")
                } else {
                    Button("Connect to a Hub") { isConnecting = true }
                }
                // Only for a hub whose folder still uses the older two-way sync.
                if let meta = store.hubMeta, !meta.hosted, meta.remoteSyncStatus != .notConfigured {
                    LabeledContent("Remote Task Sync", value: meta.remoteSyncDescription)
                }
            }

            Section("Workspace") {
                Picker("Active Workspace", selection: Binding(
                    get: { store.selectedWorkspace },
                    set: { store.selectedWorkspace = $0 }
                )) {
                    Text("None").tag(Optional<Workspace>.none)
                    ForEach(store.allBoards) { ws in
                        Text(ws.displayName).tag(Optional(ws))
                    }
                }
            }

            if store.client != nil {
                Section {
                    Button("Disconnect", role: .destructive) {
                        store.disconnect()
                    }
                }
            }
        }
        .sheet(isPresented: $isConnecting) { ConnectionView(isSheet: true).sheetSize() }
        #if !os(tvOS)
        .devicesRequests(store.devices, $devicesRequest)
        #endif
        .navigationTitle("Settings")
    }
}

#Preview {
    RootView()
        .environment(AppStore())
}

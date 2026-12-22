import SwiftUI

struct WatchRootView: View {
    @Environment(AppStore.self) private var store

    var body: some View {
        if store.client == nil {
            WatchConnectView()
        } else {
            NavigationStack { WatchBoardView() }
        }
    }
}

// MARK: - Board

/// The board as a list of columns: a watch is too narrow for them side by side.
private struct WatchBoardView: View {
    @Environment(AppStore.self) private var store
    @Environment(\.scenePhase) private var scenePhase
    @State private var stream: EventStream?

    var body: some View {
        List {
            if !store.isOnline {
                Label("Offline", systemImage: "wifi.slash")
                    .foregroundStyle(.secondary)
            } else if store.tickets.isEmpty, let problem = store.error {
                Text(problem).foregroundStyle(.secondary)
            }

            Section {
                ForEach(store.boardColumns) { column in
                    NavigationLink(value: column) {
                        HStack {
                            Circle()
                                .fill(column.accentColor)
                                .frame(width: 8, height: 8)
                                .accessibilityHidden(true)
                            Text(column.label)
                            Spacer()
                            Text(count(in: column), format: .number)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }

            if store.workspaces.count > 1 {
                Section {
                    NavigationLink("Switch Board") { WatchBoardPicker() }
                }
            }
        }
        .navigationTitle(store.selectedWorkspace?.displayName ?? "Scope")
        .navigationDestination(for: BoardColumn.self) { WatchColumnView(column: $0) }
        .navigationDestination(for: Ticket.self) { WatchTicketView(original: $0) }
        .refreshable { await store.loadTickets() }
        .task(id: store.selectedWorkspace?.id) { listen() }
        .onChange(of: scenePhase) {
            if scenePhase == .active { listen() } else { stream?.disconnect() }
        }
    }

    private func count(in column: BoardColumn) -> Int {
        store.tickets.count { $0.status == column.status }
    }

    /// Live updates while the app is on screen.
    private func listen() {
        stream?.disconnect()
        guard let client = store.client, store.selectedWorkspace != nil else { return }
        let stream = client.makeEventStream()
        stream.onEvent = { [store] event in
            switch event {
            case .connected, .disconnected, .ticketsChanged:
                Task { await store.loadTickets() }
            case .workspacesChanged:
                Task {
                    await store.loadWorkspaces()
                    await store.loadTickets()
                }
            case .relationsChanged:
                break
            }
        }
        self.stream = stream
        stream.connect(workspaceId: client.workspaceId)
    }
}

private struct WatchBoardPicker: View {
    @Environment(AppStore.self) private var store
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        List(store.workspaces) { board in
            Button {
                store.selectedWorkspace = board
                dismiss()
            } label: {
                HStack {
                    Text(board.displayName)
                    Spacer()
                    if board.id == store.selectedWorkspace?.id {
                        Image(systemName: "checkmark").accessibilityLabel("Current")
                    }
                }
            }
        }
        .navigationTitle("Boards")
    }
}

private struct WatchColumnView: View {
    let column: BoardColumn
    @Environment(AppStore.self) private var store

    private var tickets: [Ticket] {
        store.tickets
            .filter { $0.status == column.status }
            .sorted { ($0.sortKey, $0.number ?? 0) < ($1.sortKey, $1.number ?? 0) }
    }

    var body: some View {
        List(tickets) { ticket in
            NavigationLink(value: ticket) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(ticket.title).lineLimit(3)
                    Text(ticket.id)
                        .font(.caption2.monospaced())
                        .foregroundStyle(.secondary)
                }
            }
        }
        .overlay {
            if tickets.isEmpty {
                Text("No tickets").foregroundStyle(.secondary)
            }
        }
        .navigationTitle(column.label)
    }
}

// MARK: - Ticket

private struct WatchTicketView: View {
    let original: Ticket
    @Environment(AppStore.self) private var store
    @State private var problem: String?

    private var ticket: Ticket { store.tickets.first { $0.id == original.id } ?? original }

    var body: some View {
        List {
            Section {
                Text(ticket.title).font(.headline)
                LabeledContent("Priority", value: ticket.priority.displayName)
                if let assignee = ticket.assignee, !assignee.isEmpty {
                    LabeledContent("Assignee", value: assignee)
                }
            }
            Section {
                Picker("Status", selection: Binding(get: { ticket.status }, set: move)) {
                    ForEach(store.boardColumns) { Text($0.label).tag($0.status) }
                }
                .pickerStyle(.navigationLink)
                .disabled(!store.canEdit)
            }
            if let description = ticket.description, !description.isEmpty {
                Section("Description") { MarkdownView(text: description) }
            }
        }
        .navigationTitle(ticket.id)
        .alert("Couldn't Move the Ticket", isPresented: .init(
            get: { problem != nil },
            set: { if !$0 { problem = nil } }
        )) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(problem ?? "")
        }
    }

    private func move(to status: TicketStatus) {
        Task {
            do { try await store.moveTicket(ticket.id, to: status) }
            catch { problem = error.localizedDescription }
        }
    }
}

// MARK: - Connect

private struct WatchConnectView: View {
    @Environment(AppStore.self) private var store
    @State private var address = ""
    @State private var key = ""
    @State private var isConnecting = false

    private var url: URL? {
        let text = address.trimmingCharacters(in: .whitespaces)
        guard !text.isEmpty else { return nil }
        return URL(string: text.contains("://") ? text : "https://\(text)")
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text("Open Scope on your iPhone and connect to your online boards. They'll appear here.")
                }
                Section("Or connect here") {
                    TextField("Hub address", text: $address).exactInput(.address)
                    SecureField("API key", text: $key).exactInput()
                    Button(isConnecting ? "Connecting…" : "Connect", action: connect)
                        .disabled(url == nil || key.isEmpty || isConnecting)
                    if let problem = store.error {
                        Text(problem).foregroundStyle(.red)
                    }
                }
            }
            .navigationTitle("Scope")
        }
    }

    private func connect() {
        guard let url else { return }
        isConnecting = true
        Task {
            await store.connect(to: url, token: key, remember: true)
            isConnecting = false
            // Stay here, with the reason, unless the hub accepted the key.
            if store.workspaces.isEmpty, let problem = store.error {
                store.disconnect()
                store.error = problem
            }
        }
    }
}

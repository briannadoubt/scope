import SwiftUI

/// Full detail and edit view for a single `Ticket`.
///
/// Displayed as a pushed `NavigationStack` destination.  Tapping **Edit** in
/// the toolbar switches to an in-place edit mode; **Save** commits changes via
/// `AppStore.updateTicket`; **Cancel** restores the original values.
struct TicketDetailView: View {

    // MARK: Dependencies

    @Environment(AppStore.self) private var store
    @Environment(\.dismiss) private var dismiss
    @Environment(\.inspectorHasOwnHeader) private var hasOwnHeader

    // MARK: Input

    /// The ticket being displayed.  The view resolves the live copy from the
    /// store on save so the list stays in sync, but keeps its own draft while
    /// editing to allow a clean Cancel.
    private let original: Ticket

    /// Closes the ticket when it isn't in something `dismiss` can close.
    private let onClose: (() -> Void)?

    /// Beside the board, where closing hides the panel.
    private let isInspector: Bool

    init(
        ticket: Ticket, edits: TicketEdits? = nil, isInspector: Bool = false, onClose: (() -> Void)? = nil
    ) {
        original = ticket
        givenEdits = edits
        self.isInspector = isInspector
        self.onClose = onClose
    }

    private func close() {
        if let onClose { onClose() } else { dismiss() }
    }

    /// The live copy, so edits made here or elsewhere show at once.
    private var ticket: Ticket { store.tickets.first { $0.id == original.id } ?? original }

    // MARK: Edit-mode state

    /// The unsaved edits. The board passes them in, so they outlive this view
    /// when it moves between the panel and the sheet.
    private var edits: TicketEdits { givenEdits ?? ownEdits }
    private let givenEdits: TicketEdits?
    @State private var ownEdits = TicketEdits()

    @State private var showDeleteConfirm: Bool = false

    // MARK: Formatters

    private static let dateFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateStyle = .medium
        f.timeStyle = .short
        return f
    }()

    // MARK: Body

    var body: some View {
        ZStack {
            content
                .safeAreaInset(edge: .top, spacing: 0) {
                    if hasOwnHeader {
                        InspectorHeader(title: title) { leadingButton } trailing: { trailingButton }
                    }
                }
                .background {
                    // Even an empty title here would replace the board's.
                    if !hasOwnHeader { Color.clear.navigationTitle(title).inlineTitle() }
                }
                .toolbar { toolbarContent }
                .confirmationDialog(
                    "Delete Ticket",
                    isPresented: $showDeleteConfirm,
                    titleVisibility: .visible
                ) {
                    Button("Delete", role: .destructive) { deleteTicket() }
                    Button("Cancel", role: .cancel) {}
                } message: {
                    Text("This action cannot be undone.")
                }

            if edits.isSaving {
                savingOverlay
            }
        }
    }

    private var title: String { edits.isEditing ? "Edit Ticket" : ticket.title }

    // MARK: Main content

    @ViewBuilder
    private var content: some View {
        @Bindable var edits = edits
        Form {
            // ── Error banner ──────────────────────────────────────────
            if let error = edits.saveError {
                Section {
                    HStack(spacing: 10) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(.red)
                        Text(error)
                            .font(.subheadline)
                            .foregroundStyle(.primary)
                        Spacer()
                        Button {
                            edits.saveError = nil
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundStyle(.secondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .listRowBackground(Color.red.opacity(0.08))
            }

            // ── Title ─────────────────────────────────────────────────
            Section("Title") {
                if edits.isEditing {
                    TextField("Ticket title", text: $edits.draftTitle)
                } else {
                    Text(ticket.title).remoteReadable()
                }
            }

            // ── Metadata ──────────────────────────────────────────────
            Section("Details") {
                if edits.isEditing {
                    Picker("Type", selection: $edits.draftType) {
                        ForEach(TicketType.allCases) { type in
                            Text(type.rawValue.capitalized).tag(type)
                        }
                    }
                    .pickerStyle(.menu)

                    Picker("Status", selection: $edits.draftStatus) {
                        ForEach(store.boardColumns) { column in
                            Text(column.label).tag(column.status)
                        }
                    }
                    .pickerStyle(.menu)

                    Picker("Priority", selection: $edits.draftPriority) {
                        ForEach(TicketPriority.allCases) { priority in
                            Text(priority.rawValue.capitalized).tag(priority)
                        }
                    }
                    .pickerStyle(.menu)
                } else {
                    metadataRow(label: "Type",     value: ticket.type.rawValue.capitalized)
                    metadataRow(label: "Status",   value: statusLabel(ticket.status))
                    metadataRow(label: "Priority", value: ticket.priority.rawValue.capitalized)
                }
            }

            // ── Assignee ──────────────────────────────────────────────
            Section("Assignee") {
                if edits.isEditing {
                    TextField("Username or email", text: $edits.draftAssignee)
                        .exactInput()
                } else if let assignee = ticket.assignee, !assignee.isEmpty {
                    Text(assignee).remoteReadable()
                } else {
                    Text("Unassigned")
                        .foregroundStyle(.secondary)
                        .remoteReadable()
                }
            }

            // ── Description ───────────────────────────────────────────
            Section("Description") {
                if edits.isEditing {
                    LongTextField(prompt: "Description", text: $edits.draftDescription)
                } else if let desc = ticket.description, !desc.isEmpty {
                    // Markdown prose + inline Mermaid blocks (matches the
                    // web UI's renderer — see MarkdownView for the splitter
                    // and MermaidView for the WKWebView).
                    MarkdownView(text: desc)
                } else {
                    Text("No description")
                        .foregroundStyle(.secondary)
                        .remoteReadable()
                }
            }

            // ── Labels ────────────────────────────────────────────────
            if !ticket.labels.isEmpty {
                Section("Labels") {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            ForEach(ticket.labels, id: \.self) { label in
                                Text(label)
                                    .font(.caption.weight(.medium))
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                    .background(Color.accentColor.opacity(0.12), in: Capsule())
                                    .foregroundStyle(Color.accentColor)
                            }
                        }
                        .padding(.vertical, 2)
                    }
                }
            }

            // ── Timestamps ────────────────────────────────────────────
            Section("Timestamps") {
                metadataRow(
                    label: "Created",
                    value: Self.dateFormatter.string(from: ticket.createdAt)
                )
                metadataRow(
                    label: "Updated",
                    value: Self.dateFormatter.string(from: ticket.updatedAt)
                )
            }

            // ── Danger zone ───────────────────────────────────────────
            Section {
                Button(role: .destructive) {
                    showDeleteConfirm = true
                } label: {
                    Label("Delete Ticket", systemImage: "trash")
                }
                .disabled(edits.isSaving || !store.canEdit)
            }
        }
        .groupedForm()
        .disabled(edits.isSaving)
    }

    // MARK: Toolbar

    @ToolbarContentBuilder
    private var toolbarContent: some ToolbarContent {
        if !hasOwnHeader {
            #if os(tvOS)
            // The remote's Back button closes the ticket.
            if edits.isEditing {
                ToolbarItem(placement: .cancellationAction) { leadingButton }
            }
            #else
            ToolbarItem(placement: .cancellationAction) { leadingButton }
            #endif
            ToolbarItem(placement: edits.isEditing ? .confirmationAction : .trailingBar) { trailingButton }
        }
    }

    @ViewBuilder
    private var leadingButton: some View {
        if edits.isEditing {
            Button("Cancel") { cancelEdits() }
                .disabled(edits.isSaving)
        } else {
            Button(
                isInspector ? "Hide Inspector" : "Close",
                systemImage: isInspector ? "sidebar.trailing" : "xmark",
                action: close
            )
            .labelStyle(.iconOnly)
        }
    }

    @ViewBuilder
    private var trailingButton: some View {
        if edits.isEditing {
            Button("Save") { saveEdits() }
                .disabled(edits.draftTitle.trimmingCharacters(in: .whitespaces).isEmpty || edits.isSaving)
                .bold()
        } else {
            Button("Edit") { beginEditing() }
                .disabled(!store.canEdit)
        }
    }

    // MARK: Saving overlay

    private var savingOverlay: some View {
        ZStack {
            Color.black.opacity(0.18)
                .ignoresSafeArea()
            VStack(spacing: 12) {
                ProgressView()
                    .controlSize(.large)
                Text("Saving…")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            .padding(28)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16))
        }
    }

    // MARK: Helpers

    private func metadataRow(label: String, value: String) -> some View {
        HStack {
            Text(label)
                .foregroundStyle(.secondary)
            Spacer()
            Text(value)
        }
        .remoteReadable()
    }

    private func statusLabel(_ status: TicketStatus) -> String {
        store.boardColumns.first { $0.status == status }?.label ?? status.displayName
    }

    // MARK: Actions

    private func beginEditing() {
        edits.draftTitle       = ticket.title
        edits.draftType        = ticket.type
        edits.draftStatus      = ticket.status
        edits.draftPriority    = ticket.priority
        edits.draftDescription = ticket.description ?? ""
        edits.draftAssignee    = ticket.assignee ?? ""
        edits.saveError        = nil
        edits.isEditing        = true
    }

    private func cancelEdits() {
        edits.isEditing = false
        edits.saveError = nil
    }

    private func saveEdits() {
        let trimmedTitle = edits.draftTitle.trimmingCharacters(in: .whitespaces)
        guard !trimmedTitle.isEmpty else { return }

        let update = TicketUpdate(
            title:       trimmedTitle,
            status:      edits.draftStatus,
            priority:    edits.draftPriority,
            description: edits.draftDescription == (ticket.description ?? "") ? nil : edits.draftDescription,
            assignee:    edits.draftAssignee == (ticket.assignee ?? "") ? nil : edits.draftAssignee
        )

        edits.isSaving  = true
        edits.saveError = nil

        Task { [edits] in
            defer { edits.isSaving = false }
            do {
                try await store.updateTicket(ticket.id, update: update)
                edits.isEditing = false
            } catch {
                edits.saveError = error.localizedDescription
            }
        }
    }

    private func deleteTicket() {
        edits.isSaving = true

        Task { [edits] in
            defer { edits.isSaving = false }
            do {
                try await store.deleteTicket(ticket.id)
                close()
            } catch {
                edits.saveError = error.localizedDescription
            }
        }
    }
}

// MARK: - Unsaved edits

/// One ticket's unsaved edits, and how saving them is going.
@Observable
final class TicketEdits {
    var isEditing = false
    var draftTitle = ""
    var draftType = TicketType.story
    var draftStatus = TicketStatus.backlog
    var draftPriority = TicketPriority.medium
    var draftDescription = ""
    var draftAssignee = ""
    var isSaving = false
    var saveError: String?
}

// MARK: - Preview

#Preview("Read-only") {
    let store = AppStore()
    let ticket = Ticket(
        id: "TKT-1",
        title: "Implement login screen",
        type: .story,
        status: .in_progress,
        priority: .high,
        description: "Build the auth flow with Face ID support.",
        parentId: nil,
        assignee: "bri",
        labels: ["auth", "ios"],
        createdAt: .now.addingTimeInterval(-86400 * 3),
        updatedAt: .now.addingTimeInterval(-3600)
    )
    return NavigationStack {
        TicketDetailView(ticket: ticket)
    }
    .environment(store)
}

#Preview("Edit mode") {
    let store = AppStore()
    let ticket = Ticket(
        id: "TKT-2",
        title: "Fix crash on launch",
        type: .bug,
        status: .todo,
        priority: .urgent,
        description: nil,
        parentId: nil,
        assignee: nil,
        labels: [],
        createdAt: .now.addingTimeInterval(-3600),
        updatedAt: .now
    )
    return NavigationStack {
        TicketDetailView(ticket: ticket)
    }
    .environment(store)
}

import SwiftUI

#if !os(tvOS) && !os(watchOS)
/// Shown until there is a board: start one on this device, or open a hub's.
struct WelcomeView: View {
    /// Shown by what is around this view, which goes away once a board is there.
    @Binding var request: DevicesRequest?
    @State private var isStartingBoard = false
    @State private var isConnecting = false

    var body: some View {
        ScrollView {
            VStack(spacing: 24) {
                Image(systemName: "square.3.layers.3d")
                    .font(.system(size: 48, weight: .light))
                    .foregroundStyle(Color.accentColor)
                    .frame(width: 104, height: 104)
                    .background(Color.accentColor.opacity(0.1), in: Circle())
                    .accessibilityHidden(true)

                VStack(spacing: 8) {
                    Text("Welcome to Scope")
                        .font(.title2.weight(.semibold))
                        .accessibilityAddTraits(.isHeader)
                    Text("Start a board and it's kept on this device. You don't need an account or a connection.")
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .multilineTextAlignment(.center)

                VStack(spacing: 12) {
                    Button { isStartingBoard = true } label: {
                        Text("Start a Board").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    Button { request = .join } label: {
                        Text("I Have Scope on Another Device").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    Button("Use a Recovery Code") { request = .useCode }
                        .buttonStyle(.borderless)
                        .padding(.top, 4)
                    Button("Connect to a Hub") { isConnecting = true }
                        .buttonStyle(.borderless)
                }
                .controlSize(.large)
                .frame(maxWidth: 320)
            }
            .padding(32)
            .frame(maxWidth: 480)
            .frame(maxWidth: .infinity)
            .containerRelativeFrame(.vertical, alignment: .center) { height, _ in height }
        }
        .scrollBounceBehavior(.basedOnSize)
        .sheet(isPresented: $isStartingBoard) { StartBoardView().sheetSize() }
        .sheet(isPresented: $isConnecting) { ConnectionView(isSheet: true).sheetSize() }
    }
}

/// Names a new board on this device.
struct StartBoardView: View {
    @Environment(AppStore.self) private var store
    @Environment(\.dismiss) private var dismiss
    @FocusState private var isNaming: Bool
    @State private var name = ""
    /// What was typed for the key, until then the one made from the name.
    @State private var typedKey: String?
    @State private var problem: String?

    private var trimmedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var key: String { typedKey ?? (trimmedName.isEmpty ? "" : LocalBoards.key(for: trimmedName)) }

    var body: some View {
        NavigationStack {
            Form {
                Section("Name") {
                    TextField("Kitchen remodel", text: $name)
                        .focused($isNaming)
                        .submitLabel(.done)
                        .onSubmit(start)
                }
                Section {
                    TextField("KR", text: Binding(get: { key }, set: { typedKey = $0.uppercased() }))
                        .exactInput()
                } header: {
                    Text("Ticket prefix")
                } footer: {
                    if key.isEmpty || LocalBoards.isValid(key: key) {
                        Text("Tickets are numbered \(key.isEmpty ? "KR" : key)-1, \(key.isEmpty ? "KR" : key)-2 and so on.")
                    } else {
                        Text("Use 2 to 10 letters and numbers, starting with a letter.").foregroundStyle(.red)
                    }
                }
                if let problem {
                    Section { Text(problem).foregroundStyle(.red) }
                }
            }
            .groupedForm()
            .navigationTitle("New Board")
            .inlineTitle()
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Start", action: start).disabled(!canStart)
                }
            }
            .onAppear { isNaming = true }
        }
    }

    private var canStart: Bool { !trimmedName.isEmpty && LocalBoards.isValid(key: key) }

    private func start() {
        guard canStart else { return }
        do {
            try store.startBoard(named: trimmedName, key: key)
            dismiss()
        } catch {
            problem = error.localizedDescription
        }
    }
}

#Preview("Welcome") { WelcomeView(request: .constant(nil)).environment(AppStore()) }
#Preview("New board") { StartBoardView().environment(AppStore()) }
#endif

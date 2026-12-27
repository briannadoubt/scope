import SwiftUI

/// The recovery code, for the settings.
struct RecoverySection: View {
    static let skipsKey = "skipsRecoveryCode"

    #if !os(tvOS) && !os(watchOS)
    let sync: DeviceSync
    let hasBoards: Bool
    @Binding var request: DevicesRequest?
    @AppStorage(skipsKey) private var skips = false

    var body: some View {
        Section {
            if sync.hasRecoveryCode {
                LabeledContent {
                    if let date = sync.recoveryCodeDate { Text("Made \(date, format: .dateTime.day().month().year())") }
                } label: {
                    Label("You have one", systemImage: "checkmark.shield")
                }
                Button("Replace Recovery Code") { request = .makeCode }
            } else if hasBoards {
                Button("Make a Recovery Code", systemImage: "key") { request = .makeCode }
                if !skips { Button("Don't Remind Me") { skips = true } }
            }
            if sync.canJoin { Button("Use a Recovery Code", systemImage: "arrow.counterclockwise") { request = .useCode } }
        } header: {
            Text("Recovery Code")
        } footer: {
            Text("If you lose your devices, only this code brings your boards back. Nobody else can, not even the people who make Scope.")
        }
    }
    #else
    var body: some View { EmptyView() }
    #endif
}

#if !os(tvOS) && !os(watchOS)
import UniformTypeIdentifiers

/// Shows a new recovery code, which starts to work once the person says they saved it.
struct MakeRecoveryCodeView: View {
    let sync: DeviceSync
    @Environment(\.dismiss) private var dismiss
    @State private var code: RecoveryCode?
    @State private var step = Step.explaining
    @State private var problem: String?
    @State private var isCopied = false

    private enum Step { case explaining, showing, working, done }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 24) { content }
                    .multilineTextAlignment(.center)
                    .padding(24)
                    .frame(maxWidth: 460)
                    .frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
            .navigationTitle("Recovery Code")
            .inlineTitle()
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    if step == .explaining || step == .showing { Button("Cancel") { dismiss() } }
                }
            }
            .interactiveDismissDisabled(step == .showing || step == .working)
        }
        .feelsSuccess(when: step == .done)
    }

    @ViewBuilder
    private var content: some View {
        switch step {
        case .explaining:
            BigSymbol(name: "key.fill")
            Text("A Way Back to Your Boards").font(.title2.weight(.semibold))
            VStack(alignment: .leading, spacing: 16) {
                Label("If you lose your devices, this code brings your boards back.", systemImage: "arrow.counterclockwise")
                Label("Nobody else can bring them back, not even the people who make Scope.", systemImage: "lock")
                Label("Anyone who has the code can open your boards. Keep it on paper or in a password manager.", systemImage: "hand.raised")
                Label("Your boards are kept in a mailbox, locked so that it can't read them. Open Scope at least twice a year to keep them there.", systemImage: "tray")
            }
            .multilineTextAlignment(.leading)
            if sync.hasRecoveryCode { Text("Your older code stops working once you save the new one.").foregroundStyle(.secondary) }
            problemText
            MainButton("Show My Code", action: show)
        case .showing:
            if let code {
                Text("Save This Code").font(.title2.weight(.semibold))
                Text(Self.lines(code.text))
                    .font(.title2.monospaced().weight(.medium))
                    .lineSpacing(8)
                    .textSelection(.enabled)
                    .privacySensitive()
                    .padding(20)
                    .frame(maxWidth: .infinity)
                    .background(Color.panel, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .accessibilityLabel(code.text.map(String.init).joined(separator: " "))
                HStack {
                    Button(isCopied ? "Copied" : "Copy", systemImage: isCopied ? "checkmark" : "doc.on.doc") {
                        Device.copySecret(note(code))
                        isCopied = true
                    }
                    ShareLink(item: note(code)) { Label("Print or Save", systemImage: "square.and.arrow.up") }
                }
                .buttonStyle(.bordered)
                Text("Write it down or put it in your password manager. It isn't shown again.").foregroundStyle(.secondary)
                problemText
                MainButton("I've Saved It") { use(code) }
            }
        case .working:
            ProgressView("Putting your locked boards in the mailbox…").controlSize(.large).padding(.vertical, 120)
        case .done:
            BigSymbol(name: "checkmark.shield.fill", color: .green)
            Text("Your Code Works").font(.title2.weight(.semibold))
            Text("If you ever need it, open Scope on a new device and choose “Use a Recovery Code”.").foregroundStyle(.secondary)
            MainButton("Done") { dismiss() }
        }
    }

    @ViewBuilder
    private var problemText: some View { if let problem { Text(problem).foregroundStyle(.red) } }

    /// Four groups, then three.
    private static func lines(_ code: String) -> String {
        let groups = code.split(separator: "-")
        return groups.prefix(4).joined(separator: "-") + "\n" + groups.dropFirst(4).joined(separator: "-")
    }

    private func note(_ code: RecoveryCode) -> String {
        let address = sync.mailboxAddress ?? MailboxPlace.standard
        let mailbox = address == MailboxPlace.standard ? "" : "Mailbox: \(address.absoluteString)\n"
        return """
        Scope recovery code
        \(code.text)
        \(mailbox)
        This brings back my Scope boards. On a new device, open Scope and choose “Use a Recovery Code”. \
        Anyone who has this code can open the boards.
        """
    }

    private func show() {
        Task {
            do {
                problem = nil
                try await Owner.check()
                code = RecoveryCode()
                step = .showing
            } catch { problem = error.localizedDescription }
        }
    }

    private func use(_ code: RecoveryCode) {
        step = .working
        problem = nil
        Task {
            do {
                try await sync.use(code)
                step = .done
            } catch {
                // They wrote it down already, so the same one is tried again.
                problem = "It doesn't work yet. " + AddingDevice.explain(error)
                step = .showing
            }
        }
    }
}

/// Gets the boards back on a device that has none of the person's others around.
struct UseRecoveryCodeView: View {
    let sync: DeviceSync
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var address = ""
    @State private var usesOwnMailbox = false
    @State private var step = Step.typing
    @State private var problem: String?

    private enum Step { case typing, working, done, makingNew }

    var body: some View {
        if step == .makingNew { MakeRecoveryCodeView(sync: sync) } else { form }
    }

    private var form: some View {
        NavigationStack {
            Group {
                switch step {
                case .typing: typing
                case .working: ProgressView("Getting your boards…").controlSize(.large).frame(maxWidth: .infinity, maxHeight: .infinity)
                case .done, .makingNew: done
                }
            }
            .navigationTitle("Use a Recovery Code")
            .inlineTitle()
            .toolbar {
                if step == .typing {
                    ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                    ToolbarItem(placement: .confirmationAction) { Button("Restore", action: restore).disabled(text.isEmpty) }
                }
            }
            .interactiveDismissDisabled(step == .working)
        }
        .feelsSuccess(when: step == .done)
    }

    private var typing: some View {
        Form {
            Section {
                TextField("XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX", text: $text, axis: .vertical)
                    .font(.body.monospaced())
                    .exactInput()
                    .privacySensitive()
                PasteButton(payloadType: String.self) { texts in
                    Task { @MainActor in if let first = texts.first { text = first } }
                }
            } header: {
                Text("Your code")
            } footer: {
                if let problem { Text(problem).foregroundStyle(.red) } else {
                    Text("Capital letters and dashes don't matter. The code works once, and then you can make a new one.")
                }
            }
            Section {
                Toggle("I use my own mailbox", isOn: $usesOwnMailbox)
                if usesOwnMailbox { TextField("https://mailbox.example.com", text: $address).exactInput(.address) }
            }
        }
        .groupedForm()
        .onChange(of: text) {
            // The saved note says where the mailbox is, too.
            guard let found = text.firstMatch(of: /Mailbox: (\S+)/) else { return }
            (usesOwnMailbox, address) = (true, String(found.output.1))
        }
    }

    private var done: some View {
        ScrollView {
            VStack(spacing: 24) {
                BigSymbol(name: "checkmark.circle.fill", color: .green)
                Text("Your Boards Are Back").font(.title2.weight(.semibold))
                Text(sync.hasRecoveryCode
                    ? "They are still arriving. You can use Scope meanwhile."
                    : "The code is used up. Make a new one, so that you can always get back.")
                    .foregroundStyle(.secondary)
                if !sync.hasRecoveryCode { MainButton("Make a New Code") { step = .makingNew } }
                Button(sync.hasRecoveryCode ? "Done" : "Later") { dismiss() }
            }
            .multilineTextAlignment(.center)
            .padding(24)
            .frame(maxWidth: 460)
            .frame(maxWidth: .infinity)
        }
    }

    private func restore() {
        guard let code = RecoveryCode(text: text) else {
            problem = "That isn't a whole code, or a letter is wrong. It has seven groups of four."
            return
        }
        guard let mailbox = usesOwnMailbox ? MailboxPlace.address(from: address) : MailboxPlace.standard else {
            problem = "Enter a mailbox address that starts with https://."
            return
        }
        problem = nil
        step = .working
        Task {
            do {
                try await sync.restore(with: code, address: mailbox)
                step = .done
            } catch {
                problem = AddingDevice.explain(error)
                step = .typing
            }
        }
    }
}

private struct BigSymbol: View {
    let name: String
    var color = Color.accentColor

    var body: some View {
        Image(systemName: name)
            .font(.system(size: 44, weight: .light))
            .foregroundStyle(color)
            .frame(width: 104, height: 104)
            .background(color.opacity(0.1), in: Circle())
            .accessibilityHidden(true)
    }
}

private struct MainButton: View {
    let title: LocalizedStringKey
    let action: () -> Void

    init(_ title: LocalizedStringKey, action: @escaping () -> Void) { (self.title, self.action) = (title, action) }

    var body: some View {
        Button(action: action) { Text(title).frame(maxWidth: 320) }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
    }
}

/// A board as a document to save or send.
struct BoardFile: Transferable {
    let board: LocalBoard
    let name: String
    var fileName: String { name.replacing("/", with: "-") + ".md" }

    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: UTType(filenameExtension: "md") ?? .plainText) { file in
            await Data(file.board.document.utf8)
        }
        .suggestedFileName(\.fileName)
    }
}
#endif

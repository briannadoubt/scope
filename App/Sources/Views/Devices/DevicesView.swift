#if !os(tvOS) && !os(watchOS)
import SwiftUI

/// Something the person wants to do with their devices.
enum DevicesRequest: Equatable {
    case add, join, rename, stop, makeCode, useCode
    case remove(DeviceSync.Member)
}

/// The person's devices, for the settings: who shares the boards and how that is going.
struct DevicesSection: View {
    let sync: DeviceSync
    @Binding var request: DevicesRequest?

    var body: some View {
        Section {
            if sync.status != .off { SyncStatusRow(status: sync.status) }
            ForEach(sync.members) { member in
                MemberRow(member: member) { request = member.isThisDevice ? .rename : .remove(member) }
            }
            Button("Add a Device", systemImage: "qrcode") { request = .add }
            if sync.canJoin {
                Button("I Have Scope on Another Device", systemImage: "iphone.and.arrow.forward") { request = .join }
            }
            if sync.isOn { Button("Stop Syncing Here", role: .destructive) { request = .stop } }
        } header: {
            Text("Your Devices")
        } footer: {
            Text(sync.isOn
                ? "Every device has all your boards. Changes are locked before they leave, so only your devices can read them."
                : "Your boards are only on this \(Device.kind). Add a device to have them there too. No account needed.")
        }
    }
}

extension View {
    /// Carries out what is asked for in `DevicesSection`. For the whole screen, because the
    /// section's rows come and go while a device is being added.
    func devicesRequests(_ sync: DeviceSync, _ request: Binding<DevicesRequest?>) -> some View {
        modifier(DevicesRequests(sync: sync, request: request))
    }
}

private struct DevicesRequests: ViewModifier {
    let sync: DeviceSync
    @Binding var request: DevicesRequest?
    @State private var newName = ""
    @State private var problem: String?

    private var removing: DeviceSync.Member? { if case .remove(let member) = request { member } else { nil } }

    func body(content: Content) -> some View {
        content
            .sheet(isPresented: isAsking(.add)) { AddDeviceView(letsIn: true, sync: sync).sheetSize() }
            .sheet(isPresented: isAsking(.join)) { AddDeviceView(letsIn: false, sync: sync).sheetSize() }
            .sheet(isPresented: isAsking(.makeCode)) { MakeRecoveryCodeView(sync: sync).sheetSize() }
            .sheet(isPresented: isAsking(.useCode)) { UseRecoveryCodeView(sync: sync).sheetSize() }
            .onChange(of: request) { if request == .rename { newName = Device.name } }
            .alert("Name This Device", isPresented: isAsking(.rename)) {
                TextField("Name", text: $newName)
                Button("Cancel", role: .cancel) {}
                Button("Save") { sync.renameThisDevice(newName) }
            }
            .alert("Remove \(removing?.name ?? "")?", isPresented: shows(removing != nil), presenting: removing) { member in
                Button("Cancel", role: .cancel) {}
                Button("Remove", role: .destructive) {
                    attempt {
                        try await Owner.check()
                        try await sync.remove(member.id)
                    }
                }
            } message: { _ in
                Text("It keeps what it already has, but gets nothing new.")
            }
            .alert("Stop Syncing on This \(Device.kind)?", isPresented: isAsking(.stop)) {
                Button("Cancel", role: .cancel) {}
                Button("Stop Syncing", role: .destructive) { attempt { try await sync.leave() } }
            } message: {
                Text(sync.members.count > 1
                    ? "Your boards stay here and on your other devices, but changes no longer reach each other."
                    : "Your boards stay here. If you have a recovery code, it stops working.")
            }
            .alert("That Didn't Work", isPresented: .init(get: { problem != nil }, set: { if !$0 { problem = nil } })) {
                Button("OK", role: .cancel) {}
            } message: {
                Text(problem ?? "")
            }
    }

    private func isAsking(_ one: DevicesRequest) -> Binding<Bool> { shows(request == one) }

    private func shows(_ isShown: Bool) -> Binding<Bool> {
        .init(get: { isShown }, set: { if !$0, isShown { request = nil } })
    }

    private func attempt(_ change: @escaping @MainActor () async throws -> Void) {
        Task { do { try await change() } catch { problem = error.localizedDescription } }
    }
}

private struct MemberRow: View {
    let member: DeviceSync.Member
    let change: () -> Void

    var body: some View {
        HStack {
            VStack(alignment: .leading) {
                Text(member.name)
                if member.isThisDevice { Text("This device").font(.caption).foregroundStyle(.secondary) }
            }
            Spacer()
            Button(member.isThisDevice ? "Rename" : "Remove", role: member.isThisDevice ? nil : .destructive, action: change)
                .buttonStyle(.borderless)
        }
        .accessibilityElement(children: .contain)
    }
}

struct SyncStatusRow: View {
    let status: DeviceSync.Status

    var body: some View {
        switch status {
        case .off: EmptyView()
        case .syncing: Label { Text("Syncing…") } icon: { ProgressView() }
        case .upToDate: Label("Up to date", systemImage: "checkmark.circle").foregroundStyle(.secondary)
        case .offline: Label("Offline. Changes are sent when you're back.", systemImage: "wifi.slash").foregroundStyle(.secondary)
        case .removed:
            Label("This device was removed from your others. Its boards are still here.", systemImage: "person.crop.circle.badge.xmark")
        case .problem(let text): Label(text, systemImage: "exclamationmark.triangle").foregroundStyle(.orange)
        }
    }
}

/// Which mailbox a board's changes go through.
struct BoardMailboxSection: View {
    let sync: DeviceSync
    let board: String
    @State private var isChanging = false
    @State private var typed = ""
    @State private var problem: String?

    var body: some View {
        if let address = sync.mailboxAddress(of: board) {
            Section {
                LabeledContent("Mailbox", value: name(address))
                Button("Change Mailbox") {
                    typed = address == MailboxPlace.standard ? "" : address.absoluteString
                    problem = nil
                    isChanging = true
                }
                if let problem { Text(problem).foregroundStyle(.red) }
            } footer: {
                Text("Your devices leave locked changes here for each other. The mailbox can't read them, and you can run your own.")
            }
            .alert("Change Mailbox", isPresented: $isChanging) {
                TextField("https://mailbox.example.com", text: $typed).exactInput(.address)
                Button("Cancel", role: .cancel) {}
                Button("Use This One") { change(typed) }
                if address != MailboxPlace.standard { Button("Use Scope's") { change(nil) } }
            } message: {
                Text("All your devices move this board to it.")
            }
        }
    }

    private func name(_ address: URL) -> String {
        address == MailboxPlace.standard ? "Scope's" : address.absoluteString.replacing("https://", with: "")
    }

    private func change(_ text: String?) {
        guard let address = text.map(MailboxPlace.address) ?? MailboxPlace.standard else {
            problem = "Enter an address that starts with https://."
            return
        }
        do { try sync.move(board, to: address) } catch { problem = error.localizedDescription }
    }
}
#endif

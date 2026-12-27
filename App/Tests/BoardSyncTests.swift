import Foundation
import Security
import Testing
@testable import Scope

/// Packets every version of Scope must open the same way, shared with the command
/// line (`test/locked-sync`).
struct LockedBoardTests {
    struct Example: Decodable, CustomTestStringConvertible {
        let about: String, packets: [Data], forged: [Data], viewers: [Viewer]
        var testDescription: String { about }
    }

    struct Viewer: Decodable {
        let name: String, device: [String: Data], welcome: LockedBoard.Welcome, sees: Sees
    }

    struct Sees: Decodable, Equatable {
        let members: [String], removed: [String], conflicting: [String], missing: [String: Int], names: [String: String]
        let changes: [String: String], canSend: Bool, refused: Int
    }

    private final class Here {}

    static func examples() throws -> [Example] {
        let folder = try #require(Bundle(for: Here.self).url(forResource: "locked-sync", withExtension: nil))
        let decoder = JSONDecoder()
        decoder.dataDecodingStrategy = .base64
        return try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" }.map { try decoder.decode(Example.self, from: Data(contentsOf: $0)) }
    }

    @Test func theSharedPacketsAreHere() throws {
        #expect(try Self.examples().count >= 3)
    }

    @Test(arguments: try examples())
    func openTheSameWayInAnyOrder(_ example: Example) throws {
        for viewer in example.viewers {
            let device = try #require(DeviceKeys(secret: viewer.device["sign"]! + viewer.device["seal"]!))
            for _ in 0..<5 {
                var board = try LockedBoard(device: device, welcome: viewer.welcome)
                var refused = 0
                for packet in (example.packets + example.forged).shuffled() { refused += board.receive([packet]) }
                #expect(viewer.sees == Sees(
                    members: board.members, removed: board.removed, conflicting: board.conflicting, missing: board.missing,
                    names: board.names, changes: board.changes.mapValues { String(decoding: $0, as: UTF8.self) },
                    canSend: board.canSend, refused: refused
                ))
            }
        }
    }

    @Test(arguments: [(1, 1024), (1024, 1024), (1025, 1088), (2047, 2048), (5000, 5120), (100_000, 100_352), (262_145, 270_336)])
    func lengthsAreRoundedUp(_ length: Int, _ rounded: Int) {
        #expect(LockedBoard.paddedLength(length) == rounded)
    }

    @Test func anAlteredPacketIsRefused() throws {
        var ana = try LockedBoard.start(on: DeviceKeys())
        let ben = DeviceKeys()
        let welcome = try ana.add(ben.card)
        let before = ana.packets
        let packet = try #require(try ana.send([Data(#"{"id":"a","kind":"x"}"#.utf8)], name: "Ana").first)
        var board = try LockedBoard(device: ben, welcome: welcome, packets: before)
        for at in [17, 48, 49, 120, 700, packet.count - 1] {
            var altered = packet
            altered[at] ^= 1
            #expect(board.receive([altered]) == 1)
        }
        for length in [0, 1, 16, 48, 64] { #expect(board.receive([packet.prefix(length)]) == 1) }
        #expect(board.changes.isEmpty)
        #expect(board.receive([packet]) == 0)
        #expect(board.changes.count == 1)
        #expect(throws: LockedBoard.Problem.self) { try LockedBoard(device: DeviceKeys(), welcome: welcome) }
    }

    @Test func aDeviceThatUsesOneNumberTwiceIsStopped() throws {
        var ana = try LockedBoard.start(on: DeviceKeys())
        let ben = DeviceKeys()
        var one = try LockedBoard(device: ben, welcome: try ana.add(ben.card), packets: ana.packets)
        var two = one
        ana.receive(try one.send([Data(#"{"id":"one"}"#.utf8)], name: "Ben"))
        ana.receive(try two.send([Data(#"{"id":"two"}"#.utf8)], name: "Ben"))
        #expect(ana.conflicting == [ben.id])
        #expect(ana.changes.isEmpty)
    }
}

/// Keys in memory instead of the Keychain.
final class TestSecrets: DeviceKeyStoring, @unchecked Sendable {
    var items: [String: Data] = [:]
    func save(_ secret: Data, as name: String) { items[name] = secret }
    func load(_ name: String) -> Data? { items[name] }
    func delete(_ name: String) { items[name] = nil }
}

@MainActor
struct BoardSyncTests {
    let root = FileManager.default.temporaryDirectory.appending(path: "Sync-\(UUID().uuidString)")
    let place = MailboxPlace.new()

    private func folder(_ name: String) -> URL { root.appending(path: "\(name)/ws_board") }

    private func start(_ name: String = "Ana") throws -> BoardSync {
        try BoardSync(
            sharing: LocalBoard(starting: "Kitchen", key: "KR", in: folder(name)), as: DeviceKeys(), mailbox: place, in: folder(name)
        )
    }

    private func join(_ name: String, by other: BoardSync) throws -> BoardSync {
        let device = DeviceKeys()
        return try BoardSync(joining: try other.add(device.card), as: device, mailbox: place, in: folder(name), board: nil)
    }

    private func reopen(_ name: String, as device: DeviceKeys) throws -> BoardSync? {
        let board = try #require(LocalBoard(opening: folder(name).appending(path: LocalBoard.fileName), id: "ws_board"))
        return try BoardSync(opening: board, as: device, in: folder(name))
    }

    private func meet(_ devices: BoardSync...) throws {
        for _ in 0..<4 {
            for device in devices { _ = try device.packetsToSend() }
            let all = devices.flatMap(\.locked.packets)
            for device in devices { #expect(try device.receive(all) == 0) }
        }
    }

    private func ticket(_ title: String) -> CreateTicket {
        CreateTicket(title: title, type: .story, status: .todo, priority: .medium)
    }

    @Test func twoDevicesThatWereApartEndUpWithOneBoard() async throws {
        let ana = try start()
        let paint = try ana.board.createTicket(ticket("Paint")).id
        let ben = try join("Ben", by: ana)
        #expect(ben.board.problem == .waiting)
        #expect(throws: LocalBoard.Problem.self) { try ben.board.createTicket(ticket("Too early")) }
        try meet(ana, ben)
        #expect(ben.board.problem == nil)
        #expect(ben.board.workspace.displayName == "Kitchen")

        try ana.board.updateTicket(paint, TicketUpdate(title: "Paint the wall"))
        _ = try ana.board.createTicket(ticket("Order tiles"))
        // Edits in the same millisecond are a tie, which either may win.
        try await Task.sleep(for: .milliseconds(5))
        try ben.board.updateTicket(paint, TicketUpdate(title: "Paint the door", status: .done))
        _ = try ben.board.createTicket(ticket("Call the plumber"))
        try meet(ana, ben)

        #expect(ana.board.state.tickets == ben.board.state.tickets)
        #expect(ana.board.state.tickets.map(\.id) == ["KR-1", "KR-2", "KR-3"])
        #expect(Set(ana.board.state.tickets.map(\.title)) == ["Paint the door", "Order tiles", "Call the plumber"])
        // Ben's title won because it is newer, and Ana's is still in the history.
        func history(_ sync: BoardSync) -> [[String?]] { sync.board.state.history.map { [$0.field, $0.oldValue, $0.newValue] } }
        #expect(history(ana) == history(ben))
        let titles = ana.board.state.history.filter { $0.field == "title" }.map(\.newValue)
        #expect(titles.contains("Paint the wall") && titles.contains("Paint the door"))
        // With nothing new there is nothing to send.
        #expect(try ana.packetsToSend().isEmpty)
    }

    @Test func aRemovedDeviceGetsNothingNew() throws {
        let ana = try start(), ben = try join("Ben", by: ana), cat = try join("Cat", by: ana)
        try meet(ana, ben, cat)
        try ana.remove(ben.locked.device.id)
        _ = try ana.board.createTicket(ticket("Secret"))
        try meet(ana, cat)
        try meet(ana, ben, cat)
        #expect(cat.board.state.tickets.map(\.title) == ["Secret"])
        #expect(ben.board.state.tickets.isEmpty)
        #expect(!ben.locked.canSend)
        _ = try ben.board.createTicket(ticket("Mine alone"))
        #expect(try ben.packetsToSend().isEmpty)
        #expect(ben.board.state.tickets.count == 1)
    }

    @Test func nothingReadableIsInAPacketOrTheLockedFolder() throws {
        let ana = try start(), ben = try join("Ben", by: ana)
        _ = try ana.board.createTicket(ticket("Surprise party"))
        try meet(ana, ben)
        let locked = folder("Ana").appending(path: "locked")
        let files = try FileManager.default.contentsOfDirectory(at: locked, includingPropertiesForKeys: nil).map { try Data(contentsOf: $0) }
        #expect(files.count >= 4)
        let secret = ana.locked.device.secret
        let hidden = ["Surprise", "party", "Kitchen", "ticket.create", "payload", "device", Device.kind, ana.locked.device.id].map { Data($0.utf8) }
            + [secret.prefix(32), secret.suffix(32), Data(hex: ana.locked.device.id)!]
        for packet in ana.locked.packets { for word in hidden { #expect(packet.range(of: word) == nil) } }
        for file in files {
            #expect(file.range(of: Data("Surprise".utf8)) == nil)
            #expect(file.range(of: Data(secret.prefix(32).base64EncodedString().utf8)) == nil)
        }
        #expect(try locked.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    }

    @Test func everythingIsThereAfterReopening() throws {
        let ana = try start(), ben = try join("Ben", by: ana)
        _ = try ana.board.createTicket(ticket("One"))
        try meet(ana, ben)
        _ = try ben.board.createTicket(ticket("Two"))
        let packets = try ben.packetsToSend()
        let again = try #require(try reopen("Ben", as: ben.locked.device))
        #expect(again.board.state.tickets == ben.board.state.tickets)
        #expect(Set(again.locked.packets) == Set(ben.locked.packets))
        #expect(try again.packetsToSend().isEmpty)
        try ana.receive(packets)
        #expect(ana.board.state.tickets.map(\.title) == ["One", "Two"])
        #expect(try reopen("Ana", as: ana.locked.device)?.board.state.tickets == ana.board.state.tickets)
    }

    /// The app can close after saving packets and before adding their changes.
    @Test func changesThatWereCutOffAreAddedOnOpening() throws {
        let ana = try start(), ben = try join("Ben", by: ana)
        try meet(ana, ben)
        let file = folder("Ben").appending(path: LocalBoard.fileName)
        let before = try Data(contentsOf: file)
        _ = try ana.board.createTicket(ticket("One"))
        try meet(ana, ben)
        try before.write(to: file)
        #expect(try reopen("Ben", as: ben.locked.device)?.board.state.tickets.map(\.title) == ["One"])
    }

    @Test func aDeviceAddedAgainKeepsItsEdits() throws {
        let ana = try start(), ben = try join("Ben", by: ana)
        try meet(ana, ben)
        _ = try ben.board.createTicket(ticket("Only here"))
        let device = DeviceKeys()
        let again = try BoardSync(joining: try ana.add(device.card), as: device, mailbox: place, in: folder("Ben"), board: ben.board)
        try meet(ana, again)
        #expect(ana.board.state.tickets.map(\.title) == ["Only here"])
    }

    @Test func aChangeFromANewerVersionIsKeptAndPassedOn() throws {
        let ana = try start(), ben = try join("Ben", by: ana), cat = try join("Cat", by: ana)
        let newer = Data(#"{"v":4,"id":"01KDFX00000000000000000009","new":1.50}"#.utf8)
        var phone = ana.locked
        try ben.receive(try phone.send([newer], name: "Ana") + ana.locked.packets)
        #expect(ben.board.problem == .newerVersion)
        #expect(try ben.board.lines().contains(newer))
        try cat.receive(ben.locked.packets)
        #expect(try cat.board.lines().contains(newer))
    }

    /// A packet may have reached the disk before the error, so making another with its
    /// number would look like two devices with the same keys.
    @Test func afterAFailedSaveTheSamePacketsAreUsed() throws {
        let ana = try start(), ben = try join("Ben", by: ana)
        try meet(ana, ben)
        let locked = folder("Ben").appending(path: "locked")
        func canWrite(_ yes: Bool) throws {
            try FileManager.default.setAttributes([.posixPermissions: yes ? 0o755 : 0o555], ofItemAtPath: locked.path)
        }
        _ = try ben.board.createTicket(ticket("One"))
        try canWrite(false)
        #expect(throws: (any Error).self) { try ben.packetsToSend() }
        let packets = Set(ben.locked.packets)
        #expect(throws: (any Error).self) { try ben.packetsToSend() }
        #expect(Set(ben.locked.packets) == packets)
        try canWrite(true)
        _ = try ben.board.createTicket(ticket("Two"))
        _ = try ben.packetsToSend()
        #expect(packets.isSubset(of: ben.locked.packets))
        let again = try #require(try reopen("Ben", as: ben.locked.device))
        #expect(again.locked.canSend && Set(again.locked.packets) == Set(ben.locked.packets))
        try meet(ana, again)
        #expect(Set(ana.board.state.tickets.map(\.title)) == ["One", "Two"])
    }

    @Test func aFileThatCantBeReadIsNeverWrittenOver() throws {
        let ana = try start()
        _ = try ana.board.createTicket(ticket("Not sent yet"))
        let file = folder("Ana").appending(path: LocalBoard.fileName)
        let before = try Data(contentsOf: file)
        try FileManager.default.setAttributes([.posixPermissions: 0o200], ofItemAtPath: file.path)
        let board = try #require(LocalBoard(opening: file, id: "ws_board"))
        #expect(board.problem == .damaged)
        #expect(throws: LocalBoard.Problem.self) { try board.merge(["x": Data(#"{"v":4,"id":"x"}"#.utf8)]) }
        #expect(throws: LocalBoard.Problem.self) { try board.lines() }
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path)
        #expect(try Data(contentsOf: file) == before)
    }

    @Test func halfAnEmojiFromTheCommandLineIsShownAsAMark() throws {
        let ana = try start(), ben = try join("Ben", by: ana)
        _ = try ana.board.createTicket(ticket("TITLE"))
        let line = try #require(try ana.board.lines().last)
        let half = String(decoding: line, as: UTF8.self).replacing("TITLE", with: #"a\\\ud83d\ud83d\ude00\ud83d"#)
        var phone = ana.locked
        try ben.receive(try phone.send([try ana.board.lines()[0], Data(half.utf8)], name: "Ana") + ana.locked.packets)
        #expect(ben.unclearChanges == 0)
        #expect(ben.board.state.tickets.map(\.title) == ["a\\\u{FFFD}\u{1F600}\u{FFFD}"])
        #expect(try ben.board.lines().contains(Data(half.utf8)))
    }

    @Test func aChangeNobodyCanMakeSenseOfIsCounted() throws {
        let ana = try start(), ben = try join("Ben", by: ana)
        var phone = ana.locked
        try ben.receive(try phone.send([Data(#"{"id":"odd","kind":5}"#.utf8)], name: "Ana") + ana.locked.packets)
        #expect(ben.unclearChanges == 1)
    }

    @Test func aBrokenOrHugeLineDoesNotHoldUpOthers() throws {
        var board = try LockedBoard.start(on: DeviceKeys())
        let good = Data(#"{"id":"good","kind":"x"}"#.utf8)
        let broken = Data(#"{"id":"broken","kind":""#.utf8) + [0xFF] + Data(#""}"#.utf8)
        let huge = Data(#"{"id":"huge","kind":"\#(String(repeating: "x", count: LockedBoard.changeBytes))"}"#.utf8)
        _ = try board.send([broken, huge, good], name: "Ana")
        #expect(Set(board.changes.keys) == ["good"])
        #expect(try board.send([broken, huge, good], name: "Ana").isEmpty)
    }

    @Test func aTicketTooLongToSyncIsRefused() throws {
        let board = try start().board
        #expect(throws: LocalBoard.EditError.self) {
            _ = try board.createTicket(ticket(String(repeating: "x", count: LockedBoard.changeBytes)))
        }
        #expect(board.state.tickets.isEmpty)
    }

    @Test func twoVersionsOfOneChangeEndAsOne() throws {
        let ana = try start(), ben = try join("Ben", by: ana)
        try meet(ana, ben)
        let line = String(decoding: try ana.board.lines()[0], as: UTF8.self).replacing("Kitchen", with: "Kitten")
        let id = try #require(LockedJSON.change(Data(line.utf8))?.id)
        try ben.board.merge([id: Data(line.utf8)])
        try meet(ana, ben)
        #expect(ana.board.workspace.name == ben.board.workspace.name)
        #expect(try reopen("Ana", as: ana.locked.device)?.board.workspace.name == ben.board.workspace.name)
        #expect(try ana.packetsToSend().isEmpty)
    }

    @Test func aBoardOnlyHereHasNoLockedFolder() throws {
        _ = try LocalBoard(starting: "Alone", key: "AL", in: folder("Dee"))
        #expect(try reopen("Dee", as: DeviceKeys()) == nil)
    }

    @Test func theRealKeychainKeepsKeysOnThisDevice() throws {
        let keychain = KeychainDeviceKeys(), name = "test-\(UUID().uuidString)"
        let secret = DeviceKeys().secret
        #expect(try keychain.load(name) == nil)
        try keychain.save(secret, as: name)
        defer { try? keychain.delete(name) }
        #expect(try keychain.load(name) == secret)
        var found: CFTypeRef?
        let query: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword, kSecAttrAccount: name, kSecReturnAttributes: true,
            kSecAttrSynchronizable: kSecAttrSynchronizableAny, kSecUseDataProtectionKeychain: true,
        ]
        #expect(SecItemCopyMatching(query as CFDictionary, &found) == errSecSuccess)
        let item = try #require(found as? [CFString: Any])
        #expect(item[kSecAttrAccessible] as? String == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
        #expect(item[kSecAttrSynchronizable] as? Bool != true)
        try keychain.delete(name)
        #expect(try keychain.load(name) == nil)
    }
}

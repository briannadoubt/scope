import Foundation

/// The person's own devices: who they are, and which boards they share. It is a locked
/// board of its own that never shows, so adding a device once is enough for every
/// board, now and later. `docs/your-devices.md` has the format.
@MainActor
final class DeviceGroup {
    let store: LockedStore
    var locked: LockedBoard { store.locked }
    var device: DeviceKeys { locked.device }
    private let folder: URL

    /// A line of the group's own log.
    private struct Line: Codable {
        var id = ULID.make(at: Stamp.milliseconds(Date()))
        let kind: String
        let board: String
        var locked: String?
        var mailbox: MailboxPlace?
        var to: String?
        var key: String?
        var sealed: String?
        /// Boards need a kind this version knows and everything it says to be there.
        var share: Share? {
            guard kind == "device.board", let locked, let mailbox, let to, let key, let sealed else { return nil }
            return Share(board: board, mailbox: mailbox, to: to, welcome: .init(board: locked, key: key, sealed: sealed))
        }
    }

    /// One device's way into one board.
    struct Share: Equatable {
        let board: String, mailbox: MailboxPlace, to: String, welcome: LockedBoard.Welcome
    }

    // MARK: Setting up

    /// Only this device so far.
    init(startingIn folder: URL, address: URL, secrets: DeviceKeyStoring) throws {
        self.folder = folder
        let device = try Self.newKeys(in: folder, secrets: secrets)
        store = try LockedStore(try LockedBoard.start(on: device), mailbox: .new(at: address), in: Self.lockedFolder(in: folder))
    }

    /// Joins the devices that let this one in. `device` is what they added.
    init(joining welcome: LockedBoard.Welcome, as device: DeviceKeys, mailbox: MailboxPlace, in folder: URL, secrets: DeviceKeyStoring) throws {
        self.folder = folder
        let locked = try LockedBoard(device: device, welcome: welcome)
        try Self.keep(device, in: folder, secrets: secrets)
        store = try LockedStore(locked, mailbox: mailbox, in: Self.lockedFolder(in: folder))
    }

    /// `nil` if this device doesn't share boards, or was restored from a backup, which
    /// has the boards but none of this.
    init?(openingIn folder: URL, secrets: DeviceKeyStoring) throws {
        guard let name = try? String(contentsOf: Self.keysFile(in: folder), encoding: .utf8),
              let secret = try secrets.load(name), let device = DeviceKeys(secret: secret),
              let store = try LockedStore(openingIn: Self.lockedFolder(in: folder), as: device) else { return nil }
        (self.folder, self.store) = (folder, store)
    }

    static func forget(in folder: URL, secrets: DeviceKeyStoring) throws {
        if let name = try? String(contentsOf: keysFile(in: folder), encoding: .utf8) { try secrets.delete(name) }
        if FileManager.default.fileExists(atPath: folder.path) { try FileManager.default.removeItem(at: folder) }
    }

    private static func newKeys(in folder: URL, secrets: DeviceKeyStoring) throws -> DeviceKeys {
        let device = DeviceKeys()
        try keep(device, in: folder, secrets: secrets)
        return device
    }

    private static func keep(_ device: DeviceKeys, in folder: URL, secrets: DeviceKeyStoring) throws {
        try forget(in: folder, secrets: secrets)
        let name = UUID().uuidString
        try secrets.save(device.secret, as: name)
        var folder = folder
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var notInBackups = URLResourceValues()
        notInBackups.isExcludedFromBackup = true
        try folder.setResourceValues(notInBackups)
        try Data(name.utf8).write(to: keysFile(in: folder), options: .atomic)
    }

    private static func keysFile(in folder: URL) -> URL { folder.appending(path: "keys") }
    private static func lockedFolder(in folder: URL) -> URL { folder.appending(path: "locked") }

    // MARK: Boards

    private var lines: [Line] {
        locked.changes.values.compactMap { try? JSONDecoder().decode(Line.self, from: $0) }.sorted { $0.id < $1.id }
    }

    /// Boards somebody deleted on all devices.
    var goneBoards: Set<String> { Set(lines.filter { $0.kind == "device.board_gone" }.map(\.board)) }

    /// Ways into the shared boards. If two devices began sharing one board while apart,
    /// everybody goes with the same one: the lowest id.
    var shares: [String: [Share]] {
        let (lines, gone) = (lines, goneBoards)
        var moved: [String: MailboxPlace] = [:]
        for line in lines where line.kind == "device.mailbox" { moved[line.board] = line.mailbox }
        return Dictionary(grouping: lines.compactMap(\.share).filter { !gone.contains($0.board) }, by: \.board).mapValues { shares in
            let first = shares.map(\.welcome.board).min()
            return shares.filter { $0.welcome.board == first }.map {
                Share(board: $0.board, mailbox: moved[$0.board] ?? $0.mailbox, to: $0.to, welcome: $0.welcome)
            }
        }
    }

    func share(_ board: BoardSync, with device: String, _ welcome: LockedBoard.Welcome) throws {
        try write(Line(
            kind: "device.board", board: board.board.id, locked: welcome.board, mailbox: board.store.mailbox, to: device,
            key: welcome.key, sealed: welcome.sealed
        ))
    }

    func deleteEverywhere(_ board: String) throws { try write(Line(kind: "device.board_gone", board: board)) }

    func move(_ board: String, to place: MailboxPlace) throws { try write(Line(kind: "device.mailbox", board: board, mailbox: place)) }

    /// Tells the others what this device is called.
    func sayName() throws {
        if locked.names[device.id] != Device.name { try write(Line(kind: "device.here", board: "")) }
    }

    // MARK: Recovery codes

    /// A code that lets a new device in, for as long as it is one of the group's devices.
    struct Recovery: Equatable {
        /// The device the code stands for.
        let device: String
        /// Its mailbox, and what belongs in there.
        let mailbox: MailboxPlace, packet: Data
        let made: Date?
    }

    /// The newest is last. There is more than one only if two devices made theirs while apart.
    var recoveries: [Recovery] {
        let members = Set(locked.members)
        var found: [Recovery] = []
        for line in lines where line.kind == "device.recovery" {
            guard let device = line.to, members.contains(device), let mailbox = line.mailbox,
                  let packet = line.sealed.flatMap({ Data(base64Encoded: $0) }) else { continue }
            found.removeAll { $0.device == device }
            found.append(Recovery(device: device, mailbox: mailbox, packet: packet, made: ULID.date(of: line.id)))
        }
        return found
    }

    /// Devices a person can hold, so without recovery codes.
    var people: [String] {
        let codes = Set(recoveries.map(\.device))
        return locked.members.filter { !codes.contains($0) }
    }

    func keep(_ code: RecoveryCode, _ packet: Data, at mailbox: MailboxPlace) throws {
        try write(Line(kind: "device.recovery", board: "", mailbox: mailbox, to: code.device.id, sealed: packet.base64EncodedString()))
    }

    // MARK: Mailboxes to delete

    private var leftoversFile: URL { folder.appending(path: "leftovers.json") }

    /// Mailboxes of deleted boards that couldn't be deleted yet.
    var leftovers: [MailboxPlace] {
        get { (try? JSONDecoder().decode([MailboxPlace].self, from: Data(contentsOf: leftoversFile))) ?? [] }
        set { try? JSONEncoder().encode(newValue).write(to: leftoversFile, options: .atomic) }
    }

    private func write(_ line: Line) throws { try send([try JSONEncoder().encode(line)]) }

    /// Also hands out keys and passes on what a removed device wrote, where that is needed.
    func send(_ new: [Data] = []) throws {
        try store.change { _ = try $0.send($0.changes.values + new, name: Device.name) }
    }
}

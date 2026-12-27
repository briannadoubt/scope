import Foundation

/// Keeps a board on this device the same as on the person's other devices, by making
/// and taking in locked packets. `DeviceSync` carries them.
@MainActor
final class BoardSync {
    let board: LocalBoard
    let store: LockedStore
    var locked: LockedBoard { store.locked }
    /// Changes from other devices that this version of Scope can't make sense of.
    private(set) var unclearChanges = 0

    /// Gets a board that is only on this device ready for others.
    init(sharing board: LocalBoard, as device: DeviceKeys, mailbox: MailboxPlace, in folder: URL) throws {
        self.board = board
        store = try LockedStore(try LockedBoard.start(on: device), mailbox: mailbox, in: Self.lockedFolder(in: folder))
    }

    /// Joins a board another device let this one into. If the board is here already, its
    /// changes are kept and sent to the others.
    init(joining welcome: LockedBoard.Welcome, as device: DeviceKeys, mailbox: MailboxPlace, in folder: URL, board: LocalBoard?) throws {
        let locked = try LockedBoard(device: device, welcome: welcome)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let hadFile = FileManager.default.fileExists(atPath: folder.appending(path: LocalBoard.fileName).path)
        store = try LockedStore(locked, mailbox: mailbox, in: Self.lockedFolder(in: folder))
        self.board = try board ?? (hadFile
            ? LocalBoard(opening: folder.appending(path: LocalBoard.fileName), id: folder.lastPathComponent)
            : nil) ?? LocalBoard(joiningIn: folder)
    }

    /// `nil` for a board that is only on this device.
    init?(opening board: LocalBoard, as device: DeviceKeys, in folder: URL) throws {
        guard let store = try LockedStore(openingIn: Self.lockedFolder(in: folder), as: device) else { return nil }
        (self.board, self.store) = (board, store)
        // The app may have closed between saving packets and adding their changes.
        unclearChanges = try board.merge(store.locked.changes)
    }

    nonisolated static func lockedFolder(in folder: URL) -> URL { folder.appending(path: "locked") }
    nonisolated static func isSetUp(in folder: URL) -> Bool { LockedStore.isSetUp(in: lockedFolder(in: folder)) }

    /// Locks everything the other devices don't have yet. The packets are saved before
    /// they are returned, and `locked.packets` has all of them. After an error, send those again.
    @discardableResult
    func packetsToSend() throws -> [Data] {
        let lines = try board.lines()
        return try store.change { try $0.send(lines, name: Device.kind) }
    }

    /// Takes in packets in any order. Returns how many were refused as altered or forged.
    @discardableResult
    func receive(_ packets: [Data]) throws -> Int {
        let refused = try store.receive(packets)
        unclearChanges = try board.merge(locked.changes)
        return refused
    }

    /// Lets another device in, and returns the welcome only that device can open.
    func add(_ device: DeviceKeys.Card) throws -> LockedBoard.Welcome { try store.change { try $0.add(device) } }

    /// Shuts a device out. The others get a new key, so it can't read what comes after.
    func remove(_ device: String) throws { try store.change { try $0.remove(device) } }
}

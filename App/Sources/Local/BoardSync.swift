import CryptoKit
import Foundation
import Security

/// Keeps a board on this device the same as on the person's other devices, by
/// making and taking in locked packets. Something else carries them between devices.
///
/// Each board has its own device keys, kept in the Keychain. Packets are in the
/// board's folder but not in backups: a restored device gets new keys and is added
/// again, so that it never uses a packet number twice.
@MainActor
final class BoardSync {
    let board: LocalBoard
    private(set) var locked: LockedBoard
    private let folder: URL
    private var saved: Set<String> = []
    /// Changes from other devices that this version of Scope can't make sense of.
    private(set) var unclearChanges = 0

    private struct Setup: Codable {
        /// Which Keychain item holds this device's keys for the board.
        let keys: String
        let welcome: LockedBoard.Welcome
    }

    enum Problem: LocalizedError {
        case keysMissing

        var errorDescription: String? {
            "This device's keys for the board are gone, which happens after restoring a backup. Add this device again."
        }
    }

    // MARK: Setting up

    /// Gets a board that is only on this device ready for others.
    static func start(_ board: LocalBoard, in folder: URL, secrets: DeviceKeyStoring = KeychainDeviceKeys()) throws -> BoardSync {
        let device = DeviceKeys()
        let locked = try LockedBoard.start(on: device)
        return try setUp(board, locked, in: folder, secrets: secrets)
    }

    /// Joins a board another device let this one into. `device` is the one it added.
    static func join(
        _ welcome: LockedBoard.Welcome, as device: DeviceKeys, in folder: URL, secrets: DeviceKeyStoring = KeychainDeviceKeys()
    ) throws -> BoardSync {
        let locked = try LockedBoard(device: device, welcome: welcome)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let file = folder.appending(path: LocalBoard.fileName)
        let existing = FileManager.default.fileExists(atPath: file.path) ? LocalBoard(opening: file, id: folder.lastPathComponent) : nil
        return try setUp(try existing ?? LocalBoard(joiningIn: folder), locked, in: folder, secrets: secrets)
    }

    private static func setUp(
        _ board: LocalBoard, _ locked: LockedBoard, in folder: URL, secrets: DeviceKeyStoring
    ) throws -> BoardSync {
        forgetKeys(in: folder, secrets: secrets)
        try? FileManager.default.removeItem(at: lockedFolder(in: folder))
        let setup = Setup(keys: UUID().uuidString, welcome: locked.welcome)
        try secrets.save(locked.device.secret, as: setup.keys)
        var packets = lockedFolder(in: folder)
        try FileManager.default.createDirectory(at: packets, withIntermediateDirectories: true)
        var notInBackups = URLResourceValues()
        notInBackups.isExcludedFromBackup = true
        try packets.setResourceValues(notInBackups)
        let sync = BoardSync(board, locked, in: folder)
        try sync.save(locked.packets)
        // Last, because the board counts as set up once this is there.
        try Self.write(try JSONEncoder().encode(setup), to: setupFile(in: folder))
        return sync
    }

    /// `nil` for a board that is only on this device.
    static func open(_ board: LocalBoard, in folder: URL, secrets: DeviceKeyStoring = KeychainDeviceKeys()) throws -> BoardSync? {
        guard let setup = setup(in: folder) else { return nil }
        guard let secret = try secrets.load(setup.keys), let device = DeviceKeys(secret: secret) else { throw Problem.keysMissing }
        let files = try FileManager.default.contentsOfDirectory(at: lockedFolder(in: folder), includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "packet" }
        let sync = BoardSync(
            board, try LockedBoard(device: device, welcome: setup.welcome, packets: try files.map { try Data(contentsOf: $0) }), in: folder
        )
        sync.saved = Set(files.map { $0.deletingPathExtension().lastPathComponent })
        // The app may have closed between saving packets and adding their changes.
        sync.unclearChanges = try board.merge(sync.locked.changes)
        return sync
    }

    private init(_ board: LocalBoard, _ locked: LockedBoard, in folder: URL) {
        (self.board, self.locked, self.folder) = (board, locked, folder)
    }

    nonisolated static func isSetUp(in folder: URL) -> Bool { setup(in: folder) != nil }

    nonisolated static func forgetKeys(in folder: URL, secrets: DeviceKeyStoring = KeychainDeviceKeys()) {
        if let setup = setup(in: folder) { try? secrets.delete(setup.keys) }
    }

    private nonisolated static func setup(in folder: URL) -> Setup? {
        (try? Data(contentsOf: setupFile(in: folder))).flatMap { try? JSONDecoder().decode(Setup.self, from: $0) }
    }

    private nonisolated static func lockedFolder(in folder: URL) -> URL { folder.appending(path: "locked") }
    private nonisolated static func setupFile(in folder: URL) -> URL { lockedFolder(in: folder).appending(path: "setup.json") }

    // MARK: Sending and receiving

    /// Locks everything the other devices don't have yet. The packets are saved before
    /// they are returned, and `locked.packets` has all of them. After an error, send those again.
    func packetsToSend() throws -> [Data] {
        let lines = try board.lines()
        return try change { try $0.send(lines, name: Device.kind) }
    }

    /// Takes in packets in any order. Returns how many were refused as altered or forged.
    @discardableResult
    func receive(_ packets: [Data]) throws -> Int {
        var next = locked
        let refused = next.receive(packets)
        try keep(next)
        unclearChanges = try board.merge(next.changes)
        return refused
    }

    /// Lets another device in, and returns the welcome only that device can open.
    func add(_ device: DeviceKeys.Card) throws -> LockedBoard.Welcome { try change { try $0.add(device) } }

    /// Shuts a device out. The others get a new key, so it can't read what comes after.
    func remove(_ device: String) throws { try change { try $0.remove(device) } }

    private func change<Result>(_ make: (inout LockedBoard) throws -> Result) throws -> Result {
        // What couldn't be saved earlier goes first.
        try save(locked.packets)
        var next = locked
        let result = try make(&next)
        try keep(next)
        return result
    }

    /// Goes on with these packets even if saving fails. Some may be on the disk already, and
    /// making others with the same numbers would look like a second device with these keys.
    private func keep(_ next: LockedBoard) throws {
        locked = next
        try save(next.packets)
    }

    /// In order, so that whatever happens, a packet is only here if the ones before it are.
    private func save(_ packets: [Data]) throws {
        let folder = Self.lockedFolder(in: folder)
        for packet in packets {
            let name = Data(SHA256.hash(data: packet)).hex
            guard !saved.contains(name) else { continue }
            try Self.write(packet, to: folder.appending(path: "\(name).packet"))
            saved.insert(name)
        }
    }

    /// Writes a whole file that is really on the disk, or none of it.
    private static func write(_ data: Data, to file: URL) throws {
        let unfinished = file.appendingPathExtension("part")
        try data.write(to: unfinished)
        try flush(unfinished)
        guard rename(unfinished.path, file.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
        try flush(file.deletingLastPathComponent())
    }

    /// Waits until a file or folder would survive the power going out.
    private static func flush(_ url: URL) throws {
        let opened = Darwin.open(url.path, O_RDONLY)
        guard opened >= 0 else { throw CocoaError(.fileWriteUnknown) }
        defer { close(opened) }
        guard fcntl(opened, F_FULLFSYNC) == 0 || fsync(opened) == 0 else { throw CocoaError(.fileWriteUnknown) }
    }
}

// MARK: - Where the keys are

protocol DeviceKeyStoring: Sendable {
    func save(_ secret: Data, as name: String) throws
    func load(_ name: String) throws -> Data?
    func delete(_ name: String) throws
}

/// In the Keychain, on this device only: never in iCloud Keychain, and not moved to
/// another device by a backup. A removed device could otherwise get back in.
struct KeychainDeviceKeys: DeviceKeyStoring {
    private func item(_ name: String) -> [CFString: Any] {
        [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: "com.briannadoubt.scope.board-keys",
            kSecAttrAccount: name,
            kSecAttrSynchronizable: false,
            kSecUseDataProtectionKeychain: true,
        ]
    }

    func save(_ secret: Data, as name: String) throws {
        var new = item(name)
        new[kSecValueData] = secret
        new[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        try check(SecItemAdd(new as CFDictionary, nil))
    }

    func load(_ name: String) throws -> Data? {
        var query = item(name)
        query[kSecReturnData] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        try check(status)
        return result as? Data
    }

    func delete(_ name: String) throws {
        let status = SecItemDelete(item(name) as CFDictionary)
        if status != errSecItemNotFound { try check(status) }
    }

    private func check(_ status: OSStatus) throws {
        if status != errSecSuccess { throw KeychainError.unexpectedStatus(status) }
    }
}

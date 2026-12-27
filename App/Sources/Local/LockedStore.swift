import CryptoKit
import Foundation

/// A `LockedBoard` saved in a folder, with where its mailbox is and how far that got.
/// It is left out of backups: a restored device gets new keys and is added again, so
/// that it never uses a packet number twice.
@MainActor
final class LockedStore {
    private(set) var locked: LockedBoard
    private(set) var mailbox: MailboxPlace
    /// What the mailbox has. Losing this only means sending or fetching something twice.
    private(set) var progress = MailboxProgress()
    private let folder: URL
    private var saved: Set<String> = []

    private struct Setup: Codable {
        let welcome: LockedBoard.Welcome
        let mailbox: MailboxPlace
    }

    /// Starts over in `folder` with these packets.
    init(_ locked: LockedBoard, mailbox: MailboxPlace, in folder: URL) throws {
        (self.locked, self.mailbox, self.folder) = (locked, mailbox, folder)
        if FileManager.default.fileExists(atPath: folder.path) { try FileManager.default.removeItem(at: folder) }
        var packets = folder
        try FileManager.default.createDirectory(at: packets, withIntermediateDirectories: true)
        var notInBackups = URLResourceValues()
        notInBackups.isExcludedFromBackup = true
        try packets.setResourceValues(notInBackups)
        try save(locked.packets)
        // Last, because the folder counts as set up once this is there.
        try saveSetup()
    }

    /// `nil` if nothing was set up in `folder`.
    init?(openingIn folder: URL, as device: DeviceKeys) throws {
        guard let setup = Self.setup(in: folder) else { return nil }
        let files = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "packet" }
        locked = try LockedBoard(device: device, welcome: setup.welcome, packets: try files.map { try Data(contentsOf: $0) })
        saved = Set(files.map { $0.deletingPathExtension().lastPathComponent })
        (mailbox, self.folder) = (setup.mailbox, folder)
        if let data = try? Data(contentsOf: progressFile) {
            progress = (try? JSONDecoder().decode(MailboxProgress.self, from: data)) ?? progress
        }
    }

    nonisolated static func isSetUp(in folder: URL) -> Bool { setup(in: folder) != nil }

    private nonisolated static func setup(in folder: URL) -> Setup? {
        (try? Data(contentsOf: folder.appending(path: "setup.json"))).flatMap { try? JSONDecoder().decode(Setup.self, from: $0) }
    }

    private func saveSetup() throws {
        try Self.write(try JSONEncoder().encode(Setup(welcome: locked.welcome, mailbox: mailbox)), to: folder.appending(path: "setup.json"))
    }

    // MARK: Packets

    /// Takes in packets in any order. Returns how many were refused as altered or forged.
    @discardableResult
    func receive(_ packets: [Data]) throws -> Int {
        var next = locked
        let refused = next.receive(packets)
        try keep(next)
        return refused
    }

    func change<Result>(_ make: (inout LockedBoard) throws -> Result) throws -> Result {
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
        for packet in packets {
            let name = Self.name(of: packet)
            guard !saved.contains(name) else { continue }
            try Self.write(packet, to: folder.appending(path: "\(name).packet"))
            saved.insert(name)
        }
    }

    private static func name(of packet: Data) -> String { Data(SHA256.hash(data: packet)).hex }

    // MARK: The mailbox

    private var progressFile: URL { folder.appending(path: "mailbox.json") }

    /// Packets the mailbox isn't known to have. Only ones that are saved here may leave.
    var toUpload: [Data] {
        locked.packets.filter { packet in
            let name = Self.name(of: packet)
            return saved.contains(name) && !progress.has.contains(name)
        }
    }

    func mailboxHas(_ packets: [Data], upTo next: Int? = nil) {
        progress.has.formUnion(packets.map(Self.name))
        if let next { progress.next = next }
        saveProgress()
    }

    func mailboxKnows(_ devices: MailboxProgress.Devices) {
        progress.devices = devices
        saveProgress()
    }

    /// For a mailbox that lost everything, or a different one.
    func startMailboxOver(at place: MailboxPlace? = nil, made: String? = nil) throws {
        if let place {
            mailbox = place
            try saveSetup()
        }
        progress = MailboxProgress(made: made)
        saveProgress()
    }

    private func saveProgress() {
        guard let data = try? JSONEncoder().encode(progress) else { return }
        try? data.write(to: progressFile, options: .atomic)
    }

    // MARK: Files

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

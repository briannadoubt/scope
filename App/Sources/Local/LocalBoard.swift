import Foundation

/// A board kept on this device, as a file with one change per line. The file is
/// only ever added to, and it is included in the device's backups.
@MainActor
final class LocalBoard {
    let id: String
    private let file: URL
    private let now: () -> Date
    private var events: [BoardEvent]
    /// Where the last whole line ends. Anything after it was cut off while being
    /// written, so it was never shown as saved.
    private var end: UInt64
    private(set) var state: BoardState
    /// Why this board can't be shown or changed, if it can't.
    private(set) var problem: Problem?

    enum Problem: LocalizedError {
        case newerVersion, damaged

        var errorDescription: String? {
            switch self {
            case .newerVersion: "A newer version of Scope changed this board. Update the app to open it. Nothing was lost."
            case .damaged: "Scope can't read part of this board's file. The file was left as it is."
            }
        }
    }

    enum EditError: LocalizedError {
        case noTitle, notFound(String), notAnEpic(String), insideItself(String)

        var errorDescription: String? {
            switch self {
            case .noTitle: "A ticket needs a title."
            case .notFound(let id): "\(id) isn't on this board anymore."
            case .notAnEpic(let id): "\(id) isn't an epic."
            case .insideItself(let id): "\(id) can't go inside itself."
            }
        }
    }

    // MARK: Opening and starting

    /// `nil` when nothing was ever saved, because starting the board was cut short.
    init?(opening file: URL, id: String, now: @escaping () -> Date = Date.init) {
        self.id = id
        self.file = file
        self.now = now
        let contents = try? Data(contentsOf: file)
        let data = contents ?? Data()
        let whole = data.lastIndex(of: UInt8(ascii: "\n")).map { data[...$0] } ?? Data()
        if contents != nil, whole.isEmpty { return nil }
        end = UInt64(whole.count)
        events = []
        let decoder = JSONDecoder()
        for line in whole.split(separator: UInt8(ascii: "\n")) {
            if let event = try? decoder.decode(BoardEvent.self, from: line) {
                if event.isFromNewerVersion { problem = .newerVersion }
                events.append(event)
            } else if problem == nil {
                let version = try? decoder.decode(Version.self, from: line).v
                problem = (version ?? 0) > BoardEvent.formatVersion ? .newerVersion : .damaged
            }
        }
        if !events.contains(where: { $0.kind == "workspace.init" }) { problem = problem ?? .damaged }
        state = BoardState(replaying: events)
    }

    init(starting name: String, key: String, in folder: URL, now: @escaping () -> Date = Date.init) throws {
        id = folder.lastPathComponent
        file = folder.appending(path: Self.fileName)
        self.now = now
        events = []
        end = 0
        state = BoardState(replaying: [])
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try Data().write(to: file, options: .withoutOverwriting)
        try record([("workspace.init", ["key": .string(key), "name": .string(name)])])
    }

    static let fileName = "changes.jsonl"
    private struct Version: Decodable { let v: Int }

    var workspace: Workspace {
        Workspace(
            id: id, label: state.name.isEmpty ? "Board" : state.name, scopeDir: nil, key: state.key, name: state.name,
            description: state.description, overview: state.overview, kind: Workspace.onThisDevice
        )
    }

    // MARK: Changes

    func createTicket(_ new: CreateTicket) throws -> Ticket {
        let title = new.title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty else { throw EditError.noTitle }
        let number = state.nextNumber
        let permanent = ULID.make(at: Stamp.milliseconds(now()))
        try record([("ticket.create", [
            "ticketId": .string(permanent),
            "number": .int(number),
            "keyPrefix": .string(state.key),
            "ticketType": .string(new.type.rawValue),
            "title": .string(title),
            "description": .string(new.description ?? ""),
            "status": .string(new.status.rawValue),
            "priority": .string(new.priority.rawValue),
            "parentId": JSONValue(try new.parentId.map(epic)),
            "branch": .null, "prUrl": .null, "assignee": .null, "labels": .array([]),
        ])])
        return state.tickets.first { $0.number == number }!
    }

    func updateTicket(_ id: Ticket.ID, _ update: TicketUpdate) throws {
        guard let ticket = state.tickets.first(where: { $0.id == id }), let permanent = state.permanentIds[id]
        else { throw EditError.notFound(id) }
        var fields: [(String, JSONValue)] = []
        if let title = update.title?.trimmingCharacters(in: .whitespacesAndNewlines), title != ticket.title {
            guard !title.isEmpty else { throw EditError.noTitle }
            fields.append(("title", .string(title)))
        }
        if let status = update.status, status != ticket.status { fields.append(("status", .string(status.rawValue))) }
        if let priority = update.priority, priority != ticket.priority {
            fields.append(("priority", .string(priority.rawValue)))
        }
        if let text = update.description, text != ticket.description ?? "" { fields.append(("description", .string(text))) }
        if let person = update.assignee, person != ticket.assignee ?? "" {
            fields.append(("assignee", person.isEmpty ? .null : .string(person)))
        }
        if let parent = update.parentId, parent != ticket.parentId {
            let permanentParent = try epic(parent)
            guard !isInside(parent, id) else { throw EditError.insideItself(id) }
            fields.append(("parentId", .string(permanentParent)))
        }
        try record(fields.map { ("ticket.set_field", ["ticketId": .string(permanent), "field": .string($0), "value": $1]) })
    }

    func deleteTicket(_ id: Ticket.ID) throws {
        guard let permanent = state.permanentIds[id] else { throw EditError.notFound(id) }
        try record([("ticket.delete", ["ticketId": .string(permanent)])])
    }

    func rename(to name: String) throws {
        try record([("workspace.set", ["name": .string(name)])])
    }

    /// Whether a ticket is `epic`, or in it at any depth.
    private func isInside(_ id: Ticket.ID, _ epic: Ticket.ID) -> Bool {
        var next: Ticket.ID? = id
        var seen: Set<Ticket.ID> = []
        while let id = next, seen.insert(id).inserted {
            if id == epic { return true }
            next = state.tickets.first { $0.id == id }?.parentId
        }
        return false
    }

    private func epic(_ id: Ticket.ID) throws -> String {
        guard let ticket = state.tickets.first(where: { $0.id == id }), let permanent = state.permanentIds[id]
        else { throw EditError.notFound(id) }
        guard ticket.type == .epic else { throw EditError.notAnEpic(id) }
        return permanent
    }

    // MARK: Saving

    /// Saves changes to the file, then shows them. Several made at once are saved as
    /// a group, which counts only once all of it is there.
    private func record(_ changes: [(kind: String, payload: [String: JSONValue])]) throws {
        if let problem { throw problem }
        guard !changes.isEmpty else { return }
        let date = now()
        let milliseconds = Stamp.milliseconds(date)
        let group = changes.count > 1 ? ULID.make(at: milliseconds) : nil
        var latest = events.map(Stamp.of).max()

        func event(_ kind: String, _ payload: [String: JSONValue]) -> BoardEvent {
            latest = Stamp.next(after: latest, at: milliseconds)
            return BoardEvent(id: ULID.make(at: milliseconds), ts: isoDates.format(date), actor: Device.kind,
                              kind: kind, payload: payload, hlc: latest)
        }
        var new = changes.enumerated().map { index, change in
            var event = event(change.kind, change.payload)
            if let group { (event.transactionId, event.transactionIndex) = (group, index) }
            return event
        }
        if let group {
            new.append(event("transaction.commit", [
                "transactionId": .string(group), "eventIds": .array(new.map { .string($0.id) }),
            ]))
        }
        try save(new)
        events += new
        state = BoardState(replaying: events)
    }

    private func save(_ new: [BoardEvent]) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        var lines = Data()
        for event in new { lines += try encoder.encode(event) + [UInt8(ascii: "\n")] }
        let handle = try FileHandle(forWritingTo: file)
        defer { try? handle.close() }
        try handle.truncate(atOffset: end)
        try handle.seekToEnd()
        try handle.write(contentsOf: lines)
        try handle.synchronize()
        end += UInt64(lines.count)
    }
}

// MARK: - All of them

/// The folder of boards kept on this device.
@MainActor
struct LocalBoards {
    private let root: URL

    init(root: URL = URL.applicationSupportDirectory.appending(path: "Boards")) { self.root = root }

    /// Apple TV may delete an app's files whenever it needs room, and Apple Watch
    /// only shows boards from elsewhere.
    static var areAvailable: Bool {
        #if os(tvOS) || os(watchOS)
        false
        #else
        true
        #endif
    }

    func open() -> [LocalBoard] {
        let folders = (try? FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? []
        return folders.compactMap { folder in
            let file = folder.appending(path: LocalBoard.fileName)
            guard FileManager.default.fileExists(atPath: file.path) else { return nil }
            return LocalBoard(opening: file, id: folder.lastPathComponent)
        }
    }

    func start(_ name: String, key: String) throws -> LocalBoard {
        let id = "ws_" + UUID().uuidString.replacing("-", with: "").lowercased().prefix(20)
        return try LocalBoard(starting: name, key: key, in: root.appending(path: id))
    }

    func delete(_ board: LocalBoard) throws {
        try FileManager.default.removeItem(at: root.appending(path: board.id))
    }

    /// The letters before each ticket's number, worked out from the board's name.
    static func key(for name: String) -> String {
        let words = name.uppercased().split(separator: " ").map { $0.filter { $0.isASCII && ($0.isLetter || $0.isNumber) } }
            .filter { !$0.isEmpty }
        let letters = words.count > 1 ? String(words.compactMap(\.first)) : words.first ?? ""
        let key = String(letters.drop { $0.isNumber }.prefix(5))
        return key.count < 2 ? (key + "XX").prefix(2).description : key
    }

    static func isValid(key: String) -> Bool { key.wholeMatch(of: /[A-Z][A-Z0-9]{1,9}/) != nil }
}

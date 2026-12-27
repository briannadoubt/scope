import Foundation

/// One change to a board, in the format every version of Scope writes
/// (`docs/event-log-format.md`). A board is nothing but its changes, replayed in order.
struct BoardEvent: Codable, Equatable, Sendable {
    var v = Self.formatVersion
    var id: String
    var ts: String
    var actor: String
    var kind: String
    var payload: [String: JSONValue]
    /// What the change sorts by. Changes from before stamps existed have none.
    var hlc: String?
    var baseRevision: String?
    var requestId: String?
    var requestCommand: String?
    var model: String?
    var transactionId: String?
    var transactionIndex: Int?

    static let formatVersion = 3

    /// Every kind of change this version understands. A board holding any other
    /// was changed by a newer Scope, and showing it anyway would show it wrong.
    static let kinds: Set<String> = [
        "transaction.commit", "workspace.init", "workspace.set", "workspace.rekey",
        "ticket.create", "ticket.set_field", "ticket.delete", "comment.add",
        "artifact.put", "artifact.remove", "relation.add", "relation.remove",
        "agent.contract.set", "agent.lease.claim", "agent.lease.renew", "agent.lease.release",
        "agent.resources.set", "agent.attempt.start", "agent.attempt.finish", "agent.discovery.add",
        "agent.plan.revise", "agent.conflict.resolve", "agent.register", "agent.heartbeat",
        "agent.message.send", "agent.message.ack",
    ]

    var isFromNewerVersion: Bool { v > Self.formatVersion || !Self.kinds.contains(kind) }

    /// Who made the change, naming the model when an agent made it for them.
    func attributed(_ person: String) -> String { model.map { "\($0) on behalf of \(person)" } ?? person }
}

// MARK: - Order

/// Milliseconds are `Int64` because `Int` is too small for them on older Apple Watches.
enum Stamp {
    /// The stamp an event sorts by: its own, or one made from its recorded time.
    static func of(_ event: BoardEvent) -> String {
        if let hlc = event.hlc { return hlc }
        return text(milliseconds: isoDates.parse(event.ts).map(milliseconds) ?? 0, count: 0)
    }

    /// Always later than `previous`, even if this device's clock is behind, so an
    /// edit beats everything its author could already see.
    static func next(after previous: String?, at now: Int64) -> String {
        guard let previous else { return text(milliseconds: now, count: 0) }
        let parts = previous.split(separator: "-").compactMap { Int64($0) }
        guard parts.count == 2, parts[0] >= now else { return text(milliseconds: now, count: 0) }
        if parts[1] < 999_999 { return text(milliseconds: parts[0], count: parts[1] + 1) }
        return parts[0] < 9_999_999_999_999 ? text(milliseconds: parts[0] + 1, count: 0) : previous
    }

    static func milliseconds(_ date: Date) -> Int64 { Int64((date.timeIntervalSince1970 * 1000).rounded()) }

    private static func text(milliseconds: Int64, count: Int64) -> String {
        padded(milliseconds, 13) + "-" + padded(count, 6)
    }

    private static func padded(_ number: Int64, _ width: Int) -> String {
        let digits = String(number)
        return String(repeating: "0", count: max(0, width - digits.count)) + digits
    }
}

extension [BoardEvent] {
    /// In the one order every device uses: stamp, then recorded time, then id.
    func inBoardOrder() -> [BoardEvent] {
        map { (stamp: Stamp.of($0), event: $0) }
            .sorted { ($0.stamp, $0.event.ts, $0.event.id) < ($1.stamp, $1.event.ts, $1.event.id) }
            .map(\.event)
    }

    /// Without the changes of any group that hasn't fully arrived.
    func committed() -> [BoardEvent] {
        var members: [String: [String: Int]] = [:]
        var commits: [String: [String]] = [:]
        for event in self {
            if event.kind == "transaction.commit" {
                guard let group = event.payload["transactionId"]?.string else { continue }
                commits[group] = event.payload["eventIds"]?.strings
            } else if let group = event.transactionId {
                members[group, default: [:]][event.id] = event.transactionIndex
            }
        }
        let complete = Set(commits.filter { group, ids in
            members[group]?.count == ids.count && ids.indices.allSatisfy { members[group]?[ids[$0]] == $0 }
        }.keys)
        return filter { event in
            let group = event.kind == "transaction.commit" ? event.payload["transactionId"]?.string : event.transactionId
            return group.map(complete.contains) ?? true
        }
    }
}

// MARK: - Ids

enum ULID {
    private static let letters = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")

    static func make(at milliseconds: Int64) -> String {
        let time = (0..<10).map { letters[Int((milliseconds >> Int64(5 * (9 - $0))) & 31)] }
        return String(time + (0..<16).map { _ in letters.randomElement()! })
    }

    static func date(of id: String) -> Date? {
        let digits = id.prefix(10).compactMap(letters.firstIndex(of:))
        guard digits.count == 10 else { return nil }
        return Date(timeIntervalSince1970: Double(digits.reduce(Int64(0)) { $0 << 5 | Int64($1) }) / 1000)
    }
}

// MARK: - JSON

/// Any JSON value. Payloads differ by kind, and what isn't understood is kept.
enum JSONValue: Codable, Equatable, Sendable {
    case null, bool(Bool), int(Int), double(Double), string(String), array([JSONValue]), object([String: JSONValue])

    init(from decoder: Decoder) throws {
        let value = try decoder.singleValueContainer()
        if value.decodeNil() { self = .null }
        else if let string = try? value.decode(String.self) { self = .string(string) }
        else if let int = try? value.decode(Int.self) { self = .int(int) }
        else if let double = try? value.decode(Double.self) { self = .double(double) }
        else if let bool = try? value.decode(Bool.self) { self = .bool(bool) }
        else if let array = try? value.decode([JSONValue].self) { self = .array(array) }
        else { self = .object(try value.decode([String: JSONValue].self)) }
    }

    func encode(to encoder: Encoder) throws {
        var value = encoder.singleValueContainer()
        switch self {
        case .null: try value.encodeNil()
        case .bool(let bool): try value.encode(bool)
        case .int(let int): try value.encode(int)
        case .double(let double): try value.encode(double)
        case .string(let string): try value.encode(string)
        case .array(let array): try value.encode(array)
        case .object(let object): try value.encode(object)
        }
    }

    init(_ string: String?) { self = string.map(JSONValue.string) ?? .null }

    var string: String? { if case .string(let string) = self { string } else { nil } }
    var array: [JSONValue]? { if case .array(let array) = self { array } else { nil } }
    var strings: [String]? { array?.compactMap(\.string) }
    var object: [String: JSONValue]? { if case .object(let object) = self { object } else { nil } }

    var number: Double? {
        switch self {
        case .int(let int): Double(int)
        case .double(let double): double
        default: nil
        }
    }
}

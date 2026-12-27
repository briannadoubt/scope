import Foundation

/// A board worked out from its changes, by the same rules as `src/replay.js` in the
/// command line. `test/convergence` holds the boards both have to build.
struct BoardState {
    var key = ""
    var name = ""
    var description = ""
    var overview = ""
    var columns = BoardColumn.defaults
    /// By number.
    private(set) var tickets: [Ticket] = []
    private(set) var comments: [Ticket.ID: [Comment]] = [:]
    private(set) var relations: Set<Relation> = []
    /// Newest first.
    private(set) var history: [HistoryEntry] = []
    fileprivate(set) var nextNumber = 1
    /// The ids tickets have in the board's changes, which stay the same when a
    /// ticket is given a new number.
    private(set) var permanentIds: [Ticket.ID: String] = [:]
    private var claims: [Ticket.ID: [Claim]] = [:]

    struct Comment: Equatable {
        let author: String?
        let body: String
        let createdAt: String
    }

    struct Relation: Hashable {
        let from: Ticket.ID
        let type: RelationType
        let to: Ticket.ID
    }

    init(replaying events: [BoardEvent]) {
        var replay = Replay(events.committed().inBoardOrder())
        replay.run()
        self = replay.board
        let created = replay.tickets.values.sorted { ($0.number ?? 0) < ($1.number ?? 0) }
        let existing = Set(created.map(\.id))
        // Deleting a ticket takes everything about it along, and leaves the
        // tickets of a deleted epic without one.
        tickets = created.map { ticket in
            var ticket = ticket
            if let parent = ticket.parentId, !existing.contains(parent) { ticket.parentId = nil }
            return ticket
        }
        permanentIds = Dictionary(uniqueKeysWithValues: replay.tickets.map { ($1.id, $0) })
        comments = replay.comments.filter { existing.contains($0.key) }
        relations = replay.relations.filter { existing.contains($0.from) && existing.contains($0.to) }
        claims = Dictionary(grouping: replay.claims.values.filter { existing.contains($0.ticket) }, by: \.ticket)
        let titles = Dictionary(uniqueKeysWithValues: created.map { ($0.id, $0.title) })
        history = replay.changes.enumerated().reversed().compactMap { index, change in
            guard let title = titles[change.ticket] else { return nil }
            return HistoryEntry(
                id: index + 1, ticketId: change.ticket, ticketTitle: title, field: change.field,
                oldValue: change.old, newValue: change.new, changedBy: change.by, changedAt: change.at
            )
        }
    }

    private init() {}

    /// The agent working on a ticket. When two claimed it while apart, the earlier
    /// claim stands, and any made while it was still held doesn't count.
    func holder(of ticket: Ticket.ID, at now: String) -> String? {
        var standing: [Claim] = []
        for claim in (claims[ticket] ?? []).sorted(by: { ($0.claimedAt, $0.id) < ($1.claimedAt, $1.id) }) {
            if let holder = standing.last, claim.claimedAt < holder.end { continue }
            standing.append(claim)
        }
        return standing.filter { $0.releasedAt == nil && $0.expiresAt > now }.min { $0.id < $1.id }?.agent
    }

    /// Tickets holding every word of the query, best match first.
    func search(_ query: String) -> [Ticket] {
        let words = query.split(whereSeparator: \.isWhitespace).map { $0.hasPrefix("@") ? $0.dropFirst() : $0 }
            .filter { !$0.isEmpty }
        guard !words.isEmpty else { return [] }
        let ref = query.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        func isNumbered(_ id: String?) -> Bool {
            guard let id else { return false }
            return id == ref || id.split(separator: "-").last.map(String.init) == ref
        }
        let ranked = tickets.compactMap { ticket -> (rank: Int, ticket: Ticket)? in
            if isNumbered(ticket.id) { return (0, ticket) }
            if isNumbered(ticket.formerId) { return (1, ticket) }
            if words.allSatisfy({ ticket.title.localizedStandardContains($0) }) { return (2, ticket) }
            let text = [ticket.id, ticket.title, ticket.description, ticket.assignee, ticket.type.rawValue,
                        ticket.status.rawValue, ticket.priority.rawValue].compactMap { $0 }
                + ticket.labels + (comments[ticket.id] ?? []).map(\.body)
            return words.allSatisfy { word in text.contains { $0.localizedStandardContains(word) } } ? (3, ticket) : nil
        }
        // Tickets are by number already, and this keeps that order within a rank.
        return (0...3).flatMap { rank in ranked.filter { $0.rank == rank }.map(\.ticket) }
    }
}

private struct Claim {
    let id: String
    let ticket: Ticket.ID
    let agent: String
    let claimedAt: String
    var expiresAt: String
    var releasedAt: String?

    /// An expired claim can be closed much later, so its end is the earlier of the two.
    var end: String { min(releasedAt ?? expiresAt, expiresAt) }
}

// MARK: - Replay

private struct Replay {
    let events: [BoardEvent]
    var board = BoardState(empty: ())
    /// These are all by permanent id.
    var numbers: [String: (id: Ticket.ID, former: Ticket.ID?, number: Int)] = [:]
    var tickets: [String: Ticket] = [:]
    var links: [String: (branch: String?, prUrl: String?)] = [:]
    var claims: [String: Claim] = [:]
    /// And these by ticket number, like the views.
    var comments: [Ticket.ID: [BoardState.Comment]] = [:]
    var relations: Set<BoardState.Relation> = []
    var changes: [Change] = []

    struct Change {
        let ticket: Ticket.ID
        let field: String
        let old: String?
        let new: String?
        let by: String
        let at: Date
    }

    init(_ events: [BoardEvent]) { self.events = events }

    mutating func run() {
        assignNumbers()
        for event in events { apply(event) }
    }

    /// The first ticket made with a number keeps it. A later one gets the next free number.
    private mutating func assignNumbers() {
        let newKey = events.last { $0.kind == "workspace.rekey" }?.payload["to"]?.string
        var used: Set<Int> = []
        var highest = 0
        for event in events where event.kind == "ticket.create" {
            guard let permanent = event.payload["ticketId"]?.string, let wanted = event.payload["number"]?.number.map({ Int($0) }),
                  let key = newKey ?? event.payload["keyPrefix"]?.string else { continue }
            let number = used.contains(wanted) ? highest + 1 : wanted
            used.insert(number)
            highest = max(highest, number)
            numbers[permanent] = ("\(key)-\(number)", number == wanted ? nil : "\(key)-\(wanted)", number)
        }
        board.nextNumber = highest + 1
    }

    private mutating func apply(_ event: BoardEvent) {
        let payload = event.payload
        /// The permanent id and number of the ticket a change is about.
        let permanent = payload["ticketId"]?.string
        let ticket = permanent.flatMap { numbers[$0]?.id }

        switch event.kind {
        case "workspace.init", "workspace.set":
            if let key = payload["key"]?.string { board.key = key }
            if let name = payload["name"]?.string { board.name = name }
            if let text = payload["description"]?.string { board.description = text }
            if let text = payload["overview"]?.string { board.overview = text }
            if let columns = payload["columns"]?.array.flatMap(BoardColumn.list) { board.columns = columns }

        case "workspace.rekey":
            if let key = payload["to"]?.string { board.key = key }

        case "ticket.create":
            guard let permanent, let number = numbers[permanent], tickets[permanent] == nil else { return }
            let date = event.date
            tickets[permanent] = Ticket(
                id: number.id,
                title: payload["title"]?.string ?? "",
                type: payload["ticketType"]?.string.flatMap(TicketType.init) ?? .story,
                status: TicketStatus(rawValue: payload["status"]?.string ?? "backlog"),
                priority: payload["priority"]?.string.flatMap(TicketPriority.init) ?? .medium,
                description: payload["description"]?.string ?? "",
                parentId: payload["parentId"]?.string.flatMap { numbers[$0]?.id },
                assignee: payload["assignee"]?.string,
                labels: payload["labels"]?.strings ?? [],
                number: number.number,
                formerId: number.former,
                createdAt: date,
                updatedAt: date
            )
            links[permanent] = (payload["branch"]?.string, payload["prUrl"]?.string)

        case "ticket.set_field":
            guard let permanent, let field = payload["field"]?.string, let value = payload["value"] else { return }
            set(field, of: permanent, to: value, by: event)

        case "ticket.delete":
            if let permanent { tickets[permanent] = nil }

        case "comment.add":
            guard let ticket, let body = payload["body"]?.string else { return }
            let author = payload["author"]?.string.map(event.attributed)
            comments[ticket, default: []].append(.init(author: author, body: body, createdAt: event.ts))

        case "relation.add", "relation.remove":
            guard let from = payload["fromId"]?.string.flatMap({ numbers[$0]?.id }),
                  let to = payload["toId"]?.string.flatMap({ numbers[$0]?.id }),
                  let type = payload["type"]?.string.flatMap(RelationType.init) else { return }
            let both: Set = [BoardState.Relation(from: from, type: type, to: to),
                             BoardState.Relation(from: to, type: type.inverse, to: from)]
            if event.kind == "relation.add" { relations.formUnion(both) } else { relations.subtract(both) }

        case "agent.lease.claim":
            guard let ticket, let id = payload["leaseId"]?.string, let agent = payload["agent"]?.string,
                  let expiresAt = payload["expiresAt"]?.string else { return }
            claims[id] = Claim(id: id, ticket: ticket, agent: agent,
                               claimedAt: payload["claimedAt"]?.string ?? event.ts, expiresAt: expiresAt)
        case "agent.lease.renew":
            guard let id = payload["leaseId"]?.string, let expiresAt = payload["expiresAt"]?.string else { return }
            claims[id]?.expiresAt = expiresAt
        case "agent.lease.release":
            guard let id = payload["leaseId"]?.string else { return }
            claims[id]?.releasedAt = payload["releasedAt"]?.string ?? event.ts

        default:
            break // The app doesn't show agents' plans, messages and files.
        }
    }

    private mutating func set(_ field: String, of permanent: String, to value: JSONValue, by event: BoardEvent) {
        // An edit of a deleted ticket changes nothing.
        guard var ticket = tickets[permanent] else { return }
        let old: String?, new: String?
        switch field {
        case "title":
            old = ticket.title; ticket.title = value.string ?? ticket.title; new = ticket.title
        case "description":
            old = ticket.description; ticket.description = value.string; new = ticket.description
        case "status":
            old = ticket.status.rawValue
            if let status = value.string { ticket.status = TicketStatus(rawValue: status) }
            new = ticket.status.rawValue
        case "priority":
            old = ticket.priority.rawValue
            ticket.priority = value.string.flatMap(TicketPriority.init) ?? ticket.priority
            new = ticket.priority.rawValue
        case "parentId":
            old = ticket.parentId; ticket.parentId = value.string.flatMap { numbers[$0]?.id }; new = ticket.parentId
        case "assignee":
            old = ticket.assignee; ticket.assignee = value.string; new = ticket.assignee
        case "labels":
            old = ticket.labels.json; ticket.labels = value.strings ?? []; new = ticket.labels.json
        case "branch":
            old = links[permanent]?.branch; new = value.string; links[permanent]?.branch = new
        case "prUrl":
            old = links[permanent]?.prUrl; new = value.string; links[permanent]?.prUrl = new
        case "rank":
            // Dragging within a column is not worth a line in the history.
            ticket.rank = value.number
            ticket.updatedAt = event.date
            tickets[permanent] = ticket
            return
        default:
            return
        }
        ticket.updatedAt = event.date
        tickets[permanent] = ticket
        changes.append(Change(ticket: ticket.id, field: Self.columns[field] ?? field, old: old, new: new,
                              by: event.attributed(event.actor), at: ticket.updatedAt))
    }

    /// The names the hub's history uses, where they differ.
    private static let columns = ["parentId": "parent_id", "prUrl": "pr_url"]
}

private extension BoardState {
    init(empty: Void) { self.init() }
}

private extension BoardEvent {
    var date: Date { isoDates.parse(ts) ?? .distantPast }
}

private extension [String] {
    var json: String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .withoutEscapingSlashes
        return (try? encoder.encode(self)).map { String(decoding: $0, as: UTF8.self) } ?? "[]"
    }
}

extension RelationType {
    var inverse: RelationType {
        switch self {
        case .blocks: .blocked_by
        case .blocked_by: .blocks
        case .relates_to: .relates_to
        case .duplicates: .duplicate_of
        case .duplicate_of: .duplicates
        }
    }
}

private extension BoardColumn {
    /// The columns a change sets, or `nil` if they aren't a valid set.
    static func list(_ values: [JSONValue]) -> [BoardColumn]? {
        var columns: [BoardColumn] = []
        for (index, value) in values.enumerated() {
            guard let column = value.object, let id = column["id"]?.string,
                  let label = column["label"]?.string?.trimmingCharacters(in: .whitespaces), !label.isEmpty,
                  !columns.contains(where: { $0.id == id }) else { return nil }
            let color = column["color"]?.string.flatMap { $0.wholeMatch(of: /#[0-9a-fA-F]{6}/) == nil ? nil : $0 }
            columns.append(BoardColumn(
                id: id, label: label,
                color: color ?? defaults.first { $0.id == id }?.color ?? "#64748b",
                kind: column["kind"]?.string ?? "open",
                order: column["order"]?.number ?? Double((index + 1) * 10)
            ))
        }
        return columns.isEmpty ? nil : columns.sorted { ($0.order, $0.id) < ($1.order, $1.id) }
    }
}

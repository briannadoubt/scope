import Foundation

extension LocalBoard {
    /// Everything on the board as a Markdown document, which any device can open without Scope.
    var document: String {
        var text = "# \(state.name) (\(state.key))\n\n"
        for part in [state.description, state.overview] where !part.isEmpty { text += "\(part)\n\n" }
        let known = Set(state.columns.map(\.status))
        let groups = state.columns.map { column in (column.label, state.tickets.filter { $0.status == column.status }) }
            + [("Other", state.tickets.filter { !known.contains($0.status) })]
        for (name, tickets) in groups where !tickets.isEmpty {
            text += "## \(name)\n\n"
            for ticket in tickets { text += describe(ticket) }
        }
        return text
    }

    private func describe(_ ticket: Ticket) -> String {
        var facts = [ticket.type.rawValue, "\(ticket.priority.rawValue) priority"]
        if let parent = ticket.parentId { facts.append("in \(parent)") }
        if let person = ticket.assignee, !person.isEmpty { facts.append("assigned to \(person)") }
        for relation in state.relations.filter({ $0.from == ticket.id }).sorted(by: { ($0.type.rawValue, $0.to) < ($1.type.rawValue, $1.to) }) {
            facts.append("\(relation.type.rawValue.replacing("_", with: " ")) \(relation.to)")
        }
        var text = "### \(ticket.id): \(ticket.title)\n\n*\(facts.joined(separator: ", "))*\n\n"
        if let description = ticket.description, !description.isEmpty { text += "\(description)\n\n" }
        for comment in state.comments[ticket.id] ?? [] {
            text += "> **\(comment.author ?? "Someone")**, \(comment.createdAt)\n>\n"
            text += comment.body.split(separator: "\n", omittingEmptySubsequences: false).map { "> \($0)\n" }.joined() + "\n"
        }
        return text
    }
}

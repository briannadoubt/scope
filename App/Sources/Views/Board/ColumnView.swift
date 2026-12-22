import SwiftUI

struct ColumnView: View {

    let column: BoardColumn
    let tickets: [Ticket]
    let columns: [BoardColumn]
    let onTap: (Ticket) -> Void
    let onMove: (Ticket.ID, TicketStatus) -> Void

    @State private var isDropTarget = false

    private static let columnWidth: CGFloat = 300

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            // MARK: Header
            HStack(spacing: 8) {
                Circle()
                    .fill(column.accentColor)
                    .frame(width: 8, height: 8)

                Text(column.label)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.primary)

                Spacer()

                if !tickets.isEmpty {
                    Text("\(tickets.count)")
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(.quaternary, in: Capsule())
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)

            Divider()
                .padding(.horizontal, 8)

            // MARK: Cards
            ScrollView(.vertical, showsIndicators: false) {
                LazyVStack(spacing: 8) {
                    ForEach(tickets) { ticket in
                        MovableCard(ticket: ticket, columns: columns) {
                            onTap(ticket)
                        } onMove: { status in
                            onMove(ticket.id, status)
                        }
                    }

                    if tickets.isEmpty {
                        Text("No tickets")
                            .font(.caption)
                            .foregroundStyle(.tertiary)
                            .frame(maxWidth: .infinity)
                            .padding(.top, 24)
                    }
                }
                .padding(10)
            }
        }
        .frame(width: Self.columnWidth)
        .background(Color(uiColor: .secondarySystemBackground),
                    in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay {
            if isDropTarget {
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(column.accentColor, lineWidth: 2)
            }
        }
        .contentShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .dropDestination(for: String.self) { ids, _ in
            guard let id = ids.first else { return false }
            onMove(id, column.status)
            return true
        } isTargeted: { isDropTarget = $0 }
    }
}

// MARK: - BoardColumn helpers

extension BoardColumn {
    var accentColor: Color {
        Color(hex: color) ?? status.accentColor
    }
}

extension TicketStatus {
    var accentColor: Color {
        switch self {
        case .backlog: .secondary
        case .todo: .blue
        case .in_progress: .orange
        case .in_review: .purple
        case .done: .green
        case .cancelled: .gray
        default: .secondary
        }
    }
}

private extension Color {
    init?(hex: String) {
        let trimmed = hex.trimmingCharacters(in: CharacterSet(charactersIn: "#"))
        guard trimmed.count == 6, let value = Int(trimmed, radix: 16) else { return nil }
        let r = Double((value >> 16) & 0xff) / 255
        let g = Double((value >> 8) & 0xff) / 255
        let b = Double(value & 0xff) / 255
        self = Color(red: r, green: g, blue: b)
    }
}

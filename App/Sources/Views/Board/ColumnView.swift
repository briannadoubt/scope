import SwiftUI

struct ColumnView: View {

    let column: BoardColumn
    let tickets: [Ticket]
    let columns: [BoardColumn]
    var selectedId: Ticket.ID?
    let onTap: (Ticket) -> Void
    let onMove: (Ticket.ID, TicketStatus) -> Void

    @State private var isDropTarget = false

    private static let columnWidth: CGFloat = {
        #if os(tvOS)
        420
        #else
        300
        #endif
    }()

    /// The selected card grows on Apple TV and needs room to do it.
    private static let cardMargin: CGFloat = {
        #if os(tvOS)
        22
        #else
        10
        #endif
    }()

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
                        MovableCard(ticket: ticket, columns: columns, isSelected: ticket.id == selectedId) {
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
                .padding(Self.cardMargin)
            }
        }
        .frame(width: Self.columnWidth)
        .background(Color.panel,
                    in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay {
            if isDropTarget {
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(column.accentColor, lineWidth: 2)
            }
        }
        .contentShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        #if !os(tvOS)
        .dropDestination(for: String.self) { ids, _ in
            guard let id = ids.first else { return false }
            onMove(id, column.status)
            return true
        } isTargeted: { isDropTarget = $0 }
        #endif
    }
}

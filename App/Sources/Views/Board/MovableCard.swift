import SwiftUI

/// A board card that can be moved to another column. Touch and hold to pick a
/// column from the menu, or keep holding and drag the card there.
///
/// It doesn't swipe: the board itself scrolls sideways, and cards fill most of
/// the screen, so the two gestures can't share one direction (SCP-363).
struct MovableCard: View {
    let ticket: Ticket
    let columns: [BoardColumn]
    var isSelected = false
    let onTap: () -> Void
    let onMove: (TicketStatus) -> Void

    @Environment(AppStore.self) private var store

    private var destinations: [BoardColumn] {
        store.canEdit ? columns.filter { $0.status != ticket.status } : []
    }

    var body: some View {
        if destinations.isEmpty {
            CardView(ticket: ticket, isSelected: isSelected, onTap: onTap)
        } else {
            CardView(ticket: ticket, isSelected: isSelected, onTap: onTap)
                .liftShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                #if !os(tvOS)
                .draggable(ticket.id)
                #endif
                .contextMenu {
                    Section("Move to") {
                        ForEach(destinations) { column in
                            Button(column.label) { onMove(column.status) }
                        }
                    }
                }
                .accessibilityElement(children: .combine)
                .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : .isButton)
                .accessibilityAction { onTap() }
                .accessibilityActions {
                    ForEach(destinations) { column in
                        Button("Move to \(column.label)") { onMove(column.status) }
                    }
                }
        }
    }
}

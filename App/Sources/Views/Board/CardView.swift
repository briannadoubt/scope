import SwiftUI

struct CardView: View {

    let ticket: Ticket
    var isSelected = false
    let onTap: () -> Void

    var body: some View {
        #if os(tvOS)
        // The remote can only reach things that take focus.
        Button(action: onTap) { face }
            .buttonStyle(.card)
        #else
        face
            .onTapGesture { onTap() }
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : .isButton)
            .accessibilityAction { onTap() }
        #endif
    }

    private var face: some View {
        VStack(alignment: .leading, spacing: 8) {
            // MARK: Title
            Text(ticket.title)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(.primary)
                .lineLimit(3)
                .fixedSize(horizontal: false, vertical: true)

            // MARK: Badges
            TicketBadges(ticket: ticket)
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.card, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
        .overlay {
            if isSelected {
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .strokeBorder(.tint, lineWidth: 2)
            }
        }
        .contentShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
    }
}

// MARK: - TicketBadges

/// Priority + type capsule badges. Shared by the board card and the search
/// results row so the two never drift in styling.
struct TicketBadges: View {
    let ticket: Ticket

    /// Colored text is hard to read on Vision Pro's and Apple TV's see-through
    /// panels, so there only the badge behind it is colored.
    private static let isOnGlass: Bool = {
        #if os(visionOS) || os(tvOS)
        true
        #else
        false
        #endif
    }()

    var body: some View {
        HStack(spacing: 6) {
            Label(ticket.priority.displayName, systemImage: ticket.priority.systemImage)
                .font(.caption2.weight(.semibold))
                .foregroundStyle(Self.isOnGlass ? .primary : ticket.priority.foregroundColor)
                .lineLimit(1)
                .fixedSize()
                .padding(.horizontal, 6)
                .padding(.vertical, 3)
                .background(Self.isOnGlass ? ticket.priority.foregroundColor.opacity(0.6) : ticket.priority.backgroundColor, in: Capsule())

            Label(ticket.type.displayName, systemImage: ticket.type.systemImage)
                .font(.caption2.weight(.semibold))
                .foregroundStyle(.secondary)
                .lineLimit(1)
                .fixedSize()
                .padding(.horizontal, 6)
                .padding(.vertical, 3)
                .background(.quaternary, in: Capsule())
        }
    }
}

// MARK: - TicketPriority display helpers

extension TicketPriority {
    var displayName: String {
        switch self {
        case .low:    "Low"
        case .medium: "Medium"
        case .high:   "High"
        case .urgent: "Urgent"
        }
    }

    var systemImage: String {
        switch self {
        case .low:    "arrow.down"
        case .medium: "minus"
        case .high:   "arrow.up"
        case .urgent: "exclamationmark.2"
        }
    }

    var foregroundColor: Color {
        switch self {
        case .low:    .secondary
        case .medium: .blue
        case .high:   .orange
        case .urgent: .red
        }
    }

    var backgroundColor: Color {
        switch self {
        case .low:    Color.gray.opacity(0.2)
        case .medium: Color.blue.opacity(0.15)
        case .high:   Color.orange.opacity(0.15)
        case .urgent: Color.red.opacity(0.15)
        }
    }
}

// MARK: - TicketType display helpers

extension TicketType {
    var displayName: String {
        switch self {
        case .story: "Story"
        case .bug:   "Bug"
        case .epic:  "Epic"
        }
    }

    var systemImage: String {
        switch self {
        case .story: "bookmark"
        case .bug:   "ant"
        case .epic:  "bolt"
        }
    }
}

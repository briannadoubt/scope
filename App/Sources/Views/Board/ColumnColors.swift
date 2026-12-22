import SwiftUI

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

import Foundation

/// Shared ISO-8601 date parse/format helper for the JSON coders.
///
/// `ISO8601DateFormatter`'s parse/format methods are documented thread-safe, but
/// the type isn't `Sendable`. Wrapping the configured instances in an
/// `@unchecked Sendable` holder lets the `@Sendable` JSON coder closures (in
/// HubClient) capture it without a strict-concurrency warning.
final class ISODates: @unchecked Sendable {
    private let fractional = ISO8601DateFormatter()
    private let plain = ISO8601DateFormatter()
    init() {
        fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        plain.formatOptions = [.withInternetDateTime]
    }
    func parse(_ s: String) -> Date? { quick(s) ?? fractional.date(from: s) ?? plain.date(from: s) }

    /// `2026-12-01T10:00:00.000Z`, the form Scope writes. Opening a board reads
    /// thousands of these, and the formatters above are some 50 times slower.
    private func quick(_ s: String) -> Date? {
        let text = Array(s.utf8)
        guard text.count == 24, text[10] == UInt8(ascii: "T"), text[19] == UInt8(ascii: "."), text[23] == UInt8(ascii: "Z")
        else { return nil }
        func number(_ range: Range<Int>) -> Int? {
            range.reduce(0) { total, index in
                guard let total, case 48...57 = text[index] else { return nil }
                return total * 10 + Int(text[index] - 48)
            }
        }
        guard let year = number(0..<4), let month = number(5..<7), let day = number(8..<10),
              let hour = number(11..<13), let minute = number(14..<16), let second = number(17..<19),
              let millisecond = number(20..<23), (1...12).contains(month), (1...31).contains(day) else { return nil }
        // Days since 1970, counting years from March so that a leap day comes last.
        let (y, m) = month > 2 ? (year, month - 3) : (year - 1, month + 9)
        let days = 365 * y + y / 4 - y / 100 + y / 400 + (153 * m + 2) / 5 + day - 1 - 719_468
        let milliseconds = ((days * 24 + hour) * 60 + minute) * 60_000 + second * 1000 + millisecond
        return Date(timeIntervalSince1970: Double(milliseconds) / 1000)
    }
    func format(_ d: Date) -> String { fractional.string(from: d) }
}

/// Module-wide shared instance.
let isoDates = ISODates()

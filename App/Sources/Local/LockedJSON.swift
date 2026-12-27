import Foundation

/// Reads JSON the way every version of Scope must, so one packet can't mean two things.
/// Ordinary parsers disagree about repeated fields, huge numbers, deep nesting and broken
/// text. `docs/locked-sync-format.md` has the rules, and `src/locked-json.js` matches this.
struct LockedJSON {
    /// A packet's first line. The text around it has to be UTF-8 already.
    static func header(_ line: Data) -> [String: JSONValue]? { read(line, loose: false) }

    /// A change's id and kind, or `nil` for a line that isn't a change.
    static func change(_ line: Data) -> (id: String, kind: String?)? {
        guard String(validating: line, as: UTF8.self) != nil, let change = read(line, loose: true), let id = change["id"]?.string, (1...64).contains(id.utf8.count),
              id.utf8.allSatisfy({ byte in
                  switch byte {
                  case UInt8(ascii: "A")...UInt8(ascii: "Z"), UInt8(ascii: "a")...UInt8(ascii: "z"),
                       UInt8(ascii: "0")...UInt8(ascii: "9"), UInt8(ascii: "_"), UInt8(ascii: "-"): true
                  default: false
                  }
              }) else { return nil }
        return (id, change["kind"]?.string)
    }

    /// `loose` also takes spaces, any number (as null) and broken text.
    private static func read(_ line: Data, loose: Bool) -> [String: JSONValue]? {
        var reader = LockedJSON(text: [UInt8](line), loose: loose)
        reader.space()
        guard let made = try? reader.object(1) else { return nil }
        reader.space()
        return reader.at == reader.text.count ? made : nil
    }

    private struct NotAllowed: Error {}
    private static let depth = 64
    private static let biggest = Int(Int32.max)

    private let text: [UInt8]
    private let loose: Bool
    private var at = 0

    private init(text: [UInt8], loose: Bool) { (self.text, self.loose) = (text, loose) }

    private var here: UInt8? { at < text.count ? text[at] : nil }

    private mutating func space() {
        while loose, let byte = here, byte == 0x20 || byte == 0x09 || byte == 0x0D { at += 1 }
    }

    private mutating func take(_ character: Unicode.Scalar) -> Bool {
        guard here == UInt8(ascii: character) else { return false }
        at += 1
        return true
    }

    private mutating func next(_ character: Unicode.Scalar) throws {
        guard take(character) else { throw NotAllowed() }
    }

    private mutating func string() throws -> String {
        try next("\"")
        var made: [UInt8] = []
        var half: UInt32?
        func isLeading(_ unit: UInt32) -> Bool { (0xD800..<0xDC00).contains(unit) }
        func isTrailing(_ unit: UInt32) -> Bool { (0xDC00..<0xE000).contains(unit) }
        /// Half a pair with nothing to go with it.
        func broken(_ made: inout [UInt8]) throws {
            guard loose else { throw NotAllowed() }
            made += "\u{FFFD}".utf8
        }
        while true {
            guard let byte = here, byte >= 0x20 else { throw NotAllowed() }
            at += 1
            var unit: UInt32?
            if byte == UInt8(ascii: "\\") {
                guard let escape = here else { throw NotAllowed() }
                at += 1
                switch escape {
                case UInt8(ascii: "\""), UInt8(ascii: "\\"), UInt8(ascii: "/"): unit = UInt32(escape)
                case UInt8(ascii: "b"): unit = 8
                case UInt8(ascii: "f"): unit = 12
                case UInt8(ascii: "n"): unit = 10
                case UInt8(ascii: "r"): unit = 13
                case UInt8(ascii: "t"): unit = 9
                case UInt8(ascii: "u"): unit = try fourDigits()
                default: throw NotAllowed()
                }
            }
            if let first = half {
                half = nil
                if let second = unit, isTrailing(second) {
                    made += String(Unicode.Scalar(0x10000 + (first - 0xD800) << 10 + (second - 0xDC00))!).utf8
                    continue
                }
                try broken(&made)
            }
            guard let unit else {
                if byte == UInt8(ascii: "\"") { break }
                made.append(byte)
                continue
            }
            if isLeading(unit) { half = unit }
            else if isTrailing(unit) { try broken(&made) }
            else { made += String(Unicode.Scalar(unit)!).utf8 }
        }
        return String(decoding: made, as: UTF8.self)
    }

    private mutating func fourDigits() throws -> UInt32 {
        var unit: UInt32 = 0
        for _ in 0..<4 {
            guard let byte = here, let digit = Unicode.Scalar(byte).properties.isASCIIHexDigit ? Character(Unicode.Scalar(byte)).hexDigitValue : nil
            else { throw NotAllowed() }
            unit = unit << 4 | UInt32(digit)
            at += 1
        }
        return unit
    }

    private mutating func value(_ depth: Int) throws -> JSONValue {
        guard depth <= Self.depth else { throw NotAllowed() }
        switch here {
        case UInt8(ascii: "{"): return .object(try object(depth))
        case UInt8(ascii: "["): return .array(try array(depth))
        case UInt8(ascii: "\""): return .string(try string())
        case UInt8(ascii: "t"): return try word("true", .bool(true))
        case UInt8(ascii: "f"): return try word("false", .bool(false))
        case UInt8(ascii: "n"): return try word("null", .null)
        default: return try number()
        }
    }

    private mutating func word(_ word: String, _ meaning: JSONValue) throws -> JSONValue {
        guard text[at...].starts(with: word.utf8) else { throw NotAllowed() }
        at += word.utf8.count
        return meaning
    }

    private mutating func digits() throws {
        let start = at
        while let byte = here, (UInt8(ascii: "0")...UInt8(ascii: "9")).contains(byte) { at += 1 }
        guard at > start else { throw NotAllowed() }
    }

    private mutating func number() throws -> JSONValue {
        let start = at
        let isNegative = take("-")
        if !take("0") { try digits() }
        let end = at
        if take(".") { try digits() }
        if take("e") || take("E") {
            if !take("+") { _ = take("-") }
            try digits()
        }
        if loose { return .null }
        guard !isNegative, end == at, at - start <= 10,
              let number = Int64(String(decoding: text[start..<at], as: UTF8.self)), number <= Self.biggest else { throw NotAllowed() }
        return .int(Int(number))
    }

    private mutating func array(_ depth: Int) throws -> [JSONValue] {
        try next("[")
        space()
        if take("]") { return [] }
        var items: [JSONValue] = []
        while true {
            space()
            items.append(try value(depth + 1))
            space()
            if take("]") { return items }
            try next(",")
        }
    }

    private mutating func object(_ depth: Int) throws -> [String: JSONValue] {
        try next("{")
        space()
        if take("}") { return [:] }
        var fields: [String: JSONValue] = [:]
        // Swift treats some different spellings as one string, and JavaScript doesn't.
        var names: Set<[UInt8]> = []
        while true {
            space()
            let name = try string()
            guard names.insert([UInt8](name.utf8)).inserted else { throw NotAllowed() }
            space()
            try next(":")
            space()
            fields[name] = try value(depth + 1)
            space()
            if take("}") { return fields }
            try next(",")
        }
    }
}

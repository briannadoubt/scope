import CryptoKit
import Foundation

/// What a QR code says: a secret that works once, the public key of the device showing
/// it, and where to meet. It never holds a board's key. `docs/your-devices.md` has the
/// whole exchange.
struct MeetingCode: Equatable, Identifiable, Sendable {
    var id: URL { url }

    enum Role: String, Sendable {
        /// The device showing the code has boards to share, or wants to be let in.
        case hasBoards = "share", wantsIn = "join"
    }

    let role: Role
    let secret: Data
    let key: P256.KeyAgreement.PublicKey
    let address: URL

    static func == (one: MeetingCode, other: MeetingCode) -> Bool { one.url == other.url }

    init(role: Role, key: P256.KeyAgreement.PublicKey, address: URL) {
        (self.role, self.key, self.address) = (role, key, address)
        secret = Data(SymmetricKey(size: .bits128))
    }

    init?(_ url: URL) {
        guard url.scheme == "scope", url.host() == "add-device",
              let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems else { return nil }
        let fields = Dictionary(items.map { ($0.name, $0.value ?? "") }) { first, _ in first }
        guard let role = fields["r"].flatMap(Role.init), let secret = fields["s"].flatMap(Data.init(urlSafe:)), secret.count == 16,
              let key = fields["k"].flatMap(Data.init(urlSafe:)).flatMap({ try? P256.KeyAgreement.PublicKey(compressedRepresentation: $0) }),
              let address = fields["m"].map(MailboxPlace.address) ?? MailboxPlace.standard else { return nil }
        (self.role, self.secret, self.key, self.address) = (role, secret, key, address)
    }

    init?(text: String) {
        guard let url = URL(string: text.trimmingCharacters(in: .whitespacesAndNewlines)) else { return nil }
        self.init(url)
    }

    var url: URL {
        var url = URLComponents()
        (url.scheme, url.host) = ("scope", "add-device")
        url.queryItems = [
            .init(name: "r", value: role.rawValue), .init(name: "s", value: secret.urlSafe),
            .init(name: "k", value: key.compressedRepresentation.urlSafe),
        ]
        // Left out when it's the usual one, which makes the code simpler to scan.
        if address != MailboxPlace.standard { url.queryItems!.append(.init(name: "m", value: address.absoluteString)) }
        return url.url!
    }
}

/// Where two devices leave each other notes. Tests use one in memory.
protocol MeetingPlace: Sendable {
    func leave(_ note: Data, in meeting: String) async throws
    /// All notes so far, once there are more than `count` or some time has passed.
    func notes(in meeting: String, moreThan count: Int) async throws -> [Data]
}

/// Two devices getting to know each other: one shows a QR code, the other scans it.
/// Both then show the same five emoji, which nobody in between can bring about.
@MainActor
final class Meeting {
    enum Problem: LocalizedError {
        case twoAnswers, tooLate, declined, sameRole, unreadable

        var errorDescription: String? {
            switch self {
            case .twoAnswers: "More than one device answered this code, so nothing was added. Start again with a new code."
            case .tooLate: "This code has expired. Start again with a new one."
            case .declined: "The other device said no."
            case .sameRole: "Neither of these devices was asked to share its boards. Start from the one that has them."
            case .unreadable: "The other device answered with something this one can't read. Update Scope on both and try again."
            }
        }
    }

    /// The device asking to be let in.
    struct Guest: Codable, Equatable { let name: String, sign: Data, seal: Data }

    /// The emoji to compare, once both devices are here.
    private(set) var emoji: [String] = []

    private struct Note: Codable {
        let from: String, step: Int
        var commit: Data?, nonce: Data?, key: Data?, sealed: Data?
    }

    private struct Answer: Codable { var invitation: DeviceSync.Invitation? }

    private let place: MeetingPlace
    private let mine: P256.KeyAgreement.PrivateKey
    private let side: String
    private let id: String
    private let noteKey: SymmetricKey
    private let code: MeetingCode
    private let ends = Date.now.addingTimeInterval(5 * 60)
    private var left: [String: Data] = [:]
    private var sending: SymmetricKey?
    private var receiving: SymmetricKey?

    private init(_ code: MeetingCode, side: String, mine: P256.KeyAgreement.PrivateKey, at place: MeetingPlace) {
        (self.code, self.side, self.mine, self.place) = (code, side, mine, place)
        (id, noteKey) = Self.place(for: code.secret)
    }

    /// Where to meet, and what locks the notes there.
    static func place(for secret: Data) -> (id: String, key: SymmetricKey) {
        let made = derive(SymmetricKey(data: secret), salt: Data(), "scope meeting v1", 64)
        return (made.prefix(32).hex, SymmetricKey(data: made.suffix(32)))
    }

    /// What both devices work out by themselves: a key for each direction, and the emoji.
    static func agree(
        _ mine: P256.KeyAgreement.PrivateKey, with theirs: P256.KeyAgreement.PublicKey, isShowing: Bool, shownNonce: Data, scannedNonce: Data
    ) throws -> (shower: SymmetricKey, scanner: SymmetricKey, emoji: [String]) {
        let (own, other) = (mine.publicKey.compressedRepresentation, theirs.compressedRepresentation)
        let (shown, scanned) = isShowing ? (own, other) : (other, own)
        let everything = Data(SHA256.hash(data: Data("scope meeting so far v1\0".utf8) + shown + scanned + scannedNonce + shownNonce))
        let shared = try mine.sharedSecretFromKeyAgreement(with: theirs).withUnsafeBytes { SymmetricKey(data: $0) }
        let made = derive(shared, salt: everything, "scope meeting keys v1", 69)
        return (
            SymmetricKey(data: made.prefix(32)), SymmetricKey(data: made.dropFirst(32).prefix(32)),
            made.suffix(5).map { pictures[Int($0 & 63)] }
        )
    }

    /// For the device that shows the code.
    static func showing(_ role: MeetingCode.Role, address: URL, at place: MeetingPlace) -> (Meeting, MeetingCode) {
        let mine = P256.KeyAgreement.PrivateKey()
        let code = MeetingCode(role: role, key: mine.publicKey, address: address)
        return (Meeting(code, side: "a", mine: mine, at: place), code)
    }

    /// For the device that scanned it.
    static func scanned(_ code: MeetingCode, at place: MeetingPlace) -> Meeting {
        Meeting(code, side: "b", mine: P256.KeyAgreement.PrivateKey(), at: place)
    }

    // MARK: The exchange

    /// Agrees on keys only these two devices have, and on the emoji. The device that
    /// scanned promises its key before it sees the other's number, so neither it nor
    /// anybody in between can try keys until the emoji match.
    func meet() async throws {
        let nonce = Data(SymmetricKey(size: .bits128))
        let own = mine.publicKey.compressedRepresentation
        let theirs: P256.KeyAgreement.PublicKey, shownNonce: Data, scannedNonce: Data
        if side == "a" {
            let promise = try await wait(for: 1).commit
            try await leave(Note(from: side, step: 2, nonce: nonce))
            let kept = try await wait(for: 3)
            guard let key = kept.key, let other = kept.nonce, let promise, promise == Self.promise(key, other),
                  let point = try? P256.KeyAgreement.PublicKey(compressedRepresentation: key) else { throw Problem.unreadable }
            (theirs, shownNonce, scannedNonce) = (point, nonce, other)
        } else {
            try await leave(Note(from: side, step: 1, commit: Self.promise(own, nonce)))
            guard let other = try await wait(for: 2).nonce, other.count == 16 else { throw Problem.unreadable }
            try await leave(Note(from: side, step: 3, nonce: nonce, key: own))
            (theirs, shownNonce, scannedNonce) = (code.key, other, nonce)
        }
        let made = try Self.agree(mine, with: theirs, isShowing: side == "a", shownNonce: shownNonce, scannedNonce: scannedNonce)
        (sending, receiving) = side == "a" ? (made.shower, made.scanner) : (made.scanner, made.shower)
        emoji = made.emoji
    }

    /// Asks to be let in, and waits until the person agrees on the other device.
    func askToJoin(as device: DeviceKeys, name: String) async throws -> DeviceSync.Invitation {
        try await leave(seal(Guest(name: name, sign: device.card.sign, seal: device.card.seal), step: 4))
        let answer: Answer = try open(try await wait(for: 5))
        guard let invitation = answer.invitation else { throw Problem.declined }
        return invitation
    }

    /// Who is asking. The person has to compare the emoji before `letIn`.
    func guest() async throws -> (name: String, card: DeviceKeys.Card) {
        let guest: Guest = try open(try await wait(for: 4))
        guard let card = DeviceKeys.Card(sign: guest.sign, seal: guest.seal) else { throw Problem.unreadable }
        return (String(guest.name.prefix(60)), card)
    }

    /// Whether anybody else answered, checked again right before letting a device in.
    func checkForOthers() async throws { _ = try read(try await place.notes(in: id, moreThan: 0)) }

    func letIn(_ invitation: DeviceSync.Invitation) async throws { try await leave(seal(Answer(invitation: invitation), step: 5)) }
    func decline() async throws { try await leave(seal(Answer(), step: 5)) }

    // MARK: Notes

    private func leave(_ note: Note) async throws {
        let sealed = try AES.GCM.seal(try JSONEncoder().encode(note), using: noteKey).combined!
        left["\(note.from)\(note.step)"] = sealed
        try await place.leave(sealed, in: id)
    }

    private func wait(for step: Int) async throws -> Note {
        let other = side == "a" ? "b" : "a"
        var count = 0
        while true {
            let notes = try await place.notes(in: id, moreThan: count)
            if let found = try read(notes)["\(other)\(step)"] { return found }
            // A busy meeting place answers at once instead of waiting.
            if notes.count == count { try await Task.sleep(for: .seconds(1)) }
            count = notes.count
            try Task.checkCancellation()
            if Date.now > ends { throw Problem.tooLate }
        }
    }

    /// Two notes for one step mean a second device knows the code.
    private func read(_ notes: [Data]) throws -> [String: Note] {
        var found: [String: (Note, Data)] = [:]
        for data in Set(notes) {
            guard let box = try? AES.GCM.SealedBox(combined: data), let text = try? AES.GCM.open(box, using: noteKey),
                  let note = try? JSONDecoder().decode(Note.self, from: text) else { continue }
            let name = "\(note.from)\(note.step)"
            if found[name] != nil || note.from == side && left[name] != data { throw Problem.twoAnswers }
            found[name] = (note, data)
        }
        return found.mapValues(\.0)
    }

    private func seal(_ value: some Encodable, step: Int) throws -> Note {
        guard let sending else { throw Problem.unreadable }
        return Note(from: side, step: step, sealed: try AES.GCM.seal(try JSONEncoder().encode(value), using: sending).combined!)
    }

    private func open<Value: Decodable>(_ note: Note) throws -> Value {
        guard let sealed = note.sealed, let receiving, let box = try? AES.GCM.SealedBox(combined: sealed),
              let text = try? AES.GCM.open(box, using: receiving), let value = try? JSONDecoder().decode(Value.self, from: text)
        else { throw Problem.unreadable }
        return value
    }

    static func promise(_ key: Data, _ nonce: Data) -> Data {
        Data(SHA256.hash(data: Data("scope meeting promise v1\0".utf8) + key + nonce))
    }

    private static func derive(_ key: SymmetricKey, salt: Data, _ info: String, _ count: Int) -> Data {
        Data(HKDF<SHA256>.deriveKey(inputKeyMaterial: key, salt: salt, info: Data("\(info)\0".utf8), outputByteCount: count))
    }

    /// Easy to tell apart, and to say out loud. The order is part of the exchange.
    static let pictures = """
        🐶 🐱 🦁 🐴 🦄 🐷 🐘 🐰 🐼 🐔 🐧 🐢 🐟 🐙 🦋 🌻 🌵 🍄 🌍 🌙 ⭐️ ⚡️ 🔥 🌈 ☂️ ⛄️ 🍌 🍎 🍓 🌽 🍕 🎂 \
        ❤️ 😀 🤖 🎩 👓 🔧 🎅 👍 🎁 🕯️ ⏰ 📖 ✏️ 📎 ✂️ 🔒 🔑 🔨 ☎️ 🏁 🚂 🚲 ✈️ 🚀 🏆 ⚽️ 🎸 🎺 🔔 ⚓️ 🎧 📌
        """.split(whereSeparator: \.isWhitespace).map(String.init)
}

/// The meeting place every mailbox has.
struct WebMeetingPlace: MeetingPlace {
    let address: URL
    var session = URLSession.mailbox

    func leave(_ note: Data, in meeting: String) async throws {
        var request = URLRequest(url: url(meeting))
        request.httpMethod = "POST"
        request.httpBody = try JSONEncoder().encode(["note": note])
        _ = try await ask(request)
    }

    func notes(in meeting: String, moreThan count: Int) async throws -> [Data] {
        struct Notes: Decodable { let notes: [Data] }
        return try JSONDecoder().decode(Notes.self, from: try await ask(URLRequest(url: url(meeting, "?after=\(count)&wait=1")))).notes
    }

    private func url(_ meeting: String, _ query: String = "") -> URL {
        URL(string: "\(address.absoluteString)/meetings/\(meeting)\(query)")!
    }

    private func ask(_ request: URLRequest) async throws -> Data {
        let (data, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status) else {
            // Two devices leave five notes, and there is room for one more.
            throw status == 409 ? Meeting.Problem.twoAnswers : MailboxError.unavailable("meeting")
        }
        return data
    }
}

extension Data {
    var urlSafe: String {
        base64EncodedString().replacing("+", with: "-").replacing("/", with: "_").replacing("=", with: "")
    }

    init?(urlSafe text: String) {
        let plain = text.replacing("-", with: "+").replacing("_", with: "/")
        self.init(base64Encoded: plain + String(repeating: "=", count: (4 - plain.count % 4) % 4))
    }
}

import CryptoKit
import Foundation

/// A device that only exists on paper or in a password manager. Its keys, and where it
/// finds its way back in, all come from the code. `docs/your-devices.md` has the format.
struct RecoveryCode: Equatable, Sendable {
    let secret: Data
    private static let letters = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")

    init() { secret = Data(SymmetricKey(size: .bits128)) }

    /// 128 bits and a 12-bit check, five bits a letter.
    var text: String {
        var bits = secret.flatMap { byte in (0..<8).map { byte >> (7 - $0) & 1 } }
        bits += Self.check(secret)
        let written = stride(from: 0, to: bits.count, by: 5).map { start in
            Self.letters[bits[start..<start + 5].reduce(0) { $0 << 1 | Int($1) }]
        }
        return stride(from: 0, to: written.count, by: 4).map { String(written[$0..<$0 + 4]) }.joined(separator: "-")
    }

    /// Reads a code somebody typed or pasted, also when it is mixed up with other text.
    /// `nil` if there is none, or a letter is wrong.
    init?(text: String) {
        let upper = text.uppercased()
        // As it is written, with dashes and nothing else.
        let written = upper.split { !$0.isLetter && !$0.isNumber && !"-‐‑‒–—".contains($0) }
        // Or with spaces. "Code" could be the first part of one, so the last that fits is it.
        let words = upper.split { !$0.isLetter && !$0.isNumber }
        let found = written.lazy.compactMap { Self.secret(in: String($0)) }.first
            ?? words.indices.dropLast(6).reversed().lazy.compactMap { Self.secret(in: words[$0..<$0 + 7].joined()) }.first
        // Or with spaces in other places.
        guard let secret = found ?? Self.secret(in: upper) else { return nil }
        self.secret = secret
    }

    private static func secret(in text: String) -> Data? {
        let digits = text.filter { $0.isLetter || $0.isNumber }.map { letter in
            // Easy to mix up when reading from paper.
            switch letter {
            case "O": 0
            case "I", "L": 1
            default: letters.firstIndex(of: letter) ?? -1
            }
        }
        guard digits.count == 28, !digits.contains(-1) else { return nil }
        let bits = digits.flatMap { digit in (0..<5).map { UInt8(digit >> (4 - $0) & 1) } }
        let secret = Data(stride(from: 0, to: 128, by: 8).map { start in bits[start..<start + 8].reduce(0) { $0 << 1 | $1 } })
        return Array(bits[128...]) == check(secret) ? secret : nil
    }

    private static func check(_ secret: Data) -> [UInt8] {
        let hash = Array(SHA256.hash(data: Data("scope recovery check v1\0".utf8) + secret))
        return (0..<12).map { hash[$0 / 8] >> (7 - UInt8($0 % 8)) & 1 }
    }

    // MARK: What it stands for

    private func derive(_ info: String, _ extra: Data = Data(), _ count: Int = 32) -> Data {
        Data(HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: secret), salt: Data(), info: Data("\(info)\0".utf8) + extra, outputByteCount: count
        ))
    }

    var device: DeviceKeys {
        /// Nearly every 32 bytes are a key. The next number is tried for the few that aren't.
        func first<Key>(_ info: String, _ make: (Data) -> Key?) -> Key {
            for number in UInt8.min...UInt8.max { if let key = make(derive(info, Data([number]))) { return key } }
            fatalError("No key in 256 tries")
        }
        return DeviceKeys(
            signing: first("scope recovery sign v1") { try? P256.Signing.PrivateKey(rawRepresentation: $0) },
            sealing: first("scope recovery seal v1") { try? P256.KeyAgreement.PrivateKey(rawRepresentation: $0) }
        )
    }

    /// A mailbox with nothing in it but the way in.
    func place(at address: URL) -> MailboxPlace { MailboxPlace(address: address, id: derive("scope recovery mailbox v1").hex) }

    private var key: SymmetricKey { SymmetricKey(data: derive("scope recovery key v1")) }

    func lock(_ invitation: DeviceSync.Invitation) throws -> Data {
        var text = try JSONEncoder().encode(invitation)
        // Mailboxes take nothing smaller than 1 KiB. JSON may end in spaces.
        text += Data(repeating: UInt8(ascii: " "), count: max(0, 2048 - text.count))
        return try AES.GCM.seal(text, using: key).combined!
    }

    func open(_ packet: Data) -> DeviceSync.Invitation? {
        guard let box = try? AES.GCM.SealedBox(combined: packet), let text = try? AES.GCM.open(box, using: key) else { return nil }
        return try? JSONDecoder().decode(DeviceSync.Invitation.self, from: text)
    }
}

/// Keys that are only needed while boards are being restored.
final class PassingDeviceKeys: DeviceKeyStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var items: [String: Data] = [:]
    func save(_ secret: Data, as name: String) { lock.withLock { items[name] = secret } }
    func load(_ name: String) -> Data? { lock.withLock { items[name] } }
    func delete(_ name: String) { lock.withLock { items[name] = nil } }
}

/// Holds the boards a recovery code opens until the new device has them.
@MainActor
final class PassingBoards: BoardKeeper {
    private(set) var boardsToSync: [LocalBoard] = []
    let openBoardId: String? = nil
    func boardArrived(_ board: LocalBoard) { boardsToSync.append(board) }
    func boardWasDeleted(_ id: String) { boardsToSync.removeAll { $0.id == id } }
    func boardsChanged() {}
}

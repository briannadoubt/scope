import CryptoKit
import Foundation

/// Locks a board's changes so only its own devices can open them, and works out
/// which packets from which devices count. `docs/locked-sync-format.md` is the
/// format, shared with the command line's `src/locked-board.js`.
///
/// Nothing here stores or sends anything: see `BoardSync`.
struct LockedBoard {
    let device: DeviceKeys
    let welcome: Welcome
    var id: String { welcome.board }

    private(set) var members: [String] = []
    private(set) var removed: [String] = []
    /// Devices that used one packet number twice. Nothing from them counts after that.
    private(set) var conflicting: [String] = []
    /// Members with packets that exist but aren't here, and how many of theirs are.
    private(set) var missing: [String: Int] = [:]
    private(set) var names: [String: String] = [:]
    /// Every change that counts, by id, exactly as it was written.
    private(set) var changes: [String: Data] = [:]
    /// Whether a newer version of Scope made some of the packets.
    private(set) var needsUpdate = false

    private var held: [SHA256Digest: Held] = [:]
    private var keys: [String: SymmetricKey] = [:]
    private var known: [String: Known] = [:]
    private var chains: [String: Chain] = [:]
    private var used: [String: ArraySlice<Content>] = [:]
    private var genuine: [Content] = []
    /// Every version of every change that counts.
    private var sent: Set<Data> = []

    /// What a new device needs to open its first packets: the board's first key,
    /// sealed for that device alone.
    struct Welcome: Codable, Equatable, Sendable {
        let board: String, key: String, sealed: String
    }

    enum Problem: LocalizedError {
        case wrongDevice, notADevice, notAMember, addedBefore, notOnThisBoard, notReadable

        var errorDescription: String? {
            switch self {
            case .wrongDevice: "This welcome is for another device."
            case .notADevice: "That isn't a device."
            case .notAMember: "This device isn't on this board anymore."
            case .addedBefore: "That device was already added once."
            case .notOnThisBoard: "That device isn't on this board."
            case .notReadable: "Scope couldn't lock these changes so that other devices can read them."
            }
        }
    }

    private static let version: UInt8 = 1
    private static let header = 1 + 16 + 32
    private static let tag = 16
    private static let smallest = 1024
    /// Roughly how much one packet holds, so a big board is sent in pieces.
    private static let packetBytes = 256 * 1024
    /// A bigger change stays on this device, so that it can't hold up the others in a
    /// mailbox that has no room for its packet.
    static let changeBytes = 1024 * 1024
    /// Kinds that say what a device is doing right now, not what changed.
    private static let staysHere: Set<String> = ["agent.heartbeat"]

    // MARK: Opening and starting

    /// A board only `device` can open so far.
    static func start(on device: DeviceKeys) throws -> LockedBoard {
        let random = Data(SymmetricKey(size: .bits128))
        let card = device.card
        let id = boardId(card, random)
        var board = try LockedBoard(device: device, welcome: seal(SymmetricKey(size: .bits256), board: id, for: card))
        _ = try board.add(["start": .object([
            "sign": .string(card.sign.base64EncodedString()), "seal": .string(card.seal.base64EncodedString()),
            "random": .string(random.base64EncodedString()),
        ])])
        return board
    }

    /// A board from what was saved, or from the welcome another device made.
    init(device: DeviceKeys, welcome: Welcome, packets: [Data] = []) throws {
        self.device = device
        self.welcome = welcome
        guard Data(hex: welcome.board)?.count == 32, let first = Self.open(welcome.sealed, key: welcome.key, board: welcome.board, with: device)
        else { throw Problem.wrongDevice }
        keys[welcome.key] = first
        receive(packets)
    }

    /// The public keys of a device that was ever added.
    func card(of device: String) -> DeviceKeys.Card? { known[device]?.card }

    /// Each device's own packets are in the order it made them.
    var packets: [Data] { held.values.sorted { ($0.content?.number ?? 0) < ($1.content?.number ?? 0) }.map(\.bytes) }

    /// Takes in packets in any order. Returns how many were refused as altered or forged.
    @discardableResult
    mutating func receive(_ packets: [Data]) -> Int {
        var refused = 0
        for packet in packets {
            let packet = Data(packet)
            let hash = SHA256.hash(data: packet)
            guard held[hash] == nil else { continue }
            if packet.isEmpty { refused += 1 } else { held[hash] = Held(bytes: packet) }
        }
        return refused + workOut()
    }

    // MARK: What counts

    private mutating func workOut() -> Int {
        var refused = 0
        var starter: String?
        known = [:]
        needsUpdate = false
        func learn(_ card: DeviceKeys.Card, by adding: (String, Int)?, _ known: inout [String: Known]) {
            known[card.id, default: Known(card: card)].addedBy += adding.map { [$0] } ?? []
        }

        // Opening a packet can bring a key or a device that opens another one.
        var unread = Set(held.keys)
        var changed = true
        while changed {
            changed = false
            for hash in unread {
                guard var packet = held[hash] else { continue }
                guard packet.bytes[0] == Self.version else {
                    needsUpdate = true
                    unread.remove(hash)
                    continue
                }
                if packet.content == nil {
                    let key = keys[packet.bytes.dropFirst().prefix(16).hex]
                    if key == nil, packet.bytes.count >= Self.header + Self.tag { continue }
                    packet.content = key.flatMap { Self.unlock(packet.bytes, with: $0, board: id) }
                    guard packet.content != nil else {
                        (held[hash], refused) = (nil, refused + 1)
                        unread.remove(hash)
                        continue
                    }
                    held[hash] = packet
                }
                let content = packet.content!
                if content.number == 1, let card = startingCard(content) {
                    learn(card, by: nil, &known)
                }
                guard let author = known[content.device] else { continue }
                unread.remove(hash)
                if !packet.isGenuine {
                    guard author.card.signed(content.signed, content.signature) else {
                        (held[hash], refused) = (nil, refused + 1)
                        continue
                    }
                    held[hash]!.isGenuine = true
                }
                changed = true
                if content.number == 1, startingCard(content) != nil { starter = content.device }
                for card in content.list("add").compactMap(DeviceKeys.Card.init(json:)) {
                    learn(card, by: (content.device, content.number), &known)
                }
                for item in content.list("keys") {
                    guard item["to"]?.string == device.id, let key = item["key"]?.string, keys[key] == nil,
                          let sealed = item["sealed"]?.string else { continue }
                    keys[key] = Self.open(sealed, key: key, board: id, with: device)
                }
            }
        }

        genuine = held.values.filter(\.isGenuine).compactMap(\.content)
        var last: [String: Int] = [:]
        for content in genuine {
            for item in content.list("remove") {
                guard let id = item["device"]?.string, known[id] != nil, let number = item["last"]?.count else { continue }
                last[id] = min(number, last[id] ?? .max)
            }
        }
        chains = Dictionary(grouping: genuine, by: \.device).mapValues(Chain.init)
        let usable = chains.reduce(into: [:]) { $0[$1.key] = min($1.value.packets.count, last[$1.key] ?? .max) }
        used = [:]
        var added = starter.map { [$0] } ?? []
        while let by = added.popLast() {
            guard used[by] == nil else { continue }
            used[by] = (chains[by]?.packets ?? []).prefix(usable[by] ?? 0)
            for (id, device) in known where used[id] == nil && device.addedBy.contains(where: {
                $0.device == by && $0.number <= usable[by] ?? 0
            }) { added.append(id) }
        }
        removed = last.keys.sorted()
        members = used.keys.filter { last[$0] == nil }.sorted()
        conflicting = chains.filter { $0.value.hasConflict }.keys.sorted()
        names = [:]
        sent = []
        var kept: [String: Content.Change] = [:]
        for id in used.keys.sorted() {
            for content in used[id]! {
                if let name = content.about["name"]?.string { names[id] = name }
                for change in content.changes {
                    sent.insert(change.hash)
                    if kept[change.id].map({ change.hash.lexicographicallyPrecedes($0.hash) }) ?? true { kept[change.id] = change }
                }
            }
        }
        changes = kept.mapValues(\.line)
        var mentioned: [String: Int] = [:]
        for content in members.flatMap({ used[$0]! }) {
            for (id, number) in content.about["seen"]?.object ?? [:] {
                if let number = number.count { mentioned[id] = max(number, mentioned[id] ?? 0) }
            }
        }
        missing = members.reduce(into: [:]) { missing, id in
            let chain = chains[id] ?? Chain([])
            if !chain.hasConflict, max(chain.newest, mentioned[id] ?? 0) > chain.packets.count {
                missing[id] = chain.packets.count
            }
        }
        return refused
    }

    private func startingCard(_ content: Content) -> DeviceKeys.Card? {
        guard let start = content.about["start"]?.object, let card = DeviceKeys.Card(json: start), card.id == content.device,
              let random = start["random"]?.bytes(16), Self.boardId(card, random) == id else { return nil }
        return card
    }

    // MARK: Sending

    /// Not while some of its own packets are missing here, since it could use a number twice.
    var canSend: Bool {
        guard members.contains(device.id) else { return false }
        return chains[device.id].map { !$0.hasConflict && $0.newest <= $0.packets.count } ?? true
    }

    /// Locks every change in `lines` that the other devices can't have yet.
    /// Returns the new packets, which are also in `packets`.
    mutating func send(_ lines: [Data], name: String) throws -> [Data] {
        guard canSend else { return [] }
        let unsent = lines.filter { line in
            guard line.count <= Self.changeBytes, let change = Content.Change(line) else { return false }
            return !sent.contains(change.hash) && !Self.staysHere.contains(change.kind ?? "")
        }
        var handOver = gaps
        var news: [String: JSONValue] = [:]
        var key = unsent.isEmpty ? nil : cleanKey
        if !unsent.isEmpty, key == nil {
            key = makeKey()
            news["make"] = .array([.string(key!)])
            handOver += members.map { (key!, $0) }
        }
        var made: [Data] = []
        if !handOver.isEmpty {
            news["keys"] = try sealed(handOver)
            made.append(try add(news))
        }
        var rest = unsent[...]
        while !rest.isEmpty {
            var (size, count) = (0, 0)
            while count < rest.count, count == 0 || size < Self.packetBytes {
                size += rest[rest.startIndex + count].count + 1
                count += 1
            }
            made.append(try add(["name": .string(name)], lines: rest.prefix(count), key: key))
            rest = rest.dropFirst(count)
        }
        return made
    }

    /// Lets another device in. The welcome is for that device; a packet tells the others.
    /// For a member it only makes a new welcome, in case the first one got lost.
    mutating func add(_ card: DeviceKeys.Card) throws -> Welcome {
        guard canSend else { throw Problem.notAMember }
        let welcome = try Self.seal(keys[welcome.key]!, board: id, for: card)
        if members.contains(card.id) { return welcome }
        guard known[card.id] == nil else { throw Problem.addedBefore }
        let others = try keys.keys.sorted().filter { $0 != self.welcome.key }.map { key in
            JSONValue.object(try Self.seal(keys[key]!, board: id, for: card).handedTo(card.id))
        }
        _ = try add(["add": .array([.object(card.json)]), "keys": .array(others)])
        return welcome
    }

    /// Shuts a device out and gives the others a new key.
    mutating func remove(_ id: String) throws {
        guard canSend else { throw Problem.notAMember }
        if removed.contains(id) { return }
        guard members.contains(id) else { throw Problem.notOnThisBoard }
        let isThisDevice = id == device.id
        let last = used[id]!.count + (isThisDevice ? 1 : 0)
        var news: [String: JSONValue] = ["remove": .array([.object(["device": .string(id), "last": .int(last)])])]
        if !isThisDevice {
            let key = makeKey()
            news["make"] = .array([.string(key)])
            news["keys"] = try sealed(members.filter { $0 != id }.map { (key, $0) })
        }
        _ = try add(news)
    }

    /// Who each key was given to, by these packets. A device that gives a key also has it.
    private func given(_ contents: [Content]) -> [String: Set<String>] {
        var given = [welcome.key: Set(known.keys)]
        for content in contents {
            for item in content.list("keys") {
                guard let key = item["key"]?.string, let to = item["to"]?.string else { continue }
                given[key, default: []].formUnion([content.device, to])
            }
        }
        return given
    }

    /// A key only members can have: one of them made it, and none of them gave it to anyone
    /// who is out by now. What a removed device says about keys is never relied on, or it
    /// could have changes locked with a key it knows.
    private var cleanKey: String? {
        let made = Set(members.flatMap { used[$0]! }.flatMap { $0.about["make"]?.strings ?? [] } + [welcome.key])
        return given(genuine.filter { members.contains($0.device) })
            .filter { made.contains($0.key) && keys[$0.key] != nil && $0.value.isSubset(of: members) }.keys.min()
    }

    /// Keys that some member hasn't been given by another member.
    private var gaps: [(String, String)] {
        let given = given(members.flatMap { used[$0]! })
        return keys.keys.sorted().flatMap { key in
            members.filter { !(given[key]?.contains($0) ?? false) }.map { (key, $0) }
        }
    }

    private mutating func makeKey() -> String {
        let key = SymmetricKey(size: .bits256)
        keys[Self.id(of: key)] = key
        return Self.id(of: key)
    }

    private func sealed(_ list: [(key: String, to: String)]) throws -> JSONValue {
        .array(try list.map { .object(try Self.seal(keys[$0.key]!, board: id, for: known[$0.to]!.card).handedTo($0.to)) })
    }

    private mutating func add(_ news: [String: JSONValue], lines: ArraySlice<Data> = [], key: String? = nil) throws -> Data {
        let mine = chains[device.id]
        var about = news
        about["device"] = .string(device.id)
        about["number"] = .int((mine?.packets.count ?? 0) + 1)
        about["previous"] = JSONValue(mine?.packets.last?.fingerprint.hex)
        about["seen"] = .object(used.filter { $0.key != device.id && !$0.value.isEmpty }.mapValues { .int($0.count) })
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        var body = try encoder.encode(about)
        for line in lines { body += [UInt8(ascii: "\n")] + line }
        let packet = try Self.lock(body, with: keys[key ?? welcome.key]!, board: id, device: device)
        let count = held.count
        receive([packet])
        guard held.count > count else { throw Problem.notReadable }
        return packet
    }

    // MARK: Packets

    private struct Held {
        let bytes: Data
        var content: Content?
        /// Whether its signature is by the device it says made it.
        var isGenuine = false
    }

    private struct Known {
        let card: DeviceKeys.Card
        var addedBy: [(device: String, number: Int)] = []
    }

    private struct Content {
        struct Change {
            let id: String, kind: String?, line: Data
            /// Tells two versions of one change apart. Every device keeps the lowest.
            let hash: Data

            init?(_ line: Data) {
                guard let change = LockedJSON.change(line) else { return nil }
                (id, kind, self.line, hash) = (change.id, change.kind, line, Data(SHA256.hash(data: line)))
            }
        }

        let about: [String: JSONValue]
        let device: String, number: Int
        let changes: [Change]
        let signed: Data, signature: Data, fingerprint: Data

        init?(body: Data, signed: Data, signature: Data) {
            let lines = body.split(separator: UInt8(ascii: "\n"), omittingEmptySubsequences: false)
            guard String(validating: body, as: UTF8.self) != nil, let about = LockedJSON.header(Data(lines[0])),
                  let device = about["device"]?.string, Data(hex: device)?.count == 16,
                  let number = about["number"]?.count, number >= 1 else { return nil }
            (self.about, self.device, self.number, self.signed, self.signature) = (about, device, number, signed, signature)
            changes = lines.dropFirst().compactMap { Change(Data($0)) }
            fingerprint = Data(SHA256.hash(data: signed))
        }

        func list(_ field: String) -> [[String: JSONValue]] { about[field]?.array?.compactMap(\.object) ?? [] }
    }

    /// One device's packets in order, up to the first that is missing or conflicting.
    private struct Chain {
        var packets: [Content] = []
        var hasConflict = false
        var newest = 0

        init(_ contents: [Content]) {
            let byNumber = Dictionary(grouping: contents, by: \.number)
            hasConflict = byNumber.values.contains { Set($0.map(\.fingerprint)).count > 1 }
            newest = byNumber.keys.max() ?? 0
            while let versions = byNumber[packets.count + 1] {
                guard Set(versions.map(\.fingerprint)).count == 1,
                      versions[0].about["previous"] == JSONValue(packets.last?.fingerprint.hex) else {
                    hasConflict = true
                    break
                }
                packets.append(versions[0])
            }
        }
    }

    private static func label(_ text: String) -> Data { Data(text.utf8) + [0] }

    private static func boardId(_ card: DeviceKeys.Card, _ random: Data) -> String {
        Data(SHA256.hash(data: label("scope board v1") + card.sign + card.seal + random)).hex
    }

    private static func id(of key: SymmetricKey) -> String {
        Data(SHA256.hash(data: label("scope key id v1") + Data(key))).prefix(16).hex
    }

    /// Padmé: rounded up so that a length says little about what was locked.
    static func paddedLength(_ length: Int) -> Int {
        let size = max(length, smallest)
        let exponent = Int.bitWidth - 1 - size.leadingZeroBitCount
        let step = 1 << (exponent - (Int.bitWidth - 1 - exponent.leadingZeroBitCount) - 1)
        return (size + step - 1) / step * step
    }

    private static func cipher(_ key: SymmetricKey, board: String, header: Data) throws -> (SymmetricKey, AES.GCM.Nonce) {
        let made = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: key, salt: header.dropFirst(17), info: label("scope packet v1") + Data(hex: board)!, outputByteCount: 44
        )
        let bytes = Data(made)
        return (SymmetricKey(data: bytes.prefix(32)), try AES.GCM.Nonce(data: bytes.dropFirst(32)))
    }

    private static func signedBytes(_ board: String, _ header: Data, _ body: Data) -> Data {
        label("scope signature v1") + Data(hex: board)! + header + body
    }

    private static func lock(_ body: Data, with key: SymmetricKey, board: String, device: DeviceKeys) throws -> Data {
        let header = Data([version]) + Data(hex: id(of: key))! + Data(SymmetricKey(size: .bits256))
        var inside = try device.sign(signedBytes(board, header, body))
        inside += withUnsafeBytes(of: UInt32(body.count).bigEndian) { Data($0) }
        inside += body
        inside += Data(count: paddedLength(inside.count) - inside.count)
        let (lock, nonce) = try cipher(key, board: board, header: header)
        let box = try AES.GCM.seal(inside, using: lock, nonce: nonce, authenticating: header)
        return header + box.ciphertext + box.tag
    }

    /// What a packet holds, before its signature is checked. `nil` if it was altered.
    private static func unlock(_ packet: Data, with key: SymmetricKey, board: String) -> Content? {
        guard packet.count >= header + tag + 68 else { return nil }
        let top = Data(packet.prefix(header))
        guard let (lock, nonce) = try? cipher(key, board: board, header: top),
              let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: packet.dropFirst(header).dropLast(tag), tag: packet.suffix(tag)),
              let inside = try? AES.GCM.open(box, using: lock, authenticating: top) else { return nil }
        let length = inside.dropFirst(64).prefix(4).reduce(0) { $0 << 8 | Int64($1) }
        guard 68 + length <= inside.count else { return nil }
        let body = Data(inside.dropFirst(68).prefix(Int(length)))
        return Content(body: body, signed: signedBytes(board, top, body), signature: Data(inside.prefix(64)))
    }

    // MARK: Handing over keys

    private static let suite = HPKE.Ciphersuite.P256_SHA256_AES_GCM_256

    private static func info(_ board: String, _ device: String) -> Data {
        label("scope key v1") + Data(hex: board)! + Data(hex: device)!
    }

    private static func seal(_ key: SymmetricKey, board: String, for card: DeviceKeys.Card) throws -> Welcome {
        let recipient = try P256.KeyAgreement.PublicKey(x963Representation: card.seal)
        var sender = try HPKE.Sender(recipientKey: recipient, ciphersuite: suite, info: info(board, card.id))
        let sealed = try sender.seal(Data(key), authenticating: Data(hex: id(of: key))!)
        return Welcome(board: board, key: id(of: key), sealed: (sender.encapsulatedKey + sealed).base64EncodedString())
    }

    private static func open(_ sealed: String, key: String, board: String, with device: DeviceKeys) -> SymmetricKey? {
        guard let keyId = Data(hex: key), keyId.count == 16, let data = JSONValue.string(sealed).bytes(113),
              var recipient = try? HPKE.Recipient(
                  privateKey: device.sealing, ciphersuite: suite, info: info(board, device.id), encapsulatedKey: Data(data.prefix(65))),
              let opened = try? recipient.open(Data(data.dropFirst(65)), authenticating: keyId), opened.count == 32 else { return nil }
        let key = SymmetricKey(data: opened)
        return id(of: key) == keyId.hex ? key : nil
    }
}

private extension LockedBoard.Welcome {
    func handedTo(_ device: String) -> [String: JSONValue] {
        ["key": .string(key), "to": .string(device), "sealed": .string(sealed)]
    }
}

// MARK: - Devices

/// This device's private keys: one to sign packets, one to be handed board keys.
struct DeviceKeys: Sendable {
    let signing: P256.Signing.PrivateKey
    let sealing: P256.KeyAgreement.PrivateKey
    let card: Card
    var id: String { card.id }

    init() { self.init(signing: .init(), sealing: .init()) }

    init(signing: P256.Signing.PrivateKey, sealing: P256.KeyAgreement.PrivateKey) {
        self.signing = signing
        self.sealing = sealing
        card = Card(sign: signing.publicKey.x963Representation, seal: sealing.publicKey.x963Representation)!
    }

    /// Both private keys, for the Keychain and nowhere else.
    init?(secret: Data) {
        guard secret.count == 64, let signing = try? P256.Signing.PrivateKey(rawRepresentation: secret.prefix(32)),
              let sealing = try? P256.KeyAgreement.PrivateKey(rawRepresentation: secret.suffix(32)) else { return nil }
        self.init(signing: signing, sealing: sealing)
    }

    var secret: Data { signing.rawRepresentation + sealing.rawRepresentation }

    func sign(_ data: Data) throws -> Data { try signing.signature(for: data).rawRepresentation }

    /// The public half, which other devices need to add this one.
    struct Card: Equatable, Sendable {
        let sign: Data, seal: Data, id: String

        init?(sign: Data, seal: Data) {
            guard (try? P256.Signing.PublicKey(x963Representation: sign)) != nil,
                  (try? P256.KeyAgreement.PublicKey(x963Representation: seal)) != nil else { return nil }
            (self.sign, self.seal) = (sign, seal)
            id = Data(SHA256.hash(data: Data("scope device v1\0".utf8) + sign + seal)).prefix(16).hex
        }

        init?(json: [String: JSONValue]) {
            guard let sign = json["sign"]?.bytes(65), let seal = json["seal"]?.bytes(65) else { return nil }
            self.init(sign: sign, seal: seal)
        }

        var json: [String: JSONValue] {
            ["sign": .string(sign.base64EncodedString()), "seal": .string(seal.base64EncodedString())]
        }

        func signed(_ data: Data, _ signature: Data) -> Bool {
            guard let key = try? P256.Signing.PublicKey(x963Representation: sign),
                  let signature = try? P256.Signing.ECDSASignature(rawRepresentation: signature) else { return false }
            return key.isValidSignature(signature, for: data)
        }
    }
}

// MARK: - Bytes as text

extension Data {
    init(_ key: SymmetricKey) { self = key.withUnsafeBytes { Data($0) } }

    var hex: String { map { ($0 < 16 ? "0" : "") + String($0, radix: 16) }.joined() }

    /// Lowercase only, so there is one way to write each id.
    init?(hex: String) {
        let digits = Array(hex.utf8)
        func value(_ digit: UInt8) -> UInt8? {
            switch digit {
            case UInt8(ascii: "0")...UInt8(ascii: "9"): digit - UInt8(ascii: "0")
            case UInt8(ascii: "a")...UInt8(ascii: "f"): digit - UInt8(ascii: "a") + 10
            default: nil
            }
        }
        guard digits.count.isMultiple(of: 2) else { return nil }
        self.init(capacity: digits.count / 2)
        for index in stride(from: 0, to: digits.count, by: 2) {
            guard let high = value(digits[index]), let low = value(digits[index + 1]) else { return nil }
            append(high << 4 | low)
        }
    }
}

private extension JSONValue {
    /// Base64 of exactly this many bytes, written the one standard way.
    func bytes(_ count: Int) -> Data? {
        guard let string, let data = Data(base64Encoded: string), data.count == count,
              data.base64EncodedString() == string else { return nil }
        return data
    }

    var count: Int? { if case .int(let int) = self, int >= 0 { int } else { nil } }
}

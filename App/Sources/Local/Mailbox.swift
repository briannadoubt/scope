import CryptoKit
import Foundation

/// Which mailbox a board uses: where the service is, and its box there.
struct MailboxPlace: Codable, Hashable, Sendable {
    let address: URL
    let id: String

    /// Bri's. It can't open anything it holds, and anyone can run their own.
    static let standard: URL = {
        #if DEBUG
        if let test = ProcessInfo.processInfo.environment["UITEST_MAILBOX"].flatMap(address) { return test }
        #endif
        return URL(string: "https://scope-hub.fly.dev/mailbox")!
    }()

    static func new(at address: URL = standard) -> MailboxPlace {
        MailboxPlace(address: address, id: Data(SymmetricKey(size: .bits256)).hex)
    }

    /// An address somebody typed, or `nil`. Only https, except on this device itself.
    static func address(from text: String) -> URL? {
        var text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        while text.hasSuffix("/") { text.removeLast() }
        if !text.contains("://") { text = "https://" + text }
        guard let url = URL(string: text), let host = url.host(), !host.isEmpty, url.query() == nil, url.fragment() == nil,
              url.user() == nil, url.scheme == "https" || url.scheme == "http" && ["localhost", "127.0.0.1"].contains(host)
        else { return nil }
        return url
    }
}

struct MailboxProgress: Codable {
    struct Devices: Codable, Equatable { var allowed: Set<Data> = [], shutOut: Set<Data> = [] }

    /// Which filling of the mailbox this is about. Another one starts from nothing.
    var made: String?
    /// Where to go on fetching.
    var next = 0
    /// Packets it has, by hash.
    var has: Set<String> = []
    var devices = Devices()
}

enum MailboxError: LocalizedError, Equatable {
    /// It isn't there, so it can be made again.
    case noMailbox
    /// Somebody deleted it on purpose.
    case deleted
    case notADevice, removed, exists, full, serverFull
    case unavailable(String)

    init(code: String) {
        self = switch code {
        case "no_mailbox": .noMailbox
        case "mailbox_deleted": .deleted
        case "not_a_device": .notADevice
        case "device_removed": .removed
        case "mailbox_exists": .exists
        case "mailbox_full": .full
        case "server_full": .serverFull
        default: .unavailable(code)
        }
    }

    var errorDescription: String? {
        switch self {
        case .noMailbox: "The mailbox isn't there."
        case .deleted: "This board's mailbox was deleted."
        case .notADevice: "Waiting for your other device to let this one in."
        case .removed: "This device was removed."
        case .exists: "The mailbox is already there."
        case .full: "This board's mailbox is full."
        case .serverFull: "The mailbox has no room left."
        case .unavailable: "The mailbox isn't answering."
        }
    }
}

/// One board's mailbox, as `docs/mailbox.md` describes it. Tests use one in memory.
protocol Mailbox: Sendable {
    /// Returns which filling of the mailbox this is.
    func create(for devices: Set<Data>) async throws -> String
    func add(_ packets: [Data]) async throws
    func packets(after: Int, wait: Bool) async throws -> MailboxPage
    func setDevices(add: Set<Data>, remove: Set<Data>) async throws
    func delete() async throws
}

struct MailboxPage: Decodable, Sendable {
    let made: String, packets: [Data], next: Int, more: Bool
}

/// Talks to a mailbox over the web, signing each request with this device's key.
actor WebMailbox: Mailbox {
    private let place: MailboxPlace
    private let device: DeviceKeys
    private let session: URLSession
    /// How far this device's clock is off, once the mailbox said so.
    private var clock: Int64 = 0
    private static let batch = 2 * 1024 * 1024

    init(_ place: MailboxPlace, as device: DeviceKeys, session: URLSession = .mailbox) {
        (self.place, self.device, self.session) = (place, device, session)
    }

    func create(for devices: Set<Data>) async throws -> String {
        struct Answer: Decodable { let made: String }
        return try JSONDecoder().decode(Answer.self, from: try await ask("PUT", "", ["devices": Array(devices)])).made
    }

    func delete() async throws { _ = try await ask("DELETE", "") }

    func setDevices(add: Set<Data>, remove: Set<Data>) async throws {
        _ = try await ask("POST", "/devices", ["add": Array(add), "remove": Array(remove)])
    }

    func add(_ packets: [Data]) async throws {
        var rest = packets[...]
        while !rest.isEmpty {
            var (size, count) = (0, 0)
            while count < rest.count, count == 0 || size + rest[rest.startIndex + count].count <= Self.batch {
                size += rest[rest.startIndex + count].count
                count += 1
            }
            _ = try await ask("POST", "/packets", ["packets": Array(rest.prefix(count))])
            rest = rest.dropFirst(count)
        }
    }

    func packets(after: Int, wait: Bool) async throws -> MailboxPage {
        try JSONDecoder().decode(MailboxPage.self, from: try await ask("GET", "/packets?after=\(after)\(wait ? "&wait=1" : "")"))
    }

    private func ask(_ method: String, _ path: String, _ fields: [String: [Data]]? = nil, again: Bool = true) async throws -> Data {
        guard let url = URL(string: place.address.absoluteString + "/boxes/\(place.id)\(path)") else { throw URLError(.badURL) }
        var request = URLRequest(url: url)
        request.httpMethod = method
        if let fields { request.httpBody = try JSONEncoder().encode(fields) }
        let time = Int64(Date().timeIntervalSince1970 * 1000) + clock
        let signature = try device.sign(Self.toSign(method, url, time: time, body: request.httpBody ?? Data()))
        request.setValue(
            "Scope-Device \(device.card.sign.base64EncodedString()) \(time) \(signature.base64EncodedString())",
            forHTTPHeaderField: "Authorization"
        )
        let (data, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        if (200..<300).contains(status) { return data }
        let refusal = try? JSONDecoder().decode(Refusal.self, from: data)
        if again, refusal?.error == "wrong_clock", let time = refusal?.time {
            clock = time - Int64(Date().timeIntervalSince1970 * 1000)
            return try await ask(method, path, fields, again: false)
        }
        throw MailboxError(code: refusal?.error ?? "status \(status)")
    }

    private struct Refusal: Decodable { let error: String, time: Int64? }

    static func toSign(_ method: String, _ url: URL, time: Int64, body: Data) -> Data {
        let port = url.port.map { $0 == (url.scheme == "https" ? 443 : 80) ? "" : ":\($0)" } ?? ""
        let path = url.path(percentEncoded: true) + (url.query(percentEncoded: true).map { "?\($0)" } ?? "")
        return Data([
            "scope mailbox v1", (url.host() ?? "").lowercased() + port, "\(time)", method, path, Data(SHA256.hash(data: body)).hex,
        ].joined(separator: "\n").utf8)
    }
}

extension URLSession {
    /// Keeps nothing on the disk, and doesn't follow a mailbox that points elsewhere.
    static let mailbox: URLSession = {
        let settings = URLSessionConfiguration.ephemeral
        settings.timeoutIntervalForRequest = 40
        settings.httpCookieStorage = nil
        settings.urlCache = nil
        return URLSession(configuration: settings, delegate: NoRedirects(), delegateQueue: nil)
    }()
}

private final class NoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest
    ) async -> URLRequest? { nil }
}

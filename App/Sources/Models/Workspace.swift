import Foundation

struct Workspace: Identifiable, Codable, Hashable {
    let id: String
    let label: String
    let scopeDir: String?
    /// Ticket key prefix, e.g. "SCP". Optional — some workspace DBs may be
    /// malformed or not yet migrated.
    var key: String?
    /// Human-readable workspace name. Optional for the same reason.
    var name: String?
    /// Short one-line blurb.
    var description: String?
    /// Long-form markdown overview.
    var overview: String?
    /// "online" or "local" from a hub on a computer; absent from a hosted hub,
    /// where every board is online. `onThisDevice` for a board of the app's own.
    var kind: String?
    /// The caller's role on an online board: owner, admin, member or viewer.
    var role: String?
    /// Set for an online board seen through a hub on a computer.
    var online: OnlineState?

    struct OnlineState: Codable, Hashable {
        let url: String
        let status: String
    }

    enum CodingKeys: String, CodingKey {
        case id, label, key, name, description, overview, kind, role, online
        case scopeDir = "scope_dir"
    }

    static let onThisDevice = "device"
    var isOnThisDevice: Bool { kind == Self.onThisDevice }

    /// The best display name: prefer `name`, fall back to `label`.
    var displayName: String {
        if let name, !name.isEmpty { return name }
        return label
    }
}

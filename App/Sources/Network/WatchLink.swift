#if os(iOS) || os(watchOS)
import Foundation
import WatchConnectivity

/// Passes the saved hub from iPhone to Apple Watch, so nobody has to enter an
/// API key on a watch. The system encrypts it between the two paired devices,
/// and the watch keeps it in its own Keychain.
///
/// Hubs paired with a 6-digit code are not passed on: their certificate stays
/// on the device that was paired.
final class WatchLink: NSObject, WCSessionDelegate, @unchecked Sendable {
    /// Called on the main actor with the hub to use, or `nil` to forget it.
    private let onReceive: (@MainActor (SavedHubConnection?) -> Void)?
    private let lock = NSLock()
    private var latest: [String: String]?

    init(onReceive: (@MainActor (SavedHubConnection?) -> Void)? = nil) {
        self.onReceive = onReceive
    }

    func start() {
        guard WCSession.isSupported() else { return }
        WCSession.default.delegate = self
        WCSession.default.activate()
    }

    func send(_ connection: SavedHubConnection?) {
        lock.withLock { latest = Self.message(for: connection) }
        sendLatest()
    }

    static func message(for connection: SavedHubConnection?) -> [String: String] {
        guard let connection, let token = connection.token else { return ["hub": ""] }
        var message = ["hub": connection.baseURL.absoluteString, "token": token]
        message["workspace"] = connection.workspaceId
        return message
    }

    static func connection(from message: [String: Any]) -> SavedHubConnection? {
        guard let hub = message["hub"] as? String, let url = URL(string: hub), url.host != nil,
              let token = message["token"] as? String else { return nil }
        return SavedHubConnection(baseURL: url, token: token, workspaceId: message["workspace"] as? String)
    }

    private func sendLatest() {
        guard WCSession.isSupported(), WCSession.default.activationState == .activated else { return }
        #if os(iOS)
        guard WCSession.default.isWatchAppInstalled else { return }
        #endif
        guard var message = lock.withLock({ latest }) else { return }
        // The system drops a message that matches the last one, even when the
        // watch app has been reinstalled since.
        message["sent"] = Date.now.ISO8601Format()
        try? WCSession.default.updateApplicationContext(message)
    }

    private func receive(_ message: [String: Any]) {
        guard let onReceive, message["hub"] != nil else { return }
        let connection = Self.connection(from: message)
        Task { @MainActor in onReceive(connection) }
    }

    // MARK: WCSessionDelegate

    func session(_ session: WCSession, activationDidCompleteWith state: WCSessionActivationState, error: Error?) {
        // A message the watch missed arrives below. The last one it handled is
        // not replayed, so it can't undo a hub entered on the watch since.
        sendLatest()
    }

    func session(_ session: WCSession, didReceiveApplicationContext context: [String: Any]) {
        receive(context)
    }

    #if os(iOS)
    func sessionDidBecomeInactive(_ session: WCSession) {}
    func sessionDidDeactivate(_ session: WCSession) { session.activate() }
    func sessionWatchStateDidChange(_ session: WCSession) { sendLatest() }
    #endif
}
#endif

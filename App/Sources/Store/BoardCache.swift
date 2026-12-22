import CryptoKit
import Foundation

/// The last loaded copy of each board, kept so it can be read without a
/// connection. It is only ever shown, never edited or sent back: the hub's copy
/// is the real one.
struct BoardCache {
    private let root: URL

    init(root: URL = URL.applicationSupportDirectory.appending(path: "BoardCache")) {
        self.root = root
    }

    func save(_ data: Data, _ name: String, for hub: URL) {
        let folder = folder(for: hub)
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            var excluded = root
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try excluded.setResourceValues(values)
            try data.write(to: file(name, in: folder), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            // Reading offline is a convenience; failing to save must not break the board.
        }
    }

    func load(_ name: String, for hub: URL) -> (data: Data, savedAt: Date)? {
        let file = file(name, in: folder(for: hub))
        guard let data = try? Data(contentsOf: file) else { return nil }
        let values = try? file.resourceValues(forKeys: [.contentModificationDateKey])
        return (data, values?.contentModificationDate ?? .distantPast)
    }

    func clear() {
        try? FileManager.default.removeItem(at: root)
    }

    private func folder(for hub: URL) -> URL { root.appending(path: hash(hub.absoluteString)) }
    private func file(_ name: String, in folder: URL) -> URL { folder.appending(path: hash(name) + ".json") }

    private func hash(_ text: String) -> String {
        SHA256.hash(data: Data(text.utf8)).prefix(16).map { String(format: "%02x", $0) }.joined()
    }
}

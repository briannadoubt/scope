import SwiftUI

@main
struct ScopeApp: App {
    @State private var store = Self.openStore()
    @Environment(\.scenePhase) private var phase
    #if os(iOS)
    private let watch = WatchLink()
    #endif

    var body: some Scene {
        WindowGroup {
            RootView()
                .environment(store)
                .task {
                    #if os(iOS)
                    watch.start()
                    store.onSavedConnectionChange = { [watch] in watch.send($0) }
                    #endif
                    if await applyUITestEnvironmentIfNeeded() == false {
                        await store.restoreSavedConnection()
                    }
                }
                .onChange(of: phase, initial: true) { _, phase in
                    switch phase {
                    case .active: store.devices.start()
                    case .background: store.devices.pause()
                    default: break
                    }
                }
                #if os(macOS)
                .frame(minWidth: 720, minHeight: 440)
                #endif
        }
        #if os(macOS) || os(iOS)
        .commands { InspectorCommands() }
        #endif
        #if os(macOS) || os(visionOS)
        .defaultSize(width: 1280, height: 800)
        #endif
    }

    private static func openStore() -> AppStore {
        let store = AppStore()
        store.openLocalBoards()
        return store
    }

    /// DEBUG-only launch hook so headless tooling (e.g. xcodebuildmcp's
    /// `launch_app_sim`) can drive the app to a connected screen without the
    /// pairing / manual-entry taps that computer-use would otherwise perform.
    /// Activated only when `UITEST_HUB_URL` is present in the environment, e.g.:
    ///   env = { UITEST_HUB_URL, UITEST_HUB_TOKEN, UITEST_WORKSPACE, UITEST_VIEW }
    @discardableResult
    private func applyUITestEnvironmentIfNeeded() async -> Bool {
        #if DEBUG
        let env = ProcessInfo.processInfo.environment
        guard let urlString = env["UITEST_HUB_URL"],
              let url = URL(string: urlString) else { return false }
        await store.connect(to: url, token: env["UITEST_HUB_TOKEN"])
        if let wsId = env["UITEST_WORKSPACE"],
           let ws = store.workspaces.first(where: { $0.id == wsId }) {
            store.selectedWorkspace = ws
        }
        return true
        #else
        return false
        #endif
    }
}

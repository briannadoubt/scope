import SwiftUI

@main
struct ScopeWatchApp: App {
    @State private var store = AppStore()
    @State private var link: WatchLink?

    var body: some Scene {
        WindowGroup {
            WatchRootView()
                .environment(store)
                .task { await start() }
        }
    }

    private func start() async {
        guard link == nil else { return }
        #if DEBUG
        let env = ProcessInfo.processInfo.environment
        if let url = env["UITEST_HUB_URL"].flatMap(URL.init(string:)) {
            await store.connect(to: url, token: env["UITEST_HUB_TOKEN"])
            return
        }
        #endif
        await store.restoreSavedConnection()
        let link = WatchLink { [store] connection in
            guard let connection else { return store.disconnect() }
            guard store.client?.baseURL != connection.baseURL || store.client?.token != connection.token else { return }
            Task {
                await store.connect(
                    to: connection.baseURL,
                    token: connection.token,
                    remember: true,
                    preferredWorkspaceId: connection.workspaceId
                )
            }
        }
        self.link = link
        link.start()
    }
}

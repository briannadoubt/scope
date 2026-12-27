import XCTest
@testable import Scope

final class EventStreamTests: XCTestCase {
    func testRemoteConnectionProfileStoresTokenOutsideDefaults() throws {
        let suiteName = "RemoteConnectionProfile-\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let secrets = InMemoryConnectionSecretStore()
        let profiles = RemoteConnectionProfileStore(defaults: defaults, secretStore: secrets)
        let profile = SavedHubConnection(
            baseURL: URL(string: "https://scope.example.test")!,
            token: "sk_mobile_secret",
            workspaceId: "tenant_2"
        )

        try profiles.save(profile)

        let rawDefaults = String(
            data: defaults.data(forKey: RemoteConnectionProfileStore.defaultsKey) ?? Data(),
            encoding: .utf8
        ) ?? ""
        XCTAssertFalse(rawDefaults.contains("sk_mobile_secret"))
        XCTAssertEqual(try profiles.load(), profile)

        try profiles.updateWorkspaceId("tenant_3")
        XCTAssertEqual(try profiles.load()?.workspaceId, "tenant_3")

        try profiles.clear()
        XCTAssertNil(try profiles.load())
        XCTAssertNil(secrets.token)
    }

    @MainActor
    func testAppStoreRestoresSavedHostedRemoteConnection() async throws {
        let suiteName = "RemoteRestore-\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }
        let profiles = RemoteConnectionProfileStore(
            defaults: defaults,
            secretStore: InMemoryConnectionSecretStore()
        )
        try profiles.save(SavedHubConnection(
            baseURL: URL(string: "https://scope.example.test")!,
            token: "sk_mobile_secret",
            workspaceId: "tenant_2"
        ))

        StubURLProtocol.requestedKeys = []
        StubURLProtocol.responses = [
            "GET /api/meta": """
            {
              "version": "0.8.2",
              "hosted": true,
              "remote": null,
              "remoteLink": null
            }
            """,
            "GET /api/workspaces": """
            [
              {
                "id": "tenant_1",
                "scope_dir": null,
                "label": "Other",
                "key": "OT",
                "name": "Other",
                "description": "",
                "overview": ""
              },
              {
                "id": "tenant_2",
                "scope_dir": null,
                "label": "Scope",
                "key": "SCP",
                "name": "Scope",
                "description": "",
                "overview": ""
              }
            ]
            """,
            "GET /api/tickets?workspace=tenant_2": "[]",
        ]
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubURLProtocol.self]
        let session = URLSession(configuration: configuration)

        let store = AppStore(connectionStore: profiles)
        await store.restoreSavedConnection(session: session, startNetworkMonitor: false)

        XCTAssertEqual(store.client?.baseURL, URL(string: "https://scope.example.test")!)
        XCTAssertEqual(store.client?.token, "sk_mobile_secret")
        XCTAssertEqual(store.hubMeta?.remoteSyncStatus, .syncing)
        XCTAssertEqual(store.selectedWorkspace?.id, "tenant_2")
        XCTAssertTrue(StubURLProtocol.requestedKeys.contains("GET /api/meta"))
        XCTAssertTrue(StubURLProtocol.requestedKeys.contains("GET /api/workspaces"))
        XCTAssertFalse(StubURLProtocol.requestedKeys.contains { $0.hasPrefix("GET /api/meta?") })
        XCTAssertFalse(StubURLProtocol.requestedKeys.contains { $0.hasPrefix("GET /api/workspaces?") })
    }

    @MainActor
    func testHubMetaRemoteTaskSyncStatusDecodesUnconfiguredAndConnectedStates() throws {
        let localOnly = try HubClient.decoder.decode(HubMeta.self, from: Data("""
        {
          "version": "0.8.2",
          "hosted": false,
          "remote": null,
          "remoteLink": null
        }
        """.utf8))

        XCTAssertEqual(localOnly.remoteSyncStatus, .notConfigured)
        XCTAssertEqual(localOnly.remoteSyncDescription, "Not configured")

        let bound = try HubClient.decoder.decode(HubMeta.self, from: Data("""
        {
          "version": "0.8.2",
          "hosted": false,
          "remote": {
            "url": "https://scope.example.test",
            "project": "tenant_123",
            "connected": true,
            "role": "owner",
            "projectName": "Scope"
          },
          "remoteLink": {
            "url": "https://scope.example.test",
            "project": "tenant_123",
            "path": ".scope/remote.json"
          }
        }
        """.utf8))

        XCTAssertEqual(bound.remoteSyncStatus, .syncing)
        XCTAssertEqual(bound.remoteSyncDescription, "Syncing to Scope")
    }

    func testRemoteSyncAppliedFrameRequestsTicketRefresh() {
        let frame = """
event: change
data: {"type":"sync.applied","workspace":"SCP","applied":1}

"""

        XCTAssertEqual(SSEFrameParser.event(from: frame), .ticketsChanged)
    }

    func testRemotePulledFrameRequestsTicketRefresh() {
        let frame = """
event: change
data: {"type":"remote.pulled","workspace":"SCP","pulled":2}

"""

        XCTAssertEqual(SSEFrameParser.event(from: frame), .ticketsChanged)
    }

    func testGossipPulledFrameRequestsTicketRefresh() {
        let frame = """
event: change
data: {"type":"gossip.pulled","workspace":"SCP","pulled":3}

"""

        XCTAssertEqual(SSEFrameParser.event(from: frame), .ticketsChanged)
    }

    func testTicketUpdatedEnvelopeWithoutEmbeddedTicketRequestsRefresh() {
        let frame = """
event: change
data: {"type":"ticket.updated","id":"SCP-265","title":"remote update","field":"status"}

"""

        XCTAssertEqual(SSEFrameParser.event(from: frame), .ticketsChanged)
    }

    func testRelationFrameRequestsRelationRefresh() {
        let frame = """
event: change
data: {"type":"relation.added","from":"SCP-1","to":"SCP-2"}

"""

        XCTAssertEqual(SSEFrameParser.event(from: frame), .relationsChanged)
    }

    func testPresenceFrameDoesNotRefreshTickets() {
        let frame = """
event: change
data: {"type":"presence","workspace":"SCP"}

"""

        XCTAssertNil(SSEFrameParser.event(from: frame))
    }

    @MainActor
    func testHubClientEventStreamCarriesBearerToken() {
        let client = HubClient(
            baseURL: URL(string: "https://scope.example.test")!,
            workspaceId: "SCP",
            token: "test-token",
            session: URLSession(configuration: .ephemeral)
        )

        let request = client.makeEventStream().request(workspaceId: client.workspaceId)

        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer test-token")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Accept"), "text/event-stream")
        XCTAssertEqual(URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?
            .queryItems?
            .first(where: { $0.name == "workspace" })?
            .value, "SCP")
    }
}

final class OnlineBoardTests: XCTestCase {
    private let hub = URL(string: "https://scope.example.test")!
    private var cacheRoot: URL!

    override func setUp() {
        cacheRoot = URL.temporaryDirectory.appending(path: UUID().uuidString)
        StubURLProtocol.failure = nil
        StubURLProtocol.status = 200
        StubURLProtocol.requestedKeys = []
        StubURLProtocol.responses = [
            "GET /api/meta": #"{"version":"1","hosted":true}"#,
            "GET /api/workspaces": #"[{"id":"t1","label":"Garden","key":"GRDN","name":"Garden","role":"owner"}]"#,
            "GET /api/board?workspace=t1": #"{"columns":[],"terminal_columns":[],"buckets":{"todo":[{"id":"GRDN-1","title":"Plant list","type":"story","status":"todo","priority":"medium","labels":[],"created_at":"2026-01-01T00:00:00.000Z","updated_at":"2026-01-01T00:00:00.000Z"}]}}"#,
        ]
    }

    override func tearDown() {
        StubURLProtocol.failure = nil
        StubURLProtocol.status = 200
        try? FileManager.default.removeItem(at: cacheRoot)
    }

    @MainActor
    private func open() async -> AppStore {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubURLProtocol.self]
        let profiles = RemoteConnectionProfileStore(
            defaults: UserDefaults(suiteName: "OnlineBoard-\(UUID().uuidString)")!,
            secretStore: InMemoryConnectionSecretStore()
        )
        let store = AppStore(connectionStore: profiles, cache: BoardCache(root: cacheRoot))
        await store.connect(to: hub, token: "sk", session: URLSession(configuration: configuration), startNetworkMonitor: false)
        await store.loadTickets()
        return store
    }

    /// The board on this device that was open last stays open, next to the hub's boards.
    @MainActor
    func testBoardOnThisDeviceAndAHubsBoardsTogether() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubURLProtocol.self]
        let session = URLSession(configuration: configuration)
        let settings = UserDefaults(suiteName: "Together-\(UUID().uuidString)")!
        let profiles = RemoteConnectionProfileStore(defaults: settings, secretStore: InMemoryConnectionSecretStore())
        func open() async -> AppStore {
            let store = AppStore(
                connectionStore: profiles, cache: BoardCache(root: cacheRoot),
                localBoards: LocalBoards(root: cacheRoot.appending(path: "Boards")), settings: settings
            )
            store.openLocalBoards()
            await store.restoreSavedConnection(session: session, startNetworkMonitor: false)
            return store
        }

        let store = await open()
        try store.startBoard(named: "Trip", key: "TRIP")
        await store.connect(to: hub, token: "sk", session: session, remember: true, startNetworkMonitor: false)
        await store.loadTickets()
        XCTAssertEqual(store.allBoards.map(\.displayName), ["Trip", "Garden"])
        XCTAssertEqual(store.tickets.map(\.id), ["GRDN-1"])
        XCTAssertTrue(store.isOnlineBoard(store.workspaces[0]))
        XCTAssertFalse(store.isOnlineBoard(store.boardsOnThisDevice[0]))
        var again = await open()
        XCTAssertEqual(again.selectedWorkspace?.displayName, "Garden")

        store.selectedWorkspace = store.boardsOnThisDevice[0]
        XCTAssertEqual(try profiles.load()?.workspaceId, "t1")
        again = await open()
        XCTAssertEqual(again.selectedWorkspace?.displayName, "Trip")
        XCTAssertEqual(again.workspaces.map(\.id), ["t1"])
        XCTAssertTrue(again.tickets.isEmpty)
    }

    @MainActor
    func testOfflineShowsLastLoadedBoardReadOnlyUntilItIsBack() async throws {
        let live = await open()
        XCTAssertTrue(live.canEdit)
        XCTAssertNil(live.savedCopyDate)

        StubURLProtocol.failure = URLError(.notConnectedToInternet)
        let store = await open() // a fresh launch with no connection
        XCTAssertEqual(store.selectedWorkspace?.name, "Garden")
        XCTAssertEqual(store.tickets.map(\.title), ["Plant list"])
        XCTAssertNotNil(store.savedCopyDate)
        XCTAssertFalse(store.isOnline)
        XCTAssertFalse(store.canEdit)
        let found = await store.search("plant")
        XCTAssertEqual(found.map(\.id), ["GRDN-1"])
        StubURLProtocol.requestedKeys = []
        do {
            try await store.updateTicket("GRDN-1", update: TicketUpdate(status: .done))
            XCTFail("a saved copy must not be editable")
        } catch {}
        XCTAssertEqual(StubURLProtocol.requestedKeys, [])

        StubURLProtocol.failure = nil
        await store.loadTickets()
        XCTAssertNil(store.savedCopyDate)
        XCTAssertTrue(store.canEdit)

        store.disconnect()
        StubURLProtocol.failure = URLError(.notConnectedToInternet)
        let after = await open()
        XCTAssertTrue(after.tickets.isEmpty, "disconnecting removes saved boards")
    }

    func testMarkdownKeepsItsBlocksApart() throws {
        let source = try AttributedString(
            markdown: "## Goal\n\nShow **every** plant.\n\n- One\n- Two\n\n1. First\n\n```\nlet a = 1\n```\n\n| A | B |\n|---|---|\n| c | d |",
            options: .init(interpretedSyntax: .full)
        )
        let blocks = MarkdownBlock.blocks(in: source)
        XCTAssertEqual(blocks.map(\.kind), [
            .heading(2), .paragraph, .item(marker: "•", depth: 1), .item(marker: "•", depth: 1),
            .item(marker: "1.", depth: 1), .code, .paragraph, .paragraph,
        ])
        XCTAssertEqual(blocks.map { String($0.text.characters) }, [
            "Goal", "Show every plant.", "One", "Two", "First", "let a = 1\n", "A   B", "c   d",
        ])
    }

    func testWatchGetsOnlyHubsWithAKey() throws {
        let url = try XCTUnwrap(URL(string: "https://hub.example.com"))
        let hub = SavedHubConnection(baseURL: url, token: "test-key", workspaceId: "t1")
        XCTAssertEqual(WatchLink.connection(from: WatchLink.message(for: hub)), hub)
        XCTAssertNil(WatchLink.connection(from: WatchLink.message(for: nil)))
        let paired = SavedHubConnection(baseURL: url, token: nil, workspaceId: nil)
        XCTAssertNil(WatchLink.connection(from: WatchLink.message(for: paired)))
    }

    @MainActor
    func testMovingACardChangesItsStatusOnce() async throws {
        let store = await open()
        StubURLProtocol.requestedKeys = []
        try await store.moveTicket("GRDN-1", to: .todo) // already there
        try await store.moveTicket("text from another app", to: .done)
        XCTAssertEqual(StubURLProtocol.requestedKeys, [])

        StubURLProtocol.responses["PATCH /api/tickets/GRDN-1?workspace=t1"] = #"{"id":"GRDN-1","title":"Plant list","type":"story","status":"done","priority":"medium","labels":[],"created_at":"2026-01-01T00:00:00.000Z","updated_at":"2026-01-01T00:00:00.000Z"}"#
        try await store.moveTicket("GRDN-1", to: .done)
        XCTAssertEqual(StubURLProtocol.requestedKeys.count, 1)
        XCTAssertEqual(store.tickets.map(\.status), [.done])
    }

    @MainActor
    func testRejectedSignInAndViewersCannotEdit() async {
        _ = await open()
        StubURLProtocol.status = 401
        let store = await open()
        XCTAssertEqual(store.tickets.count, 1)
        XCTAssertFalse(store.canEdit)
        XCTAssertTrue(store.error?.contains("sign-in") ?? false)

        StubURLProtocol.status = 200
        StubURLProtocol.responses["GET /api/workspaces"] = #"[{"id":"t1","label":"Garden","role":"viewer"}]"#
        let viewer = await open()
        XCTAssertNil(viewer.savedCopyDate)
        XCTAssertFalse(viewer.canEdit)
    }

    func testFramesAreSplitAtBlankLines() {
        var splitter = SSEFrameSplitter()
        let text = "retry: 2000\nevent: hello\ndata: {}\n\n: keepalive\n\nevent: change\r\ndata: {\"type\":\"ticket.updated\"}\r\n\r\n"
        let events = text.utf8.compactMap { splitter.append($0) }.compactMap(SSEFrameParser.event)
        XCTAssertEqual(events, [.ticketsChanged])
    }

    func testOnlyLocalHubsMayUseAnUntrustedCertificate() {
        for host in ["localhost", "127.0.0.1", "10.0.0.83", "192.168.1.4", "172.20.1.1", "169.254.1.1", "studio.local", "::1", "fe80::1", "fd00::1"] {
            XCTAssertTrue(HubTrustDelegate.isLocalNetwork(host), host)
        }
        for host in ["scope-hub.fly.dev", "8.8.8.8", "172.32.0.1", "10.0.0.83.example.com", "local", "2606:4700::1"] {
            XCTAssertFalse(HubTrustDelegate.isLocalNetwork(host), host)
        }
    }
}

final class InMemoryConnectionSecretStore: RemoteConnectionSecretStoring {
    var token: String?

    func saveToken(_ token: String) throws {
        self.token = token
    }

    func loadToken() throws -> String? {
        token
    }

    func clearToken() throws {
        token = nil
    }
}

private final class StubURLProtocol: URLProtocol {
    nonisolated(unsafe) static var responses: [String: String] = [:]
    nonisolated(unsafe) static var requestedKeys: [String] = []
    nonisolated(unsafe) static var failure: URLError?
    nonisolated(unsafe) static var status = 200

    override class func canInit(with request: URLRequest) -> Bool {
        true
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest {
        request
    }

    override func startLoading() {
        let method = request.httpMethod ?? "GET"
        let url = request.url!
        let query = url.query.map { "?\($0)" } ?? ""
        let key = "\(method) \(url.path)\(query)"
        Self.requestedKeys.append(key)
        if let failure = Self.failure {
            client?.urlProtocol(self, didFailWithError: failure)
            return
        }
        let body = Self.responses[key] ?? "{}"
        let response = HTTPURLResponse(
            url: url,
            statusCode: Self.status,
            httpVersion: nil,
            headerFields: ["Content-Type": "application/json"]
        )!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

import Foundation
import Testing
@testable import Scope

/// The boards every version of Scope must build from the same changes, shared with
/// the command line (`test/convergence`).
struct ConvergenceTests {
    struct Example: Decodable, CustomTestStringConvertible {
        let about: String
        let now: String
        let events: [BoardEvent]
        let board: Board
        var testDescription: String { about }
    }

    struct Board: Decodable, Equatable {
        struct Row: Decodable, Equatable {
            let id: String, former_id: String?, title: String, status: String, priority: String, labels: [String]
            let parent: String?, comments: [String], held_by: String?
        }
        let tickets: [Row]
        let relations: [[String]]
    }

    private final class Here {}

    static func examples() throws -> [Example] {
        let folder = try #require(Bundle(for: Here.self).url(forResource: "convergence", withExtension: nil))
        return try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" }
            .map { try JSONDecoder().decode(Example.self, from: Data(contentsOf: $0)) }
    }

    @Test func theSharedBoardsAreHere() throws {
        #expect(try Self.examples().count >= 7)
    }

    @Test(arguments: try examples())
    func sameBoardInAnyOrder(_ example: Example) {
        for _ in 0..<40 {
            let state = BoardState(replaying: example.events.shuffled())
            let board = Board(
                tickets: state.tickets.map { ticket in
                    .init(id: ticket.id, former_id: ticket.formerId, title: ticket.title, status: ticket.status.rawValue,
                          priority: ticket.priority.rawValue, labels: ticket.labels, parent: ticket.parentId,
                          comments: (state.comments[ticket.id] ?? []).map(\.body), held_by: state.holder(of: ticket.id, at: example.now))
                },
                relations: state.relations.map { [$0.from, $0.type.rawValue, $0.to] }
                    .sorted { $0.joined(separator: ",") < $1.joined(separator: ",") }
            )
            #expect(board == example.board)
        }
    }

    @Test func stampsAlwaysMoveForward() {
        #expect(Stamp.next(after: nil, at: 1_787_443_200_000) == "1787443200000-000000")
        #expect(Stamp.next(after: "1787443200000-000004", at: 1_787_443_200_000) == "1787443200000-000005")
        #expect(Stamp.next(after: "1787443200009-000004", at: 1_787_443_200_000) == "1787443200009-000005")
        #expect(Stamp.next(after: "1787443200000-999999", at: 1_787_443_200_000) == "1787443200001-000000")
        #expect(Stamp.next(after: "1787443200000-000004", at: 1_787_443_200_001) == "1787443200001-000000")
    }

    @Test(arguments: ["2026-12-27T09:08:07.123Z", "2024-02-29T23:59:59.999Z", "2000-01-01T00:00:00.000Z", "1970-01-01T00:00:00.001Z"])
    func datesReadBackAsWritten(_ text: String) throws {
        #expect(isoDates.format(try #require(isoDates.parse(text))) == text)
    }
}

@MainActor
struct LocalBoardTests {
    let root = FileManager.default.temporaryDirectory.appending(path: "Boards-\(UUID().uuidString)")
    var boards: LocalBoards { LocalBoards(root: root) }

    private func file(of board: LocalBoard) -> URL { root.appending(path: "\(board.id)/\(LocalBoard.fileName)") }

    private func ticket(_ title: String, _ type: TicketType = .story, in parent: String? = nil) -> CreateTicket {
        CreateTicket(title: title, type: type, status: .todo, priority: .medium, parentId: parent)
    }

    @Test func everythingIsThereAfterReopening() throws {
        let board = try boards.start("Kitchen Remodel", key: "KR")
        let epic = try board.createTicket(ticket("Cabinets", .epic))
        let story = try board.createTicket(ticket("Pick a color", in: epic.id))
        let other = try board.createTicket(ticket("Call the plumber"))
        try board.updateTicket(story.id, TicketUpdate(title: "Pick a paint", status: .done, priority: .high, description: "Matte", assignee: "ana"))
        try board.updateTicket(story.id, TicketUpdate(assignee: ""))
        try board.deleteTicket(other.id)
        try board.rename(to: "Kitchen")

        let again = try #require(boards.open().first)
        #expect(again.problem == nil)
        #expect(again.workspace == board.workspace)
        #expect(again.workspace.displayName == "Kitchen")
        #expect(again.state.tickets == board.state.tickets)
        #expect(again.state.tickets.map(\.id) == ["KR-1", "KR-2"])
        let saved = try #require(again.state.tickets.last)
        #expect(saved.title == "Pick a paint" && saved.status == .done && saved.priority == .high)
        #expect(saved.description == "Matte" && saved.assignee == nil && saved.parentId == "KR-1")
        #expect(again.state.history.count == 6)
        #expect(again.state.history.first?.field == "assignee")
        // A deleted ticket's number is not given out again.
        #expect(try again.createTicket(ticket("New")).id == "KR-4")
    }

    @Test func anEditThatChangesNothingIsNotSaved() throws {
        let board = try boards.start("Board", key: "BO")
        let made = try board.createTicket(ticket("One"))
        let before = try Data(contentsOf: file(of: board))
        try board.updateTicket(made.id, TicketUpdate(title: "One", status: .todo, description: "", assignee: ""))
        #expect(try Data(contentsOf: file(of: board)) == before)
    }

    @Test func aBoardWithAFastClockCanStillBeEdited() throws {
        var time = Date(timeIntervalSince1970: 1_800_000_000)
        let folder = root.appending(path: "ws_clock")
        let board = try LocalBoard(starting: "Clock", key: "CL", in: folder, now: { time })
        let made = try board.createTicket(ticket("One"))
        try board.updateTicket(made.id, TicketUpdate(title: "Two"))
        time -= 86_400
        try board.updateTicket(made.id, TicketUpdate(title: "Three"))
        #expect(board.state.tickets.first?.title == "Three")
    }

    /// The app can be closed at any moment, also halfway through saving.
    @Test func aChangeCutOffWhileSavingIsLeftOutAndTheRestIsKept() throws {
        let board = try boards.start("Board", key: "BO")
        let made = try board.createTicket(ticket("One"))
        let whole = try Data(contentsOf: file(of: board))
        try board.updateTicket(made.id, TicketUpdate(title: "Two", status: .done))
        let full = try Data(contentsOf: file(of: board))

        for length in stride(from: whole.count, to: full.count, by: 7) {
            try full.prefix(length).write(to: file(of: board))
            let again = try #require(boards.open().first)
            #expect(again.problem == nil)
            #expect(again.state.tickets.first?.title == "One")
            #expect(again.state.tickets.first?.status == .todo)
            try again.updateTicket(made.id, TicketUpdate(title: "After"))
            #expect(try #require(boards.open().first).state.tickets.first?.title == "After")
        }
    }

    @Test func aBoardThatWasNeverSavedIsNotShown() throws {
        let board = try boards.start("Board", key: "BO")
        try Data(contentsOf: file(of: board)).prefix(20).write(to: file(of: board))
        #expect(boards.open().isEmpty)
    }

    @Test(arguments: [
        (#"{"v":3,"id":"01KDFX00000000000000000009","ts":"2030-01-01T00:00:00.000Z","actor":"a","kind":"ticket.teleport","payload":{}}"#, true),
        (#"{"v":4,"id":"01KDFX00000000000000000009","new":true}"#, true),
        ("not a change", false),
    ])
    func aFileThisVersionCannotReadIsLeftAlone(_ line: String, isNewer: Bool) throws {
        let board = try boards.start("Board", key: "BO")
        let made = try board.createTicket(ticket("One"))
        let contents = try Data(contentsOf: file(of: board)) + Data((line + "\n").utf8)
        try contents.write(to: file(of: board))

        let again = try #require(boards.open().first)
        #expect(again.workspace.displayName == "Board")
        #expect(again.problem == (isNewer ? .newerVersion : .damaged))
        #expect(throws: LocalBoard.Problem.self) { try again.updateTicket(made.id, TicketUpdate(title: "Two")) }
        #expect(try Data(contentsOf: file(of: board)) == contents)
    }

    @Test func mistakesAreRefused() throws {
        let board = try boards.start("Board", key: "BO")
        let epic = try board.createTicket(ticket("Epic", .epic))
        let inner = try board.createTicket(ticket("Inner", .epic, in: epic.id))
        let story = try board.createTicket(ticket("Story"))
        #expect(throws: LocalBoard.EditError.self) { try board.createTicket(ticket("  ")) }
        #expect(throws: LocalBoard.EditError.self) { try board.updateTicket(epic.id, TicketUpdate(parentId: inner.id)) }
        #expect(throws: LocalBoard.EditError.self) { try board.updateTicket(epic.id, TicketUpdate(parentId: story.id)) }
        #expect(throws: LocalBoard.EditError.self) { try board.deleteTicket("BO-99") }
    }

    @Test func searchLooksEverywhereAndPutsTheNumberFirst() throws {
        let board = try boards.start("Board", key: "BO")
        for title in ["Paint the café wall", "Order tiles", "Ask about BO-1"] { _ = try board.createTicket(ticket(title)) }
        try board.updateTicket("BO-2", TicketUpdate(description: "Matte paint", assignee: "ana"))
        func found(_ query: String) -> [String] { board.state.search(query).map(\.id) }
        #expect(found("bo-1") == ["BO-1", "BO-3"])
        #expect(found("2") == ["BO-2"])
        #expect(found("paint") == ["BO-1", "BO-2"])
        #expect(found("CAFE wall") == ["BO-1"])
        #expect(found("@ana") == ["BO-2"])
        #expect(found("tiles nowhere").isEmpty)
        #expect(found("  ").isEmpty)
    }

    @Test(arguments: [("Kitchen Remodel", "KR"), ("Groceries", "GROCE"), ("a", "AX"), ("2026 plans", "PX"), ("計画", "XX"), ("Scope", "SCOPE")])
    func keysComeFromTheName(_ name: String, _ key: String) {
        #expect(LocalBoards.key(for: name) == key)
        #expect(LocalBoards.isValid(key: key))
    }
}

/// The app's store with a board on the device, and no hub, account or network.
@MainActor
struct AppStoreOnDeviceTests {
    let boards = LocalBoards(root: FileManager.default.temporaryDirectory.appending(path: "Boards-\(UUID().uuidString)"))
    let settings: UserDefaults
    let cache = BoardCache(root: FileManager.default.temporaryDirectory.appending(path: "Cache-\(UUID().uuidString)"))

    init() throws {
        let suite = "OnDevice-\(UUID().uuidString)"
        settings = try #require(UserDefaults(suiteName: suite))
    }

    private func open() async -> AppStore {
        let profiles = RemoteConnectionProfileStore(defaults: settings, secretStore: InMemoryConnectionSecretStore())
        let store = AppStore(connectionStore: profiles, cache: cache, localBoards: boards, settings: settings)
        store.openLocalBoards()
        await store.restoreSavedConnection(startNetworkMonitor: false)
        return store
    }

    @Test func createEditMoveSearchAndDeleteWithoutAHub() async throws {
        let store = await open()
        #expect(store.allBoards.isEmpty)
        try store.startBoard(named: "Trip", key: "TRIP")
        #expect(store.canEdit)
        let made = try await store.createTicket(CreateTicket(title: "Book a train", type: .story, status: .todo, priority: .high))
        _ = try await store.createTicket(CreateTicket(title: "Pack", type: .story, status: .todo, priority: .low))
        try await store.updateTicket(made.id, update: TicketUpdate(title: "Book the night train"))
        try await store.moveTicket(made.id, to: .done)
        #expect(await store.search("night").map(\.id) == [made.id])
        try await store.deleteTicket("TRIP-2")
        #expect(store.tickets.map(\.title) == ["Book the night train"])
        #expect(store.tickets.first?.status == .done)
        #expect(try await store.loadHistory().entries.map(\.field) == ["status", "title"])
        #expect(store.error == nil)

        let again = await open()
        #expect(again.selectedWorkspace?.displayName == "Trip")
        #expect(again.tickets == store.tickets)
    }

    @Test func boardsStayWhenAHubIsConnectedAndDisconnected() async throws {
        let store = await open()
        try store.startBoard(named: "Trip", key: "TRIP")
        _ = try await store.createTicket(CreateTicket(title: "Pack", type: .story, status: .todo, priority: .low))
        // Nothing answers there.
        await store.connect(to: URL(string: "http://127.0.0.1:9")!, remember: true, startNetworkMonitor: false)
        #expect(store.hubProblem != nil)
        #expect(store.error == nil)
        #expect(store.canEdit)
        #expect(store.tickets.count == 1)
        store.disconnect()
        #expect(store.tickets.count == 1)
        #expect(await open().tickets.count == 1)
    }

    @Test func deletingTheLastBoardGoesBackToTheStart() async throws {
        let store = await open()
        try store.startBoard(named: "One", key: "ONE")
        try store.startBoard(named: "Two", key: "TWO")
        try store.renameBoard(to: "Second")
        #expect(store.boardsOnThisDevice.map(\.displayName) == ["One", "Second"])
        try store.deleteBoard()
        #expect(store.selectedWorkspace?.displayName == "One")
        try store.deleteBoard()
        #expect(store.selectedWorkspace == nil && store.tickets.isEmpty && store.allBoards.isEmpty)
        #expect(await open().allBoards.isEmpty)
    }
}

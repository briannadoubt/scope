import CoreImage
import CryptoKit
import Foundation
import SwiftUI
import Testing
@testable import Scope

/// Mailboxes and meeting places in memory, as strict as the real ones (`src/mailbox.js`).
actor TestMailboxes: MeetingPlace {
    struct Box { var allowed: Set<Data>, shutOut: Set<Data> = [], packets: [Data] = [], isDeleted = false, made = UUID().uuidString }

    var boxes: [String: Box] = [:]
    var meetings: [String: [Data]] = [:]
    var downAddresses: Set<URL> = []
    var limit = Int.max
    /// How many more requests get an answer before the connection is gone.
    var requestsLeft = Int.max

    func setDown(_ address: URL, _ isDown: Bool) { if isDown { downAddresses.insert(address) } else { downAddresses.remove(address) } }
    func setLimit(_ limit: Int) { self.limit = limit }
    func answerOnly(_ count: Int) { requestsLeft = count }
    private func answer() throws {
        guard requestsLeft > 0 else { throw URLError(.notConnectedToInternet) }
        if requestsLeft < .max { requestsLeft -= 1 }
    }
    func loseEverything() { boxes = [:] }
    var everything: [Data] { boxes.values.flatMap(\.packets) + meetings.values.joined() }

    nonisolated func mailbox(_ place: MailboxPlace, _ device: DeviceKeys) -> Mailbox { Client(server: self, place: place, key: device.card.sign) }

    func use<Result: Sendable>(_ place: MailboxPlace, _ key: Data, _ work: @Sendable (inout Box) throws -> Result) throws -> Result {
        try answer()
        guard !downAddresses.contains(place.address) else { throw URLError(.cannotConnectToHost) }
        guard var box = boxes[place.id] else { throw MailboxError.noMailbox }
        if box.isDeleted { throw MailboxError.deleted }
        if box.shutOut.contains(key) { throw MailboxError.removed }
        guard box.allowed.contains(key) else { throw MailboxError.notADevice }
        let result = try work(&box)
        boxes[place.id] = box
        return result
    }

    func create(_ place: MailboxPlace, _ devices: Set<Data>) throws -> String {
        try answer()
        guard !downAddresses.contains(place.address) else { throw URLError(.cannotConnectToHost) }
        guard boxes[place.id] == nil else { throw MailboxError.exists }
        let box = Box(allowed: devices)
        boxes[place.id] = box
        return box.made
    }

    func leave(_ note: Data, in meeting: String) { meetings[meeting, default: []].append(note) }

    func notes(in meeting: String, moreThan count: Int) async throws -> [Data] {
        for _ in 0..<200 where meetings[meeting, default: []].count <= count { try await Task.sleep(for: .milliseconds(5)) }
        return meetings[meeting, default: []]
    }

    private struct Client: Mailbox {
        let server: TestMailboxes, place: MailboxPlace, key: Data

        func create(for devices: Set<Data>) async throws -> String { try await server.create(place, devices) }
        func delete() async throws { try await server.use(place, key) { $0 = Box(allowed: [], isDeleted: true) } }

        func add(_ packets: [Data]) async throws {
            let limit = await server.limit
            try await server.use(place, key) { box in
                box.packets += packets.filter { !box.packets.contains($0) }
                if box.packets.map(\.count).reduce(0, +) > limit { throw MailboxError.full }
            }
        }

        func packets(after: Int, wait: Bool) async throws -> MailboxPage {
            try await server.use(place, key) { box in
                let page = Array(box.packets.dropFirst(after).prefix(3))
                return MailboxPage(made: box.made, packets: page, next: after + page.count, more: after + page.count < box.packets.count)
            }
        }

        func setDevices(add: Set<Data>, remove: Set<Data>) async throws {
            try await server.use(place, key) { box in
                box.allowed.formUnion(add)
                box.shutOut.formUnion(remove)
            }
        }
    }
}

@MainActor
struct DeviceSyncTests {
    let server = TestMailboxes()

    /// A device with its own files and keys.
    @MainActor
    final class Phone: BoardKeeper {
        let root = FileManager.default.temporaryDirectory.appending(path: "Phone-\(UUID().uuidString)")
        let secrets = TestSecrets()
        let boards: LocalBoards
        let connect: @Sendable (MailboxPlace, DeviceKeys) -> Mailbox
        var sync: DeviceSync
        var boardsToSync: [LocalBoard] = []
        var openBoardId: String?

        init(_ connect: @escaping @Sendable (MailboxPlace, DeviceKeys) -> Mailbox) {
            self.connect = connect
            boards = LocalBoards(root: root.appending(path: "Boards"))
            sync = DeviceSync(localBoards: boards, folder: root.appending(path: "Devices"), secrets: secrets, connect: connect)
            sync.keeper = self
        }

        convenience init(_ server: TestMailboxes) { self.init { server.mailbox($0, $1) } }

        func reopen() {
            boardsToSync = boards.open()
            sync = DeviceSync(localBoards: boards, folder: root.appending(path: "Devices"), secrets: secrets, connect: connect)
            sync.keeper = self
            sync.open()
        }

        func start(_ name: String) throws -> LocalBoard {
            let board = try boards.start(name, key: LocalBoards.key(for: name))
            boardsToSync.append(board)
            return board
        }

        func boardArrived(_ board: LocalBoard) { boardsToSync.append(board) }
        func boardsChanged() {}
        func boardWasDeleted(_ id: String) {
            boardsToSync.removeAll { board in
                if board.id == id { try? boards.delete(board) }
                return board.id == id
            }
        }

        var names: [String] { boardsToSync.map(\.state.name).sorted() }
        func board(_ name: String) -> LocalBoard? { boardsToSync.first { $0.state.name == name } }
        func add(_ title: String, to name: String) throws {
            _ = try board(name)!.createTicket(CreateTicket(title: title, type: .story, status: .todo, priority: .medium))
        }
        func titles(_ name: String) -> [String] { board(name)?.state.tickets.map(\.title).sorted() ?? [] }
    }

    private func pair(_ host: Phone, _ guest: Phone) async throws {
        try await host.sync.prepareToAdd()
        let device = DeviceKeys()
        try guest.sync.join(try await host.sync.add(device.card), as: device)
    }

    /// One after another, never at the same time.
    private func turns(_ phones: Phone..., rounds: Int = 3) async {
        for _ in 0..<rounds { for phone in phones { await phone.sync.syncOnce() } }
    }

    @Test func addingADeviceOnceSharesEveryBoardNowAndLater() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        _ = try ben.start("Garden")
        try ana.add("Paint", to: "Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        #expect(ana.names == ["Garden", "Kitchen"] && ben.names == ana.names)
        #expect(ben.titles("Kitchen") == ["Paint"])

        _ = try ben.start("Attic")
        try ben.add("Insulate", to: "Attic")
        await turns(ben, ana)
        #expect(ana.titles("Attic") == ["Insulate"])
        #expect(ana.sync.status == .upToDate && ben.sync.status == .upToDate)
        #expect(ana.sync.members.count == 2 && ben.sync.members.first?.isThisDevice == true)
        #expect(ana.sync.members.allSatisfy { $0.name == Device.name })
    }

    @Test func aThirdDeviceGetsBoardsEveryoneHas() async throws {
        let ana = Phone(server), ben = Phone(server), cat = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        _ = try ana.start("Attic")
        await turns(ana, rounds: 1)
        // Ben lets Cat in without having heard of the attic yet.
        try await pair(ben, cat)
        await turns(ben, cat, ana)
        #expect(cat.names == ["Attic", "Kitchen"])
        try cat.add("From Cat", to: "Attic")
        await turns(cat, ana, ben)
        #expect(ben.titles("Attic") == ["From Cat"])
    }

    @Test func editsMadeApartMeet() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        try ana.add("One", to: "Kitchen")
        try ben.add("Two", to: "Kitchen")
        await turns(ana, ben)
        #expect(ana.titles("Kitchen") == ["One", "Two"])
        #expect(ana.board("Kitchen")!.state.tickets == ben.board("Kitchen")!.state.tickets)
    }

    @Test func aRemovedDeviceKeepsItsBoardsAndHearsNothingNew() async throws {
        let ana = Phone(server), ben = Phone(server), cat = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        try await pair(ana, cat)
        await turns(ana, ben, cat)
        let id = try #require(ben.sync.members.first(where: \.isThisDevice)?.id)
        try await ana.sync.remove(id)
        try ana.add("Secret", to: "Kitchen")
        await turns(ana, ben, cat)
        #expect(cat.titles("Kitchen") == ["Secret"])
        #expect(ben.sync.status == .removed)
        #expect(ben.titles("Kitchen").isEmpty && ben.names == ["Kitchen"])
        #expect(ana.sync.members.count == 2)

        // It can be added again, with what it changed meanwhile.
        try ben.add("Mine", to: "Kitchen")
        try await pair(cat, ben)
        await turns(cat, ben, ana)
        #expect(ben.titles("Kitchen") == ["Mine", "Secret"] && ana.titles("Kitchen") == ben.titles("Kitchen"))
    }

    /// Ana hears of the removal before she has what the removed device did on the board.
    @Test func whatARemovedDeviceDidBeforeStillCounts() async throws {
        let ana = Phone(server), ben = Phone(server), cat = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        try await pair(ben, cat)
        try ben.add("From Ben", to: "Kitchen")
        await turns(ben, cat)
        try await cat.sync.remove(try #require(ben.sync.members.first { $0.isThisDevice }).id)
        await turns(cat)
        await turns(ana, cat)
        try ana.add("From Ana", to: "Kitchen")
        await turns(ana, cat)
        #expect(ana.titles("Kitchen") == ["From Ana", "From Ben"] && cat.titles("Kitchen") == ana.titles("Kitchen"))
    }

    @Test func removingADeviceKeepsWhoItJustLetIn() async throws {
        let ana = Phone(server), ben = Phone(server), cat = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        try await pair(ben, cat)
        await turns(ben, cat)
        // Ana hasn't heard of Cat yet.
        try await ana.sync.remove(try #require(ana.sync.members.first { !$0.isThisDevice }).id)
        await turns(ana, cat, ben)
        #expect(cat.sync.status == .upToDate && ben.sync.status == .removed && ana.sync.members.count == 2)
        try cat.add("From Cat", to: "Kitchen")
        await turns(cat, ana)
        #expect(ana.titles("Kitchen") == ["From Cat"])
    }

    @Test func aBoardWhosePacketsCantBeReadCanBeDeleted() async throws {
        let ana = Phone(server), ben = Phone(server)
        let kitchen = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        let folder = BoardSync.lockedFolder(in: ben.boards.folder(of: kitchen.id))
        let packet = try #require(FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil).first { $0.pathExtension == "packet" })
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: packet.path)
        ben.reopen()
        try ben.sync.delete(kitchen.id)
        ben.boardWasDeleted(kitchen.id)
        await turns(ben, ana)
        ben.reopen()
        await turns(ben, ana)
        #expect(ana.names.isEmpty && ben.names.isEmpty && ben.sync.status == .upToDate)
    }

    @Test func oneMailboxBeingDownDoesNotHoldUpOthers() async throws {
        let ana = Phone(server), ben = Phone(server), other = URL(string: "https://other.example")!
        let kitchen = try ana.start("Kitchen")
        _ = try ana.start("Garden")
        try await pair(ana, ben)
        await turns(ana, ben)
        try ana.sync.move(kitchen.id, to: other)
        await turns(ana, ben)
        #expect(ben.sync.mailboxAddress(of: kitchen.id) == other)
        try ana.add("Paint", to: "Kitchen")
        await turns(ana, ben)
        #expect(ben.titles("Kitchen") == ["Paint"], "the new mailbox works")

        await server.setDown(other, true)
        try ana.add("Later", to: "Kitchen")
        try ana.add("Weed", to: "Garden")
        await turns(ana, ben)
        #expect(ben.titles("Garden") == ["Weed"] && ben.titles("Kitchen") == ["Paint"])
        #expect(ana.sync.status == .offline)
        await server.setDown(other, false)
        await turns(ana, ben)
        #expect(ben.titles("Kitchen") == ["Later", "Paint"] && ana.sync.status == .upToDate)
    }

    @Test func aMailboxThatLostEverythingIsFilledAgain() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        await server.loseEverything()
        try ana.add("Still here", to: "Kitchen")
        await turns(ben, ana)
        #expect(ben.titles("Kitchen") == ["Still here"])
        #expect(ana.sync.status == .upToDate && ben.sync.status == .upToDate)
    }

    /// The one that made it again got ahead of a device that still remembers the old one.
    @Test func aDeviceThatMissedALostMailboxStartsOver() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        for title in ["One", "Two", "Three"] {
            try ana.add(title, to: "Kitchen")
            if title == "One" { try await pair(ana, ben) }
            await turns(ana, ben)
        }
        await server.loseEverything()
        try ben.add("Only Ben has it", to: "Kitchen")
        try ana.add("After", to: "Kitchen")
        await turns(ana, rounds: 2)
        await turns(ben, ana)
        #expect(ben.titles("Kitchen") == ["After", "One", "Only Ben has it", "Three", "Two"])
        #expect(ana.titles("Kitchen") == ben.titles("Kitchen"))
    }

    @Test func aFullMailboxIsReportedAndNothingIsLost() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        await server.setLimit(0)
        try ana.add("No room", to: "Kitchen")
        await turns(ana, ben)
        #expect(ana.sync.status == .problem("This board's mailbox is full."))
        await server.setLimit(.max)
        await turns(ana, ben)
        #expect(ben.titles("Kitchen") == ["No room"])
    }

    @Test func deletingABoardDeletesItEverywhere() async throws {
        let ana = Phone(server), ben = Phone(server)
        let kitchen = try ana.start("Kitchen")
        _ = try ana.start("Garden")
        try await pair(ana, ben)
        await turns(ana, ben)
        try ana.sync.delete(kitchen.id)
        ana.boardWasDeleted(kitchen.id)
        await turns(ben, ana)
        #expect(ben.names == ["Garden"] && ana.names == ["Garden"])
        #expect(ben.sync.status == .upToDate && ana.sync.status == .upToDate)
        #expect(await server.boxes.values.contains { $0.isDeleted && $0.packets.isEmpty })
    }

    @Test func everythingGoesOnAfterClosingTheApp() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        try ana.add("One", to: "Kitchen")
        ana.reopen()
        ben.reopen()
        #expect(ana.sync.isOn && ana.sync.members.count == 2)
        await turns(ana, ben)
        #expect(ben.titles("Kitchen") == ["One"])
    }

    @Test func aRestoredDeviceHasItsBoardsAndIsAddedAgain() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        try ben.add("Only here", to: "Kitchen")
        // Backups leave out the keys and everything locked.
        ben.secrets.items = [:]
        try FileManager.default.removeItem(at: ben.root.appending(path: "Devices"))
        for board in ben.boardsToSync { try FileManager.default.removeItem(at: BoardSync.lockedFolder(in: ben.boards.folder(of: board.id))) }
        ben.reopen()
        #expect(ben.sync.status == .off && ben.titles("Kitchen") == ["Only here"])
        try await pair(ana, ben)
        await turns(ana, ben)
        #expect(ana.titles("Kitchen") == ["Only here"] && ana.boardsToSync.count == 1)
    }

    /// Joining the board again would use packet numbers twice.
    @Test func aBoardWhosePacketsCantBeReadWaits() async throws {
        let ana = Phone(server), ben = Phone(server)
        let kitchen = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        try ben.add("One", to: "Kitchen")
        await turns(ben, ana)
        let folder = BoardSync.lockedFolder(in: ben.boards.folder(of: kitchen.id))
        let packet = try #require(FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil).first { $0.pathExtension == "packet" })
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: packet.path)
        ben.reopen()
        try ben.add("Two", to: "Kitchen")
        await turns(ben, ana)
        #expect(ben.sync.status == .problem(DeviceSync.Problem.unreadable.localizedDescription))
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: packet.path)
        ben.reopen()
        await turns(ben, ana)
        #expect(ana.titles("Kitchen") == ["One", "Two"] && ben.sync.status == .upToDate)
    }

    @Test func leavingKeepsTheBoardsHere() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        await #expect(throws: DeviceSync.Problem.self) { try await pair(Phone(server), ben) }
        try await ben.sync.leave()
        #expect(ben.sync.status == .off && ben.names == ["Kitchen"] && ben.secrets.items.isEmpty)
        await turns(ana)
        #expect(ana.sync.members.count == 1)
        #expect(try LocalBoard(opening: ben.boards.folder(of: ben.boardsToSync[0].id).appending(path: LocalBoard.fileName), id: "x")?.problem == nil)
    }

    @Test func theMailboxNeverSeesAnythingReadable() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Surprise party")
        try await pair(ana, ben)
        try ana.add("Balloons", to: "Surprise party")
        await turns(ana, ben)
        let words = ["Surprise", "Balloons", "device.board", "ws_", Device.name, "mailbox", "kind"].map { Data($0.utf8) }
        for packet in await server.everything { for word in words { #expect(packet.range(of: word) == nil) } }
    }

    /// The loop itself, with edits arriving while both devices are awake.
    @Test func devicesThatAreAwakeKeepUp() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        ana.sync.start()
        ben.sync.start()
        defer { ana.sync.stop(); ben.sync.stop() }
        for title in ["One", "Two"] {
            try ana.add(title, to: "Kitchen")
            ana.sync.wake()
            for _ in 0..<200 where !ben.titles("Kitchen").contains(title) {
                ben.sync.wake()
                try await Task.sleep(for: .milliseconds(20))
            }
        }
        #expect(ben.titles("Kitchen") == ["One", "Two"])
    }

    @Test func aRemovedDeviceThatIsAwakeFindsOutSoon() async throws {
        let ana = Phone(server), ben = Phone(server)
        _ = try ana.start("Kitchen")
        try await pair(ana, ben)
        await turns(ana, ben)
        ben.sync.start()
        defer { ben.sync.stop() }
        try await Task.sleep(for: .milliseconds(500))
        #expect(ben.sync.status == .upToDate)
        try await ana.sync.remove(try #require(ana.sync.members.first { !$0.isThisDevice }).id)
        await turns(ana)
        for _ in 0..<500 where ben.sync.status != .removed { try await Task.sleep(for: .milliseconds(20)) }
        #expect(ben.sync.status == .removed)
        #expect(ben.sync.members.map(\.isThisDevice) == [true] && ben.sync.mailboxAddress(of: ben.boardsToSync[0].id) == nil)
    }

    /// Against a real mailbox: `scope mailbox`, with `TEST_RUNNER_SCOPE_MAILBOX` set to its address.
    @Test(.enabled(if: ProcessInfo.processInfo.environment["SCOPE_MAILBOX"] != nil))
    func theRealMailboxWorks() async throws {
        let address = try #require(ProcessInfo.processInfo.environment["SCOPE_MAILBOX"].flatMap(MailboxPlace.address))
        let ana = Phone { WebMailbox($0, as: $1) }, ben = Phone { WebMailbox($0, as: $1) }
        _ = try ana.start("Kitchen")
        try ana.add("Paint", to: "Kitchen")
        try await ana.sync.prepareToAdd(address: address)
        let (shower, code) = Meeting.showing(.hasBoards, address: address, at: WebMeetingPlace(address: address))
        let scanner = Meeting.scanned(try #require(MeetingCode(code.url)), at: WebMeetingPlace(address: code.address))
        let device = DeviceKeys()
        async let asking = { try await scanner.meet(); return try await scanner.askToJoin(as: device, name: "Ben") }()
        try await shower.meet()
        let guest = try await shower.guest()
        #expect(shower.emoji == scanner.emoji && guest.name == "Ben")
        try await shower.letIn(try await ana.sync.add(guest.card))
        try ben.sync.join(try await asking, as: device)
        await turns(ana, ben)
        #expect(ben.titles("Kitchen") == ["Paint"])
        try await ana.sync.remove(try #require(ana.sync.members.first { !$0.isThisDevice }).id)
        await turns(ana, ben)
        #expect(ben.sync.status == .removed)
    }
}

@MainActor
struct MeetingTests {
    let place = TestMailboxes()
    let address = MailboxPlace.standard

    private func bothMeet(_ role: MeetingCode.Role = .hasBoards) async throws -> (shower: Meeting, scanner: Meeting) {
        let (shower, code) = Meeting.showing(role, address: address, at: place)
        let scanner = Meeting.scanned(try #require(MeetingCode(text: " \(code.url.absoluteString)\n")), at: place)
        async let one: Void = shower.meet()
        try await scanner.meet()
        try await one
        return (shower, scanner)
    }

    private var invitation: DeviceSync.Invitation {
        .init(welcome: .init(board: "b", key: "k", sealed: "s"), mailbox: .new())
    }

    @Test func bothSeeTheSameEmojiAndTheGuestIsLetIn() async throws {
        let (shower, scanner) = try await bothMeet()
        #expect(shower.emoji.count == 5 && shower.emoji == scanner.emoji)
        let device = DeviceKeys(), invitation = invitation
        async let answer = scanner.askToJoin(as: device, name: "Ben's iPad")
        let guest = try await shower.guest()
        #expect(guest.name == "Ben's iPad" && guest.card == device.card)
        try await shower.checkForOthers()
        try await shower.letIn(invitation)
        #expect(try await answer == invitation)
    }

    @Test func theDeviceShowingTheCodeCanBeTheNewOne() async throws {
        let (shower, scanner) = try await bothMeet(.wantsIn)
        let device = DeviceKeys(), invitation = invitation
        async let answer = shower.askToJoin(as: device, name: "Mac")
        #expect(try await scanner.guest().card == device.card)
        try await scanner.letIn(invitation)
        #expect(try await answer == invitation)
    }

    @Test func sayingNoIsPassedOn() async throws {
        let (shower, scanner) = try await bothMeet()
        let answer = Task { try await scanner.askToJoin(as: DeviceKeys(), name: "Ben") }
        _ = try await shower.guest()
        try await shower.decline()
        await #expect(throws: Meeting.Problem.self) { try await answer.value }
    }

    @Test func aSecondDeviceWithTheSameCodeStopsEverything() async throws {
        let (shower, code) = Meeting.showing(.hasBoards, address: address, at: place)
        let scanner = Meeting.scanned(code, at: place), stranger = Meeting.scanned(code, at: place)
        async let one: Void = shower.meet()
        try await scanner.meet()
        try await one
        async let _ = scanner.askToJoin(as: DeviceKeys(), name: "Ben")
        _ = try await shower.guest()
        await #expect(throws: Meeting.Problem.self) { try await stranger.meet() }
        await #expect(throws: Meeting.Problem.self) { try await shower.checkForOthers() }
    }

    /// Someone who photographed the code and controls the mailbox can stand between the
    /// two, but then the emoji differ.
    @Test func somebodyInBetweenShows() async throws {
        let left = TestMailboxes(), right = TestMailboxes()
        let (shower, code) = Meeting.showing(.hasBoards, address: address, at: left)
        let scanner = Meeting.scanned(code, at: right)
        let toShower = Meeting.scanned(code, at: left)
        async let one: Void = shower.meet()
        try await toShower.meet()
        try await one
        // Towards the scanner, the best they can do is make up the other side's number.
        let id = try #require(await left.meetings.keys.first)
        async let two: Void = scanner.meet()
        _ = try await right.notes(in: id, moreThan: 0)
        await right.leave(try #require(await left.meetings[id]?[1]), in: id)
        try await two
        #expect(shower.emoji != scanner.emoji)
    }

    /// The whole way, as the screens go through it.
    @Test(arguments: [true, false]) func addingThroughTheScreens(theOneWithBoardsShows: Bool) async throws {
        let ana = DeviceSyncTests.Phone(place), ben = DeviceSyncTests.Phone(place), place = place
        _ = try ana.start("Kitchen")
        var checks = 0
        let host = AddingDevice(letsIn: true, sync: ana.sync, checkOwner: { checks += 1 }, place: { _ in place })
        // Whoever scans learns from the code which side it is on.
        let guest = AddingDevice(letsIn: theOneWithBoardsShows, sync: ben.sync, checkOwner: { checks += 10 }, place: { _ in place })
        if !theOneWithBoardsShows { #expect(!guest.letsIn) }
        let (shower, scanner) = theOneWithBoardsShows ? (host, guest) : (guest, host)
        shower.show()
        let code = try await until { if case .showing(let code) = shower.step { code } else { nil } }
        scanner.answer(code)
        let shown = try await until { if case .comparing(let emoji, _?) = host.step { emoji } else { nil } }
        #expect(guest.step == .comparing(emoji: shown, asking: nil))
        #expect(ben.sync.status == .off, "nothing is shared before the person agrees")
        host.letIn()
        _ = try await until { guest.step == .done(name: nil) ? true : nil }
        #expect(host.step == .done(name: Device.name) && checks == 1)
        for _ in 0..<2 { await ana.sync.syncOnce(); await ben.sync.syncOnce() }
        #expect(ben.names == ["Kitchen"])
    }

    @Test func closingTheScreenTurnsTheOtherDeviceAway() async throws {
        let ana = DeviceSyncTests.Phone(place), ben = DeviceSyncTests.Phone(place), place = place
        let host = AddingDevice(letsIn: true, sync: ana.sync, checkOwner: {}, place: { _ in place })
        let guest = AddingDevice(letsIn: false, sync: ben.sync, checkOwner: {}, place: { _ in place })
        host.show()
        guest.answer(try await until { if case .showing(let code) = host.step { code } else { nil } })
        _ = try await until { if case .comparing(_, _?) = host.step { true } else { nil } }
        host.stop()
        #expect(try await until { if case .failed(let text) = guest.step { text } else { nil } } == "The other device said no.")
        #expect(ana.sync.members.count == 1 && ben.sync.status == .off)
    }

    @Test func withoutTheOwnerNoCodeIsShown() async throws {
        let ana = DeviceSyncTests.Phone(place)
        let host = AddingDevice(letsIn: true, sync: ana.sync, checkOwner: { throw CancellationError() }, place: { [place] _ in place })
        host.show()
        _ = try await until { if case .failed = host.step { true } else { nil } }
        #expect(ana.sync.status == .off)
    }

    private func until<Value>(_ ready: () -> Value?) async throws -> Value {
        for _ in 0..<400 {
            if let value = ready() { return value }
            try await Task.sleep(for: .milliseconds(10))
        }
        return try #require(ready())
    }

    /// What a camera sees, read the way cameras do.
    @Test(arguments: ColorScheme.allCases) func theCodeScans(scheme: ColorScheme) throws {
        for address in [address, try #require(MailboxPlace.address(from: "https://a-rather-long-name.mailbox.example.com:8443/scope/mailbox"))] {
            let (_, code) = Meeting.showing(.hasBoards, address: address, at: place)
            for width in [160.0, 300, 600] {
                let view = QRCodeView(code: try #require(QRCode(code.url.absoluteString))).frame(width: width)
                    .padding(20).background(scheme == .dark ? .black : .white).environment(\.colorScheme, scheme)
                let renderer = ImageRenderer(content: view)
                renderer.scale = 2
                let image = CIImage(cgImage: try #require(renderer.cgImage))
                let reader = try #require(CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]))
                let found = reader.features(in: image).compactMap { ($0 as? CIQRCodeFeature)?.messageString }
                #expect(found.first.flatMap(MeetingCode.init(text:)) == code, "\(scheme) \(width)")
            }
        }
    }

    /// Worked out by a script that shares no code with the app.
    @Test func theSharedExampleComesOutTheSame() throws {
        struct Side: Decodable { let privateKey: Data, key: Data, nonce: Data }
        struct Example: Decodable {
            let code: String, secret: Data, a: Side, b: Side, meeting: String, noteKey: Data, commit: Data, fromA: Data, fromB: Data
            let emoji: [String]
        }
        let file = try #require(Bundle(for: TestSecrets.self).url(forResource: "example", withExtension: "json", subdirectory: "locked-sync/meeting"))
        let example = try JSONDecoder().decode(Example.self, from: Data(contentsOf: file))
        let code = try #require(MeetingCode(text: example.code))
        #expect(code.secret == example.secret && code.key.compressedRepresentation == example.a.key && code.role == .hasBoards)
        #expect(code.url.absoluteString == example.code)
        let place = Meeting.place(for: example.secret)
        #expect(place.id == example.meeting && place.key == SymmetricKey(data: example.noteKey))
        #expect(Meeting.promise(example.b.key, example.b.nonce) == example.commit)
        for (mine, theirs, isShowing) in [(example.a, example.b, true), (example.b, example.a, false)] {
            let made = try Meeting.agree(
                P256.KeyAgreement.PrivateKey(rawRepresentation: mine.privateKey),
                with: P256.KeyAgreement.PublicKey(compressedRepresentation: theirs.key),
                isShowing: isShowing, shownNonce: example.a.nonce, scannedNonce: example.b.nonce
            )
            #expect(made.shower == SymmetricKey(data: example.fromA) && made.scanner == SymmetricKey(data: example.fromB))
            #expect(made.emoji == example.emoji)
        }
    }

    @Test func codesThatAreNotOursAreIgnored() {
        for text in ["", "https://example.com", "scope://add-device", "scope://add-device?r=share&s=AA&k=AA&m=https://a.example"] {
            #expect(MeetingCode(text: text) == nil)
        }
        #expect(Set(Meeting.pictures).count == 64)
    }

    @Test func mailboxAddresses() {
        #expect(MailboxPlace.address(from: " mail.example.com/box/ ")?.absoluteString == "https://mail.example.com/box")
        #expect(MailboxPlace.address(from: "http://localhost:4330") != nil)
        for text in ["", "http://mail.example.com", "ftp://a.example", "https://a.example/?x=1", "https://me:you@a.example"] {
            #expect(MailboxPlace.address(from: text) == nil)
        }
    }
}

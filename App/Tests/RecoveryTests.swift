import CryptoKit
import Foundation
import Testing
@testable import Scope

@MainActor
struct RecoveryTests {
    typealias Phone = DeviceSyncTests.Phone
    let server = TestMailboxes()

    private func turns(_ phones: Phone..., rounds: Int = 3) async {
        for _ in 0..<rounds { for phone in phones { await phone.sync.syncOnce() } }
    }

    private func pair(_ host: Phone, _ guest: Phone) async throws {
        try await host.sync.prepareToAdd()
        let device = DeviceKeys()
        try guest.sync.join(try await host.sync.add(device.card), as: device)
    }

    // MARK: The code

    @Test func codesCanBeReadHoweverTheyAreTyped() throws {
        for _ in 0..<50 {
            let code = RecoveryCode()
            let text = code.text
            #expect(text.wholeMatch(of: /([0-9A-HJKMNP-TV-Z]{4}-){6}[0-9A-HJKMNP-TV-Z]{4}/) != nil)
            let sloppy = text.lowercased().replacing("0", with: "o").replacing("1", with: "l")
            for typed in [text, sloppy, text.replacing("-", with: ""), text.replacing("-", with: " "), "Scope recovery code\n\(text)\nMailbox: https://a.example\n"] {
                #expect(RecoveryCode(text: typed) == code)
            }
        }
        let text = RecoveryCode().text
        for wrong in ["", "code", String(text.dropLast()), text + "0", (text.first == "0" ? "1" : "0") + text.dropFirst()] {
            #expect(RecoveryCode(text: wrong)?.text != text)
        }
    }

    /// "Code" and the first six parts of this one pass the check too, as for one code in 4096.
    @Test func theWordBeforeACodeIsNotPartOfIt() {
        let text = "GRF3-1VB3-FCWS-ZQYA-93T2-053S-4EZ6"
        for typed in [text, "Scope recovery code\n\(text)\n", "code \(text)", "Code: \(text.replacing("-", with: " "))", "code \(text.replacing("-", with: "–"))"] {
            #expect(RecoveryCode(text: typed)?.text == text)
        }
    }

    /// Worked out by a script that shares no code with the app.
    @Test func theSharedExampleComesOutTheSame() throws {
        struct Example: Decodable { let code: String, secret: Data, sign: Data, seal: Data, device: String, mailbox: String, packet: Data, opened: DeviceSync.Invitation }
        final class Here {}
        let file = try #require(Bundle(for: Here.self).url(forResource: "example", withExtension: "json", subdirectory: "locked-sync/recovery"))
        let example = try JSONDecoder().decode(Example.self, from: Data(contentsOf: file))
        let code = try #require(RecoveryCode(text: example.code))
        #expect(code.secret == example.secret && code.text == example.code)
        #expect(code.device.secret == example.sign + example.seal && code.device.id == example.device)
        #expect(code.place(at: MailboxPlace.standard).id == example.mailbox)
        #expect(code.open(example.packet) == example.opened)
        #expect(RecoveryCode().open(example.packet) == nil)
    }

    // MARK: Getting back

    @Test func aCodeBringsEverythingBackOnce() async throws {
        let ana = Phone(server), ben = Phone(server), cat = Phone(server), code = RecoveryCode()
        _ = try ana.start("Kitchen")
        try ana.add("Paint", to: "Kitchen")
        try await ana.sync.use(code)
        #expect(ana.sync.hasRecoveryCode && ana.sync.members.count == 1 && ana.sync.status == .upToDate)
        #expect(try #require(ana.sync.recoveryCodeDate).timeIntervalSinceNow > -60)

        // What came later is there, too.
        _ = try ana.start("Attic")
        try ana.add("Insulate", to: "Attic")
        try ana.add("Tiles", to: "Kitchen")
        await turns(ana, rounds: 2)

        try await ben.sync.restore(with: code)
        #expect(ben.names == ["Attic", "Kitchen"] && ben.titles("Kitchen") == ["Paint", "Tiles"] && ben.titles("Attic") == ["Insulate"])
        #expect(ben.sync.status == .upToDate && !ben.sync.hasRecoveryCode)
        await turns(ben)
        await #expect(throws: DeviceSync.Problem.usedCode) { try await cat.sync.restore(with: code) }
        #expect(cat.names.isEmpty && cat.sync.status == .off)

        // The old phone turned up again. It is still one of the person's devices.
        await turns(ana, ben)
        try ana.add("Lamp", to: "Attic")
        await turns(ana, ben)
        #expect(ben.titles("Attic") == ["Insulate", "Lamp"] && ben.sync.members.count == 2 && ana.sync.members.count == 2)

        let next = RecoveryCode()
        try await ben.sync.use(next)
        try await cat.sync.restore(with: next)
        #expect(cat.names == ["Attic", "Kitchen"] && cat.titles("Attic") == ["Insulate", "Lamp"])
    }

    @Test func aNewCodeReplacesTheOldOne() async throws {
        let ana = Phone(server), ben = Phone(server), old = RecoveryCode(), new = RecoveryCode()
        _ = try ana.start("Kitchen")
        try await ana.sync.use(old)
        try await ana.sync.use(new)
        await turns(ana)
        await #expect(throws: DeviceSync.Problem.usedCode) { try await ben.sync.restore(with: old) }
        await #expect(throws: DeviceSync.Problem.unknownCode) { try await ben.sync.restore(with: RecoveryCode()) }
        try await ben.sync.restore(with: new)
        #expect(ben.names == ["Kitchen"])
    }

    @Test func theCodeWorksAfterDevicesCameAndWent() async throws {
        let ana = Phone(server), ben = Phone(server), cat = Phone(server), code = RecoveryCode()
        _ = try ana.start("Kitchen")
        try await ana.sync.use(code)
        try await pair(ana, ben)
        await turns(ana, ben)
        #expect(ben.sync.hasRecoveryCode && ben.sync.members.count == 2 && !ben.sync.canJoin)
        try await ben.sync.remove(try #require(ben.sync.members.first { !$0.isThisDevice }).id)
        try ben.add("After Ana", to: "Kitchen")
        await turns(ben, ana)
        #expect(ana.sync.status == .removed && !ana.sync.hasRecoveryCode)
        try await cat.sync.restore(with: code)
        #expect(cat.titles("Kitchen") == ["After Ana"])
    }

    @Test func theCodeWorksAfterAMailboxLostEverything() async throws {
        let ana = Phone(server), ben = Phone(server), code = RecoveryCode()
        _ = try ana.start("Kitchen")
        try ana.add("Paint", to: "Kitchen")
        try await ana.sync.use(code)
        await server.loseEverything()
        ana.reopen()
        await turns(ana)
        try await ben.sync.restore(with: code)
        #expect(ben.titles("Kitchen") == ["Paint"])
    }

    @Test func stoppingOnTheOnlyDeviceEndsTheCode() async throws {
        let ana = Phone(server), ben = Phone(server), code = RecoveryCode()
        _ = try ana.start("Kitchen")
        try await ana.sync.use(code)
        try await ana.sync.leave()
        #expect(ana.sync.status == .off && !ana.sync.hasRecoveryCode && ana.names == ["Kitchen"])
        await #expect(throws: DeviceSync.Problem.usedCode) { try await ben.sync.restore(with: code) }
    }

    @Test func mailboxesLearnNothingFromIt() async throws {
        let ana = Phone(server), code = RecoveryCode()
        _ = try ana.start("Kitchen")
        try await ana.sync.use(code)
        let all = await server.everything.reduce(Data(), +)
        for secret in ["Kitchen", MailboxPlace.standard.absoluteString, "welcome"] { #expect(all.firstRange(of: Data(secret.utf8)) == nil) }
        #expect(all.firstRange(of: code.secret) == nil)
    }

    /// The connection goes away after any number of requests. Whatever was done by then,
    /// this device or the next try gets everything, and nobody is shut out by mistake.
    @Test(arguments: Array(1...45))
    func restoringCanBeCutShort(after requests: Int) async throws {
        let ana = Phone(server), ben = Phone(server), code = RecoveryCode()
        _ = try ana.start("Kitchen")
        try ana.add("Paint", to: "Kitchen")
        try await ana.sync.use(code)
        await server.answerOnly(requests)
        let worked = (try? await ben.sync.restore(with: code)) != nil
        await server.answerOnly(.max)
        if !worked {
            #expect(ben.sync.status == .off && ben.names.isEmpty)
            try await ben.sync.restore(with: code)
        }
        await turns(ben, ana)
        try ben.add("Again", to: "Kitchen")
        await turns(ben, ana)
        #expect(ana.titles("Kitchen") == ["Again", "Paint"] && ben.titles("Kitchen") == ["Again", "Paint"])
        #expect(ana.sync.status == .upToDate && ben.sync.status == .upToDate)
    }

    @Test func aBoardCanBeReadWithoutScope() throws {
        let ana = Phone(server)
        let board = try ana.start("Kitchen")
        let epic = try board.createTicket(CreateTicket(title: "Walls", type: .epic, status: .todo, priority: .high))
        _ = try board.createTicket(CreateTicket(title: "Paint", type: .story, status: .done, priority: .low, description: "Two coats.", parentId: epic.id))
        #expect(board.document == """
        # Kitchen (KITCH)

        ## Todo

        ### KITCH-1: Walls

        *epic, high priority*

        ## Done

        ### KITCH-2: Paint

        *story, low priority, in KITCH-1*

        Two coats.


        """)
    }
}

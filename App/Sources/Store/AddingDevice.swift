import Foundation

/// Letting a device in, or being let in, one step at a time. One device shows a code
/// and the other scans it, whichever way round suits them.
@Observable
@MainActor
final class AddingDevice {
    enum Step: Equatable {
        case preparing
        case showing(MeetingCode)
        /// The code was scanned. Both devices are agreeing on keys.
        case meeting
        /// Both show these. `asking` is who wants in, once this device is the one to decide.
        case comparing(emoji: [String], asking: String?)
        case finishing
        case done(name: String?)
        case failed(String)
    }

    private(set) var step = Step.preparing
    /// Whether this device has the boards, and so lets the other one in.
    private(set) var letsIn: Bool

    @ObservationIgnored private let sync: DeviceSync
    @ObservationIgnored private let checkOwner: @MainActor () async throws -> Void
    @ObservationIgnored private let place: @Sendable (URL) -> MeetingPlace
    @ObservationIgnored private var meeting: Meeting?
    @ObservationIgnored private var asking: (name: String, card: DeviceKeys.Card)?
    @ObservationIgnored private var work: Task<Void, Never>?
    @ObservationIgnored private var ownerIsHere = false

    init(
        letsIn: Bool, sync: DeviceSync, checkOwner: @escaping @MainActor () async throws -> Void = Owner.check,
        place: @escaping @Sendable (URL) -> MeetingPlace = { WebMeetingPlace(address: $0) }
    ) {
        (self.letsIn, self.sync, self.checkOwner, self.place) = (letsIn, sync, checkOwner, place)
    }

    /// Shows a new code. An older one stops working.
    func show() {
        run { [self] in
            step = .preparing
            try await prepare()
            let address = sync.mailboxAddress ?? MailboxPlace.standard
            let (meeting, code) = Meeting.showing(letsIn ? .hasBoards : .wantsIn, address: address, at: place(address))
            step = .showing(code)
            try await meet(meeting)
        }
    }

    /// Answers a code another device shows, which also says who has the boards.
    func answer(_ code: MeetingCode) {
        run { [self] in
            letsIn = code.role == .wantsIn
            step = .preparing
            try await prepare()
            step = .meeting
            try await meet(Meeting.scanned(code, at: place(code.address)))
        }
    }

    /// The person saw the same emoji on both devices.
    func letIn() {
        guard let meeting, let asking else { return }
        run { [self] in
            step = .finishing
            try await meeting.checkForOthers()
            let invitation = try await sync.add(asking.card)
            do {
                try await meeting.letIn(invitation)
            } catch {
                // It never got its invitation, so it isn't one of the person's devices.
                try? await sync.remove(asking.card.id)
                throw error
            }
            step = .done(name: asking.name)
        }
    }

    /// Stops whatever is going on, and tells the other device if it waits for an answer.
    func stop() {
        work?.cancel()
        if case .comparing = step, let meeting, asking != nil { Task { try? await meeting.decline() } }
        (meeting, asking) = (nil, nil)
    }

    private func prepare() async throws {
        if letsIn {
            if !ownerIsHere { try await checkOwner() }
            ownerIsHere = true
            try await sync.prepareToAdd()
        } else if !sync.canJoin {
            throw DeviceSync.Problem.hasOtherDevices
        }
    }

    private func meet(_ meeting: Meeting) async throws {
        self.meeting = meeting
        try await meeting.meet()
        step = .comparing(emoji: meeting.emoji, asking: nil)
        if letsIn {
            let guest = try await meeting.guest()
            asking = guest
            step = .comparing(emoji: meeting.emoji, asking: guest.name)
        } else {
            let device = DeviceKeys()
            let invitation = try await meeting.askToJoin(as: device, name: Device.name)
            step = .finishing
            try sync.join(invitation, as: device)
            step = .done(name: nil)
        }
    }

    private func run(_ steps: @escaping @MainActor () async throws -> Void) {
        work?.cancel()
        work = Task {
            do {
                try await steps()
            } catch {
                if Task.isCancelled { return }
                step = .failed(Self.explain(error))
            }
        }
    }

    private static func explain(_ error: Error) -> String {
        switch error {
        case let error as URLError where error.code == .notConnectedToInternet:
            "This device isn't connected to the internet. Connect it and try again."
        case is URLError: "Scope can't reach the mailbox your devices use. Check the connection and try again."
        default: error.localizedDescription
        }
    }
}

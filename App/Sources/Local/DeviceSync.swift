import Foundation

/// The boards `DeviceSync` keeps the same on every device. `AppStore` has them.
@MainActor
protocol BoardKeeper: AnyObject {
    var boardsToSync: [LocalBoard] { get }
    /// The board on screen, whose changes should show up at once.
    var openBoardId: String? { get }
    func boardArrived(_ board: LocalBoard)
    func boardWasDeleted(_ id: String)
    func boardsChanged()
}

/// Carries locked changes between the person's devices, through each board's mailbox.
/// Nothing here can stop the app from working by itself: a mailbox that is away only
/// means the others hear later.
@Observable
@MainActor
final class DeviceSync {
    enum Status: Equatable {
        /// Boards are only on this device.
        case off
        case syncing, upToDate, offline
        /// Another device shut this one out. The boards stay as they were.
        case removed
        case problem(String)
    }

    struct Member: Identifiable, Equatable { let id: String, name: String, isThisDevice: Bool }

    /// What a new device needs from the one letting it in.
    struct Invitation: Codable, Equatable { let welcome: LockedBoard.Welcome, mailbox: MailboxPlace }

    enum Problem: LocalizedError {
        case hasOtherDevices, notSyncing, unreadable

        var errorDescription: String? {
            switch self {
            case .hasOtherDevices: "This device already shares its boards with others. Stop syncing on it first, in Settings."
            case .notSyncing: "This device doesn't share its boards."
            case .unreadable: "Scope couldn't open what it needs to sync one of your boards. Close Scope and open it again."
            }
        }
    }

    private(set) var status = Status.off
    private(set) var members: [Member] = []

    @ObservationIgnored weak var keeper: BoardKeeper?
    @ObservationIgnored private var group: DeviceGroup?
    @ObservationIgnored private var boards: [String: BoardSync] = [:]
    @ObservationIgnored private var unreadable: Set<String> = []
    @ObservationIgnored private var mailboxes: [MailboxPlace: Mailbox] = [:]
    @ObservationIgnored private var loop: Task<Void, Never>?
    @ObservationIgnored private var isBusy = false
    @ObservationIgnored private var isWoken = false
    @ObservationIgnored private var sleeper: CheckedContinuation<Void, Never>?

    private let folder: URL
    private let localBoards: LocalBoards
    private let secrets: DeviceKeyStoring
    private let connect: @Sendable (MailboxPlace, DeviceKeys) -> Mailbox

    init(
        localBoards: LocalBoards = LocalBoards(), folder: URL = URL.applicationSupportDirectory.appending(path: "Devices"),
        secrets: DeviceKeyStoring = KeychainDeviceKeys(),
        connect: @escaping @Sendable (MailboxPlace, DeviceKeys) -> Mailbox = { WebMailbox($0, as: $1) }
    ) {
        (self.localBoards, self.folder, self.secrets, self.connect) = (localBoards, folder, secrets, connect)
    }

    var isOn: Bool { status != .off && status != .removed }

    /// Opens what was set up before.
    func open() {
        do {
            group = try DeviceGroup(openingIn: folder, secrets: secrets)
            guard let group else { return }
            for board in keeper?.boardsToSync ?? [] {
                do {
                    boards[board.id] = try BoardSync(opening: board, as: group.device, in: localBoards.folder(of: board.id))
                } catch {
                    // Joining it again would start its packet numbers over, and the others
                    // would take this for a second device with the same keys.
                    unreadable.insert(board.id)
                }
            }
            status = .syncing
            listMembers()
        } catch {
            status = .problem(error.localizedDescription)
        }
    }

    // MARK: Devices

    /// Makes this device the first of a group, if it isn't in one, and checks that the
    /// others will be able to reach its mailbox.
    func prepareToAdd(address: URL = MailboxPlace.standard) async throws {
        if group == nil || status == .removed {
            try reset()
            group = try DeviceGroup(startingIn: folder, address: address, secrets: secrets)
            listMembers()
        }
        try await exchange(group!)
        status = .syncing
        wake()
    }

    /// Lets a device in to every board. The invitation can only be opened by that device.
    func add(_ card: DeviceKeys.Card) async throws -> Invitation {
        guard let group else { throw Problem.notSyncing }
        let welcome = try group.store.change { try $0.add(card) }
        listMembers()
        // The new device has to find its way in as soon as it has the invitation.
        try await exchange(group)
        wake()
        return Invitation(welcome: welcome, mailbox: group.store.mailbox)
    }

    var canJoin: Bool { group == nil || status == .removed || group!.locked.members.count <= 1 }

    /// Joins the devices that let `device` in. Boards that are here already come along.
    func join(_ invitation: Invitation, as device: DeviceKeys) throws {
        guard canJoin else { throw Problem.hasOtherDevices }
        try reset()
        group = try DeviceGroup(joining: invitation.welcome, as: device, mailbox: invitation.mailbox, in: folder, secrets: secrets)
        status = .syncing
        listMembers()
        wake()
    }

    /// Shuts a device out of every board. It keeps what it has but gets nothing new.
    func remove(_ member: Member.ID) async throws {
        guard let group else { throw Problem.notSyncing }
        // Whoever it let in just now stays, if that can be found out.
        try? await exchange(group)
        guard group === self.group else { throw Problem.notSyncing }
        try group.store.change { try $0.remove(member) }
        try settle()
        listMembers()
        wake()
    }

    /// Goes back to keeping boards only here. The other devices are told if they can be.
    func leave() async throws {
        if let group, status != .removed, group.locked.canSend, group.locked.members.count > 1 {
            try group.store.change { try $0.remove(group.device.id) }
            try? await exchange(group)
        }
        try reset()
        status = .off
        listMembers()
    }

    /// The boards stay. Only what ties them to other devices goes.
    private func reset() throws {
        (group, boards, mailboxes, unreadable) = (nil, [:], [:], [])
        try DeviceGroup.forget(in: folder, secrets: secrets)
        for board in keeper?.boardsToSync ?? [] {
            let locked = BoardSync.lockedFolder(in: localBoards.folder(of: board.id))
            if FileManager.default.fileExists(atPath: locked.path) { try FileManager.default.removeItem(at: locked) }
        }
    }

    private func listMembers() {
        guard let group else { members = []; return }
        // After being removed, the others are no longer this device's to change.
        members = group.locked.members.filter { status != .removed || $0 == group.device.id }.map {
            Member(id: $0, name: $0 == group.device.id ? Device.name : group.locked.names[$0] ?? "New device", isThisDevice: $0 == group.device.id)
        }.sorted { ($0.isThisDevice ? 0 : 1, $0.name, $0.id) < ($1.isThisDevice ? 0 : 1, $1.name, $1.id) }
    }

    // MARK: Boards

    /// Deletes a board on the other devices, and what its mailbox holds.
    func delete(_ board: String) throws {
        // Also a board whose packets can't be read here, or it would come back.
        guard let group, let mailbox = boards[board]?.store.mailbox ?? group.shares[board]?.first?.mailbox else { return }
        try group.deleteEverywhere(board)
        group.leftovers.append(mailbox)
        boards[board] = nil
        unreadable.remove(board)
        wake()
    }

    /// Where this device meets others, and where new boards leave their changes.
    var mailboxAddress: URL? { group?.store.mailbox.address }

    func renameThisDevice(_ name: String) {
        Device.name = name
        listMembers()
        wake()
    }

    func mailboxAddress(of board: String) -> URL? { isOn ? boards[board]?.store.mailbox.address : nil }

    /// Uses another mailbox for a board from now on. Every device still has the whole
    /// board, so the new one is filled again.
    func move(_ board: String, to address: URL) throws {
        guard let group, boards[board] != nil else { throw Problem.notSyncing }
        try group.move(board, to: .new(at: address))
        try settle()
        wake()
    }

    // MARK: Keeping up

    /// Runs while the app is on screen.
    func start() {
        guard loop == nil else { return }
        loop = Task { [weak self] in
            var pause = 5.0
            while !Task.isCancelled, let self {
                let went = group == nil || status == .removed ? true : await syncOnce()
                pause = went ? 5 : min(pause * 2, 60)
                await rest(upTo: went ? 60 : pause, listening: went)
            }
        }
    }

    /// Sends what was changed last, for as long as the system allows in the background.
    func pause() {
        #if os(macOS)
        // An app without open windows goes on running on a Mac.
        #else
        guard loop != nil else { return }
        stop()
        guard isOn else { return }
        ProcessInfo.processInfo.performExpiringActivity(withReason: "Send changes to your other devices") { hasExpired in
            guard !hasExpired else { return }
            let sent = DispatchSemaphore(value: 0)
            Task { @MainActor in
                await self.syncOnce()
                sent.signal()
            }
            _ = sent.wait(timeout: .now() + 20)
        }
        #endif
    }

    func stop() {
        loop?.cancel()
        loop = nil
    }

    /// Something changed here, so there is something to send.
    func wake() {
        isWoken = true
        sleeper?.resume()
        sleeper = nil
    }

    /// Fetches and sends everything once. Returns whether all of it worked.
    @discardableResult
    func syncOnce() async -> Bool {
        guard let group, !isBusy else { return false }
        isBusy = true
        defer { isBusy = false }
        isWoken = false
        if status == .offline || status != .upToDate { status = .syncing }
        do {
            try await exchange(group)
            try settle()
        } catch {
            show(error)
            if error as? MailboxError == .removed { return false }
        }
        guard group === self.group else { return false }

        // Each board by itself, so that one mailbox being down doesn't hold up the rest.
        var problems: [Error] = []
        let exchanges = boards.values.map { sync in
            Task { () -> Error? in
                do { try await exchange(sync); return nil } catch { return error }
            }
        }
        for exchange in exchanges { if let problem = await exchange.value { problems.append(problem) } }
        guard group === self.group else { return false }
        do {
            // Sharing a board or letting someone in is news for the group's mailbox.
            try settle()
            try await exchange(group)
            // Only now that the others can know why it's gone.
            for place in group.leftovers {
                do { try await connect(place, group.device).delete() } catch let error as MailboxError {
                    guard [.noMailbox, .deleted, .removed].contains(error) else { throw error }
                }
                group.leftovers.removeAll { $0 == place }
            }
        } catch { problems.append(error) }
        listMembers()
        keeper?.boardsChanged()
        if !unreadable.isEmpty { problems.append(Problem.unreadable) }
        if let first = problems.first(where: { !Self.isOffline($0) }) ?? problems.first {
            show(first)
            return false
        }
        status = .upToDate
        return true
    }

    private static func isOffline(_ error: Error) -> Bool { error is URLError || error is CancellationError }

    private func show(_ error: Error) {
        switch error {
        case MailboxError.removed:
            status = .removed
            listMembers()
        case _ where Self.isOffline(error): status = .offline
        default: status = .problem(error.localizedDescription)
        }
    }

    /// Makes boards and devices match: every board is shared with every device, and with
    /// no device that was removed.
    private func settle() throws {
        guard let group, let keeper, group.locked.canSend else { return }
        try group.sayName()
        let (me, gone) = (group.device.id, group.goneBoards)
        for board in keeper.boardsToSync where gone.contains(board.id) {
            boards[board.id] = nil
            keeper.boardWasDeleted(board.id)
        }
        var shares = group.shares
        var problem: Error?
        for board in keeper.boardsToSync where shares[board.id] == nil && board.canBeShared && !unreadable.contains(board.id) {
            do {
                let sync = try boards[board.id] ?? BoardSync(
                    sharing: board, as: group.device, mailbox: .new(at: group.store.mailbox.address), in: localBoards.folder(of: board.id)
                )
                boards[board.id] = sync
                try group.share(sync, with: me, sync.locked.welcome)
            } catch { problem = error }
        }
        shares = group.shares
        for (id, ways) in shares where !unreadable.contains(id) {
            // One board that can't be opened doesn't stop the others.
            do { try settle(id, ways, group, keeper) } catch { problem = error }
        }
        if let problem { throw problem }
    }

    private func settle(_ id: String, _ ways: [DeviceGroup.Share], _ group: DeviceGroup, _ keeper: BoardKeeper) throws {
        if boards[id]?.locked.id != ways[0].welcome.board {
            guard let way = ways.last(where: { $0.to == group.device.id }) else { return }
            let here = keeper.boardsToSync.first { $0.id == id }
            let sync = try BoardSync(joining: way.welcome, as: group.device, mailbox: way.mailbox, in: localBoards.folder(of: id), board: here)
            boards[id] = sync
            if here == nil { keeper.boardArrived(sync.board) }
        }
        guard let sync = boards[id] else { return }
        if sync.store.mailbox != ways[0].mailbox { try sync.store.startMailboxOver(at: ways[0].mailbox) }
    }

    /// Lets every device of the group into a board, and nobody who was removed. Only right
    /// after fetching: removing a device says how many of its packets count, so one that
    /// isn't here yet would be lost, and with it whoever that packet let in.
    private func matchDevices(_ sync: BoardSync) throws {
        guard let group, sync.locked.canSend, let ways = group.shares[sync.board.id], ways[0].welcome.board == sync.locked.id else { return }
        for member in group.locked.members where !ways.contains(where: { $0.to == member }) {
            guard let card = group.locked.card(of: member), !sync.locked.removed.contains(member) else { continue }
            try group.share(sync, with: member, try sync.add(card))
        }
        for member in sync.locked.members where group.locked.removed.contains(member) { try sync.remove(member) }
    }

    // MARK: One mailbox

    private func mailbox(_ store: LockedStore) -> Mailbox {
        if let known = mailboxes[store.mailbox] { return known }
        let made = connect(store.mailbox, store.locked.device)
        mailboxes[store.mailbox] = made
        return made
    }

    private func exchange(_ group: DeviceGroup) async throws {
        try await exchange(group.store, take: { try group.store.receive($0) }, prepare: { try group.send() })
    }

    private func exchange(_ sync: BoardSync) async throws {
        try await exchange(sync.store, take: {
            try sync.receive($0)
            self.keeper?.boardsChanged()
        }, prepare: {
            try self.matchDevices(sync)
            try sync.packetsToSend()
        })
    }

    private func exchange(
        _ store: LockedStore, take: ([Data]) throws -> Void, prepare: () throws -> Void
    ) async throws {
        let place = store.mailbox
        let mailbox = mailbox(store)
        do {
            var more = true
            while more {
                let page = try await mailbox.packets(after: store.progress.next, wait: false)
                guard store.mailbox == place else { return }
                if store.progress.made != page.made {
                    // It was lost and another device made it again, so what is known about it is wrong.
                    let isNews = store.progress.made != nil
                    try store.startMailboxOver(made: page.made)
                    if isNews { continue }
                }
                if !page.packets.isEmpty { try take(page.packets) }
                store.mailboxHas(page.packets, upTo: page.next)
                more = page.more
            }
        } catch MailboxError.noMailbox {
            // New, or it lost everything. Whoever comes first makes it and sends all there is.
            guard store.locked.canSend else { throw MailboxError.notADevice }
            try store.startMailboxOver()
            let allowed = Self.keys(store.locked.members, store.locked)
            do {
                try store.startMailboxOver(made: try await mailbox.create(for: allowed))
                store.mailboxKnows(.init(allowed: allowed))
            } catch MailboxError.exists {
                // Another device was quicker.
            }
        }
        guard store.mailbox == place else { return }
        try prepare()
        if store.locked.canSend {
            let known = store.progress.devices
            let allowed = Self.keys(store.locked.members, store.locked).subtracting(known.allowed)
            let shutOut = Self.keys(store.locked.removed, store.locked).subtracting(known.shutOut)
            if !allowed.isEmpty || !shutOut.isEmpty {
                try await mailbox.setDevices(add: allowed, remove: shutOut)
                store.mailboxKnows(.init(allowed: known.allowed.union(allowed), shutOut: known.shutOut.union(shutOut)))
            }
        }
        let packets = store.toUpload
        if !packets.isEmpty, store.mailbox == place {
            try await mailbox.add(packets)
            if store.mailbox == place { store.mailboxHas(packets) }
        }
    }

    private static func keys(_ devices: [String], _ locked: LockedBoard) -> Set<Data> {
        Set(devices.compactMap { locked.card(of: $0)?.sign })
    }

    // MARK: Waiting

    /// Until something changes here, news arrives, or it has been long enough.
    private func rest(upTo seconds: Double, listening: Bool) async {
        let stores = listening && isOn ? [group?.store, keeper?.openBoardId.flatMap { boards[$0]?.store }].compactMap(\.self) : []
        let waits = stores.map { (mailbox($0), $0.progress) }
        await withTaskGroup(of: Void.self) { tasks in
            tasks.addTask { try? await Task.sleep(for: .seconds(seconds)) }
            tasks.addTask { await self.untilWoken() }
            for (mailbox, known) in waits {
                tasks.addTask {
                    do {
                        while !Task.isCancelled {
                            let page = try await mailbox.packets(after: known.next, wait: true)
                            if !page.packets.isEmpty || page.made != known.made { return }
                            // A mailbox with too many waiting answers at once.
                            try await Task.sleep(for: .seconds(2))
                        }
                    } catch MailboxError.removed, MailboxError.deleted, MailboxError.noMailbox {
                        // That is news too.
                        return
                    } catch {}
                    try? await Task.sleep(for: .seconds(seconds))
                }
            }
            await tasks.next()
            tasks.cancelAll()
        }
        // Several edits in a row go together.
        if isWoken { try? await Task.sleep(for: .milliseconds(300)) }
    }

    private func untilWoken() async {
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                if isWoken || Task.isCancelled { continuation.resume() } else { sleeper = continuation }
            }
        } onCancel: {
            Task { @MainActor in
                self.sleeper?.resume()
                self.sleeper = nil
            }
        }
    }
}

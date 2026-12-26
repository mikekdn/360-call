import CallCore
import SwiftUI

/// One room that is open on screen: its chat, who is in its call, and the call once joined.
@MainActor
final class RoomModel: ObservableObject {
    private(set) var saved: SavedRoom
    let app: AppModel
    let client: RoomClient
    var id: String { saved.id }
    var title: String { app.rooms.first { $0.id == id }?.title ?? saved.title }
    var like: String { app.rooms.first { $0.id == id }?.like ?? saved.like }

    @Published private(set) var log = ChatLog()
    @Published private(set) var typing: [String] = []
    @Published private(set) var seen: [String: Int] = [:]
    /// How many are in the room's call.
    @Published private(set) var live = 0
    @Published private(set) var call: CallModel?
    /// In the call but looking at the full-screen chat.
    @Published var showsChatOnly = true { didSet { if showsChatOnly { unread = 0; markSeen() } } }
    /// The chat's panel beside the call.
    @Published var chatOpen = false { didSet { if chatOpen { unread = 0; markSeen() } } }
    @Published private(set) var unread = 0
    @Published private(set) var status = ""

    // The message box.
    @Published var draft = "" { didSet { if draft != oldValue { tellTyping() } } }
    @Published private(set) var replyingTo: ChatMessage?
    @Published private(set) var editing: ChatMessage?
    /// Since when the like button has been held.
    @Published private(set) var likeHeldSince: Date?

    /// Messages whose time is shown because they were tapped.
    @Published private(set) var timesShown: Set<Int> = []
    /// The message whose menu is open.
    @Published var menuFor: ChatMessage?
    /// Where the chat should scroll to, and a message to make blink there.
    @Published var goTo: Int?
    @Published var blinking: Int?
    /// The chat is scrolled to its end.
    var atEnd = true { didSet { if atEnd, !oldValue { markSeen() } } }

    private var myMark: String?
    private var following: Task<Void, Never>?
    private var watching: Task<Void, Never>?
    private var statusFades: Task<Void, Never>?
    private var typingFades: Task<Void, Never>?
    private var ringEnds: Task<Void, Never>?
    private var ringCard: UUID?
    private var passwordCard: UUID?
    private var typingToldAt = Date.distantPast
    private var seenSent = 0
    private var loadingOlder = false
    private var inFront = true

    init(room: SavedRoom, app: AppModel) {
        saved = room
        self.app = app
        client = room.client
        start()
    }

    private func start() {
        following?.cancel()
        watching?.cancel()
        following = Task { await followChat() }
        watching = Task { await watchForCall() }
    }

    func close() {
        endCall()
        stopRinging()
        following?.cancel()
        watching?.cancel()
        following = nil
        watching = nil
    }

    /// The app came back on screen, or left it. A held request does not outlive the app's sleep.
    func isInFront(_ now: Bool) {
        let was = inFront
        inFront = now
        if now, !was {
            if call == nil { start() }
            markSeen()
        }
    }

    /// Says something in the pill above the buttons; it fades after a few seconds.
    func say(_ text: String) {
        status = text
        statusFades?.cancel()
        guard !text.isEmpty else { return }
        statusFades = Task {
            try? await Task.sleep(for: .seconds(6))
            if !Task.isCancelled { status = "" }
        }
    }

    // MARK: Following the chat

    func isMine(_ message: ChatMessage) -> Bool {
        message.kind != .info && (message.by.map { $0 == myMark } ?? (message.name == app.myName))
    }

    var rows: [ChatRow] {
        ChatRow.rows(log, myName: app.myName, seen: seen, timesShown: timesShown, isMine: isMine)
    }

    private func followChat() async {
        while !Task.isCancelled {
            do {
                if myMark == nil { myMark = try await client.whoAmI() }
                if log.loaded {
                    let news = try await client.followChat(after: log.lastId, rev: log.rev)
                    if Task.isCancelled { return }
                    let fresh = log.follow(news)
                    show(news)
                    fresh.forEach(arrived)
                    // One sound, however many came at once.
                    if inFront, fresh.contains(where: { !$0.isNote }) { Sounds.shared.ping() }
                } else {
                    let news = try await client.latestChat()
                    if Task.isCancelled { return }
                    log.load(news, readBefore: saved.lastRead, isMine: isMine)
                    show(news)
                    if let title = try? await client.peek(lastRead: 0, by: "").title { app.update(id) { $0.title = title } }
                }
                markSeen()
            } catch CallError.refused {
                return askPassword()
            } catch CallError.shutOut(let seconds) {
                say(CallError.shutOut(seconds: seconds).words(usual: ""))
                try? await Task.sleep(for: .seconds(seconds))
            } catch {
                if Task.isCancelled { return }
                try? await Task.sleep(for: .seconds(4))
            }
        }
    }

    private func askPassword() {
        guard following?.isCancelled == false else { return }
        // Asked once: the app coming back on screen must not wipe what was being typed.
        if let passwordCard, app.cards.card?.id == passwordCard { return }
        let card = Card(title: title, text: "That password is no longer right.", inputs: [.init(hint: "Room password", secret: true)], choices: [
            .init(label: "Join room", style: .main) { [self] typed in
                Keychain.write(typed[0], as: "room " + id)
                app.cards.close()
                let room = saved
                app.leaveScreen()
                app.enter(app.rooms.first { $0.id == room.id } ?? room)
            },
            .init(label: "Cancel") { [self] _ in app.cards.close(); app.leaveScreen() },
        ], canDismiss: false)
        passwordCard = card.id
        app.cards.show(card)
    }

    private func show(_ news: ChatNews) {
        seen = news.seen
        typing = news.typing.filter { $0 != app.myName }
        typingFades?.cancel()
        guard !typing.isEmpty else { return }
        typingFades = Task {
            try? await Task.sleep(for: .seconds(6))
            if !Task.isCancelled { typing = [] }
        }
    }

    private func arrived(_ message: ChatMessage) {
        let mine = isMine(message)
        if mine || atEnd { goTo = message.id }
        // Not for a call of a while ago, met on coming back to the app. (Clocks may differ a little.)
        if message.kind == .ring, !mine, Date().timeIntervalSince1970 * 1000 - message.time < 60_000 { ring(message) }
        if !chatIsOnScreen, message.kind != .info, !mine { unread += 1 }
        let joined = message.kind == .info && message.text.hasSuffix("joined the room") && message.name != app.myName
        let notify = app.rooms.first { $0.id == id }?.notify ?? true
        if !inFront, notify, !mine, message.kind != .info || joined {
            Notices.tell(room: saved, message.isNote ? message.text : "\(message.name): \(message.text)")
            Notices.told(id, upTo: message.time)
        }
    }

    /// The whole chat, or its panel beside the call.
    var chatIsOnScreen: Bool { call == nil || showsChatOnly || chatOpen }

    /// Tells the server how far this person has read, once the chat is really on screen.
    private func markSeen() {
        let last = log.lastId
        guard inFront, atEnd, chatIsOnScreen, last > seenSent, !app.myName.isEmpty else { return }
        seenSent = last
        app.update(id) { $0.lastRead = max($0.lastRead, last) }
        Task { try? await client.tellSeen(last, name: app.myName) }
    }

    /// Fetches the batch of messages before the oldest one here.
    func loadOlder() async {
        guard log.hasOlder, !loadingOlder, let first = log.firstId else { return }
        loadingOlder = true
        defer { loadingOlder = false }
        if let older = try? await client.olderChat(before: first) { log.addOlder(older) }
    }

    /// Goes to a message and makes it blink, loading back to it first if need be.
    func jump(to id: Int) {
        Task {
            if !chatIsOnScreen {
                chatOpen = true
                try? await Task.sleep(for: .milliseconds(400)) // until its panel is there to be scrolled
            }
            for _ in 0..<100 where log.message(id) == nil {
                guard log.hasOlder, let first = log.firstId, id < first else { break }
                await loadOlder()
            }
            guard log.message(id) != nil else { return say("That message is no longer kept.") }
            goTo = id
            blinking = id
            try? await Task.sleep(for: .seconds(1.2))
            if blinking == id { blinking = nil }
        }
    }

    // MARK: Writing

    private var name: String { app.myName.isEmpty ? "Someone" : app.myName }

    /// A grey line in the chat, such as a change of name.
    func note(_ text: String) { Task { try? await client.say(text, name: name, kind: .info) } }

    func send() {
        let text = String(draft.trimmingCharacters(in: .whitespacesAndNewlines).prefix(500))
        guard !text.isEmpty else { return }
        draft = ""
        let changing = editing, answering = replyingTo
        editing = nil
        replyingTo = nil
        Task {
            do {
                if let changing { try await client.edit(changing.id, text: text, name: name) } else {
                    try await client.say(text, name: name, reply: answering?.id)
                }
            } catch CallError.server(let status, let message) where status == 403 {
                say(message ?? "The message was refused.")
            } catch {
                // Give the words back so they are not lost.
                if draft.isEmpty { draft = text; editing = changing; replyingTo = answering }
                say(changing == nil ? "Message not sent: the server could not be reached." : "The message could not be changed.")
            }
        }
    }

    func reply(to message: ChatMessage?) {
        if editing != nil { draft = "" }
        editing = nil
        replyingTo = message
    }

    func edit(_ message: ChatMessage) {
        replyingTo = nil
        editing = message
        draft = message.text
    }

    private func tellTyping() {
        guard !draft.isEmpty, Date().timeIntervalSince(typingToldAt) > 3 else { return }
        typingToldAt = Date()
        Task { try? await client.tellTyping(name: name) }
    }

    // MARK: Likes and reactions

    /// Holding the like makes it grow; held on at its largest it shakes for a moment, and pops.
    func holdLike() {
        guard likeHeldSince == nil else { return }
        let since = Date()
        likeHeldSince = since
        Task {
            try? await Task.sleep(for: .seconds(Likes.growSeconds + Likes.shakeSeconds))
            if likeHeldSince == since { likeHeldSince = nil; Sounds.shared.pop() }
        }
    }

    func letGoOfLike(send: Bool) {
        guard let since = likeHeldSince else { return }
        likeHeldSince = nil
        guard send else { return }
        let size = Likes.size(heldFor: Date().timeIntervalSince(since))
        let answering = replyingTo?.id
        replyingTo = nil
        Task {
            do { try await client.say(like, name: name, size: size, reply: answering) } catch {
                say("Message not sent: the server could not be reached.")
            }
        }
    }

    func react(to message: ChatMessage, with emoji: String) {
        Task { try? await client.react(to: message.id, with: emoji, name: name) }
    }

    func delete(_ message: ChatMessage) { Task { try? await client.delete(message.id, name: name) } }

    func toggleTime(_ id: Int) { if timesShown.remove(id) == nil { timesShown.insert(id) } }

    // MARK: Files

    func sendFile(_ file: URL, called fileName: String, type: String, voice: Int? = nil) async {
        let size = (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? Int) ?? 0
        guard size <= RoomClient.largestFile else { return say("That file is too big (the limit is \(ChatWords.size(RoomClient.largestFile))).") }
        say(voice == nil ? "Sending \(fileName)…" : "Sending the voice message…")
        do {
            try await client.sendFile(file, called: fileName, type: type, from: name, voice: voice)
            say("")
        } catch CallError.server(let status, _) where status == 413 {
            say("That file is too big.")
        } catch {
            say(voice == nil ? "The file could not be sent." : "The voice message could not be sent.")
        }
    }

    private let fetched = NSCache<NSString, NSData>()

    func data(of file: ChatMessage.File) async throws -> Data {
        if let here = fetched.object(forKey: file.id as NSString) { return here as Data }
        let data = try await client.file(file.id)
        fetched.setObject(data as NSData, forKey: file.id as NSString, cost: data.count)
        return data
    }

    /// The file on this phone under its own name, to share or to play.
    func localCopy(of file: ChatMessage.File) async -> URL? {
        do {
            let data = try await data(of: file)
            let folder = FileManager.default.temporaryDirectory.appendingPathComponent(file.id)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            let place = folder.appendingPathComponent(file.name.replacingOccurrences(of: "/", with: "_"))
            try data.write(to: place, options: .atomic)
            return place
        } catch {
            say("Could not get that file.")
            return nil
        }
    }

    func forward(_ message: ChatMessage, to other: SavedRoom) {
        say("Forwarding to \(other.title)…")
        Task {
            do {
                if let file = message.file {
                    guard let place = await localCopy(of: file) else { return }
                    try await other.client.sendFile(place, called: file.name, type: file.type, from: name, voice: file.voice)
                } else {
                    try await other.client.say(message.text, name: name, size: message.size)
                }
                say("Forwarded to \(other.title).")
            } catch { say("It could not be forwarded there.") }
        }
    }

    // MARK: Pictures of people

    @Published private(set) var faces: [String: UIImage] = [:]
    private var facesAsked: Set<String> = []

    func wantFace(of mark: String?) {
        guard let mark, facesAsked.insert(mark).inserted else { return }
        Task {
            if let data = try? await client.picture(of: mark), let face = UIImage(data: data) { faces[mark] = face }
        }
    }

    var myFace: UIImage? { myMark.flatMap { faces[$0] } }
    func wantMyFace() { wantFace(of: myMark) }

    func setMyFace(_ picture: UIImage) {
        let side: CGFloat = 160
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let small = UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format).image { _ in
            let scale = side / min(picture.size.width, picture.size.height)
            let size = CGSize(width: picture.size.width * scale, height: picture.size.height * scale)
            picture.draw(in: CGRect(x: (side - size.width) / 2, y: (side - size.height) / 2, width: size.width, height: size.height))
        }
        guard let jpeg = small.jpegData(compressionQuality: 0.85) else { return say("That picture could not be used.") }
        Task {
            do {
                try await client.setPicture(jpeg)
                if let myMark { faces[myMark] = small }
                say("Your picture is set. Others see it beside your messages.")
            } catch { say("That picture could not be used.") }
        }
    }

    // MARK: The call

    private func watchForCall() async {
        while !Task.isCancelled {
            if call == nil, let people = try? await client.people() { live = people.live }
            try? await Task.sleep(for: .seconds(call == nil ? 4 : 15))
        }
    }

    func join(video: Bool) {
        guard call == nil else { return }
        stopRinging()
        guard !app.myName.isEmpty else { return app.askName() }
        let made = CallModel(room: self)
        call = made
        showsChatOnly = false
        chatOpen = false
        unread = 0
        say("Joining room \"\(title)\"…")
        made.join(video: video)
        // Written in the chat so that others can be told; the apps look for these exact closing words.
        note("\(app.myName) joined the room")
    }

    func endCall() {
        call?.end()
        call = nil
        live = 0
        showsChatOnly = true
        chatOpen = false
    }

    // MARK: Ringing

    func ringEveryone() {
        Task {
            do {
                try await client.say("\(name) is calling", name: name, kind: .ring)
                say("Ringing everyone in the room…")
            } catch { say("Message not sent: the server could not be reached.") }
        }
    }

    private func ring(_ message: ChatMessage) {
        guard call == nil, ringCard == nil else { return }
        let card = Card(title: "\(message.name) is calling", text: "Room \(title)", choices: [
            .init(label: "Answer with voice", style: .main) { [self] _ in stopRinging(); join(video: false) },
            .init(label: "Answer with video") { [self] _ in stopRinging(); join(video: true) },
            .init(label: "Decline", style: .danger) { [self] _ in stopRinging() },
        ], canDismiss: false)
        ringCard = card.id
        app.cards.show(card)
        Sounds.shared.startRinging()
        ringEnds = Task {
            try? await Task.sleep(for: .seconds(30))
            guard !Task.isCancelled else { return }
            stopRinging()
            say("Missed call from \(message.name).")
        }
    }

    private func stopRinging() {
        ringEnds?.cancel()
        Sounds.shared.stopRinging()
        if let ringCard { app.cards.close(ringCard) }
        ringCard = nil
    }
}

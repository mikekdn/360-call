import XCTest
@testable import CallCore

/// Talks to a real copy of the server (server/serve-viewer.js), run on this computer for the
/// purpose. Skipped unless CALL_TEST_SERVER (its address, standing in for the https front) and
/// CALL_TEST_PASSWORD (room "x6"'s password, from the rooms.json that copy made) are set.
/// Never point this at a server people use: it writes in the chat and rings the room.
final class ServerTests: XCTestCase {
    private var password = ""
    private var server: ServerAddress!

    override func setUpWithError() throws {
        let given = ProcessInfo.processInfo.environment
        guard let address = given["CALL_TEST_SERVER"], let word = given["CALL_TEST_PASSWORD"] else { throw XCTSkip("no test server") }
        server = ServerAddress(address)
        password = word
    }

    private func client(_ room: String = "x6", key: String? = nil, device: String = "device-one-0123456789abcdef") -> RoomClient {
        RoomClient(server: server, room: room, key: key ?? password, deviceKey: device)
    }

    private func refusal(_ ask: () async throws -> Void) async -> CallError? {
        do { try await ask(); return nil } catch { return error as? CallError }
    }

    func testGettingIn() async throws {
        let found = try await client("-").find("X6")
        XCTAssertEqual(found.room, "x6")
        let title = try await client().peek(lastRead: 0, by: "").title
        XCTAssertEqual(title, "x6")
        let refused = await refusal { _ = try await self.client(key: "wrong-password").peek(lastRead: 0, by: "") }
        XCTAssertEqual(refused, .refused)
        let missing = await refusal { _ = try await self.client("-").find("nowhere") }
        XCTAssertEqual(missing, .notFound("no such room"))
        // A shared link's key opens the room without naming it.
        let key = try await client().linkKey()
        guard case .room(let link) = RoomLink.read("https://call.example.org/call/#k=\(key)") else { return XCTFail() }
        let room = try await client("-", key: link.key).whichRoom()
        XCTAssertEqual(room, "x6")
        _ = try await client(key: link.key).latestChat()
    }

    func testChat() async throws {
        let ann = client(), mike = client(device: "device-two-0123456789abcdef")
        let me = try await ann.whoAmI()
        XCTAssertEqual(me.count, 16)
        let before = try await ann.latestChat()
        async let next = ann.followChat(after: before.messages.last?.id ?? 0, rev: before.rev)
        try await Task.sleep(nanoseconds: 300_000_000)
        let id = try await mike.say("Hello + 100% “ünïcode” 👋", name: "Mike")
        let news = try await next
        XCTAssertEqual(news.messages.map(\.id), [id])
        XCTAssertEqual(news.messages[0].text, "Hello + 100% “ünïcode” 👋")
        XCTAssertNotEqual(news.messages[0].by, me)

        let answer = try await ann.say("Hi", name: "Ann", reply: id)
        let like = try await ann.say("👍", name: "Ann", size: 2.4)
        try await ann.react(to: id, with: "❤️", name: "Ann")
        try await ann.edit(answer, text: "Hi there", name: "Ann")
        let notMine = await refusal { try await mike.delete(answer, name: "Mike") }
        XCTAssertEqual(notMine, .server(status: 403, message: "Only the person who wrote a message can delete it."))
        try await ann.tellTyping(name: "Ann")
        try await ann.tellSeen(like, name: "Ann")
        var log = ChatLog()
        log.load(try await ann.latestChat(), readBefore: 0) { $0.by == me }
        XCTAssertEqual(log.message(answer)?.reply?.id, id)
        XCTAssertEqual(log.message(answer)?.text, "Hi there")
        XCTAssertEqual(log.message(answer)?.edited, true)
        XCTAssertEqual(log.message(like)?.size, 2.4)
        XCTAssertEqual(log.message(id)?.reactions, ["Ann": "❤️"])
        let news2 = try await ann.latestChat()
        XCTAssertEqual(news2.typing, ["Ann"])
        XCTAssertEqual(news2.seen["Ann"], like)
        try await ann.delete(answer, name: "Ann")
        log.follow(try await ann.followChat(after: log.lastId, rev: log.rev))
        XCTAssertEqual(log.message(answer)?.deleted, true)
        let peek = try await ann.peek(lastRead: id - 1, by: me)
        XCTAssertEqual(peek.unread, 1)
        let found = try await ann.searchChat("ünïcode")
        XCTAssertTrue(found.contains { $0.id == id })
        let kept = try await ann.wholeChat()
        XCTAssertTrue(String(decoding: kept, as: UTF8.self).contains("Mike: Hello"))
    }

    func testScrollingBack() async throws {
        let ann = client()
        for n in 0..<60 { try await ann.say("line \(n)", name: "Ann") }
        var log = ChatLog()
        log.load(try await ann.latestChat(), readBefore: 0) { _ in true }
        XCTAssertEqual(log.messages.count, 50)
        XCTAssertTrue(log.hasOlder)
        log.addOlder(try await ann.olderChat(before: log.firstId!))
        XCTAssertGreaterThanOrEqual(log.messages.count, 60)
        XCTAssertEqual(log.messages.map(\.id), log.messages.map(\.id).sorted())
    }

    func testFilesAndPictures() async throws {
        let ann = client()
        let place = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let contents = Data((0..<100_000).map { UInt8($0 % 251) })
        try contents.write(to: place)
        try await ann.sendFile(place, called: "holiday & more.jpg", type: "image/jpeg", from: "Ann")
        try await ann.sendFile(place, called: "voice.m4a", type: "audio/mp4", from: "Ann", voice: 7)
        let sent = try await ann.latestChat().messages.compactMap(\.file).suffix(2).map { $0 }
        XCTAssertEqual(sent[0].name, "holiday & more.jpg")
        XCTAssertTrue(sent[0].isPicture)
        XCTAssertEqual(sent[1].voice, 7)
        let back = try await ann.file(sent[0].id)
        XCTAssertEqual(back, contents)
        let mark = try await ann.whoAmI()
        try await ann.setPicture(Data([0xFF, 0xD8]) + contents.prefix(500))
        let face = try await ann.picture(of: mark)
        XCTAssertEqual(face?.count, 502)
        let none = try await ann.picture(of: "0000000000000000")
        XCTAssertNil(none)
    }

    func testTheCall() async throws {
        let ann = client()
        let there = try await ann.here(3, name: "Ann", viewer: "viewer1")
        XCTAssertEqual(there.name(at: 3), "Ann")
        XCTAssertEqual(there.live, 1)
        try await ann.leaveCall(viewer: "viewer1")
        let after = try await ann.people()
        XCTAssertEqual(after.live, 0)
        // The stand-in media server answers with what it was sent, and knows room streams only.
        let (answer, session) = try await ann.setUp(.send, stream: Streams.place(3, in: "x6"), offer: "v=0 offer")
        XCTAssertEqual(answer, "POST /x6-p3/whip application/sdp key:none v=0 offer")
        XCTAssertEqual(session?.path, "/media/x6-p3/whip/session-1")
        if let session { await ann.end(session) }
        let nobody = await refusal { _ = try await ann.setUp(.watch, stream: Streams.sharp("x6"), offer: "v=0") }
        XCTAssertEqual(nobody, .notFound(nil))
        let locked = await refusal { _ = try await self.client(key: "wrong-password").setUp(.watch, stream: "x6", offer: "v=0") }
        XCTAssertEqual(locked, .refused)
    }

    func testTheSharedView() async throws {
        let ann = client()
        var look = SharedLook(viewer: "ann")
        _ = look.hear(try await ann.look(viewer: "ann", name: "Ann", tanH: 0.5, tanV: 1, .init()), now: 0, motion: false)
        async let changed = client().followLooks(after: look.version)
        try await Task.sleep(nanoseconds: 200_000_000)
        let mine = try await ann.look(viewer: "ann", name: "Ann", tanH: 0.5, tanV: 1, .init(aim: Aim(yaw: 1.5, pitch: -0.25)))
        XCTAssertEqual(mine.holder?.id, "ann")
        let heard = try await changed
        XCTAssertEqual(heard.yaw, 1.5)
        XCTAssertEqual(heard.pitch, -0.25)
        let claimed = try await client().look(viewer: "mike", name: "Mike", tanH: 1, tanV: 1, .init(claim: true))
        XCTAssertEqual(claimed.holder?.name, "Mike")
        XCTAssertEqual(claimed.holder?.kept, true)
        let ignored = try await ann.look(viewer: "ann", name: "Ann", tanH: 0.5, tanV: 1, .init(aim: Aim(yaw: 0, pitch: 0)))
        XCTAssertEqual(ignored.yaw, 1.5)
        let released = try await client().look(viewer: "mike", name: "Mike", tanH: 1, tanV: 1, .init(release: true))
        XCTAssertNil(released.holder)
        let spots = try await ann.saveViewpoint("front door", yaw: 1, pitch: 0.1)
        XCTAssertEqual(spots, [Viewpoint(name: "front door", yaw: 1, pitch: 0.1)])
        let left = try await ann.removeViewpoint("front door")
        XCTAssertEqual(left, [])
    }

    func testPhoneToPhone() async throws {
        let host = client(), guest = client()
        try await host.leave(.offer, code: "123456", text: "the offer")
        async let answer = host.collect(.answer, code: "123456")
        let offer = try await guest.collect(.offer, code: "123456")
        XCTAssertEqual(offer, "the offer")
        try await guest.leave(.answer, code: "123456", text: "the answer")
        let got = try await answer
        XCTAssertEqual(got, "the answer")
        let used = await refusal { _ = try await guest.collect(.offer, code: "123456") }
        XCTAssertEqual(used, .notFound("no such host"))
    }

    func testCancellingAHeldRequest() async throws {
        let ann = client()
        let now = try await ann.latestChat()
        let following = Task { try await ann.followChat(after: now.messages.last?.id ?? 0, rev: now.rev) }
        try await Task.sleep(nanoseconds: 200_000_000)
        following.cancel()
        let end = await refusal { _ = try await following.value }
        XCTAssertEqual(end, .cancelled)
    }
}

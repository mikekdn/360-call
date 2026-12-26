import XCTest
@testable import CallCore

final class LogicTests: XCTestCase {
    // MARK: Addresses and links

    func testServerAddresses() {
        XCTAssertEqual(ServerAddress("call.example.org")?.site, "https://call.example.org")
        XCTAssertEqual(ServerAddress(" https://Call.Example.org/call/ ")?.site, "https://call.example.org")
        XCTAssertEqual(ServerAddress("http://call.example.org")?.site, "https://call.example.org", "a public name is never reached in the clear")
        XCTAssertEqual(ServerAddress("192.168.1.50")?.site, "http://192.168.1.50:8080")
        XCTAssertEqual(ServerAddress("http://192.168.1.50:9000/?room=x6")?.site, "http://192.168.1.50:9000")
        XCTAssertEqual(ServerAddress("home")?.site, "http://home:8080")
        XCTAssertEqual(ServerAddress("mikes-pc.local")?.site, "http://mikes-pc.local:8080")
        XCTAssertNil(ServerAddress(""))
        XCTAssertNil(ServerAddress("two words"))
        XCTAssertNil(ServerAddress("https://user:secret@call.example.org"))
        XCTAssertEqual(ServerAddress("call.example.org")?.isSecure, true)
        XCTAssertEqual(ServerAddress("192.168.1.50")?.isSecure, false)
    }

    func testReadingLinks() {
        let key = "0123456789abcdef.AbC-_123"
        guard case .room(let link) = RoomLink.read("Join us: https://call.example.org/call/#k=\(key) tonight") else { return XCTFail() }
        XCTAssertEqual(link, RoomLink(server: ServerAddress("call.example.org")!, room: nil, key: key))
        guard case .room(let old) = RoomLink.read("https://call.example.org/call/?room=x6#k=a%2Bb") else { return XCTFail() }
        XCTAssertEqual(old.room, "x6")
        XCTAssertEqual(old.key, "a+b")
        guard case .room(let home) = RoomLink.read("http://192.168.1.50:8080/?room=x6") else { return XCTFail() }
        XCTAssertEqual(home.room, "x6")
        XCTAssertEqual(RoomLink.read("https://call.example.org/call/kit#k=\(key)"), .developerPage)
        XCTAssertEqual(RoomLink.read("https://call.example.org/call/"), .notALink)
        XCTAssertEqual(RoomLink.read("hello"), .notALink)
        let shared = RoomLink.share(server: ServerAddress("call.example.org")!, room: "x6", linkKey: key)
        XCTAssertEqual(shared, "https://call.example.org/call/#k=\(key)")
        guard case .room(let back) = RoomLink.read(shared) else { return XCTFail() }
        XCTAssertEqual(back.key, key)
    }

    func testHomeLinks() {
        let home = ServerAddress("192.168.1.50")!
        let shared = RoomLink.share(server: home, room: "x6", linkKey: "0123456789abcdef.AbC")
        XCTAssertEqual(shared, "http://192.168.1.50:8080/#k=0123456789abcdef.AbC")
        guard case .room(let back) = RoomLink.read(shared) else { return XCTFail() }
        XCTAssertEqual(back, RoomLink(server: home, room: nil, key: "0123456789abcdef.AbC"))
    }

    func testAddressesThatAreNotAddresses() {
        for typed in ["a%20b.com", "a%3Ab.com", "a%5Bb.com", "a%40b.com", "a%2Fb.com", "a<b.com", "[x", "::", "http://", "https://a%25b.com/call/"] {
            if let made = ServerAddress(typed) { XCTAssertNotNil(URL(string: made.site)?.host, typed); XCTAssertFalse(made.site.dropFirst(8).contains("@"), typed) }
        }
        XCTAssertNil(ServerAddress("a%40b.com"))
        XCTAssertNil(ServerAddress("a%20b.com"))
    }

    // MARK: The view

    func testDraggingAndPinching() {
        var view = LookAround()
        view.drag(x: 100, y: 0, height: 900)
        XCTAssertEqual(view.aim.yaw, -100 * (Double.pi / 2) / 900, accuracy: 1e-12)
        view.drag(x: 0, y: 100_000, height: 900)
        XCTAssertEqual(view.aim.pitch, LookAround.steepest)
        view.pinch(spread: 2)
        XCTAssertEqual(view.fov, 45)
        view.pinch(spread: 100)
        XCTAssertEqual(view.fov, 30)
        view.pinch(spread: 0.01)
        XCTAssertEqual(view.fov, 120)
    }

    func testGlidingGoesTheShortWayRound() {
        var view = LookAround()
        view.aim.yaw = 3
        for _ in 0..<200 { view.glide(to: Aim(yaw: -3, pitch: 0.5)) }
        XCTAssertEqual(view.aim.yaw, 2 * .pi - 3, accuracy: 1e-6)
        XCTAssertEqual(view.aim.pitch, 0.5, accuracy: 1e-6)
    }

    /// The attitude matrix of a phone held upright, turned by [heading] to the right.
    private func upright(_ heading: Double) -> [Double] {
        // Rows are the phone's right, top and front, in a world of (east, north, up).
        [cos(heading), -sin(heading), 0, 0, 0, 1, -sin(heading), -cos(heading), 0]
    }

    func testMotionFollowsThePhone() {
        for turned in [false, true] { // whichever way round the matrix is given
            var view = LookAround()
            view.aim = Aim(yaw: 1, pitch: 0.2)
            var motion = MotionAim()
            func matrix(_ heading: Double) -> [Double] {
                let m = upright(heading)
                return turned ? [m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]] : m
            }
            let gravity = (x: 0.0, y: -1.0, z: 0.0)
            motion.hear(MotionAim.back(matrix: matrix(0.7), gravity: gravity), view: &view)
            var looking = motion.looking(from: view)
            XCTAssertEqual(looking.yaw, 1, accuracy: 1e-9, "switching on does not swing the view")
            XCTAssertEqual(looking.pitch, 0.2, accuracy: 1e-9)
            for _ in 0..<100 { motion.hear(MotionAim.back(matrix: matrix(1.2), gravity: gravity), view: &view) }
            looking = motion.looking(from: view)
            XCTAssertEqual(looking.yaw, 1.5, accuracy: 1e-6, "turning right looks right")
        }
    }

    func testMotionLooksUpWhenThePhoneDoes() {
        // Tipped back by 0.4 from upright: its back points up, gravity runs down the phone and towards its front.
        let t = 0.4
        let m = [1, 0, 0, 0, -sin(t), cos(t), 0, -cos(t), -sin(t)]
        let back = MotionAim.back(matrix: m, gravity: (0, -cos(t), sin(t)))
        var view = LookAround(), motion = MotionAim()
        motion.hear(MotionAim.back(matrix: upright(0), gravity: (0, -1, 0)), view: &view)
        for _ in 0..<100 { motion.hear(back, view: &view) }
        XCTAssertEqual(motion.looking(from: view).pitch, 0.4, accuracy: 1e-6)
    }

    // MARK: The marker, packed the way the Android app packs it (SharpView.kt)

    private func androidMarker(yaw: Double, pitch: Double, fovSteps: Int) -> [Bool] {
        let turn = (yaw + .pi) / (2 * .pi)
        let yawSteps = Int(((turn - floor(turn)) * 4096).rounded()) % 4096
        let pitchSteps = Int(((pitch + .pi / 2) / .pi * 2047).rounded())
        var blocks = yawSteps << 20 | pitchSteps << 9 | fovSteps << 2
        blocks |= (1 ^ (((blocks >> 20) & 0xFFF).nonzeroBitCount & 1)) << 1
        blocks |= 1 ^ (((blocks >> 2) & 0x3FFFF).nonzeroBitCount & 1)
        return (0..<32).map { blocks >> (31 - $0) & 1 == 1 }
    }

    func testMarker() throws {
        for (yaw, pitch, fov) in [(0.0, 0.0, 70), (2.9, -1.2, 0), (-3.1, 1.5, 127), (1.234, 0.5, 33)] {
            var lit = androidMarker(yaw: yaw, pitch: pitch, fovSteps: fov)
            let marker = try XCTUnwrap(SharpMarker(lit: lit))
            XCTAssertEqual(marker.aim.yaw, yaw, accuracy: 0.001)
            XCTAssertEqual(marker.aim.pitch, pitch, accuracy: 0.001)
            XCTAssertEqual(marker.tanX, tan(Double(fov + 20) * .pi / 360), accuracy: 1e-9)
            lit[5].toggle()
            XCTAssertNil(SharpMarker(lit: lit))
        }
        XCTAssertNil(SharpMarker(lit: Array(repeating: false, count: 32)), "black is no marker")
    }

    // MARK: The shared view

    func testSwipingIsSentOnceAndHeld() {
        var look = SharedLook(viewer: "me")
        XCTAssertEqual(look.tick(now: 0, looking: Aim(yaw: 0, pitch: 0), motion: false), SharedLook.Post(), "still watching")
        XCTAssertNil(look.finished(now: 0.1))
        look.turnedByMe = true
        XCTAssertEqual(look.tick(now: 0.2, looking: Aim(yaw: 1, pitch: 0), motion: false)?.aim, Aim(yaw: 1, pitch: 0))
        look.turnedByMe = true // moved again while the first is on its way
        XCTAssertNil(look.tick(now: 0.3, looking: Aim(yaw: 2, pitch: 0), motion: false))
        XCTAssertNil(look.finished(now: 0.35))
        XCTAssertEqual(look.tick(now: 0.4, looking: Aim(yaw: 2, pitch: 0), motion: false)?.aim?.yaw, 2, "the last move is not lost")
        XCTAssertTrue(look.iSteer(now: 1))
    }

    func testSomeoneElseSteers() {
        var look = SharedLook(viewer: "me")
        let other = LooksState(version: 5, yaw: 1, pitch: 0, holder: .init(id: "you", name: "Mike"))
        XCTAssertEqual(look.hear(other, now: 0, motion: false).say, "Mike is turning the view.")
        XCTAssertNil(look.hear(other, now: 0, motion: false).say, "said once")
        XCTAssertTrue(look.follows(now: 0, touching: true))
        look.turnedByMe = true
        XCTAssertEqual(look.tick(now: 1, looking: Aim(yaw: 9, pitch: 0), motion: false), SharedLook.Post(), "no turning now")
        _ = look.finished(now: 1)
        // Claiming with motion: the old holder is still named for a moment, which does not switch it off.
        look.willClaim(now: 2)
        XCTAssertFalse(look.hear(other, now: 3, motion: true).stopMotion)
        XCTAssertTrue(look.hear(other, now: 7, motion: true).stopMotion)
        let locked = LooksState(version: 6, yaw: 1, pitch: 0, holder: .init(id: "you", name: "Mike", kept: true, locked: true))
        look.willClaim(now: 8)
        let heard = look.hear(locked, now: 8, motion: true)
        XCTAssertTrue(heard.stopMotion)
        XCTAssertEqual(heard.say, "Mike has locked the view.")
    }

    func testClaimWaitsForTheRequestInFlight() {
        var look = SharedLook(viewer: "me")
        XCTAssertNotNil(look.begin(.init(), now: 0))
        XCTAssertNil(look.begin(.init(claim: true), now: 0.1))
        XCTAssertEqual(look.finished(now: 0.2), .init(claim: true))
        XCTAssertNil(look.finished(now: 0.3))
    }

    // MARK: The chat

    private func said(_ id: Int, _ name: String, _ text: String = "hi", at minutes: Double = 1, kind: ChatMessage.Kind = .chat) -> ChatMessage {
        ChatMessage(id: id, name: name, text: text, kind: kind, time: minutes * 60_000 + 1e12)
    }

    func testRows() {
        let mine: (ChatMessage) -> Bool = { $0.name == "Ann" }
        var log = ChatLog()
        log.load(ChatNews(messages: [said(1, "Mike"), said(2, "Mike"), said(3, "Ann"), said(4, "Mike", at: 100)], rev: 7, more: true), readBefore: 2, isMine: mine)
        XCTAssertEqual(ChatRow.rows(log, myName: "Ann", seen: ["Mike": 3, "Ann": 4], timesShown: [1], isMine: mine).map(\.id),
                       ["stamp1", "who1", "m1", "sent1", "m2", "m3", "seen3", "stamp4", "new", "who4", "m4"])
        var changed = said(2, "Mike", "")
        changed.deleted = true
        XCTAssertEqual(log.follow(ChatNews(messages: [said(4, "Mike"), said(5, "Mike")], edits: [changed], rev: 9)).map(\.id), [5])
        XCTAssertEqual(log.rev, 9)
        XCTAssertTrue(log.message(2)!.deleted)
        log.addOlder(ChatNews(messages: [said(0, "Mike"), said(1, "Mike")], more: false))
        XCTAssertEqual(log.messages.map(\.id), [0, 1, 2, 3, 4, 5])
        XCTAssertFalse(log.hasOlder)
        XCTAssertEqual(log.firstNew, 4)
    }

    func testStamps() {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "America/New_York")!
        let us = Locale(identifier: "en_US")
        let now = calendar.date(from: DateComponents(year: 2026, month: 12, day: 26, hour: 10))!
        func stamp(_ year: Int, _ month: Int, _ day: Int) -> String {
            let sent = calendar.date(from: DateComponents(year: year, month: month, day: day, hour: 9, minute: 23))!
            return ChatWords.stamp(sent.timeIntervalSince1970 * 1000, now: now, calendar: calendar, locale: us)
                .replacingOccurrences(of: "\u{202F}", with: " ")
        }
        XCTAssertEqual(stamp(2026, 12, 26), "9:23 AM")
        XCTAssertEqual(stamp(2026, 12, 25), "Yesterday at 9:23 AM")
        XCTAssertEqual(stamp(2026, 12, 24), "Thu at 9:23 AM")
        XCTAssertEqual(stamp(2026, 12, 15), "Dec 15 at 9:23 AM")
        XCTAssertEqual(stamp(2025, 12, 15), "Dec 15, 2025 at 9:23 AM")
    }

    func testWords() {
        let text = "see https://example.org/a?b=1, or http://x.test/y."
        XCTAssertEqual(ChatWords.links(in: text).map { String(text[$0]) }, ["https://example.org/a?b=1", "http://x.test/y"])
        XCTAssertEqual(ChatWords.typing(["Mike", "Ann", "Bo"]), "Mike, Ann and Bo are typing…")
        XCTAssertEqual(ChatWords.length(65), "1:05")
        XCTAssertEqual(ChatWords.size(1_572_864), "1.5 MB")
        XCTAssertEqual(CallError.shutOut(seconds: 61).words(usual: ""), "Too many wrong tries. Try again in 2 minutes.")
        XCTAssertEqual(Likes.size(heldFor: 0.9), 2)
    }

    // MARK: Drawing and sounds

    func testPaths() throws {
        XCTAssertEqual(SVGPath("M1 2h3v4l-1-1z")?.steps, [.move(.init(1, 2)), .line(.init(4, 2)), .line(.init(4, 6)), .line(.init(3, 5)), .close])
        XCTAssertEqual(SVGPath("M0 0c1 0 2 1 2 2s1 2 2 2")?.steps.last, .curve(.init(2, 3), .init(3, 4), to: .init(4, 4)))
        XCTAssertEqual(SVGPath("M.5.5-1-.5")?.steps, [.move(.init(0.5, 0.5)), .line(.init(-1, -0.5))])
        XCTAssertNil(SVGPath("M1 2 Q3 4 5 6"))
        // A half circle from (0,0) to (2,0) passes one above or one below its middle.
        let half = try XCTUnwrap(SVGPath("M0 0a1 1 0 0 1 2 0")).steps
        XCTAssertEqual(half.count, 3)
        guard case .curve(_, _, let top) = half[1], case .curve(_, _, let end) = half[2] else { return XCTFail() }
        XCTAssertEqual(top.x, 1, accuracy: 1e-9)
        XCTAssertEqual(top.y, -1, accuracy: 1e-9)
        XCTAssertEqual(end, .init(2, 0))
    }

    func testSoundsAreWholeWavFiles() {
        for sound in [Tones.ping(), Tones.pop(), Tones.ring()] {
            XCTAssertEqual(String(decoding: sound.prefix(4), as: UTF8.self), "RIFF")
            let said = sound[4..<8].enumerated().reduce(0) { $0 + Int($1.element) << (8 * $1.offset) }
            XCTAssertEqual(said, sound.count - 8)
        }
    }
}

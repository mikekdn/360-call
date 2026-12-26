import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Why a request to the server did not work.
public enum CallError: Error, Equatable, Sendable {
    /// Neither the room's password nor its link key.
    case refused
    /// Too many wrong passwords from this address: shut out for this many seconds.
    case shutOut(seconds: Int)
    case notFound(String?)
    /// Any other refusal, with the server's own words if it gave any.
    case server(status: Int, message: String?)
    case unreachable
    case cancelled

    /// What to tell someone who tried a room and password.
    public func words(usual: String) -> String {
        switch self {
        case .shutOut(let seconds):
            let minutes = max(1, Int((Double(seconds) / 60).rounded(.up)))
            return "Too many wrong tries. Try again in \(minutes == 1 ? "a minute" : "\(minutes) minutes")."
        case .unreachable, .cancelled: return "Could not reach the server."
        case .server(_, let message?): return message
        default: return usual
        }
    }
}

/// Requests to one room of one server. The room's password or link key goes in a header and never
/// in an address. A public server is always reached over https; one on the home network has no
/// https, and the password goes over that network as it is, as in the Android app.
public final class RoomClient: Sendable {
    public let server: ServerAddress
    /// The room's plain name, which never changes and is what addresses use. "-" asks the server itself.
    public let room: String
    private let key: String
    private let deviceKey: String
    private let session: URLSession

    public init(server: ServerAddress, room: String, key: String, deviceKey: String) {
        self.server = server; self.room = room; self.key = key; self.deviceKey = deviceKey
        session = Self.makeSession()
    }

    private static func makeSession() -> URLSession {
        let setup = URLSessionConfiguration.ephemeral // nothing of a room is left in a cache on disk
        setup.httpMaximumConnectionsPerHost = 12 // two requests are always being held open by the server
        setup.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: setup)
    }

    // A session is kept for good unless it is told that it is over.
    deinit { session.finishTasksAndInvalidate() }

    // MARK: Finding a room

    private struct Found: Decodable { var room: String; var title: String? }

    /// Which room a shared link opens.
    public func whichRoom() async throws -> String {
        try await json(Found.self, [("whichRoom", "1")]).room
    }

    /// The room someone typed, by the name people see. Not found if the name or the password is wrong.
    public func find(_ typed: String) async throws -> (room: String, title: String) {
        let found = try await json(Found.self, [("find", typed)])
        return (found.room, found.title ?? found.room)
    }

    /// The room's display name, newest message, and how many others have written since [lastRead].
    public func peek(lastRead: Int, by: String) async throws -> RoomPeek {
        try await json(RoomPeek.self, [("peek", String(lastRead)), ("by", by)])
    }

    /// The key for a link to share. Empty if the room has none.
    public func linkKey() async throws -> String {
        struct Answer: Decodable { var key: String }
        return try await json(Answer.self, [("link", "1")]).key
    }

    // MARK: Chat

    /// The mark this device's messages carry.
    public func whoAmI() async throws -> String {
        struct Answer: Decodable { var by: String }
        return try await json(Answer.self, [("whoami", "1")], post: ["key": deviceKey]).by
    }

    public func latestChat() async throws -> ChatNews { try await json(ChatNews.self, []) }

    /// Waits (up to 25 seconds) for something new after what is already shown.
    public func followChat(after: Int, rev: Int) async throws -> ChatNews {
        try await json(ChatNews.self, [("after", String(after)), ("rev", String(rev))], timeout: 45)
    }

    public func olderChat(before: Int) async throws -> ChatNews {
        try await json(ChatNews.self, [("before", String(before))])
    }

    public func searchChat(_ words: String) async throws -> [ChatMessage] {
        try await json(ChatNews.self, [("search", words)]).messages
    }

    @discardableResult
    public func say(_ text: String, name: String, kind: ChatMessage.Kind = .chat, size: Double = 1, reply: Int? = nil) async throws -> Int {
        struct Answer: Decodable { var id: Int }
        var body: [String: Any] = ["name": name, "key": deviceKey, "text": text, "kind": kind.rawValue, "size": size]
        if let reply { body["reply"] = reply }
        return try await json(Answer.self, [], post: body).id
    }

    public func react(to id: Int, with emoji: String, name: String) async throws {
        try await tell([("react", String(id))], ["name": name, "key": deviceKey, "emoji": emoji])
    }

    public func edit(_ id: Int, text: String, name: String) async throws {
        try await tell([("edit", String(id))], ["name": name, "key": deviceKey, "text": text])
    }

    public func delete(_ id: Int, name: String) async throws {
        try await tell([("delete", String(id))], ["name": name, "key": deviceKey])
    }

    public func tellTyping(name: String) async throws { try await tell([("typing", "1")], ["name": name]) }

    public func tellSeen(_ id: Int, name: String) async throws { try await tell([("seen", String(id))], ["name": name]) }

    /// The title of the page behind a web address, which the server looks up. Empty if it has none.
    public func pageTitle(of address: String) async throws -> (title: String, site: String) {
        struct Answer: Decodable { var title: String; var site: String }
        let page = try await json(Answer.self, [("preview", address)])
        return (page.title, page.site)
    }

    public func wholeChat() async throws -> Data { try await send(request([("export", "1")])).0 }

    // MARK: Files

    /// The largest file the server takes.
    public static let largestFile = 100 * 1024 * 1024

    public func sendFile(_ file: URL, called name: String, type: String, from person: String, voice: Int? = nil) async throws {
        var query = [("file", name), ("from", person)]
        if let voice { query.append(("voice", String(voice))) }
        var asked = request(query, timeout: 300)
        asked.httpMethod = "POST"
        asked.setValue(type, forHTTPHeaderField: "Content-Type")
        asked.setValue(deviceKey, forHTTPHeaderField: "X-Device-Key")
        _ = try await answer { try await self.session.upload(for: asked, fromFile: file) }
    }

    public func file(_ id: String) async throws -> Data {
        try await send(request([("get", id)], timeout: 120)).0
    }

    /// A device's profile picture, or nil if it has none.
    public func picture(of by: String) async throws -> Data? {
        do { return try await send(request([("avatar", by)])).0 } catch CallError.notFound { return nil }
    }

    /// Sets this device's profile picture. The server takes a small JPEG only.
    public func setPicture(_ jpeg: Data) async throws {
        var asked = request([("avatar", "1")])
        asked.httpMethod = "POST"
        asked.httpBody = jpeg
        asked.setValue("image/jpeg", forHTTPHeaderField: "Content-Type")
        asked.setValue(deviceKey, forHTTPHeaderField: "X-Device-Key")
        _ = try await send(asked)
    }

    // MARK: The call

    /// Who is in the room's call. In the call [viewer] says that this device is in it too.
    public func people(viewer: String? = nil) async throws -> RoomPeople {
        var query = [("who", "1")]
        if let viewer { query.append(("in", viewer)) }
        return try await json(RoomPeople.self, query)
    }

    /// Says which place this device sends from, and answers like people().
    public func here(_ place: Int, name: String, viewer: String) async throws -> RoomPeople {
        try await json(RoomPeople.self, [("here", String(place)), ("in", viewer)], post: ["name": name])
    }

    public func leaveCall(viewer: String) async throws { _ = try await send(request([("who", "1"), ("out", viewer)])) }

    public enum Direction: String, Sendable {
        case watch = "whep", send = "whip"
    }

    /// Swaps this side's offer for the media server's answer. [session] is what to end afterwards.
    public func setUp(_ direction: Direction, stream: String, offer: String) async throws -> (answer: String, session: URL?) {
        let address = "\(server.site)/media/\(encoded(stream))/\(direction.rawValue)"
        guard let url = URL(string: address) else { throw CallError.unreachable }
        var asked = URLRequest(url: url, timeoutInterval: 10)
        asked.httpMethod = "POST"
        asked.httpBody = Data(offer.utf8)
        asked.setValue("application/sdp", forHTTPHeaderField: "Content-Type")
        sign(&asked)
        let (data, response) = try await send(asked)
        let place = response.value(forHTTPHeaderField: "Location").flatMap { URL(string: $0, relativeTo: url)?.absoluteURL }
        // The key goes with the request that ends the session, so it must be this same server's.
        let session = place.flatMap { $0.host == url.host && $0.scheme == url.scheme && $0.port == url.port ? $0 : nil }
        return (String(decoding: data, as: UTF8.self), session)
    }

    public func end(_ session: URL) async {
        var asked = URLRequest(url: session, timeoutInterval: 5)
        asked.httpMethod = "DELETE"
        sign(&asked)
        _ = try? await send(asked)
    }

    // MARK: The shared view

    public func look(viewer: String, name: String, tanH: Double, tanV: Double, _ post: SharedLook.Post) async throws -> LooksState {
        var body: [String: Any] = ["tanH": tanH, "tanV": tanV, "name": name]
        if let aim = post.aim { body["yaw"] = aim.yaw; body["pitch"] = aim.pitch }
        if post.claim { body["claim"] = true }
        if post.release { body["release"] = true }
        return try await json(LooksState.self, [("look", viewer)], post: body)
    }

    /// Waits (up to 10 seconds) for the shared view to change.
    public func followLooks(after version: Int) async throws -> LooksState {
        try await json(LooksState.self, [("looks", String(version))], timeout: 25)
    }

    private struct Spots: Decodable { var spots: [Viewpoint] }

    public func viewpoints() async throws -> [Viewpoint] { try await json(Spots.self, [("spots", "1")]).spots }

    @discardableResult
    public func saveViewpoint(_ name: String, yaw: Double, pitch: Double) async throws -> [Viewpoint] {
        try await json(Spots.self, [("spot", name)], post: ["yaw": yaw, "pitch": pitch]).spots
    }

    @discardableResult
    public func removeViewpoint(_ name: String) async throws -> [Viewpoint] {
        try await json(Spots.self, [("spot", name)], post: ["remove": true]).spots
    }

    // MARK: Phone to phone

    public enum Part: String, Sendable { case offer, answer }

    public func leave(_ part: Part, code: String, text: String) async throws {
        var asked = request([("direct", code), ("part", part.rawValue)])
        asked.httpMethod = "POST"
        asked.httpBody = Data(text.utf8)
        asked.setValue("text/plain", forHTTPHeaderField: "Content-Type")
        _ = try await send(asked)
    }

    /// The other phone's part. An answer that has not come yet is empty, after a wait of up to 25 seconds.
    public func collect(_ part: Part, code: String) async throws -> String {
        struct Answer: Decodable { var text: String }
        return try await json(Answer.self, [("direct", code), ("part", part.rawValue)], timeout: 45).text
    }

    // MARK: Requests

    private func request(_ query: [(String, String)], timeout: TimeInterval = 15) -> URLRequest {
        var address = "\(server.site)/chat/\(encoded(room))"
        if !query.isEmpty { address += "?" + query.map { "\(encoded($0.0))=\(encoded($0.1))" }.joined(separator: "&") }
        // (Every part is percent-encoded, so this is always an address.)
        var asked = URLRequest(url: URL(string: address)!, timeoutInterval: timeout)
        sign(&asked)
        return asked
    }

    private func sign(_ asked: inout URLRequest) {
        if !key.isEmpty { asked.setValue(key, forHTTPHeaderField: "X-Call-Key") }
    }

    private func json<Answer: Decodable>(_ type: Answer.Type, _ query: [(String, String)], post body: [String: Any]? = nil,
                                         timeout: TimeInterval = 15) async throws -> Answer {
        var asked = request(query, timeout: timeout)
        if let body {
            asked.httpMethod = "POST"
            asked.httpBody = try? JSONSerialization.data(withJSONObject: body)
            asked.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await send(asked)
        do { return try JSONDecoder().decode(type, from: data) } catch {
            throw CallError.server(status: response.statusCode, message: nil)
        }
    }

    private func tell(_ query: [(String, String)], _ body: [String: Any]) async throws {
        struct Nothing: Decodable {}
        _ = try await json(Nothing.self, query, post: body)
    }

    private func send(_ asked: URLRequest) async throws -> (Data, HTTPURLResponse) {
        try await answer { try await self.session.data(for: asked) }
    }

    private func answer(_ ask: () async throws -> (Data, URLResponse)) async throws -> (Data, HTTPURLResponse) {
        let data: Data, response: URLResponse
        do { (data, response) = try await ask() } catch {
            if error is CancellationError || (error as? URLError)?.code == .cancelled { throw CallError.cancelled }
            throw CallError.unreachable
        }
        guard let http = response as? HTTPURLResponse else { throw CallError.unreachable }
        if (200...299).contains(http.statusCode) { return (data, http) }
        struct Refusal: Decodable { var error: String?; var wait: Int? }
        let said = try? JSONDecoder().decode(Refusal.self, from: data)
        switch http.statusCode {
        case 401: throw CallError.refused
        case 404: throw CallError.notFound(said?.error)
        case 429: throw CallError.shutOut(seconds: said?.wait ?? Int(http.value(forHTTPHeaderField: "Retry-After") ?? "") ?? 60)
        default: throw CallError.server(status: http.statusCode, message: said?.error)
        }
    }
}

/// Names of a room's streams on the media server.
public enum Streams {
    /// Places 1 to 6 are what the page and the Android app use.
    public static let places = 6
    /// The whole 360 picture, with the sound of the phone that sends it.
    public static func camera(_ room: String) -> String { room }
    /// The sharp picture of the part everyone is looking at.
    public static func sharp(_ room: String) -> String { room + "-v1" }
    /// One person's own camera and microphone.
    public static func place(_ number: Int, in room: String) -> String { room + "-p\(number)" }
}

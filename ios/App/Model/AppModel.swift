import CallCore
import SwiftUI

/// A room this phone has joined. What opens it (its password or link key) is in the Keychain.
struct SavedRoom: Codable, Identifiable, Hashable {
    var server: ServerAddress
    /// The plain name, which never changes and is what addresses use.
    var name: String
    /// The name people see.
    var title: String
    /// The newest message that has been on screen here.
    var lastRead = 0
    var like = Likes.all[0]
    var notify = true

    var id: String { server.site + "/" + name }

    var client: RoomClient {
        RoomClient(server: server, room: name, key: Keychain.read("room " + id) ?? "", deviceKey: Keychain.deviceKey)
    }
}

/// What the list of rooms says about each one.
struct RoomNews: Equatable {
    var last = ""
    /// When the last message was written.
    var time = 0.0
    var unread = 0
    var live = 0
}

@MainActor
final class AppModel: ObservableObject {
    static let shared = AppModel()

    @Published private(set) var rooms: [SavedRoom]
    @Published var news: [String: RoomNews] = [:]
    @Published private(set) var open: RoomModel?
    @Published var direct: DirectCall?
    @Published private(set) var myName: String
    let cards = Cards()

    private let kept = UserDefaults.standard
    private var marks: [String: String]

    private init() {
        rooms = (kept.data(forKey: "rooms")).flatMap { try? JSONDecoder().decode([SavedRoom].self, from: $0) } ?? []
        myName = kept.string(forKey: "name") ?? ""
        marks = kept.dictionary(forKey: "marks") as? [String: String] ?? [:]
    }

    // MARK: Rooms

    private func keepRooms() {
        if let data = try? JSONEncoder().encode(rooms) { kept.set(data, forKey: "rooms") }
    }

    func update(_ id: String, _ change: (inout SavedRoom) -> Void) {
        guard let at = rooms.firstIndex(where: { $0.id == id }) else { return }
        var room = rooms[at]
        change(&room)
        guard room != rooms[at] else { return }
        rooms[at] = room
        keepRooms()
    }

    func enter(_ room: SavedRoom) {
        guard open?.id != room.id else { return }
        open?.close()
        open = RoomModel(room: room, app: self)
        if myName.isEmpty { askName() } else { Notices.ask() }
    }

    func leaveScreen() {
        open?.close()
        open = nil
        refreshRooms()
    }

    func forget(_ room: SavedRoom) {
        Keychain.remove("room " + room.id)
        rooms.removeAll { $0.id == room.id }
        news[room.id] = nil
        keepRooms()
    }

    /// Puts a room first on the list, with what opens it, and goes in.
    private func add(server: ServerAddress, name: String, title: String, key: String) {
        var room = SavedRoom(server: server, name: name, title: title)
        if let before = rooms.first(where: { $0.id == room.id }) {
            room = before
            room.title = title
        }
        Keychain.write(key, as: "room " + room.id)
        rooms.removeAll { $0.id == room.id }
        rooms.insert(room, at: 0)
        keepRooms()
        kept.set(server.shown, forKey: "server")
        cards.close()
        if open?.id == room.id { leaveScreen() } // so that it opens afresh with the new key
        enter(room)
    }

    private var looking: Task<Void, Never>?

    /// Asks each room for its newest message and how many are unread.
    func refreshRooms() {
        looking?.cancel()
        looking = Task {
            for room in rooms {
                if Task.isCancelled { return }
                await look(at: room)
            }
        }
    }

    func look(at room: SavedRoom) async {
        let client = room.client
        if marks[room.server.site] == nil, let mark = try? await client.whoAmI() {
            marks[room.server.site] = mark
            kept.set(marks, forKey: "marks")
        }
        guard let peek = try? await client.peek(lastRead: room.lastRead, by: marks[room.server.site] ?? "") else { return }
        let live = (try? await client.people())?.live ?? 0
        update(room.id) { $0.title = peek.title }
        news[room.id] = RoomNews(last: peek.last.map { "\($0.name): \($0.text)" } ?? "", time: peek.last?.time ?? 0, unread: peek.unread, live: live)
    }

    // MARK: Joining

    func showAdd() {
        cards.show(Card(title: "Join a room", choices: [
            .init(label: "Paste a room's link", style: .main) { [self] _ in askLink() },
            .init(label: "Type its name and password") { [self] _ in askRoom() },
        ]))
    }

    private func askLink() {
        cards.show(Card(title: "Join by link", text: "Copy the room's link, then paste it here.", inputs: [.init(hint: "https://…", longest: 1000)], choices: [
            .init(label: "Join room", style: .main) { [self] typed in join(link: typed[0]) },
            .init(label: "Cancel") { [self] _ in cards.close() },
        ]))
    }

    func join(link text: String) {
        switch RoomLink.read(text) {
        case .developerPage: cards.problem = "That link is for the developer page. Ask for the link to a room."
        case .notALink: cards.problem = "That is not a room's link."
        case .room(let link):
            cards.problem = "Checking…"
            Task {
                do {
                    let asking = RoomClient(server: link.server, room: link.room ?? "-", key: link.key, deviceKey: Keychain.deviceKey)
                    var name = link.room
                    if name == nil { name = try await asking.whichRoom() }
                    guard let name else { return }
                    let client = RoomClient(server: link.server, room: name, key: link.key, deviceKey: Keychain.deviceKey)
                    let title = try await client.peek(lastRead: 0, by: "").title
                    add(server: link.server, name: name, title: title, key: link.key)
                } catch {
                    cards.problem = ((error as? CallError) ?? .unreachable).words(usual: "That link does not work any more.")
                }
            }
        }
    }

    private func askRoom() {
        cards.show(Card(title: "Join a room", inputs: [
            .init(hint: "Server, such as call.example.org", value: kept.string(forKey: "server") ?? ""),
            .init(hint: "Room name", longest: 60),
            .init(hint: "Room password", secret: true),
        ], choices: [
            .init(label: "Join room", style: .main) { [self] typed in join(server: typed[0], name: typed[1], password: typed[2]) },
            .init(label: "Cancel") { [self] _ in cards.close() },
        ]))
    }

    private func join(server typed: String, name: String, password: String) {
        guard let server = ServerAddress(typed) else { cards.problem = "Type the server's address."; return }
        guard !name.isEmpty else { cards.problem = "Type the room's name."; return }
        guard !password.isEmpty || !server.isSecure else { cards.problem = "Enter the password."; return }
        cards.problem = "Checking…"
        Task {
            do {
                // What was typed is the display name, or the plain name: the server says which room it is.
                let found = try await RoomClient(server: server, room: "-", key: password, deviceKey: Keychain.deviceKey).find(name)
                add(server: server, name: found.room, title: found.title, key: password)
            } catch {
                cards.problem = ((error as? CallError) ?? .unreachable).words(usual: "Wrong room or password.")
            }
        }
    }

    // MARK: This person

    func askName() {
        cards.show(Card(title: "What is your name?",
                        text: "Others in the call see it on your tile and next to your chat messages. You can change it later from the chat.",
                        inputs: [.init(hint: "Your name", value: myName, longest: 40)],
                        choices: [.init(label: "Save", style: .main) { [self] typed in setName(typed[0]) }],
                        canDismiss: !myName.isEmpty))
    }

    private func setName(_ name: String) {
        guard !name.isEmpty else { return }
        let before = myName
        myName = name
        kept.set(name, forKey: "name")
        cards.close()
        // A change of name is written into the chat, so nobody wonders who the new person is.
        if !before.isEmpty, before != name { open?.note("\(before) is now called \(name)") }
        if before.isEmpty { Notices.ask() }
    }
}

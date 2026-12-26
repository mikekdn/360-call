import Foundation

/// One line of a room's chat. Fields the server leaves out get their usual value.
public struct ChatMessage: Identifiable, Equatable, Codable, Sendable {
    public enum Kind: String, Codable, Sendable {
        case chat, info, ring
    }

    public struct File: Equatable, Codable, Sendable {
        public var id: String
        public var name: String
        public var type: String
        public var size: Int
        /// How many seconds a voice message runs; nil for any other file.
        public var voice: Int?

        public init(id: String, name: String, type: String, size: Int, voice: Int? = nil) {
            self.id = id; self.name = name; self.type = type; self.size = size; self.voice = voice
        }

        public var isPicture: Bool { ["image/png", "image/jpeg", "image/gif", "image/webp"].contains(type) }
        public var isVideo: Bool { type == "video/mp4" || type == "video/webm" || type == "video/quicktime" }
    }

    public struct Reply: Equatable, Codable, Sendable {
        public var id: Int
        public var name: String
        public var text: String

        public init(id: Int, name: String, text: String) { self.id = id; self.name = name; self.text = text }
    }

    public var id: Int
    public var name: String
    public var text: String
    public var size: Double
    public var kind: Kind
    /// Milliseconds since 1970, as the server counts them.
    public var time: Double
    /// The mark of the device that wrote it.
    public var by: String?
    public var file: File?
    public var reply: Reply?
    public var reactions: [String: String]
    public var deleted: Bool
    public var edited: Bool

    public init(id: Int, name: String, text: String, size: Double = 1, kind: Kind = .chat, time: Double = 0,
                by: String? = nil, file: File? = nil, reply: Reply? = nil, reactions: [String: String] = [:],
                deleted: Bool = false, edited: Bool = false) {
        self.id = id; self.name = name; self.text = text; self.size = size; self.kind = kind; self.time = time
        self.by = by; self.file = file; self.reply = reply; self.reactions = reactions
        self.deleted = deleted; self.edited = edited
    }

    public init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: CodingKeys.self)
        id = try box.decode(Int.self, forKey: .id)
        name = (try? box.decode(String.self, forKey: .name)) ?? "Someone"
        text = (try? box.decode(String.self, forKey: .text)) ?? ""
        size = (try? box.decode(Double.self, forKey: .size)) ?? 1
        kind = (try? box.decode(Kind.self, forKey: .kind)) ?? .chat
        time = (try? box.decode(Double.self, forKey: .time)) ?? 0
        by = try? box.decode(String.self, forKey: .by)
        file = try? box.decode(File.self, forKey: .file)
        reply = try? box.decode(Reply.self, forKey: .reply)
        reactions = (try? box.decode([String: String].self, forKey: .reactions)) ?? [:]
        deleted = (try? box.decode(Bool.self, forKey: .deleted)) ?? false
        edited = (try? box.decode(Bool.self, forKey: .edited)) ?? false
    }

    /// A grey line in the middle rather than someone's words: a change of name, someone calling.
    public var isNote: Bool { kind != .chat }
}

/// What the server says about a room's chat: the first load, and every answer after it.
public struct ChatNews: Decodable, Equatable, Sendable {
    public var messages: [ChatMessage]
    /// Messages that changed after they were sent (a reaction, new words, a deletion), whole.
    public var edits: [ChatMessage]
    public var rev: Int
    /// True while the server has messages older than the ones it gave.
    public var more: Bool
    public var typing: [String]
    /// The newest message each person has had on screen.
    public var seen: [String: Int]

    enum CodingKeys: String, CodingKey { case messages, edits, rev, more, typing, seen }

    public init(messages: [ChatMessage] = [], edits: [ChatMessage] = [], rev: Int = 0, more: Bool = false,
                typing: [String] = [], seen: [String: Int] = [:]) {
        self.messages = messages; self.edits = edits; self.rev = rev; self.more = more
        self.typing = typing; self.seen = seen
    }

    public init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: CodingKeys.self)
        messages = try box.decode([ChatMessage].self, forKey: .messages)
        edits = (try? box.decode([ChatMessage].self, forKey: .edits)) ?? []
        rev = (try? box.decode(Int.self, forKey: .rev)) ?? 0
        more = (try? box.decode(Bool.self, forKey: .more)) ?? false
        typing = (try? box.decode([String].self, forKey: .typing)) ?? []
        seen = (try? box.decode([String: Int].self, forKey: .seen)) ?? [:]
    }
}

/// A room as the list of rooms shows it.
public struct RoomPeek: Decodable, Equatable, Sendable {
    public struct Last: Decodable, Equatable, Sendable {
        public var name: String
        public var text: String
        public var time: Double
    }
    public var title: String
    public var last: Last?
    public var unread: Int
}

/// Who is in which place of a room, and how many are in its call.
public struct RoomPeople: Decodable, Equatable, Sendable {
    public var names: [String: String]
    public var live: Int

    public func name(at place: Int) -> String? { names[String(place)] }
}

/// The room's shared direction, and who is turning it.
public struct LooksState: Decodable, Equatable, Sendable {
    public struct Holder: Decodable, Equatable, Sendable {
        public var id: String
        public var name: String
        public var kept: Bool
        public var locked: Bool

        public init(id: String, name: String, kept: Bool = false, locked: Bool = false) {
            self.id = id; self.name = name; self.kept = kept; self.locked = locked
        }
    }
    public var version: Int
    public var yaw: Double
    public var pitch: Double
    public var viewers: Int
    public var holder: Holder?

    public init(version: Int, yaw: Double, pitch: Double, viewers: Int = 1, holder: Holder? = nil) {
        self.version = version; self.yaw = yaw; self.pitch = pitch; self.viewers = viewers; self.holder = holder
    }
}

/// A saved direction of the 360 view.
public struct Viewpoint: Codable, Equatable, Sendable {
    public var name: String
    public var yaw: Double
    public var pitch: Double
}

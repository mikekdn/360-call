import Foundation

/// The messages of one room as this device has them, kept in step with the server.
public struct ChatLog: Equatable, Sendable {
    public private(set) var messages: [ChatMessage] = []
    public private(set) var rev = 0
    /// False until the room's latest messages have been loaded.
    public private(set) var loaded = false
    /// True while the server has older messages than the ones here.
    public private(set) var hasOlder = false
    /// The first message not read the last time this room was open, for the "New messages" line.
    public private(set) var firstNew: Int?

    public init() {}

    public var lastId: Int { messages.last?.id ?? 0 }
    public var firstId: Int? { messages.first?.id }
    public func message(_ id: Int) -> ChatMessage? { messages.first { $0.id == id } }

    public mutating func load(_ news: ChatNews, readBefore: Int, isMine: (ChatMessage) -> Bool) {
        messages = news.messages
        rev = news.rev
        hasOlder = news.more
        loaded = true
        firstNew = readBefore > 0 ? messages.first { $0.id > readBefore && !$0.isNote && !isMine($0) }?.id : nil
    }

    /// Takes an answer to following the chat. Gives the messages that are new here.
    @discardableResult
    public mutating func follow(_ news: ChatNews) -> [ChatMessage] {
        if news.rev != 0 { rev = news.rev }
        for edit in news.edits {
            if let at = messages.firstIndex(where: { $0.id == edit.id }) { messages[at] = edit }
        }
        let last = lastId
        let fresh = news.messages.filter { $0.id > last }
        messages += fresh
        return fresh
    }

    public mutating func addOlder(_ news: ChatNews) {
        let first = firstId ?? Int.max
        let older = news.messages.filter { $0.id < first }
        messages = older + messages
        hasOlder = news.more && !older.isEmpty
    }
}

/// One line of the chat as it is drawn.
public enum ChatRow: Identifiable, Equatable, Sendable {
    /// A time in the middle, above a message that comes a while after the one before.
    case stamp(before: Int, time: Double)
    /// The name above a run of messages from one person.
    case who(before: Int, name: String, by: String?)
    case newMessages
    case message(ChatMessage, mine: Bool)
    /// Under a message that was tapped: when it was sent.
    case sent(Int, time: Double)
    /// Who has read as far as the message above.
    case seen(after: Int, names: [String])

    public var id: String {
        switch self {
        case .stamp(let id, _): return "stamp\(id)"
        case .who(let id, _, _): return "who\(id)"
        case .newMessages: return "new"
        case .message(let message, _): return "m\(message.id)"
        case .sent(let id, _): return "sent\(id)"
        case .seen(let id, _): return "seen\(id)"
        }
    }

    /// After a lull this long (in milliseconds) the time is shown.
    static let lull = 60.0 * 60 * 1000

    public static func rows(_ log: ChatLog, myName: String, seen: [String: Int], timesShown: Set<Int>,
                            isMine: (ChatMessage) -> Bool) -> [ChatRow] {
        var rows: [ChatRow] = []
        var lastName: String?
        var lastTime = 0.0
        var readers: [Int: [String]] = [:]
        for (name, id) in seen where name != myName { readers[id, default: []].append(name) }
        for message in log.messages {
            let mine = isMine(message)
            if message.time > 0, message.time - lastTime > lull {
                rows.append(.stamp(before: message.id, time: message.time))
                lastName = nil
            }
            if message.time > 0 { lastTime = message.time }
            if message.id == log.firstNew { rows.append(.newMessages) }
            if !message.isNote, !mine, message.name != lastName {
                rows.append(.who(before: message.id, name: message.name, by: message.by))
            }
            rows.append(.message(message, mine: mine))
            lastName = message.isNote ? nil : message.name
            if timesShown.contains(message.id) { rows.append(.sent(message.id, time: message.time)) }
            if let names = readers[message.id] { rows.append(.seen(after: message.id, names: names.sorted())) }
        }
        return rows
    }
}

public enum ChatWords {
    /// A time as the chat shows it: "9:23 AM" today, "Yesterday at 9:23 AM", the weekday for the
    /// rest of the last week, and the date before that (with the year if it is not this one).
    public static func stamp(_ milliseconds: Double, now: Date = Date(), calendar: Calendar = .current, locale: Locale = .current) -> String {
        let sent = Date(timeIntervalSince1970: milliseconds / 1000)
        func text(_ template: String) -> String {
            let format = DateFormatter()
            format.locale = locale
            format.calendar = calendar
            format.timeZone = calendar.timeZone
            format.setLocalizedDateFormatFromTemplate(template)
            return format.string(from: sent)
        }
        let clock = text("jmm")
        let days = calendar.dateComponents([.day], from: calendar.startOfDay(for: sent), to: calendar.startOfDay(for: now)).day ?? 0
        if days <= 0 { return clock }
        if days == 1 { return "Yesterday at \(clock)" }
        if days < 7 { return "\(text("EEE")) at \(clock)" }
        let sameYear = calendar.component(.year, from: sent) == calendar.component(.year, from: now)
        return "\(text(sameYear ? "MMMd" : "yMMMd")) at \(clock)"
    }

    public static func size(_ bytes: Int) -> String {
        bytes >= 1_048_576 ? String(format: "%.1f MB", Double(bytes) / 1_048_576) : "\(max(1, Int((Double(bytes) / 1024).rounded()))) KB"
    }

    public static func length(_ seconds: Int) -> String { String(format: "%d:%02d", seconds / 60, seconds % 60) }

    public static func typing(_ names: [String]) -> String? {
        guard let last = names.last else { return nil }
        return names.count == 1 ? "\(last) is typing…" : "\(names.dropLast().joined(separator: ", ")) and \(last) are typing…"
    }

    /// Where the web addresses are in a message.
    public static func links(in text: String) -> [Range<String.Index>] {
        guard let pattern = try? NSRegularExpression(pattern: #"https?://[^\s<>"']+[^\s<>"'.,;:!?)\]]"#) else { return [] }
        return pattern.matches(in: text, range: NSRange(text.startIndex..., in: text)).compactMap { Range($0.range, in: text) }
    }
}

/// The likes the like button can send, and the reactions a message can be given.
public enum Likes {
    public static let all = ["👍", "❤️", "👎", "💔"]
    public static let names = ["Thumbs up", "Heart", "Thumbs down", "Broken heart"]
    public static let reactions = ["❤️", "😆", "😮", "😢", "😡", "👍"]
    public static let reactionNames = ["Love", "Laugh", "Wow", "Sad", "Angry", "Like"]
    /// Holding the like grows it to this many times its size, over this many seconds; then it
    /// shakes for a moment, and pops.
    public static let largest = 3.0
    public static let growSeconds = 1.8
    public static let shakeSeconds = 0.9

    public static func size(heldFor seconds: Double) -> Double {
        min(largest, max(1, 1 + (largest - 1) * seconds / growSeconds))
    }
}

import CallCore
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// A room's chat: the messages, and the box to write in. It fills the screen outside a call and is
/// a panel beside the pictures in one.
struct ChatView: View {
    @EnvironmentObject private var app: AppModel
    @ObservedObject var room: RoomModel
    let isPanel: Bool
    let showMe: () -> Void

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Button(action: showMe) {
                    HStack(spacing: 8) {
                        if let face = room.myFace { Image(uiImage: face).resizable().scaledToFill().frame(width: 20, height: 20).clipShape(Circle()) }
                        Text(app.myName.isEmpty ? "Your name" : app.myName).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(Capsule().fill(Color.white.opacity(0.15)))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Your name and picture")
                Spacer()
                if isPanel { RoundButton(icon: .close, label: "Close the chat", size: 32) { room.chatOpen = false } }
            }
            .padding(.bottom, 6)
            ChatLogView(room: room)
            if let words = ChatWords.typing(room.typing) {
                Text(words).font(.system(size: 12)).italic().opacity(0.7).padding(.leading, 14).padding(.top, 4).frame(maxWidth: .infinity, alignment: .leading)
            }
            ChatBox(room: room, isPanel: isPanel)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .background(Theme.card)
        .clipShape(RoundedRectangle(cornerRadius: 28))
        .overlay(RoundedRectangle(cornerRadius: 28).stroke(Color.white.opacity(0.2)))
        .onAppear { room.wantMyFace() }
        .onChange(of: room.log.loaded) { _, _ in room.wantMyFace() }
    }
}

struct ChatLogView: View {
    @ObservedObject var room: RoomModel
    @State private var showsLatest = false
    private static let end = "end"

    var body: some View {
        ScrollViewReader { scroll in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 3) {
                    if room.log.hasOlder {
                        // Runs for as long as this is on screen, so a try that failed is made again.
                        ProgressView().frame(maxWidth: .infinity).padding(8).task {
                            while !Task.isCancelled {
                                if room.log.loaded, !room.atEnd {
                                    let first = room.log.firstId
                                    await room.loadOlder()
                                    // What was on screen stays where it was.
                                    if let first, room.log.firstId != first { scroll.scrollTo("m\(first)", anchor: .top) }
                                }
                                try? await Task.sleep(for: .milliseconds(700))
                            }
                        }
                    }
                    ForEach(room.rows) { row in
                        ChatRowView(room: room, row: row)
                    }
                    if room.likeHeldSince != nil { GrowingLike(room: room) }
                    Color.clear.frame(height: 1).id(Self.end)
                        .onAppear { room.atEnd = true; showsLatest = false }
                        .onDisappear { room.atEnd = false; showsLatest = true }
                }
            }
            .defaultScrollAnchor(.bottom)
            .scrollDismissesKeyboard(.interactively)
            .overlay { if room.log.loaded, room.log.messages.isEmpty { Text("No messages yet.").opacity(0.6) } }
            .overlay(alignment: .bottom) {
                if showsLatest, !room.log.messages.isEmpty {
                    Button { withAnimation { scroll.scrollTo(Self.end, anchor: .bottom) } } label: {
                        Text("↓ Latest messages").font(.system(size: 13)).padding(.horizontal, 14).padding(.vertical, 6).background(Capsule().fill(Theme.blue))
                    }
                    .buttonStyle(.plain)
                    .padding(.bottom, 6)
                }
            }
            .onChange(of: room.goTo) { _, id in
                guard let id else { return }
                room.goTo = nil
                withAnimation { if id == room.log.lastId { scroll.scrollTo(Self.end, anchor: .bottom) } else { scroll.scrollTo("m\(id)", anchor: .center) } }
            }
            .onChange(of: room.log.loaded) { _, _ in
                // A room opened with unread messages starts at the "New messages" line.
                if room.log.firstNew != nil { scroll.scrollTo(ChatRow.newMessages.id, anchor: .top) } else { scroll.scrollTo(Self.end, anchor: .bottom) }
            }
            .onChange(of: room.likeHeldSince) { _, held in if held != nil { scroll.scrollTo(Self.end, anchor: .bottom) } }
        }
    }
}

/// The like while its button is held: it grows where it will be once sent, then shakes.
struct GrowingLike: View {
    @ObservedObject var room: RoomModel

    var body: some View {
        TimelineView(.animation) { timeline in icon(at: timeline.date) }
    }

    private func icon(at now: Date) -> some View {
        let held: Double = now.timeIntervalSince(room.likeHeldSince ?? now)
        let shaking: Double = held - Likes.growSeconds
        let angle: Double = shaking > 0 ? 10 * sin(shaking * 1000 / 35) : 0
        return LikeIcon(like: room.like, size: CGFloat(40 * Likes.size(heldFor: held)))
            .rotationEffect(.degrees(angle))
            .frame(maxWidth: .infinity, alignment: .trailing)
    }
}

struct ChatRowView: View {
    @ObservedObject var room: RoomModel
    let row: ChatRow

    var body: some View {
        switch row {
        case .stamp(_, let time), .sent(_, let time):
            Text(ChatWords.stamp(time)).font(.system(size: 11)).textCase(.uppercase).opacity(0.6).padding(.top, 8).padding(.bottom, 4).frame(maxWidth: .infinity)
        case .who(_, let name, let mark):
            HStack(spacing: 5) {
                if let mark, let face = room.faces[mark] { Image(uiImage: face).resizable().scaledToFill().frame(width: 18, height: 18).clipShape(Circle()) }
                Text(name).font(.system(size: 12)).opacity(0.7)
            }
            .padding(.top, 6)
            .padding(.leading, 14)
            .onAppear { room.wantFace(of: mark) }
        case .newMessages:
            VStack(spacing: 4) {
                Rectangle().fill(Color(hex: 0xFF6B6B)).frame(height: 1)
                Text("New messages").font(.system(size: 12)).foregroundColor(Theme.problem)
            }
            .padding(.vertical, 6)
        case .seen(_, let names):
            HStack(spacing: 2) {
                ForEach(names.prefix(8), id: \.self) { name in
                    Text(String(name.prefix(1)).uppercased()).font(.system(size: 10)).frame(width: 16, height: 16).background(Circle().fill(Color.white.opacity(0.28)))
                }
            }
            .frame(maxWidth: .infinity, alignment: .trailing)
            .padding(.trailing, 6)
            .accessibilityLabel("Seen by \(names.joined(separator: ", "))")
        case .message(let message, let mine):
            MessageView(room: room, message: message, mine: mine)
        }
    }
}

struct MessageView: View {
    @ObservedObject var room: RoomModel
    let message: ChatMessage
    let mine: Bool

    var body: some View {
        if message.isNote {
            Text(message.text).font(.system(size: 13)).opacity(0.7).multilineTextAlignment(.center).padding(.vertical, 6).frame(maxWidth: .infinity)
        } else {
            VStack(alignment: mine ? .trailing : .leading, spacing: 0) {
                words
                    .scaleEffect(room.blinking == message.id ? 1.04 : 1)
                    .brightness(room.blinking == message.id ? 0.25 : 0)
                    .animation(.easeOut(duration: 0.4), value: room.blinking)
                    .onTapGesture { if message.file == nil { room.toggleTime(message.id) } }
                    .onLongPressGesture(minimumDuration: 0.4) { if !message.deleted { room.menuFor = message } }
                if !message.reactions.isEmpty { reactions }
            }
            .padding(mine ? .leading : .trailing, 56)
            .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
        }
    }

    @ViewBuilder
    private var words: some View {
        if message.deleted {
            Text(mine ? "You deleted a message" : "\(message.name) deleted a message")
                .font(.system(size: 14)).italic().opacity(0.6)
                .padding(.horizontal, 14).padding(.vertical, 6)
                .overlay(RoundedRectangle(cornerRadius: 20).stroke(Color.white.opacity(0.25)))
        } else if Likes.all.contains(message.text), message.file == nil {
            VStack(alignment: mine ? .trailing : .leading) {
                quote
                LikeIcon(like: message.text, size: 40 * min(Likes.largest, max(1, message.size)))
            }
            .accessibilityLabel(message.text)
        } else {
            VStack(alignment: .leading, spacing: 4) {
                quote
                if let file = message.file { AttachmentView(room: room, file: file) } else {
                    HStack(alignment: .lastTextBaseline, spacing: 8) {
                        Text(Self.linked(message.text)).font(.system(size: 16))
                        if message.edited { Text("edited").font(.system(size: 11)).opacity(0.65) }
                    }
                    if !ChatWords.links(in: message.text).isEmpty { LinkPreview(room: room, text: message.text) }
                }
            }
            .padding(.horizontal, message.file?.isPicture == true ? 4 : 14)
            .padding(.vertical, message.file?.isPicture == true ? 4 : 8)
            .background(RoundedRectangle(cornerRadius: 20).fill(mine ? Theme.blue : Color.white.opacity(0.19)))
        }
    }

    /// What a reply answers, small, above its own words. A tap goes to that message.
    @ViewBuilder
    private var quote: some View {
        if let reply = message.reply {
            HStack(spacing: 4) {
                Text("\(reply.name):")
                if Likes.all.contains(reply.text) { LikeIcon(like: reply.text, size: 14) } else { Text(reply.text) }
            }
            .font(.system(size: 13))
            .lineLimit(1)
            .opacity(0.8)
            .padding(.leading, 10)
            .overlay(alignment: .leading) { Rectangle().fill(Color.white.opacity(0.6)).frame(width: 2) }
            .onTapGesture { room.jump(to: reply.id) }
        }
    }

    /// Each kind once, then how many in all.
    private var reactions: some View {
        let given = message.reactions.sorted { $0.key < $1.key }.map(\.value)
        var kinds: [String] = []
        for kind in given where !kinds.contains(kind) { kinds.append(kind) }
        return HStack(spacing: 3) {
            ForEach(kinds, id: \.self) { ReactionIcon(kind: $0) }
            if given.count > 1 { Text("\(given.count)").font(.system(size: 12)) }
        }
        .padding(.horizontal, 7)
        .padding(.vertical, 3)
        .background(Capsule().fill(Color(hex: 0x2B3270)))
        .overlay(Capsule().stroke(Color.white.opacity(0.25)))
        .padding(.horizontal, 10)
        .padding(.top, -6)
        .onTapGesture { room.menuFor = message }
        .accessibilityLabel("Reactions from \(message.reactions.keys.sorted().joined(separator: ", "))")
    }

    static func linked(_ text: String) -> AttributedString {
        var whole = AttributedString()
        var at = text.startIndex
        for range in ChatWords.links(in: text) {
            whole += AttributedString(String(text[at..<range.lowerBound]))
            var link = AttributedString(String(text[range]))
            link.link = URL(string: String(text[range]))
            link.swiftUI.underlineStyle = Text.LineStyle.single
            whole += link
            at = range.upperBound
        }
        return whole + AttributedString(String(text[at...]))
    }
}

/// The title of the first web page a message names. The server looks it up, so nobody's phone
/// visits a link just because it was posted.
struct LinkPreview: View {
    @ObservedObject var room: RoomModel
    let text: String
    @State private var page: (title: String, site: String)?

    private var address: String? { ChatWords.links(in: text).first.map { String(text[$0]) } }

    var body: some View {
        // (Not a Group: with nothing in it yet, a Group would never start the task.)
        ZStack {
            if let page, let address, let url = URL(string: address) {
                Link(destination: url) {
                    VStack(alignment: .leading) {
                        Text(page.title).fontWeight(.semibold).lineLimit(2).multilineTextAlignment(.leading)
                        Text(page.site).font(.system(size: 12)).opacity(0.7)
                    }
                    .font(.system(size: 13))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(RoundedRectangle(cornerRadius: 6).fill(Color.black.opacity(0.18)))
                }
            }
        }
        .task(id: address) {
            guard let address, page == nil, let found = try? await room.client.pageTitle(of: address), !found.title.isEmpty else { return }
            page = found
        }
    }
}

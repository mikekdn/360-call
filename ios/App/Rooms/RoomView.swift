import CallCore
import SwiftUI

/// A room: its chat with the two green call buttons above it, or its call.
struct RoomView: View {
    @EnvironmentObject private var app: AppModel
    @EnvironmentObject private var cards: Cards
    @ObservedObject var room: RoomModel
    @State private var sharing: SharedItem?
    @State private var pickingFace = false

    var body: some View {
        ZStack {
            // The call stays underneath while its chat fills the screen, so nothing of it is lost.
            if let call = room.call {
                FloatingAnchor(floating: call.floating)
                CallView(room: room, call: call, showMenu: showMenu, showMe: showMe, share: shareLink)
                    .opacity(room.showsChatOnly ? 0 : 1)
                    .allowsHitTesting(!room.showsChatOnly)
            }
            if room.call == nil || room.showsChatOnly {
                VStack(spacing: 8) {
                    top
                    ChatView(room: room, isPanel: false, showMe: showMe)
                }
                .frame(maxWidth: 760)
                .padding(8)
                .background { if room.call != nil { Backdrop() } }
            }
            VStack {
                Spacer()
                StatusPill(text: room.status).padding(.bottom, 108)
            }
            if let message = room.menuFor { MessageMenu(room: room, message: message, share: share(file:)) }
        }
        .sheet(item: $sharing) { ShareSheet(items: $0.items) }
        .sheet(isPresented: $pickingFace) { PicturePicker { picture in if let picture { room.setMyFace(picture) } } }
    }

    private var top: some View {
        HStack(spacing: 10) {
            if room.call == nil {
                RoundButton(icon: .back, label: "Back to the list of rooms", size: 44) { app.leaveScreen() }
            }
            Button { showMenu() } label: {
                Text(room.title)
                    .font(.system(size: 16, weight: .bold))
                    .lineLimit(1)
                    .padding(.horizontal, 18)
                    .frame(height: 44)
                    .background(Capsule().fill(Color.white.opacity(0.3)))
            }
            .buttonStyle(.plain)
            .accessibilityLabel("This room: who is in the call, and sharing")
            Spacer(minLength: 0)
            callButtons
        }
        .padding(4)
    }

    /// Two green buttons, surrounded by a green bar while a call is going on in the room.
    @ViewBuilder
    private var callButtons: some View {
        if room.call != nil {
            Button { room.showsChatOnly = false } label: {
                Text("Back to the call").font(.system(size: 14, weight: .semibold)).padding(.horizontal, 18).frame(height: 44).background(Capsule().fill(Theme.live))
            }
            .buttonStyle(.plain)
        } else {
            HStack(spacing: 10) {
                if room.live > 0 {
                    Text("Call in progress").font(.system(size: 14, weight: .semibold)).lineLimit(1).padding(.leading, 12)
                        .onTapGesture { room.join(video: false) }
                        .accessibilityLabel(room.live == 1 ? "1 person is in the call" : "\(room.live) people are in the call")
                }
                RoundButton(icon: .camera, label: "Join the call with voice and video", size: 44, fill: Theme.join) { room.join(video: true) }
                RoundButton(icon: .call, label: "Join the call with voice", size: 44, fill: Theme.join) { room.join(video: false) }
            }
            .padding(room.live > 0 ? 4 : 0)
            .background(Capsule().fill(room.live > 0 ? Theme.live : .clear))
        }
    }

    // MARK: The room's menu

    private func showMenu() {
        var choices: [Card.Choice] = [
            .init(label: "Share the link to this room") { _ in cards.close(); shareLink() },
            .init(label: "Ring everyone") { _ in cards.close(); room.ringEveryone() },
        ]
        if let call = room.call, call.has360 { choices.append(.init(label: "Viewpoints") { _ in showViewpoints(call) }) }
        choices += [
            .init(label: "Search messages") { _ in askSearch() },
            .init(label: "Save the chat to a file") { _ in cards.close(); saveChat() },
            .init(label: "Change the like button") { _ in chooseLike() },
        ]
        let card = Card(title: room.title, text: "…", choices: choices)
        cards.show(card)
        Task {
            let people = try? await room.client.people()
            guard cards.card?.id == card.id else { return }
            guard let people else { cards.text = "Could not ask the server who is in the call."; return }
            let names = people.names.sorted { $0.key < $1.key }.map(\.value)
            cards.text = names.isEmpty ? "No one is in the call." : "In the call:\n" + names.map { "•  \($0)" }.joined(separator: "\n")
        }
    }

    private func shareLink() {
        Task {
            do {
                let key = try await room.client.linkKey()
                sharing = SharedItem(items: [RoomLink.share(server: room.client.server, room: room.client.room, linkKey: key)])
            } catch { room.say("Could not reach the server.") }
        }
    }

    private func share(file: ChatMessage.File) {
        Task { if let place = await room.localCopy(of: file) { sharing = SharedItem(items: [place]) } }
    }

    private func saveChat() {
        Task {
            do {
                let place = FileManager.default.temporaryDirectory.appendingPathComponent("chat-\(room.client.room).txt")
                try await room.client.wholeChat().write(to: place, options: .atomic)
                sharing = SharedItem(items: [place])
            } catch { room.say("The chat could not be saved.") }
        }
    }

    private func chooseLike() {
        cards.show(Card(choices: zip(Likes.all, Likes.names).map { like, name in
            .init(label: name, like: like, chosen: like == room.like) { _ in
                app.update(room.id) { $0.like = like }
                room.objectWillChange.send()
                cards.close()
            }
        }))
    }

    private func askSearch() {
        cards.show(Card(title: "Search messages", inputs: [.init(hint: "Words to find", longest: 80)], choices: [
            .init(label: "Search", style: .main) { typed in
                guard !typed[0].isEmpty else { return }
                Task {
                    guard let found = try? await room.client.searchChat(typed[0]) else { cards.problem = "The server could not be reached."; return }
                    guard !found.isEmpty else { cards.problem = "Nothing found."; return }
                    cards.show(Card(title: found.count == 1 ? "1 message" : "\(found.count) messages", choices: found.map { message in
                        .init(label: "\(message.name): \(message.text)") { _ in
                            cards.close()
                            room.jump(to: message.id)
                        }
                    }))
                }
            },
        ]))
    }

    /// Saved viewpoints of the 360 view. A tap turns the view there, for everyone.
    private func showViewpoints(_ call: CallModel) {
        Task {
            let spots = (try? await room.client.viewpoints()) ?? []
            var choices: [Card.Choice] = spots.map { spot in
                .init(label: spot.name) { _ in cards.close(); call.look(at: spot) }
            }
            choices.append(.init(label: "Save this view", style: .main) { _ in askViewpoint(call) })
            if !spots.isEmpty {
                choices.append(.init(label: "Remove a viewpoint") { _ in
                    cards.show(Card(title: "Remove a viewpoint", choices: spots.map { spot in
                        .init(label: spot.name, style: .danger) { _ in
                            Task {
                                _ = try? await room.client.removeViewpoint(spot.name)
                                showViewpoints(call)
                            }
                        }
                    }))
                })
            }
            cards.show(Card(title: "Viewpoints", text: spots.isEmpty ? "None saved yet. Turn the view to a place worth coming back to and save it." : "", choices: choices))
        }
    }

    private func askViewpoint(_ call: CallModel) {
        cards.show(Card(title: "Save this view", inputs: [.init(hint: "Name, such as crib or door", longest: 24)], choices: [
            .init(label: "Save", style: .main) { typed in
                guard !typed[0].isEmpty else { return }
                let aim = call.looking
                Task {
                    do {
                        try await room.client.saveViewpoint(typed[0], yaw: aim.yaw, pitch: aim.pitch)
                        showViewpoints(call)
                    } catch { cards.problem = ((error as? CallError) ?? .unreachable).words(usual: "It could not be saved.") }
                }
            },
        ]))
    }

    /// This person's own card.
    private func showMe() {
        cards.show(Card(title: app.myName.isEmpty ? "You" : app.myName, choices: [
            .init(label: "Set your picture") { _ in cards.close(); pickingFace = true },
            .init(label: "Change name") { _ in app.askName() },
            .init(label: "Permissions") { _ in
                cards.close()
                if let settings = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(settings) }
            },
        ]))
    }
}

struct SharedItem: Identifiable {
    let id = UUID()
    let items: [Any]
}

/// The phone's share sheet, which also saves a picture or a file.
struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

/// What the app has to say, in a pill above the buttons.
struct StatusPill: View {
    let text: String

    var body: some View {
        Text(text)
            .multilineTextAlignment(.center)
            .padding(.horizontal, 16)
            .padding(.vertical, 8)
            .background(RoundedRectangle(cornerRadius: 18).fill(Color.black.opacity(0.55)))
            .padding(.horizontal, 24)
            .opacity(text.isEmpty ? 0 : 1)
            .animation(.easeOut(duration: 0.3), value: text)
            .allowsHitTesting(false)
    }
}

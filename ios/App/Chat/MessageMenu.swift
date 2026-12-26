import CallCore
import SwiftUI

/// A message's menu, from a long press: the reactions in a pill, and what can be done with the
/// message along the bottom of the screen.
struct MessageMenu: View {
    @EnvironmentObject private var app: AppModel
    @EnvironmentObject private var cards: Cards
    @ObservedObject var room: RoomModel
    let message: ChatMessage
    let share: (ChatMessage.File) -> Void

    private var mine: Bool { room.isMine(message) }
    private var isWords: Bool { message.file == nil && !message.text.isEmpty }
    private var otherRooms: [SavedRoom] { app.rooms.filter { $0.id != room.id } }

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black.opacity(0.45).ignoresSafeArea().onTapGesture { close() }
            VStack(spacing: 14) {
                HStack(spacing: 4) {
                    ForEach(Array(zip(Likes.reactions, Likes.reactionNames)), id: \.0) { kind, name in
                        Button {
                            room.react(to: message, with: kind)
                            close()
                        } label: {
                            ReactionIcon(kind: kind, size: 30)
                                .frame(width: 44, height: 44)
                                .background(Circle().fill(Color.white.opacity(message.reactions[app.myName] == kind ? 0.3 : 0)))
                        }
                        .accessibilityLabel(name)
                    }
                }
                .padding(6)
                .background(Capsule().fill(Theme.card))
                .overlay(Capsule().stroke(Color.white.opacity(0.2)))
                HStack {
                    action(.reply, "Reply") { room.reply(to: message) }
                    if isWords {
                        action(.copy, "Copy") {
                            UIPasteboard.general.string = message.text
                            room.say("Copied.")
                        }
                    }
                    if let file = message.file { action(.save, "Save") { share(file) } }
                    if !otherRooms.isEmpty { action(.forward, "Forward") { askForward() } }
                    if mine, isWords, !Likes.all.contains(message.text) { action(.edit, "Edit") { room.edit(message) } }
                    if mine { action(.delete, "Delete", color: Color(hex: 0xFF3B30)) { room.delete(message) } }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 12)
                .background(Theme.card.ignoresSafeArea())
            }
        }
        .buttonStyle(.plain)
    }

    private func close() { room.menuFor = nil }

    private func action(_ icon: Icon, _ label: String, color: Color = Color(hex: 0x2F7BFF), _ act: @escaping () -> Void) -> some View {
        Button {
            close()
            act()
        } label: {
            VStack(spacing: 4) {
                PathShape(icon.rawValue).fill(color).frame(width: 28, height: 28)
                Text(label).font(.system(size: 14))
            }
            .frame(maxWidth: .infinity)
            .contentShape(Rectangle())
        }
    }

    private func askForward() {
        cards.show(Card(title: "Forward to", choices: otherRooms.prefix(8).map { other in
            .init(label: other.title) { _ in
                cards.close()
                room.forward(message, to: other)
            }
        }))
    }
}

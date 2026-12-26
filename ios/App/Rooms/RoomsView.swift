import CallCore
import SwiftUI

/// The rooms this phone has joined.
struct RoomsView: View {
    @EnvironmentObject private var app: AppModel
    @EnvironmentObject private var cards: Cards

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Spacer()
                RoundButton(icon: .add, label: "Join a room", size: 44) { app.showAdd() }
            }
            .padding(12)
            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Rooms").font(.system(size: 24, weight: .bold)).padding(.horizontal, 6).padding(.bottom, 6)
                    if app.rooms.isEmpty {
                        Text("No rooms yet. Ask for a room's link, then press the plus to join it.").opacity(0.75).padding(.horizontal, 6)
                    }
                    ForEach(app.rooms) { room in
                        HStack(spacing: 8) {
                            Button { app.enter(room) } label: { row(room) }
                            Button { showOptions(room) } label: {
                                Text("⋯").font(.system(size: 18)).frame(width: 56, height: 56).background(Capsule().fill(Color.white.opacity(0.15)))
                            }
                            .accessibilityLabel("More about room \(room.title)")
                        }
                        .buttonStyle(.plain)
                    }
                }
                .frame(maxWidth: 520)
                .padding(.horizontal, 16)
                .padding(.bottom, 24)
            }
            .refreshable { app.refreshRooms() }
        }
        .onAppear { app.refreshRooms() }
    }

    private func row(_ room: SavedRoom) -> some View {
        let news = app.news[room.id] ?? RoomNews()
        return HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text(room.title).font(.system(size: 18)).lineLimit(1)
                if news.live > 0 {
                    Text("Call in progress").font(.system(size: 12, weight: .semibold)).foregroundColor(Theme.go)
                } else if !news.last.isEmpty {
                    Text(news.last).font(.system(size: 12)).opacity(0.65).lineLimit(1)
                }
            }
            Spacer(minLength: 8)
            if news.unread > 0 {
                Text(news.unread > 99 ? "99+" : "\(news.unread)")
                    .font(.system(size: 12))
                    .padding(.horizontal, 6)
                    .frame(minWidth: 24, minHeight: 24)
                    .background(Capsule().fill(Theme.blue))
            }
        }
        .padding(.horizontal, 20)
        .frame(maxWidth: .infinity, minHeight: 56)
        .background(Capsule().fill(Color.white.opacity(0.15)))
        .contentShape(Capsule())
    }

    private func showOptions(_ room: SavedRoom) {
        cards.show(Card(title: room.title, choices: [
            .init(label: room.notify ? "Turn notifications off" : "Turn notifications on") { _ in
                app.update(room.id) { $0.notify.toggle() }
                cards.close()
            },
            .init(label: "Phone to Phone: Host") { _ in startDirect(room, code: nil) },
            .init(label: "Phone to Phone: Join") { _ in askCode(room) },
            .init(label: "Leave Room", style: .danger) { _ in
                app.forget(room)
                cards.close()
            },
        ]))
    }

    private func askCode(_ room: SavedRoom) {
        cards.show(Card(title: "Phone to Phone", inputs: [.init(hint: "Code: six digits", longest: 6)], choices: [
            .init(label: "Join", style: .main) { typed in
                if typed[0].count == 6, typed[0].allSatisfy(\.isNumber) { startDirect(room, code: typed[0]) } else { cards.problem = "The code is six digits." }
            },
        ]))
    }

    private func startDirect(_ room: SavedRoom, code: String?) {
        cards.close()
        app.direct = DirectCall(room: room, code: code, myName: app.myName)
    }
}

/// A call straight between two phones, on a screen of its own.
struct DirectCallView: View {
    @EnvironmentObject private var app: AppModel
    @ObservedObject var call: DirectCall
    @State private var typed = ""

    var body: some View {
        ZStack {
            Color(hex: 0x0B0F1E).ignoresSafeArea()
            if let picture = call.theirPicture { VideoView(track: picture, fills: false).ignoresSafeArea() }
            VStack {
                HStack {
                    Spacer()
                    if let picture = call.myPicture {
                        VideoView(track: picture)
                            .mirrored(true)
                            .frame(width: 120, height: 160)
                            .clipShape(RoundedRectangle(cornerRadius: 16))
                    }
                }
                .padding(14)
                Spacer()
                if !call.words.isEmpty {
                    Text(call.words)
                        .font(.system(size: 20))
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 20)
                        .padding(.vertical, 12)
                        .background(RoundedRectangle(cornerRadius: 20).fill(Color.black.opacity(0.5)))
                }
                if let code = call.code {
                    ShareLink(item: "Join my 360 Call with the code \(code)") {
                        Text("Share the code").padding(.horizontal, 20).frame(height: 44).background(Capsule().fill(Color.white.opacity(0.15)))
                    }
                }
                Spacer()
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(call.lines.suffix(6)) { line in
                        Text(line.mine ? line.text : "\(line.name): \(line.text)")
                            .font(.system(size: 14))
                            .padding(.horizontal, 13)
                            .padding(.vertical, 7)
                            .background(RoundedRectangle(cornerRadius: 18).fill(line.mine ? Theme.blue : Color(hex: 0x3C4050, opacity: 0.9)))
                            .frame(maxWidth: .infinity, alignment: line.mine ? .trailing : .leading)
                    }
                    TextField("", text: $typed, prompt: Text("Message").foregroundColor(.white.opacity(0.6)))
                        .submitLabel(.send)
                        .onSubmit {
                            let text = typed.trimmingCharacters(in: .whitespacesAndNewlines)
                            if !text.isEmpty, call.send(text) { typed = "" }
                        }
                        .padding(.horizontal, 16)
                        .frame(height: 40)
                        .background(Capsule().fill(Color.white.opacity(0.14)))
                }
                .frame(maxWidth: 320)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 14)
                HStack(spacing: 14) {
                    RoundButton(icon: call.isTalking ? .mic : .micOff, label: call.isTalking ? "Mute" : "Unmute", off: !call.isTalking) { call.toggleTalking() }
                    RoundButton(icon: call.isSharingCamera ? .camera : .cameraOff, label: call.isSharingCamera ? "Stop camera" : "Share camera",
                                off: !call.isSharingCamera) { call.toggleCamera() }
                    RoundButton(icon: .endCall, label: "End the call", size: 64, fill: Theme.end) {
                        call.end()
                        app.direct = nil
                    }
                }
                .padding(.vertical, 14)
            }
        }
    }
}

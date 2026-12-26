import AVKit
import CallCore
import SwiftUI

/// A file in the chat: a picture, a voice message, a video, or a name to tap.
struct AttachmentView: View {
    @ObservedObject var room: RoomModel
    let file: ChatMessage.File
    @State private var picture: UIImage?
    @State private var isOpen = false
    @State private var movie: SharedItem?
    @State private var shared: SharedItem?
    @State private var isGetting = false

    var body: some View {
        Group {
            if let voice = file.voice {
                VoiceView(room: room, file: file, seconds: voice)
            } else if file.isPicture {
                // (Taps, not buttons: a button would swallow the long press that opens the message's menu.)
                Group {
                    if let picture {
                        Image(uiImage: picture).resizable().scaledToFit().frame(maxWidth: 240, maxHeight: 240).clipShape(RoundedRectangle(cornerRadius: 16))
                    } else {
                        Text("📎 \(file.name)").padding(10)
                    }
                }
                .onTapGesture { if picture != nil { isOpen = true } }
                .accessibilityAddTraits(.isButton)
                .accessibilityLabel(file.name)
                .task { if picture == nil, let data = try? await room.data(of: file) { picture = UIImage(data: data) } }
            } else {
                Text(isGetting ? "Getting \(file.isVideo ? "the video" : "the file")…" : "\(file.isVideo ? "▶" : "📎") \(file.name) (\(ChatWords.size(file.size)))")
                    .underline()
                    .multilineTextAlignment(.leading)
                    .onTapGesture { open() }
                    .accessibilityAddTraits(.isButton)
            }
        }
        .fullScreenCover(isPresented: $isOpen) { PictureViewer(room: room, first: file) }
        .fullScreenCover(item: $movie) { item in MovieView(place: item.items.first as? URL, inCall: room.call != nil) }
        .sheet(item: $shared) { ShareSheet(items: $0.items) }
    }

    private func open() {
        guard !isGetting else { return }
        isGetting = true
        Task {
            let place = await room.localCopy(of: file)
            isGetting = false
            guard let place else { return }
            // (WebM, which some browsers record, is not something iPhones play: it can still be saved.)
            if file.isVideo, file.type != "video/webm" { movie = SharedItem(items: [place]) } else { shared = SharedItem(items: [place]) }
        }
    }
}

struct MovieView: View {
    let place: URL?
    let inCall: Bool
    @Environment(\.dismiss) private var dismiss
    @State private var player: AVPlayer?

    var body: some View {
        ZStack(alignment: .topTrailing) {
            Color.black.ignoresSafeArea()
            if let player { VideoPlayer(player: player) }
            RoundButton(icon: .close, label: "Close", size: 44) { dismiss() }.padding(12)
        }
        .onAppear {
            guard let place else { return }
            // Heard even when the phone is on silent, as it was asked for. In a call the sound is already set up.
            if !inCall { try? AVAudioSession.sharedInstance().setCategory(.playback) }
            player = AVPlayer(url: place)
            player?.play()
        }
        .onDisappear {
            player?.pause()
            if !inCall { try? AVAudioSession.sharedInstance().setCategory(.ambient) }
        }
    }
}

/// A voice message: a tap plays it, another stops it.
struct VoiceView: View {
    @ObservedObject var room: RoomModel
    let file: ChatMessage.File
    let seconds: Int
    @State private var player: AVAudioPlayer?
    @State private var isPlaying = false

    var body: some View {
        Text("\(isPlaying ? "❚❚" : "▶") Voice message \(ChatWords.length(seconds))")
            .monospacedDigit()
            .onTapGesture { toggle() }
            .accessibilityAddTraits(.isButton)
        .onDisappear { player?.stop() }
    }

    private func toggle() {
        if isPlaying { player?.stop(); isPlaying = false; return }
        Task {
            guard let data = try? await room.data(of: file) else { return room.say("Could not play that voice message.") }
            guard let made = try? AVAudioPlayer(data: data) else {
                return room.say(file.type == "audio/webm" ? "That voice message was recorded in a browser, in a form iPhones cannot play." : "Could not play that voice message.")
            }
            // Heard even when the phone is on silent, as it was asked for. In a call the sound is already set up.
            if room.call == nil { try? AVAudioSession.sharedInstance().setCategory(.playback) }
            player = made
            isPlaying = true
            made.play()
            while made.isPlaying { try? await Task.sleep(for: .milliseconds(200)) }
            if player === made { isPlaying = false }
            if room.call == nil { try? AVAudioSession.sharedInstance().setCategory(.ambient) }
        }
    }
}

/// A picture from the chat over the whole screen, with the room's other pictures a swipe away.
struct PictureViewer: View {
    @ObservedObject var room: RoomModel
    let first: ChatMessage.File
    @Environment(\.dismiss) private var dismiss
    @State private var at = ""
    @State private var shared: SharedItem?

    private var pictures: [ChatMessage.File] { room.log.messages.compactMap(\.file).filter(\.isPicture) }

    var body: some View {
        VStack(spacing: 0) {
            TabView(selection: $at) {
                ForEach(pictures, id: \.id) { file in ZoomedPicture(room: room, file: file).tag(file.id) }
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
            HStack(spacing: 10) {
                Text(pictures.first { $0.id == at }?.name ?? "").font(.system(size: 13)).lineLimit(1).opacity(0.75)
                Spacer()
                Button("Save") {
                    guard let file = pictures.first(where: { $0.id == at }) else { return }
                    Task { if let place = await room.localCopy(of: file) { shared = SharedItem(items: [place]) } }
                }
                .padding(.horizontal, 16)
                .frame(height: 44)
                .background(Capsule().fill(Color.white.opacity(0.15)))
                RoundButton(icon: .close, label: "Close", size: 44) { dismiss() }
            }
            .padding(12)
        }
        .foregroundColor(.white)
        .background(Color.black.ignoresSafeArea())
        .onAppear { at = first.id }
        .sheet(item: $shared) { ShareSheet(items: $0.items) }
    }
}

struct ZoomedPicture: View {
    @ObservedObject var room: RoomModel
    let file: ChatMessage.File
    @State private var picture: UIImage?
    @State private var isClose = false

    var body: some View {
        GeometryReader { space in
            ScrollView(isClose ? [.horizontal, .vertical] : []) {
                Group {
                    if let picture { Image(uiImage: picture).resizable().scaledToFit() } else { ProgressView() }
                }
                .frame(width: space.size.width * (isClose ? 2.5 : 1), height: space.size.height * (isClose ? 2.5 : 1))
                .onTapGesture(count: 2) { withAnimation { isClose.toggle() } }
            }
        }
        .task { if picture == nil, let data = try? await room.data(of: file) { picture = UIImage(data: data) } }
    }
}

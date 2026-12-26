import AVFoundation
import CallCore
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// The box to write in, with what can be attached beside it. One button does two jobs: a like
/// while nothing is typed, Send once there is text.
struct ChatBox: View {
    @ObservedObject var room: RoomModel
    let isPanel: Bool

    @FocusState private var writing: Bool
    @State private var pickingFile = false
    @State private var pickingPicture = false
    @State private var picked: PhotosPickerItem?
    @State private var takingPhoto = false
    @StateObject private var voice = VoiceRecorder()

    private var hasText: Bool { !room.draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        VStack(spacing: 6) {
            if let bar = barText {
                HStack(spacing: 8) {
                    Text(bar).font(.system(size: 13)).lineLimit(1).opacity(0.85)
                    Spacer()
                    RoundButton(icon: .close, label: "Stop replying", size: 28) { room.reply(to: nil) }
                }
                .padding(.leading, 14)
                .padding([.vertical, .trailing], 6)
                .background(RoundedRectangle(cornerRadius: 16).fill(Color.white.opacity(0.12)))
            }
            // Beside a call the box is narrow, so the words have a row to themselves.
            if isPanel {
                field
                HStack(spacing: 8) {
                    attachments
                    Spacer()
                    sendButton
                }
            } else {
                HStack(spacing: 8) {
                    if !writing || !hasText { attachments }
                    field
                    sendButton
                }
            }
        }
        .padding(.top, 6)
        .onChange(of: room.replyingTo?.id) { _, id in if id != nil { writing = true } }
        .onChange(of: room.editing?.id) { _, id in if id != nil { writing = true } }
        .photosPicker(isPresented: $pickingPicture, selection: $picked, matching: .any(of: [.images, .videos]))
        .onChange(of: picked) { _, item in
            guard let item else { return }
            picked = nil
            Task { await send(item) }
        }
        .fileImporter(isPresented: $pickingFile, allowedContentTypes: [.item]) { result in
            if case .success(let place) = result { Task { await send(place) } }
        }
        .fullScreenCover(isPresented: $takingPhoto) {
            CameraPicker { taken in Task { await send(taken) } }.ignoresSafeArea()
        }
    }

    private var barText: String? {
        if room.editing != nil { return "Changing your message" }
        guard let answered = room.replyingTo else { return nil }
        return "Replying to \(room.isMine(answered) ? "yourself" : answered.name): \(answered.file.map { "📎 \($0.name)" } ?? answered.text)"
    }

    private var field: some View {
        TextField("", text: $room.draft, prompt: Text("Message").foregroundColor(.white.opacity(0.6)))
            .focused($writing)
            .submitLabel(.send)
            .onSubmit {
                room.send()
                writing = true
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 10)
            .background(Capsule().fill(Color.white.opacity(0.15)))
    }

    @ViewBuilder
    private var attachments: some View {
        Menu {
            Button("Photo or video") { pickingPicture = true }
            Button("File") { pickingFile = true }
        } label: { small(.attach) }
            .accessibilityLabel("Attach a file or picture")
        if UIImagePickerController.isSourceTypeAvailable(.camera) {
            Button { takePhoto() } label: { small(.photo) }.buttonStyle(.plain).accessibilityLabel("Take a photo or a short video and send it")
        }
        // Held to record and let go to send; sliding away before letting go throws it away.
        small(.mic)
            .background(Circle().fill(voice.isRecording ? Theme.end : .clear))
            .scaleEffect(voice.isRecording ? 1.15 : 1)
            .gesture(DragGesture(minimumDistance: 0)
                .updating($micDown) { _, down, _ in down = true }
                .onChanged { _ in if !voice.isHeld { startVoice() } }
                .onEnded { stopVoice(send: abs($0.translation.width) < 50 && abs($0.translation.height) < 50) })
            // iOS may take the touch away (a phone call, a question on screen): then nothing is sent.
            .onChange(of: micDown) { _, down in if !down, voice.isHeld { stopVoice(send: false) } }
            .accessibilityLabel("Hold to record a voice message")
    }

    private func small(_ icon: Icon) -> some View {
        PathShape(icon.rawValue).fill(.white).frame(width: 20, height: 20).frame(width: 36, height: 36).background(Circle().fill(Color.white.opacity(0.14)))
    }

    @ViewBuilder
    private var sendButton: some View {
        if hasText {
            Button { room.send() } label: { small(.send) }.buttonStyle(.plain).accessibilityLabel("Send")
        } else {
            LikeIcon(like: room.like, size: 24)
                .frame(width: 44, height: 40)
                .background(Capsule().fill(Color.white.opacity(0.14)))
                .gesture(DragGesture(minimumDistance: 0).updating($likeDown) { _, down, _ in down = true }.onChanged { _ in press() }.onEnded { _ in letGo() })
                .onChange(of: likeDown) { _, down in
                    guard !down, pressed else { return }
                    pressed = false
                    room.letGoOfLike(send: false)
                }
                .accessibilityLabel("Send a like")
                .accessibilityAddTraits(.isButton)
                .accessibilityAction { room.holdLike(); room.letGoOfLike(send: true) }
        }
    }

    // A like that popped must not start again while the finger is still down.
    @State private var pressed = false
    // These fall back to false however the touch ends, also when iOS takes it away.
    @GestureState private var likeDown = false
    @GestureState private var micDown = false

    private func press() {
        guard !pressed else { return }
        pressed = true
        room.holdLike()
    }

    private func letGo() {
        pressed = false
        room.letGoOfLike(send: true)
    }

    // MARK: Voice messages

    private func startVoice() {
        Task {
            if await voice.start(inCall: room.call != nil) { room.say("Recording… let go to send, slide away to cancel.") } else if voice.wasRefused {
                room.say("The microphone is not allowed, so nothing can be recorded.")
            } else if voice.wasAsked { room.say("Now hold the microphone to record a voice message.") }
        }
    }

    private func stopVoice(send: Bool) {
        guard let (place, seconds) = voice.stop() else { return }
        guard send, seconds >= 0.7 else {
            try? FileManager.default.removeItem(at: place)
            return room.say(send ? "Hold the microphone to record a voice message." : "Recording thrown away.")
        }
        Task {
            await room.sendFile(place, called: "voice.m4a", type: "audio/mp4", voice: max(1, Int(seconds.rounded())))
            try? FileManager.default.removeItem(at: place)
        }
    }

    // MARK: Files

    private func takePhoto() {
        // The camera is one at a time: sharing it in the call has to stop first.
        guard room.call?.isSharingCamera != true else { return room.say("Stop sharing your camera in the call first.") }
        takingPhoto = true
    }

    private static let stamp: () -> String = {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "yyyyMMdd-HHmmss"
        return format.string(from: Date())
    }

    private func send(_ item: PhotosPickerItem) async {
        if item.supportedContentTypes.contains(where: { $0.conforms(to: .movie) }) {
            room.say("Getting the video…")
            guard let movie = try? await item.loadTransferable(type: PickedMovie.self) else { return room.say("That video could not be read.") }
            await send(.video(movie.place))
        } else if let data = try? await item.loadTransferable(type: Data.self), let picture = UIImage(data: data) {
            await send(.photo(picture))
        } else { room.say("That picture could not be read.") }
    }

    private func send(_ taken: Taken) async {
        switch taken {
        case .photo(let picture):
            // Always as a JPEG, which everyone's phone and browser can show. It carries no place or date.
            guard let jpeg = picture.jpegData(compressionQuality: 0.9) else { return room.say("That picture could not be read.") }
            let place = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".jpg")
            guard (try? jpeg.write(to: place)) != nil else { return }
            await room.sendFile(place, called: "photo-\(Self.stamp()).jpg", type: "image/jpeg")
            try? FileManager.default.removeItem(at: place)
        case .video(let movie):
            room.say("Getting the video ready…")
            let made = await Movies.asMP4(movie)
            try? FileManager.default.removeItem(at: movie) // a copy of the app's own
            guard let place = made else { return room.say("That video could not be read.") }
            await room.sendFile(place, called: "video-\(Self.stamp()).mp4", type: "video/mp4")
            try? FileManager.default.removeItem(at: place)
        }
    }

    private func send(_ place: URL) async {
        let open = place.startAccessingSecurityScopedResource()
        defer { if open { place.stopAccessingSecurityScopedResource() } }
        let type = UTType(filenameExtension: place.pathExtension)?.preferredMIMEType ?? "application/octet-stream"
        await room.sendFile(place, called: place.lastPathComponent, type: type)
    }
}

/// A video from the phone's library, copied to where the app can read it.
struct PickedMovie: Transferable {
    let place: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(contentType: .movie) { SentTransferredFile($0.place) } importing: { received in
            let copy = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + "." + received.file.pathExtension)
            try FileManager.default.copyItem(at: received.file, to: copy)
            return PickedMovie(place: copy)
        }
    }
}

enum Movies {
    /// Makes an ordinary H.264 mp4, which browsers and Android phones can play too.
    static func asMP4(_ movie: URL) async -> URL? {
        let place = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mp4")
        guard let making = AVAssetExportSession(asset: AVURLAsset(url: movie), presetName: AVAssetExportPreset1280x720) else { return nil }
        making.outputURL = place
        making.outputFileType = .mp4
        making.shouldOptimizeForNetworkUse = true
        making.metadata = [] // no place where it was filmed
        await making.export()
        return making.status == .completed ? place : nil
    }
}

enum Taken {
    case photo(UIImage)
    case video(URL)
}

/// The phone's own camera screen, for a photo or a video of up to 30 seconds.
struct CameraPicker: UIViewControllerRepresentable {
    let done: (Taken) -> Void
    @Environment(\.dismiss) private var dismiss

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let camera = UIImagePickerController()
        camera.sourceType = .camera
        camera.mediaTypes = [UTType.image.identifier, UTType.movie.identifier]
        camera.videoMaximumDuration = 30
        camera.delegate = context.coordinator
        return camera
    }

    func updateUIViewController(_ camera: UIImagePickerController, context: Context) {}

    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        private let picker: CameraPicker
        init(_ picker: CameraPicker) { self.picker = picker }

        func imagePickerController(_ camera: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            picker.dismiss()
            if let movie = info[.mediaURL] as? URL { picker.done(.video(movie)) } else if let photo = info[.originalImage] as? UIImage { picker.done(.photo(photo)) }
        }

        func imagePickerControllerDidCancel(_ camera: UIImagePickerController) { picker.dismiss() }
    }
}

/// Picks one picture from the phone's library.
struct PicturePicker: View {
    let done: (UIImage?) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var picked: PhotosPickerItem?

    var body: some View {
        VStack(spacing: 20) {
            Text("Set your picture").font(.system(size: 20, weight: .bold))
            PhotosPicker(selection: $picked, matching: .images) {
                Text("Choose a photo").fontWeight(.semibold).padding(.horizontal, 24).frame(height: 48).background(Capsule().fill(Theme.go))
            }
        }
        .presentationDetents([.height(200)])
        .onChange(of: picked) { _, item in
            guard let item else { return }
            Task {
                let data = try? await item.loadTransferable(type: Data.self)
                done(data.flatMap { UIImage(data: $0) })
                dismiss()
            }
        }
    }
}

/// Records a voice message while its button is held.
@MainActor
final class VoiceRecorder: ObservableObject {
    @Published private(set) var isRecording = false
    /// The button is down; the microphone may still be being asked for.
    private(set) var isHeld = false
    private(set) var wasRefused = false
    /// This time went to iOS asking about the microphone.
    private(set) var wasAsked = false
    private var recorder: AVAudioRecorder?
    private var startedAt = Date()
    private var inCall = false

    /// True once it is recording. False if the button was let go first, or it cannot record.
    func start(inCall: Bool) async -> Bool {
        isHeld = true
        self.inCall = inCall
        // The question takes the finger off the button, so recording waits for the next press.
        wasAsked = AVCaptureDevice.authorizationStatus(for: .audio) == .notDetermined
        wasRefused = !(await AVCaptureDevice.requestAccess(for: .audio))
        if wasAsked { isHeld = false }
        guard isHeld, !wasRefused else { return false }
        // In a call the phone's sound is already set up for the microphone.
        if !inCall {
            try? AVAudioSession.sharedInstance().setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
            try? AVAudioSession.sharedInstance().setActive(true)
        }
        let place = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".m4a")
        let settings: [String: Any] = [AVFormatIDKey: Int(kAudioFormatMPEG4AAC), AVSampleRateKey: 44100, AVNumberOfChannelsKey: 1, AVEncoderBitRateKey: 64000]
        guard let made = try? AVAudioRecorder(url: place, settings: settings), made.record() else { return false }
        recorder = made
        startedAt = Date()
        isRecording = true
        return true
    }

    /// Gives the recording and how many seconds it runs.
    func stop() -> (place: URL, seconds: Double)? {
        isHeld = false
        isRecording = false
        guard let recorder else { return nil }
        self.recorder = nil
        recorder.stop()
        if !inCall { try? AVAudioSession.sharedInstance().setCategory(.ambient) }
        return (recorder.url, Date().timeIntervalSince(startedAt))
    }
}

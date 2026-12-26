import AVFoundation
import CallCore
import SwiftUI
import WebRTC

/// A call straight between two phones: sound, pictures and chat go from one to the other and
/// through no server. The server only passes the introduction, under a six-digit code in this
/// room. The web page's and the Android app's "Phone to Phone" speak the same way.
@MainActor
final class DirectCall: NSObject, ObservableObject {
    struct Line: Identifiable {
        let id = UUID()
        let name: String
        let text: String
        let mine: Bool
    }

    @Published private(set) var words = "Connecting…"
    @Published private(set) var code: String?
    @Published private(set) var lines: [Line] = []
    @Published private(set) var isTalking = false
    @Published private(set) var isSharingCamera = false
    @Published private(set) var isConnected = false
    @Published private(set) var theirPicture: RTCVideoTrack?
    @Published private(set) var myPicture: RTCVideoTrack?

    private let client: RoomClient
    private let roomTitle: String
    private let myName: String
    private var link: PeerLink?
    private var channel: RTCDataChannel?
    private var camera: CameraSource?
    private var microphone: RTCAudioTrack?
    private var running: Task<Void, Never>?
    private var soundTurn = 0

    /// Hosts a call, or with a code joins one.
    init(room: SavedRoom, code: String?, myName: String) {
        client = room.client
        roomTitle = room.title
        self.myName = myName.isEmpty ? "Someone" : myName
        super.init()
        UIApplication.shared.isIdleTimerDisabled = true
        running = Task {
            // Asked for up front so that the buttons work at once; the call goes ahead whatever the answer.
            let hears = await AVCaptureDevice.requestAccess(for: .audio)
            guard !Task.isCancelled else { return }
            soundTurn = MediaEngine.startSound(microphone: hears)
            do { if let code { try await join(code) } else { try await host() } } catch {
                if !Task.isCancelled { words = "Could not connect." }
            }
        }
    }

    private func makeLink() -> PeerLink? {
        // The two phones may be anywhere, so each has to learn its own public address.
        link = PeerLink(iceServers: ["stun:stun.l.google.com:19302"])
        link?.changed = { [weak self] state in
            switch state {
            case .connected: self?.isConnected = true; self?.words = ""
            case .over:
                self?.words = self?.isConnected == true ? "The call has ended."
                    : "The two devices could not reach each other. Some networks do not allow it: use a room instead."
            case .interrupted: self?.words = "Connection interrupted. Waiting for it to come back…"
            case .connecting: break
            }
        }
        link?.channelOpened = { [weak self] in self?.use($0) }
        return link
    }

    private func findTheirPicture() {
        theirPicture = link?.transceivers.first { $0.mediaType == .video }?.receiver.track as? RTCVideoTrack
    }

    private func host() async throws {
        guard let link = makeLink() else { return }
        let mine = String(Int.random(in: 100_000...999_999))
        link.bothWays(.audio)
        link.bothWays(.video)
        if let channel = link.openChannel("chat") { use(channel) }
        let offer = try await link.offer(gatheringFor: 4)
        do { try await client.leave(.offer, code: mine, text: offer) } catch { words = "The server did not take the call. Try again."; return }
        code = mine
        words = "Code: \(mine)"
        // The server holds each question for a while; asked again until the code runs out.
        let until = Date().addingTimeInterval(10 * 60)
        while !Task.isCancelled, Date() < until {
            do {
                let answer = try await client.collect(.answer, code: mine)
                guard !answer.isEmpty else { continue }
                words = "Connecting…"
                code = nil
                try await link.accept(.answer, answer)
                findTheirPicture()
                return
            } catch CallError.notFound { break } catch CallError.unreachable { try await Task.sleep(for: .seconds(2)) }
        }
        code = nil
        if !Task.isCancelled { words = "Nobody joined. Host again for a new code." }
    }

    private func join(_ code: String) async throws {
        guard let link = makeLink() else { return }
        let offer: String
        do { offer = try await client.collect(.offer, code: code) } catch {
            words = "No host is waiting with that code in room \"\(roomTitle)\". Codes last 10 minutes and work once."
            return
        }
        try await link.accept(.offer, offer)
        // Able to send from the start, with nothing sent until the buttons switch something on.
        for transceiver in link.transceivers {
            var problem: NSError?
            transceiver.setDirection(.sendRecv, error: &problem)
        }
        let answer = try await link.answer(gatheringFor: 4)
        do { try await client.leave(.answer, code: code, text: answer) } catch {
            words = "The host is no longer waiting. Ask them to host again."
            return
        }
        findTheirPicture()
    }

    private func put(_ track: RTCMediaStreamTrack?, _ kind: RTCRtpMediaType) {
        link?.transceivers.first { $0.mediaType == kind }?.sender.track = track
    }

    func toggleTalking() {
        Task {
            if !isTalking {
                guard await AVCaptureDevice.requestAccess(for: .audio) else { words = "The microphone was not allowed."; return }
                if microphone == nil {
                    let factory = MediaEngine.shared.factory
                    microphone = factory.audioTrack(with: factory.audioSource(with: nil), trackId: "microphone")
                }
            }
            isTalking.toggle()
            put(isTalking ? microphone : nil, .audio)
        }
    }

    func toggleCamera() {
        Task {
            if isSharingCamera {
                isSharingCamera = false
                myPicture = nil
                put(nil, .video)
                await camera?.stop()
                return
            }
            guard await AVCaptureDevice.requestAccess(for: .video) else { words = "The camera was not allowed."; return }
            let source = camera ?? CameraSource()
            camera = source
            guard await source.start(front: true) else { return }
            isSharingCamera = true
            myPicture = source.track
            put(source.track, .video)
        }
    }

    // MARK: Chat

    private func use(_ made: RTCDataChannel) {
        channel = made
        made.delegate = self
    }

    private struct Said: Codable {
        var name: String?
        var text: String?
    }

    func send(_ text: String) -> Bool {
        guard let channel, channel.readyState == .open, let data = try? JSONEncoder().encode(Said(name: myName, text: text)) else {
            words = "Chat works once the call is connected."
            return false
        }
        channel.sendData(RTCDataBuffer(data: data, isBinary: false))
        lines.append(Line(name: "", text: text, mine: true))
        return true
    }

    func end() {
        running?.cancel()
        link?.close()
        link = nil
        UIApplication.shared.isIdleTimerDisabled = false
        let camera = camera, soundTurn = soundTurn
        Task {
            await camera?.stop()
            MediaEngine.stopSound(soundTurn)
        }
    }
}

extension DirectCall: RTCDataChannelDelegate {
    nonisolated func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {}

    nonisolated func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        let data = buffer.data
        Task { @MainActor in
            guard let said = try? JSONDecoder().decode(Said.self, from: data), let text = said.text, !text.isEmpty else { return }
            lines.append(Line(name: String((said.name ?? "Them").prefix(40)), text: String(text.prefix(2000)), mine: false))
        }
    }
}

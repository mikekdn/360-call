import AVFoundation
import CallCore
import WebRTC

/// What every WebRTC link of the app is made from. One for the whole app.
@MainActor
final class MediaEngine {
    static let shared = MediaEngine()
    let factory: RTCPeerConnectionFactory

    private init() {
        RTCInitializeSSL()
        let encoders = RTCDefaultVideoEncoderFactory()
        // H.264 is encoded by the phone's own hardware and plays in every browser, Safari included.
        if let h264 = RTCDefaultVideoEncoderFactory.supportedCodecs().first(where: { $0.name == "H264" }) {
            encoders.preferredCodec = h264
        }
        factory = RTCPeerConnectionFactory(encoderFactory: encoders, decoderFactory: RTCDefaultVideoDecoderFactory())
    }

    /// Goes up each time a call sets the sound up, so that a call that has ended does not switch off
    /// the sound of the next one.
    private static var soundTurn = 0
    private static var isSoundOn = false

    /// How the phone's sound is set up for a call. Without the microphone's permission the call
    /// can still be heard. Give what this returns to stopSound.
    static func startSound(microphone: Bool) -> Int {
        let setup = RTCAudioSessionConfiguration.webRTC()
        setup.category = (microphone ? AVAudioSession.Category.playAndRecord : .playback).rawValue
        setup.mode = (microphone ? AVAudioSession.Mode.videoChat : .default).rawValue
        setup.categoryOptions = microphone ? [.allowBluetooth, .defaultToSpeaker] : []
        RTCAudioSessionConfiguration.setWebRTC(setup)
        let session = RTCAudioSession.sharedInstance()
        session.lockForConfiguration()
        // (Switching on is counted by WebRTC, so it is done once.)
        if isSoundOn { try? session.setConfiguration(setup) } else { try? session.setConfiguration(setup, active: true) }
        session.unlockForConfiguration()
        isSoundOn = true
        soundTurn += 1
        return soundTurn
    }

    static func stopSound(_ turn: Int) {
        guard isSoundOn, turn == soundTurn else { return }
        isSoundOn = false
        let session = RTCAudioSession.sharedInstance()
        session.lockForConfiguration()
        try? session.setActive(false)
        session.unlockForConfiguration()
        try? AVAudioSession.sharedInstance().setCategory(.ambient)
    }
}

/// One WebRTC connection. Its offer and answer cross in a plain web request, all at once, so each
/// side first gathers its network addresses.
@MainActor
final class PeerLink: NSObject {
    enum State { case connecting, connected, interrupted, over }

    private(set) var state = State.connecting { didSet { if state != oldValue { changed?(state) } } }
    var changed: ((State) -> Void)?
    var channelOpened: ((RTCDataChannel) -> Void)?
    private var pc: RTCPeerConnection!

    /// How long a link may be interrupted before it is given up and made again.
    static let gapAllowed = 5.0

    init?(iceServers: [String] = []) {
        super.init()
        let setup = RTCConfiguration()
        setup.sdpSemantics = .unifiedPlan
        if !iceServers.isEmpty { setup.iceServers = [RTCIceServer(urlStrings: iceServers)] }
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let made = MediaEngine.shared.factory.peerConnection(with: setup, constraints: constraints, delegate: self) else { return nil }
        pc = made
    }

    var transceivers: [RTCRtpTransceiver] { pc.transceivers }

    /// Asks to receive sound or a picture; gives the track it will come in on.
    func receive(_ kind: RTCRtpMediaType) -> RTCMediaStreamTrack? {
        let setup = RTCRtpTransceiverInit()
        setup.direction = .recvOnly
        return pc.addTransceiver(of: kind, init: setup)?.receiver.track
    }

    func send(_ track: RTCMediaStreamTrack) {
        let setup = RTCRtpTransceiverInit()
        setup.direction = .sendOnly
        _ = pc.addTransceiver(with: track, init: setup)
    }

    /// Sound or pictures both ways, with nothing sent until a track is put in.
    func bothWays(_ kind: RTCRtpMediaType) {
        let setup = RTCRtpTransceiverInit()
        setup.direction = .sendRecv
        _ = pc.addTransceiver(of: kind, init: setup)
    }

    func openChannel(_ name: String) -> RTCDataChannel? {
        pc.dataChannel(forLabel: name, configuration: RTCDataChannelConfiguration())
    }

    /// Makes this side's offer, with its network addresses in it.
    func offer(gatheringFor seconds: Double = 2) async throws -> String {
        try await describe(gatheringFor: seconds) { pc, constraints, done in pc.offer(for: constraints, completionHandler: done) }
    }

    func answer(gatheringFor seconds: Double = 2) async throws -> String {
        try await describe(gatheringFor: seconds) { pc, constraints, done in pc.answer(for: constraints, completionHandler: done) }
    }

    private struct Failed: Error {}

    private func describe(gatheringFor seconds: Double,
                          _ ask: (RTCPeerConnection, RTCMediaConstraints, @escaping @Sendable (RTCSessionDescription?, Error?) -> Void) -> Void) async throws -> String {
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        let made: RTCSessionDescription = try await withCheckedThrowingContinuation { waiting in
            ask(pc, constraints) { @Sendable description, error in
                if let description { waiting.resume(returning: description) } else { waiting.resume(throwing: error ?? Failed()) }
            }
        }
        try await withCheckedThrowingContinuation { (waiting: CheckedContinuation<Void, Error>) in
            pc.setLocalDescription(made) { @Sendable error in
                if let error { waiting.resume(throwing: error) } else { waiting.resume() }
            }
        }
        // The other side needs only the first addresses, so a slow one is not waited for.
        let until = Date().addingTimeInterval(seconds)
        while pc.iceGatheringState != .complete, Date() < until { try await Task.sleep(for: .milliseconds(30)) }
        return pc.localDescription?.sdp ?? made.sdp
    }

    func accept(_ type: RTCSdpType, _ sdp: String) async throws {
        let theirs = RTCSessionDescription(type: type, sdp: sdp)
        try await withCheckedThrowingContinuation { (waiting: CheckedContinuation<Void, Error>) in
            pc.setRemoteDescription(theirs) { @Sendable error in
                if let error { waiting.resume(throwing: error) } else { waiting.resume() }
            }
        }
    }

    /// Returns when the link is plainly over, or has been interrupted for longer than a short gap
    /// (weak signal, a hop between Wi-Fi and mobile data) that would heal by itself.
    func untilOver() async {
        let started = Date()
        var gapSince: Date?
        while state != .over, !Task.isCancelled {
            try? await Task.sleep(for: .milliseconds(250))
            switch state {
            case .interrupted:
                gapSince = gapSince ?? Date()
                if Date().timeIntervalSince(gapSince ?? Date()) > Self.gapAllowed { return }
            case .connecting: if Date().timeIntervalSince(started) > 20 { return }
            case .connected, .over: gapSince = nil
            }
        }
    }

    /// Packets lost and received so far, over sound and picture together.
    func arrivals() async -> (lost: Double, got: Double) {
        await withCheckedContinuation { waiting in
            pc.statistics { @Sendable report in
                var lost = 0.0, got = 0.0
                for entry in report.statistics.values where entry.type == "inbound-rtp" {
                    lost += (entry.values["packetsLost"] as? NSNumber)?.doubleValue ?? 0
                    got += (entry.values["packetsReceived"] as? NSNumber)?.doubleValue ?? 0
                }
                waiting.resume(returning: (lost, got))
            }
        }
    }

    func close() {
        changed = nil
        channelOpened = nil
        pc.delegate = nil
        pc.close()
        state = .over
    }
}

// WebRTC calls these on a thread of its own.
extension PeerLink: RTCPeerConnectionDelegate {
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        let now: State
        switch newState {
        case .connected, .completed: now = .connected
        case .disconnected: now = .interrupted
        case .failed, .closed: now = .over
        default: return
        }
        Task { @MainActor in if state != .over { state = now } }
    }

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {
        Task { @MainActor in channelOpened?(dataChannel) }
    }

    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    nonisolated func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {}
    nonisolated func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
}

/// Keeps trying to receive one stream of the room for as long as it runs. Nobody may be sending it
/// yet, and people come and go.
@MainActor
final class StreamWatcher {
    enum Change {
        /// Nobody is sending, or the server could not be asked.
        case nobody(CallError)
        case arrived(picture: RTCVideoTrack?, sound: RTCAudioTrack?)
        case state(PeerLink.State)
        case gone
    }

    private let client: RoomClient
    private let stream: String
    private let sound: Bool
    private let retry: Double
    private let tell: (Change) -> Void
    private var running: Task<Void, Never>?
    private(set) var link: PeerLink?
    /// Someone is sending.
    private(set) var isLive = false
    /// The stream has been asked for at least once since this was started.
    private(set) var checked = false

    init(client: RoomClient, stream: String, sound: Bool = true, retry: Double = 3, tell: @escaping (Change) -> Void) {
        self.client = client; self.stream = stream; self.sound = sound; self.retry = retry; self.tell = tell
    }

    func start() {
        guard running == nil else { return }
        running = Task { await run() }
    }

    func stop() {
        running?.cancel()
        running = nil
        link?.close()
        link = nil
        isLive = false
    }

    private func run() async {
        while !Task.isCancelled {
            await watchOnce()
            checked = true
            if Task.isCancelled { return }
            try? await Task.sleep(for: .seconds(retry))
        }
    }

    private func watchOnce() async {
        guard let made = PeerLink() else { return }
        link = made
        var session: URL?
        do {
            let hears = sound ? made.receive(.audio) as? RTCAudioTrack : nil
            let sees = made.receive(.video) as? RTCVideoTrack
            let offer = try await made.offer()
            let reply = try await client.setUp(.watch, stream: stream, offer: offer)
            session = reply.session
            try await made.accept(.answer, reply.answer)
            if !Task.isCancelled {
                isLive = true
                checked = true
                made.changed = { [weak self] in self?.tell(.state($0)) }
                tell(.arrived(picture: sees, sound: hears))
                await made.untilOver()
                if !Task.isCancelled { isLive = false; tell(.gone) }
            }
        } catch {
            if !Task.isCancelled { tell(.nobody((error as? CallError) ?? .unreachable)) }
        }
        made.close()
        if link === made { link = nil }
        // (Not part of this task, which may have been cancelled.)
        if let session { Task.detached { [client] in await client.end(session) } }
    }
}

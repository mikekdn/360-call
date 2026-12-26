import AVFoundation
import WebRTC

/// This phone's own camera, as a picture to send.
@MainActor
final class CameraSource {
    let track: RTCVideoTrack
    private let source: RTCVideoSource
    private let capturer: RTCCameraVideoCapturer
    private(set) var isFront = true
    private(set) var isRunning = false
    /// Goes up with every start and stop, so that a start that was overtaken knows it.
    private var turn = 0

    init() {
        source = MediaEngine.shared.factory.videoSource()
        track = MediaEngine.shared.factory.videoTrack(with: source, trackId: "camera")
        capturer = RTCCameraVideoCapturer(delegate: source)
    }

    /// Starts the camera, or switches it. False if this phone has no such camera or it will not start.
    @discardableResult
    func start(front: Bool) async -> Bool {
        if isRunning { await stop() }
        turn += 1
        let mine = turn
        let side: AVCaptureDevice.Position = front ? .front : .back
        let cameras = RTCCameraVideoCapturer.captureDevices()
        guard let camera = cameras.first(where: { $0.position == side }) ?? cameras.first,
              let format = Self.best(of: RTCCameraVideoCapturer.supportedFormats(for: camera)) else { return false }
        let fastest = format.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 30
        let started = await withCheckedContinuation { waiting in
            capturer.startCapture(with: camera, format: format, fps: Int(min(30, fastest))) { @Sendable error in waiting.resume(returning: error == nil) }
        }
        guard mine == turn else { return false }
        isRunning = started
        isFront = camera.position == .front
        return started
    }

    func stop() async {
        // (Also while it is still starting: WebRTC does the one after the other.)
        guard turn > 0 else { return }
        turn += 1
        isRunning = false
        await withCheckedContinuation { (waiting: CheckedContinuation<Void, Never>) in capturer.stopCapture { @Sendable in waiting.resume() } }
    }

    /// The format nearest to 1280 by 720, which is what the web page asks for.
    private static func best(of formats: [AVCaptureDevice.Format]) -> AVCaptureDevice.Format? {
        formats.min { distance($0) < distance($1) }
    }

    private static func distance(_ format: AVCaptureDevice.Format) -> Int {
        let size = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
        return abs(Int(size.width) - 1280) + abs(Int(size.height) - 720)
    }
}

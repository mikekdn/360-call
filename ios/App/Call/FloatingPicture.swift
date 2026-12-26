import AVKit
import CoreMedia
import SwiftUI
import WebRTC

/// The call's small window over other apps (picture in picture). iOS shows it by itself when the
/// app is left during a call that has a picture.
@MainActor
final class FloatingPicture: NSObject {
    weak var call: CallModel?
    private var controller: AVPictureInPictureController?
    private let inside = AVPictureInPictureVideoCallViewController()
    private let picture = SampleView()
    private var track: RTCVideoTrack?

    var isShowing: Bool { controller?.isPictureInPictureActive == true }

    /// Ties the window to the view it grows out of.
    func attach(to source: UIView) {
        guard AVPictureInPictureController.isPictureInPictureSupported(), controller == nil else { return }
        picture.frame = inside.view.bounds
        picture.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        inside.view.addSubview(picture)
        inside.preferredContentSize = CGSize(width: 180, height: 240)
        let content = AVPictureInPictureController.ContentSource(activeVideoCallSourceView: source, contentViewController: inside)
        controller = AVPictureInPictureController(contentSource: content)
        pictureChanged()
    }

    /// The call has another big picture, or none.
    func pictureChanged() {
        let next = call?.floatingTrack
        controller?.canStartPictureInPictureAutomaticallyFromInline = next != nil
        guard next !== track else { return }
        track?.remove(picture.frames)
        track = next
        picture.clear()
        next?.add(picture.frames)
    }

    func stop() {
        track?.remove(picture.frames)
        track = nil
        controller?.stopPictureInPicture()
        controller = nil
    }
}

/// Shows video frames without Metal, which iOS does not let an app use in the background.
final class SampleView: UIView {
    let frames = FrameBox()
    private let shown = AVSampleBufferDisplayLayer()
    private var turned = RTCVideoRotation._0

    init() {
        super.init(frame: .zero)
        shown.videoGravity = .resizeAspectFill
        layer.addSublayer(shown)
        clipsToBounds = true
        backgroundColor = .black
        frames.setPassOn { @Sendable [weak self] frame in
            guard let sample = SampleView.sample(of: frame) else { return }
            let rotation = frame.rotation
            DispatchQueue.main.async { [weak self] in MainActor.assumeIsolated { self?.show(sample, rotation) } }
        }
    }

    required init?(coder: NSCoder) { nil }

    override func layoutSubviews() {
        super.layoutSubviews()
        place()
    }

    private func place() {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        let sideways = turned == ._90 || turned == ._270
        shown.setAffineTransform(CGAffineTransform(rotationAngle: CGFloat(turned.rawValue) * .pi / 180))
        shown.bounds = CGRect(x: 0, y: 0, width: sideways ? bounds.height : bounds.width, height: sideways ? bounds.width : bounds.height)
        shown.position = CGPoint(x: bounds.midX, y: bounds.midY)
        CATransaction.commit()
    }

    private func show(_ sample: CMSampleBuffer, _ rotation: RTCVideoRotation) {
        if rotation != turned {
            turned = rotation
            place()
        }
        if shown.sampleBufferRenderer.status == .failed { shown.sampleBufferRenderer.flush() }
        shown.sampleBufferRenderer.enqueue(sample)
    }

    func clear() { shown.flushAndRemoveImage() }

    /// Wraps a frame the way iOS's own video layer takes it, to be shown at once.
    nonisolated private static func sample(of frame: RTCVideoFrame) -> CMSampleBuffer? {
        guard let pixels = (frame.buffer as? RTCCVPixelBuffer)?.pixelBuffer ?? copy(frame) else { return nil }
        var format: CMVideoFormatDescription?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: pixels, formatDescriptionOut: &format)
        guard let format else { return nil }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMTime(value: frame.timeStampNs, timescale: 1_000_000_000), decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        CMSampleBufferCreateReadyWithImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: pixels, formatDescription: format, sampleTiming: &timing, sampleBufferOut: &sample)
        guard let sample else { return nil }
        if let notes = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) as? [NSMutableDictionary] {
            notes.first?[kCMSampleAttachmentKey_DisplayImmediately] = true
        }
        return sample
    }

    /// A frame that the phone's hardware did not decode, copied into the form the layer takes.
    nonisolated private static func copy(_ frame: RTCVideoFrame) -> CVPixelBuffer? {
        let from = frame.buffer.toI420()
        let width = Int(frame.width) / 2 * 2, height = Int(frame.height) / 2 * 2
        var made: CVPixelBuffer?
        let wanted = [kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()] as CFDictionary
        CVPixelBufferCreate(kCFAllocatorDefault, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, wanted, &made)
        guard let made, CVPixelBufferLockBaseAddress(made, []) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(made, []) }
        guard let light = CVPixelBufferGetBaseAddressOfPlane(made, 0)?.assumingMemoryBound(to: UInt8.self),
              let colour = CVPixelBufferGetBaseAddressOfPlane(made, 1)?.assumingMemoryBound(to: UInt8.self) else { return nil }
        let lightRow = CVPixelBufferGetBytesPerRowOfPlane(made, 0), colourRow = CVPixelBufferGetBytesPerRowOfPlane(made, 1)
        for y in 0..<height { (light + y * lightRow).update(from: from.dataY + y * Int(from.strideY), count: width) }
        for y in 0..<height / 2 {
            let row = colour + y * colourRow, u = from.dataU + y * Int(from.strideU), v = from.dataV + y * Int(from.strideV)
            for x in 0..<width / 2 {
                row[2 * x] = u[x]
                row[2 * x + 1] = v[x]
            }
        }
        return made
    }
}

/// An empty view behind the call's picture, for the small window to grow out of.
struct FloatingAnchor: UIViewRepresentable {
    let floating: FloatingPicture

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        view.isUserInteractionEnabled = false
        floating.attach(to: view)
        return view
    }

    func updateUIView(_ view: UIView, context: Context) {}
}

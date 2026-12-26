import CallCore
import CoreVideo
import WebRTC

/// Holds the newest frame of a picture that is drawn by the app itself. WebRTC hands frames over
/// on a thread of its own.
final class FrameBox: NSObject, RTCVideoRenderer, @unchecked Sendable {
    private let lock = NSLock()
    private var newest: RTCVideoFrame?
    private var count = 0
    private var at = 0.0
    /// Also given every frame as it comes, on WebRTC's thread.
    private var passOn: ((RTCVideoFrame) -> Void)?

    func setSize(_ size: CGSize) {}

    func renderFrame(_ frame: RTCVideoFrame?) {
        guard let frame else { return }
        lock.lock()
        newest = frame
        count += 1
        at = ProcessInfo.processInfo.systemUptime
        let next = passOn
        lock.unlock()
        next?(frame)
    }

    func setPassOn(_ next: ((RTCVideoFrame) -> Void)?) {
        lock.lock()
        passOn = next
        lock.unlock()
    }

    /// The newest frame, its number, and how many seconds ago it came.
    var latest: (frame: RTCVideoFrame, number: Int, age: Double)? {
        lock.lock()
        defer { lock.unlock() }
        return newest.map { ($0, count, ProcessInfo.processInfo.systemUptime - at) }
    }

    func clear() {
        lock.lock()
        newest = nil
        lock.unlock()
    }
}

/// Reads how light a frame is at a few places, from 0 (black) to 1 (white).
enum Light {
    static func read(_ frame: RTCVideoFrame, at places: [(x: Double, y: Double)]) -> [Double] {
        let width = Int(frame.width), height = Int(frame.height)
        guard width > 0, height > 0 else { return [] }
        func pick(_ bytes: UnsafePointer<UInt8>, _ stride: Int, _ w: Int, _ h: Int, full: Bool) -> [Double] {
            places.map { place in
                let x = min(w - 1, max(0, Int(place.x * Double(w)))), y = min(h - 1, max(0, Int(place.y * Double(h))))
                let value = Double(bytes[y * stride + x])
                return min(1, max(0, full ? value / 255 : (value - 16) / 219))
            }
        }
        if let kept = frame.buffer as? RTCCVPixelBuffer {
            let pixels = kept.pixelBuffer
            guard CVPixelBufferLockBaseAddress(pixels, .readOnly) == kCVReturnSuccess else { return [] }
            defer { CVPixelBufferUnlockBaseAddress(pixels, .readOnly) }
            guard CVPixelBufferGetPlaneCount(pixels) >= 2, let base = CVPixelBufferGetBaseAddressOfPlane(pixels, 0) else { return [] }
            return pick(base.assumingMemoryBound(to: UInt8.self), CVPixelBufferGetBytesPerRowOfPlane(pixels, 0),
                        CVPixelBufferGetWidthOfPlane(pixels, 0), CVPixelBufferGetHeightOfPlane(pixels, 0), full: isFull(pixels))
        }
        let planes = frame.buffer.toI420()
        return pick(planes.dataY, Int(planes.strideY), width, height, full: false)
    }

    static func isFull(_ pixels: CVPixelBuffer) -> Bool {
        CVPixelBufferGetPixelFormatType(pixels) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
    }

    private static let grid: [(x: Double, y: Double)] = {
        var places: [(x: Double, y: Double)] = []
        for y in 0..<8 {
            for x in 0..<16 { places.append((x: (Double(x) + 0.5) / 16, y: (Double(y) + 0.5) / 8)) }
        }
        return places
    }()

    /// The phone with the 360 camera sends an all-black picture while its video is switched off.
    static func isBlack(_ frame: RTCVideoFrame) -> Bool {
        let seen = read(frame, at: grid)
        return !seen.isEmpty && seen.allSatisfy { $0 <= 0.065 }
    }

    private static let blocks: [(x: Double, y: Double)] = (0..<SharpMarker.blocks).map { (block: Int) -> (x: Double, y: Double) in
        (x: (Double(block) + 0.5) / Double(SharpMarker.blocks), y: SharpMarker.strip / 2)
    }

    /// Where a sharp picture was taken from, by the marker along its top.
    static func marker(_ frame: RTCVideoFrame) -> SharpMarker? {
        SharpMarker(lit: read(frame, at: blocks).map { $0 > 0.5 })
    }
}

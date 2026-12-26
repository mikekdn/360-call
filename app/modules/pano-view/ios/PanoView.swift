import CoreVideo
import ExpoModulesCore
import MetalKit
import Vision
import WebRTC

/// The look-around view on the screen. For each point the shader works out which way that point
/// looks, then takes the matching spot of the 360 picture. While there is a sharp picture that
/// covers it, that is laid on top. (The drawing comes from the iPhone app, ios/App/Call.)
final class PanoView: ExpoView, MTKViewDelegate {
  let onNumbers = EventDispatcher()

  private let metal = MTKView(frame: .zero, device: MTLCreateSystemDefaultDevice())
  private let around = Shown()
  private let sharp = Shown()
  private var aim = (yaw: 0.0, pitch: 0.0, tanV: 1.0)
  private var queue: MTLCommandQueue?
  private var pipeline: MTLRenderPipelineState?
  private var wrapped: MTLSamplerState?
  private var clamped: MTLSamplerState?
  private var aroundTextures: FrameTextures?
  private var sharpTextures: FrameTextures?
  /// Where the newest sharp frame whose marker could be read was taken from.
  private var marker: Marker?
  private var markerOf = -1
  private var drawn = 0, arrivedBefore = 0, countedAt = CACurrentMediaTime()

  /// One of the two pictures: which track was asked for, the one being drawn, and its newest frame.
  private final class Shown {
    var wanted: TrackRef?
    var track: RTCVideoTrack?
    let box = FrameBox()
  }

  required init(appContext: AppContext? = nil) {
    super.init(appContext: appContext)
    metal.delegate = self
    metal.colorPixelFormat = .bgra8Unorm
    metal.clearColor = MTLClearColor(red: 0.043, green: 0.043, blue: 0.043, alpha: 1)
    metal.preferredFramesPerSecond = 60
    metal.isUserInteractionEnabled = false
    metal.autoresizingMask = [.flexibleWidth, .flexibleHeight]
    addSubview(metal)
    guard let device = metal.device else { return }
    queue = device.makeCommandQueue()
    aroundTextures = FrameTextures(device: device)
    sharpTextures = FrameTextures(device: device)
    // Made from its text as the app runs, so that building the app needs no Metal compiler.
    if let library = try? device.makeLibrary(source: PanoShader.source, options: nil) {
      let setup = MTLRenderPipelineDescriptor()
      setup.vertexFunction = library.makeFunction(name: "corner")
      setup.fragmentFunction = library.makeFunction(name: "look")
      setup.colorAttachments[0].pixelFormat = .bgra8Unorm
      pipeline = try? device.makeRenderPipelineState(descriptor: setup)
    }
    let sampling = MTLSamplerDescriptor()
    sampling.minFilter = .linear
    sampling.magFilter = .linear
    sampling.tAddressMode = .clampToEdge
    sampling.sAddressMode = .clampToEdge
    clamped = device.makeSamplerState(descriptor: sampling)
    sampling.sAddressMode = .repeat // hides the seam behind the camera
    wrapped = device.makeSamplerState(descriptor: sampling)
  }

  deinit {
    for shown in [around, sharp] { shown.track?.remove(shown.box) }
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    metal.frame = bounds
  }

  func show(_ track: TrackRef?, sharp isSharp: Bool) {
    let shown = isSharp ? sharp : around
    guard shown.wanted != track else { return }
    shown.track?.remove(shown.box)
    shown.track = nil
    shown.wanted = track
    shown.box.clear()
    if let track { attach(shown, track, triesLeft: 20) }
  }

  private func attach(_ shown: Shown, _ track: TrackRef, triesLeft: Int) {
    guard shown.wanted == track, shown.track == nil else { return }
    if let found = find(track) {
      found.add(shown.box)
      shown.track = found
    } else if triesLeft > 0 {
      DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in self?.attach(shown, track, triesLeft: triesLeft - 1) }
    }
  }

  /// react-native-webrtc keeps its connections by number, and each connection its incoming tracks by
  /// id. Both are asked for by name, so that this needs none of its Objective-C headers.
  private func find(_ track: TrackRef) -> RTCVideoTrack? {
    guard let calls: NSObject = appContext?.nativeModule(named: "WebRTCModule") else { return nil }
    if track.link < 0 { return OwnPicture.find(calls, track.id) }
    guard
          let connections = calls.value(forKey: "peerConnections") as? NSDictionary,
          let connection = connections[NSNumber(value: track.link)] as? NSObject,
          connection.responds(to: NSSelectorFromString("remoteTracks")),
          let tracks = connection.value(forKey: "remoteTracks") as? NSDictionary else { return nil }
    return tracks[track.id] as? RTCVideoTrack
  }

  func look(yaw: Double, pitch: Double, tanV: Double) { aim = (yaw, pitch, tanV) }

  /// How light the whole 360 picture is, made small, one byte a square. Empty while there is none.
  func smallPicture(_ across: Int, _ down: Int) -> Data {
    guard let latest = around.box.latest else { return Data() }
    var places: [(x: Double, y: Double)] = []
    for y in 0..<down { for x in 0..<across { places.append(((Double(x) + 0.5) / Double(across), (Double(y) + 0.5) / Double(down))) } }
    return Data(Light.read(latest.frame, at: places).map { UInt8(($0 * 255).rounded()) })
  }

  /// The people around where the view looks, each a middle and how far it reaches to a side and up or
  /// down, in radians. Apple's own detector looks at that part of the whole 360 picture; near the
  /// horizon, where people are, the picture is hardly bent. A look takes a moment, so it is made elsewhere.
  func people(yaw: Double, pitch: Double, tell: @escaping ([[String: Double]]) -> Void) {
    guard let pixels = (around.box.latest?.frame.buffer as? RTCCVPixelBuffer)?.pixelBuffer else { return tell([]) }
    let half = 0.17 // of the whole width: about 60 degrees to each side
    let middle = yaw / (2 * .pi) + 0.5
    let left = middle - half - (middle - half).rounded(.down)
    // The picture joins up left to right, so a part that runs over the edge is looked at in two.
    let parts: [(Double, Double)] = left + 2 * half <= 1 ? [(left, 2 * half)] : [(left, 1 - left), (0, left + 2 * half - 1)]
    let top = min(0.95, pitch / .pi + 0.5 + 0.3), bottom = max(0.05, pitch / .pi + 0.5 - 0.3) // (Vision counts from below)
    DispatchQueue.global(qos: .utility).async {
      var found: [[String: Double]] = []
      for (x, width) in parts where width > 0.02 {
        let look = VNDetectHumanRectanglesRequest()
        look.upperBodyOnly = false
        let part = CGRect(x: x, y: bottom, width: width, height: top - bottom)
        look.regionOfInterest = part
        try? VNImageRequestHandler(cvPixelBuffer: pixels, options: [:]).perform([look])
        for one in look.results ?? [] where one.confidence > 0.4 {
          let box = one.boundingBox // shares of the part looked at
          found.append([
            "yaw": (Double(part.minX + box.midX * part.width) - 0.5) * 2 * .pi,
            "pitch": (Double(part.minY + box.midY * part.height) - 0.5) * .pi,
            "wide": Double(box.width * part.width) * .pi,
            "tall": Double(box.height * part.height) * .pi / 2,
          ])
        }
      }
      tell(found)
    }
  }

  // MARK: Drawing

  func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {}

  private func tellNumbers(_ now: Double) {
    let frame = around.box.latest?.frame, count = around.box.count, seconds = now - countedAt
    let numbers: [String: Any] = [
      "drawn": Double(drawn) / seconds,
      "arrived": Double(count - arrivedBefore) / seconds,
      "width": Int(frame?.width ?? 0),
      "height": Int(frame?.height ?? 0),
      "sharp": marker != nil,
    ]
    onNumbers(numbers)
    (drawn, arrivedBefore, countedAt) = (0, count, now)
  }

  func draw(in view: MTKView) {
    let now = CACurrentMediaTime()
    let near = sharp.box.latest.flatMap { now - $0.at < 0.8 ? $0 : nil }
    if near == nil { marker = nil }
    if now - countedAt >= 1 { tellNumbers(now) }
    let size = view.drawableSize
    guard size.width > 0, size.height > 0, let latest = around.box.latest, let queue, let pipeline, let aroundTextures, let sharpTextures,
          aroundTextures.load(latest.frame, number: latest.number),
          let pass = view.currentRenderPassDescriptor, let drawable = view.currentDrawable,
          let commands = queue.makeCommandBuffer(), let encoder = commands.makeRenderCommandEncoder(descriptor: pass) else { return }

    var values = [Float](repeating: 0, count: PanoShader.valueCount)
    values[0] = Float(aim.yaw)
    values[1] = Float(aim.pitch)
    values[2] = Float(aim.tanV)
    values[3] = Float(size.width / size.height)
    values[4] = aroundTextures.isPlanar ? 1 : 0
    values[5] = aroundTextures.isFull ? 1 : 0
    if let near {
      if near.number != markerOf {
        markerOf = near.number
        // A frame whose marker cannot be read is drawn where the last good one was; they are a moment apart.
        marker = Marker(near.frame) ?? marker
      }
      if let marker, sharpTextures.load(near.frame, number: near.number) {
        values[6] = 1
        values[7] = Float(marker.yaw)
        values[8] = Float(marker.pitch)
        values[9] = Float(marker.tanX)
        values[10] = Float(marker.tanX * Double(near.frame.height) * (1 - Marker.strip) / Double(max(1, near.frame.width)))
        values[11] = Float(Marker.strip)
        values[12] = sharpTextures.isPlanar ? 1 : 0
        values[13] = sharpTextures.isFull ? 1 : 0
      }
    }
    encoder.setRenderPipelineState(pipeline)
    encoder.setFragmentBytes(&values, length: values.count * MemoryLayout<Float>.stride, index: 0)
    // (Every slot must hold a texture; without a sharp picture its slots hold the other one's.)
    let second = values[6] == 1 ? sharpTextures : aroundTextures
    for slot in 0..<3 {
      encoder.setFragmentTexture(aroundTextures.planes[min(slot, aroundTextures.planes.count - 1)], index: slot)
      encoder.setFragmentTexture(second.planes[min(slot, second.planes.count - 1)], index: slot + 3)
    }
    encoder.setFragmentSamplerState(wrapped, index: 0)
    encoder.setFragmentSamplerState(clamped, index: 1)
    encoder.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
    encoder.endEncoding()
    // The frames' memory must stay until the drawing is done.
    let held: [Any] = aroundTextures.holding + second.holding
    commands.addCompletedHandler { _ in withExtendedLifetime(held) {} }
    commands.present(drawable)
    commands.commit()
    drawn += 1
  }
}

/// Holds the newest frame of a picture. WebRTC hands frames over on a thread of its own.
final class FrameBox: NSObject, RTCVideoRenderer {
  private let lock = NSLock()
  private var newest: RTCVideoFrame?
  private var number = 0
  private var at = 0.0

  func setSize(_ size: CGSize) {}

  func renderFrame(_ frame: RTCVideoFrame?) {
    guard let frame else { return }
    lock.lock()
    defer { lock.unlock() }
    newest = frame
    number += 1
    at = CACurrentMediaTime()
  }

  var latest: (frame: RTCVideoFrame, number: Int, at: Double)? {
    lock.lock()
    defer { lock.unlock() }
    return newest.map { ($0, number, at) }
  }

  var count: Int {
    lock.lock()
    defer { lock.unlock() }
    return number
  }

  func clear() {
    lock.lock()
    defer { lock.unlock() }
    newest = nil
  }
}

/// Reads how light a frame is at a few places, from 0 (black) to 1 (white).
enum Light {
  static func read(_ frame: RTCVideoFrame, at places: [(x: Double, y: Double)]) -> [Double] {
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
    return pick(planes.dataY, Int(planes.strideY), Int(frame.width), Int(frame.height), full: false)
  }

  static func isFull(_ pixels: CVPixelBuffer) -> Bool {
    CVPixelBufferGetPixelFormatType(pixels) == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
  }
}

/// The strip along the top of the sharp picture: 32 light and dark blocks that say where the
/// picture was taken from (12 of direction, 11 up-down, 7 of width, and two check blocks).
struct Marker {
  /// The share of the picture's height the strip takes.
  static let strip = 1.0 / 40
  let yaw: Double, pitch: Double
  /// How far the picture reaches sideways, as a tangent.
  let tanX: Double

  /// Nil when the check blocks do not fit, as with an all-black picture.
  init?(_ frame: RTCVideoFrame) {
    let lit = Light.read(frame, at: (0..<32).map { ((Double($0) + 0.5) / 32, Marker.strip / 2) }).map { $0 > 0.5 }
    guard lit.count == 32 else { return nil }
    func number(_ range: Range<Int>) -> Int { lit[range].reduce(0) { $0 * 2 + ($1 ? 1 : 0) } }
    func odd(_ range: Range<Int>) -> Bool { number(range).nonzeroBitCount % 2 == 1 }
    guard lit[30] == !odd(0..<12), lit[31] == !odd(12..<30) else { return nil }
    yaw = Double(number(0..<12)) / 4096 * 2 * .pi - .pi
    pitch = Double(number(12..<23)) / 2047 * .pi - .pi / 2
    tanX = tan(Double(number(23..<30) + 20) * .pi / 360)
  }
}

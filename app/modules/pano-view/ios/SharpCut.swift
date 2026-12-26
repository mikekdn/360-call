import CoreVideo
import Metal
import WebRTC

/// A picture made on this phone, given to react-native-webrtc so that the calls can send it like
/// one of its own. It is reached by name, so that this needs none of its Objective-C headers.
public final class OwnPicture {
  public let source: RTCVideoSource
  /// What the calls' code needs to find it (OwnTrack in PanoView.tsx).
  public let described: [String: Any]
  private let capturer: RTCVideoCapturer

  public init?(_ calls: NSObject?, width: Int, height: Int) {
    guard let calls, let factory = calls.value(forKey: "peerConnectionFactory") as? RTCPeerConnectionFactory,
          let tracks = calls.value(forKey: "localTracks") as? NSMutableDictionary,
          let streams = calls.value(forKey: "localStreams") as? NSMutableDictionary,
          let queue = calls.value(forKey: "workerQueue") as? DispatchQueue else { return nil }
    let id = UUID().uuidString, streamId = UUID().uuidString
    let source = factory.videoSource()
    let track = factory.videoTrack(with: source, trackId: id)
    let stream = factory.mediaStream(withStreamId: streamId)
    stream.addVideoTrack(track)
    queue.sync {
      tracks[id] = track
      streams[streamId] = stream
    }
    self.source = source
    capturer = RTCVideoCapturer(delegate: source)
    let settings: [String: Any] = ["deviceId": "own", "groupId": "", "width": width, "height": height, "frameRate": 30]
    described = ["streamId": streamId, "track": ["enabled": true, "id": id, "kind": "video", "readyState": "live", "remote": false, "settings": settings] as [String: Any]]
  }

  public func show(_ pixels: CVPixelBuffer, at nanoseconds: Int64) {
    source.capturer(capturer, didCapture: RTCVideoFrame(buffer: RTCCVPixelBuffer(pixelBuffer: pixels), rotation: ._0, timeStampNs: nanoseconds))
  }

  /// One of this phone's own pictures by its track's id.
  static func find(_ calls: NSObject?, _ id: String) -> RTCVideoTrack? {
    (calls?.value(forKey: "localTracks") as? NSDictionary)?[id] as? RTCVideoTrack
  }
}

/// The sharp picture that a phone with a 360 camera sends beside the whole one: the part the room is
/// looking at, drawn as an ordinary flat view. What to draw is worked out in src/core/sharp.ts.
final class SharpCut: NSObject, RTCVideoRenderer {
  let picture: OwnPicture
  private let of: RTCVideoTrack
  private let queue: MTLCommandQueue
  private let pipeline: MTLRenderPipelineState
  private let sampler: MTLSamplerState
  private let textures: FrameTextures
  private var cache: CVMetalTextureCache?
  private var pool: CVPixelBufferPool?
  private var poolSize = (0, 0)
  private let drawing = DispatchQueue(label: "SharpCut")
  private let lock = NSLock()
  private var busy = false, number = 0
  private var newestPlan: [Float] = []

  init?(of track: RTCVideoTrack, _ calls: NSObject?) {
    guard let device = MTLCreateSystemDefaultDevice(), let queue = device.makeCommandQueue(), let picture = OwnPicture(calls, width: 1040, height: 1040),
          let library = try? device.makeLibrary(source: PanoShader.source, options: nil) else { return nil }
    let setup = MTLRenderPipelineDescriptor()
    setup.vertexFunction = library.makeFunction(name: "corner")
    setup.fragmentFunction = library.makeFunction(name: "cut")
    setup.colorAttachments[0].pixelFormat = .bgra8Unorm
    let sampling = MTLSamplerDescriptor()
    sampling.minFilter = .linear
    sampling.magFilter = .linear
    sampling.sAddressMode = .repeat
    sampling.tAddressMode = .clampToEdge
    guard let pipeline = try? device.makeRenderPipelineState(descriptor: setup), let sampler = device.makeSamplerState(descriptor: sampling) else { return nil }
    (of, self.queue, self.pipeline, self.sampler, self.picture) = (track, queue, pipeline, sampler, picture)
    textures = FrameTextures(device: device)
    super.init()
    CVMetalTextureCacheCreate(kCFAllocatorDefault, nil, device, nil, &cache)
    of.add(self)
  }

  func stop() { of.remove(self) }

  /// Width, height, strip, yaw, pitch, reach sideways and up, and the strip's 32 blocks in two halves.
  var plan: [Float] {
    get { lock.lock(); defer { lock.unlock() }; return newestPlan }
    set { lock.lock(); defer { lock.unlock() }; newestPlan = newValue }
  }

  func setSize(_ size: CGSize) {}

  func renderFrame(_ frame: RTCVideoFrame?) {
    let plan = plan
    lock.lock()
    let free = frame != nil && plan.count == 9 && !busy
    if free { busy = true }
    lock.unlock()
    guard free, let frame else { return } // (one that arrives while another is being drawn is skipped)
    drawing.async { self.draw(frame, plan) }
  }

  private func done() { lock.lock(); busy = false; lock.unlock() }

  private func draw(_ frame: RTCVideoFrame, _ plan: [Float]) {
    number += 1
    guard textures.load(frame, number: number), let (pixels, target) = canvas(Int(plan[0]), Int(plan[1])), let texture = CVMetalTextureGetTexture(target),
          let commands = queue.makeCommandBuffer() else { return done() }
    let pass = MTLRenderPassDescriptor()
    pass.colorAttachments[0].texture = texture
    pass.colorAttachments[0].loadAction = .dontCare
    pass.colorAttachments[0].storeAction = .store
    guard let encoder = commands.makeRenderCommandEncoder(descriptor: pass) else { return done() }
    var values = plan + [textures.isPlanar ? 1 : 0, textures.isFull ? 1 : 0]
    encoder.setRenderPipelineState(pipeline)
    encoder.setFragmentBytes(&values, length: values.count * MemoryLayout<Float>.stride, index: 0)
    for slot in 0..<3 { encoder.setFragmentTexture(textures.planes[min(slot, textures.planes.count - 1)], index: slot) }
    encoder.setFragmentSamplerState(sampler, index: 0)
    encoder.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
    encoder.endEncoding()
    let held: [Any] = textures.holding + [target]
    commands.addCompletedHandler { [weak self] _ in
      withExtendedLifetime(held) {}
      self?.picture.show(pixels, at: frame.timeStampNs)
      self?.done()
    }
    commands.commit()
  }

  /// Something to draw on that the phone's video encoder takes as it is.
  private func canvas(_ width: Int, _ height: Int) -> (CVPixelBuffer, CVMetalTexture)? {
    if poolSize != (width, height) {
      pool = nil
      let shape: [String: Any] = [
        kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
        kCVPixelBufferWidthKey as String: width,
        kCVPixelBufferHeightKey as String: height,
        kCVPixelBufferMetalCompatibilityKey as String: true,
        kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any](),
      ]
      CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, shape as CFDictionary, &pool)
      poolSize = (width, height)
    }
    guard let pool, let cache else { return nil }
    var pixels: CVPixelBuffer?
    CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &pixels)
    guard let pixels else { return nil }
    var target: CVMetalTexture?
    CVMetalTextureCacheCreateTextureFromImage(kCFAllocatorDefault, cache, pixels, nil, .bgra8Unorm, width, height, 0, &target)
    return target.map { (pixels, $0) }
  }
}

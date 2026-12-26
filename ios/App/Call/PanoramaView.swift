import CallCore
import CoreVideo
import MetalKit
import SwiftUI
import WebRTC

/// What the 360 view is drawn from. The call keeps it up to date.
@MainActor
protocol PanoramaScene: AnyObject {
    /// The small picture of everything around the camera.
    var around: FrameBox { get }
    /// The sharp, flat picture of the part everyone is looking at.
    var sharp: FrameBox { get }
    /// Called before each drawing; gives where to look and how much to show.
    func look(width: Double, height: Double, isMain: Bool) -> (aim: Aim, tanV: Double)
    func dragged(x: Double, y: Double, height: Double)
    func pinched(spread: Double)
    func touching(_ now: Bool)
    func tapped()
}

/// The look-around picture. For each point of the screen the shader works out which way that point
/// looks, then takes the matching spot of the 360 picture (360 degrees wide, 180 tall). While there
/// is a sharp picture that covers it, that is laid on top.
struct PanoramaView: UIViewRepresentable {
    let scene: PanoramaScene
    /// False for the small tile, which only shows the view.
    var isMain = true

    func makeCoordinator() -> PanoramaDrawer { PanoramaDrawer(scene: scene, isMain: isMain) }

    func makeUIView(context: Context) -> MTKView {
        let view = MTKView(frame: .zero, device: context.coordinator.device)
        view.delegate = context.coordinator
        view.colorPixelFormat = .bgra8Unorm
        view.clearColor = MTLClearColor(red: 0.043, green: 0.043, blue: 0.043, alpha: 1)
        view.preferredFramesPerSecond = isMain ? 60 : 15
        view.isUserInteractionEnabled = isMain
        if isMain {
            let drag = UIPanGestureRecognizer(target: context.coordinator, action: #selector(PanoramaDrawer.drag(_:)))
            drag.maximumNumberOfTouches = 1
            let pinch = UIPinchGestureRecognizer(target: context.coordinator, action: #selector(PanoramaDrawer.pinch(_:)))
            view.addGestureRecognizer(drag)
            view.addGestureRecognizer(UITapGestureRecognizer(target: context.coordinator, action: #selector(PanoramaDrawer.tap)))
            view.addGestureRecognizer(pinch)
        }
        return view
    }

    func updateUIView(_ view: MTKView, context: Context) {}

    static func dismantleUIView(_ view: MTKView, coordinator: PanoramaDrawer) {
        view.isPaused = true
        view.delegate = nil
    }
}

@MainActor
final class PanoramaDrawer: NSObject, MTKViewDelegate {
    let device = MTLCreateSystemDefaultDevice()
    private let scene: PanoramaScene
    private let isMain: Bool
    private var queue: MTLCommandQueue?
    private var pipeline: MTLRenderPipelineState?
    private var sampler: MTLSamplerState?
    private var sharpSampler: MTLSamplerState?
    private var around: FrameTextures?
    private var sharp: FrameTextures?
    /// Where the newest sharp frame whose marker could be read was taken from.
    private var marker: SharpMarker?
    private var markerOf = -1

    /// A sharp picture that stopped moving is no longer laid over the view.
    private static let sharpStale = 0.8

    init(scene: PanoramaScene, isMain: Bool) {
        self.scene = scene
        self.isMain = isMain
        super.init()
        guard let device else { return }
        queue = device.makeCommandQueue()
        around = FrameTextures(device: device)
        sharp = FrameTextures(device: device)
        // Made from its text as the app runs, so that building the app needs no Metal compiler.
        if let library = try? device.makeLibrary(source: PanoramaShader.source, options: nil) {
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
        sharpSampler = device.makeSamplerState(descriptor: sampling)
        // Wrapping left to right hides the seam behind the camera.
        sampling.sAddressMode = .repeat
        sampler = device.makeSamplerState(descriptor: sampling)
    }

    func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {}

    func draw(in view: MTKView) {
        let size = view.drawableSize
        guard size.width > 0, size.height > 0 else { return }
        let (aim, tanV) = scene.look(width: Double(size.width), height: Double(size.height), isMain: isMain)
        guard let latest = scene.around.latest, let queue, let pipeline, let around, let sharp,
              around.load(latest.frame, number: latest.number),
              let pass = view.currentRenderPassDescriptor, let drawable = view.currentDrawable,
              let commands = queue.makeCommandBuffer(), let encoder = commands.makeRenderCommandEncoder(descriptor: pass) else { return }

        var values = [Float](repeating: 0, count: PanoramaShader.valueCount)
        values[0] = Float(aim.yaw)
        values[1] = Float(aim.pitch)
        values[2] = Float(tanV)
        values[3] = Float(size.width / size.height)
        values[4] = around.isPlanar ? 1 : 0
        values[5] = around.isFull ? 1 : 0
        if let near = scene.sharp.latest, near.age < Self.sharpStale {
            if near.number != markerOf {
                markerOf = near.number
                // A frame whose marker cannot be read is drawn where the last good one was; they are a moment apart.
                marker = Light.marker(near.frame) ?? marker
            }
            if let marker, sharp.load(near.frame, number: near.number) {
                values[6] = 1
                values[7] = Float(marker.aim.yaw)
                values[8] = Float(marker.aim.pitch)
                values[9] = Float(marker.tanX)
                values[10] = Float(marker.tanY(width: Double(near.frame.width), height: Double(near.frame.height)))
                values[11] = Float(SharpMarker.strip)
                values[12] = sharp.isPlanar ? 1 : 0
                values[13] = sharp.isFull ? 1 : 0
            }
        } else { marker = nil }

        encoder.setRenderPipelineState(pipeline)
        encoder.setFragmentBytes(&values, length: values.count * MemoryLayout<Float>.stride, index: 0)
        // (Every slot must hold a texture; without a sharp picture its slots hold the other one's.)
        let near = values[6] == 1 ? sharp : around
        for slot in 0..<3 {
            encoder.setFragmentTexture(around.planes[min(slot, around.planes.count - 1)], index: slot)
            encoder.setFragmentTexture(near.planes[min(slot, near.planes.count - 1)], index: slot + 3)
        }
        encoder.setFragmentSamplerState(sampler, index: 0)
        encoder.setFragmentSamplerState(sharpSampler, index: 1)
        encoder.drawPrimitives(type: .triangleStrip, vertexStart: 0, vertexCount: 4)
        encoder.endEncoding()
        // The frames' memory must stay until the drawing is done.
        let held: [Any] = around.holding + near.holding
        commands.addCompletedHandler { @Sendable _ in withExtendedLifetime(held) {} }
        commands.present(drawable)
        commands.commit()
    }

    @objc func drag(_ gesture: UIPanGestureRecognizer) {
        guard let view = gesture.view else { return }
        scene.touching(gesture.state == .began || gesture.state == .changed)
        let moved = gesture.translation(in: view)
        gesture.setTranslation(.zero, in: view)
        if gesture.state == .changed || gesture.state == .began {
            scene.dragged(x: Double(moved.x), y: Double(moved.y), height: Double(view.bounds.height))
        }
    }

    @objc func tap() { scene.tapped() }

    @objc func pinch(_ gesture: UIPinchGestureRecognizer) {
        if gesture.state == .changed { scene.pinched(spread: Double(gesture.scale)) }
        gesture.scale = 1
    }
}

/// A video frame's planes as textures: light and colour apart, the way video carries them.
@MainActor
final class FrameTextures {
    private let device: MTLDevice
    private var cache: CVMetalTextureCache?
    private(set) var planes: [MTLTexture] = []
    /// What has to be kept while the textures are in use.
    private(set) var holding: [Any] = []
    /// Three planes (light and two colours) rather than two.
    private(set) var isPlanar = false
    /// Light runs from 0 to 255 rather than from 16 to 235.
    private(set) var isFull = false
    private var number = -1

    init(device: MTLDevice) {
        self.device = device
        CVMetalTextureCacheCreate(kCFAllocatorDefault, nil, device, nil, &cache)
    }

    /// Takes in a frame, unless it is the one already here. False if it cannot be drawn.
    func load(_ frame: RTCVideoFrame, number: Int) -> Bool {
        if number == self.number { return !planes.isEmpty }
        self.number = number
        if let kept = frame.buffer as? RTCCVPixelBuffer, let made = share(kept.pixelBuffer) {
            planes = made.compactMap { CVMetalTextureGetTexture($0) }
            holding = made + [frame]
            isPlanar = false
            isFull = Light.isFull(kept.pixelBuffer)
            return planes.count == 2
        }
        let i420 = frame.buffer.toI420()
        let width = Int(frame.width), height = Int(frame.height)
        let halfWidth = (width + 1) / 2, halfHeight = (height + 1) / 2
        let made = [copy(i420.dataY, Int(i420.strideY), width, height),
                    copy(i420.dataU, Int(i420.strideU), halfWidth, halfHeight),
                    copy(i420.dataV, Int(i420.strideV), halfWidth, halfHeight)].compactMap { $0 }
        planes = made.count == 3 ? made : []
        holding = made
        isPlanar = true
        isFull = false
        return made.count == 3
    }

    /// The textures of a frame the phone's hardware decoded, without copying it.
    private func share(_ pixels: CVPixelBuffer) -> [CVMetalTexture]? {
        guard let cache, CVPixelBufferGetPlaneCount(pixels) == 2 else { return nil }
        let formats: [MTLPixelFormat] = [.r8Unorm, .rg8Unorm]
        var made: [CVMetalTexture] = []
        for (plane, format) in formats.enumerated() {
            var texture: CVMetalTexture?
            CVMetalTextureCacheCreateTextureFromImage(kCFAllocatorDefault, cache, pixels, nil, format,
                                                      CVPixelBufferGetWidthOfPlane(pixels, plane), CVPixelBufferGetHeightOfPlane(pixels, plane), plane, &texture)
            guard let texture else { return nil }
            made.append(texture)
        }
        return made
    }

    private func copy(_ bytes: UnsafePointer<UInt8>, _ stride: Int, _ width: Int, _ height: Int) -> MTLTexture? {
        let setup = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .r8Unorm, width: width, height: height, mipmapped: false)
        setup.usage = .shaderRead
        guard let texture = device.makeTexture(descriptor: setup) else { return nil }
        texture.replace(region: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0, withBytes: bytes, bytesPerRow: stride)
        return texture
    }
}

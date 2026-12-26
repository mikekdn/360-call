import AVFoundation
import CoreMotion
import ExpoModulesCore
import MetalKit
import WebRTC

/// Which picture to draw: the connection it came in on (react-native-webrtc's number) and the track's id.
struct TrackRef: Record, Equatable {
  @Field var link: Int = -1
  @Field var id: String = ""

  static func == (a: TrackRef, b: TrackRef) -> Bool { a.link == b.link && a.id == b.id }
}

/// The parts of the call that have to be the iPhone's own: the 360 drawing, where the sound comes
/// out, and how the phone is held.
public final class PanoViewModule: Module {
  private let motion = CMMotionManager()

  private var sharp: SharpCut?
  private func stopSharp() { sharp?.stop(); sharp = nil }
  private var host: SameWifiHost?
  private let guest = SameWifiGuest()

  public func definition() -> ModuleDefinition {
    Name("PanoView")
    Events("onMotion", "onOpened", "onWifiAnswer")

    Function("startSound") { Self.startSound() }
    Function("stopSound") { Self.stopSound() }
    Function("startMotion") { self.startMotion() }
    Function("stopMotion") { self.motion.stopDeviceMotionUpdates() }
    Function("soundRoutes") { Self.soundRoutes() }
    Function("setSoundRoute") { (id: String) in Self.setSoundRoute(id) }
    // (iOS keeps a call with sound going by itself, and its crashes go to TestFlight.)
    Function("keepCall") { (_: String?) -> Void in return }
    AsyncFunction("hostWifi") { (offer: String) async throws -> [String: Any]? in
      self.host?.stop()
      guard let address = SameWifi.address() else { return nil }
      let host = try SameWifiHost(offer: offer) { [weak self] answer in self?.sendEvent("onWifiAnswer", ["answer": answer]) }
      guard let port = await host.start() else { return nil }
      self.host = host
      return ["address": address, "port": port, "key": host.key]
    }
    AsyncFunction("openWifi") { (address: String, port: Int, key: String) async throws -> String in try await self.guest.open(address, port, key) }
    AsyncFunction("answerWifi") { (answer: String) async throws -> Void in try await self.guest.answer(answer) }
    Function("stopWifi") {
      self.host?.stop()
      self.host = nil
      self.guest.close()
    }
    AsyncFunction("snapshot") { (path: String) -> Bool in MainActor.assumeIsolated { Self.snapshot(path) } }.runOnQueue(.main)
    AsyncFunction("startSharp") { (of: String) throws -> [String: Any] in
      self.stopSharp()
      let calls: NSObject? = self.appContext?.nativeModule(named: "WebRTCModule")
      guard let whole = OwnPicture.find(calls, of), let cut = SharpCut(of: whole, calls) else { throw Exception(name: "NoPicture", description: "The sharp picture could not be made.") }
      self.sharp = cut
      return cut.picture.described
    }
    Function("lookSharp") { (plan: [Double]) in self.sharp?.plan = plan.map(Float.init) }
    Function("stopSharp") { self.stopSharp() }
    Function("lastEnds") { [[String: Any]]() }
    // (An iPhone rings by a notice only, and runs nothing for long in the background without a call.)
    Function("listen") { (_: Bool) -> Void in return }
    Function("ring") { (_: String, _: String, _: String) -> Void in return }
    Function("stopRinging") {}
    Function("overLockScreen") { (_: Bool) -> Void in return }
    Function("opened") { () -> [String: Any]? in nil }
    // (On an iPhone the picture itself brings its small window: RTCPIPView in src/ui/CallScreen.tsx.)
    Function("smallWindow") { (_: Bool) -> Void in return }
    OnDestroy { self.motion.stopDeviceMotionUpdates() }

    View(PanoView.self) {
      Events("onNumbers")
      Prop("around") { (view: PanoView, track: TrackRef?) in view.show(track, sharp: false) }
      Prop("sharp") { (view: PanoView, track: TrackRef?) in view.show(track, sharp: true) }
      AsyncFunction("look") { (view: PanoView, yaw: Double, pitch: Double, tanV: Double) in view.look(yaw: yaw, pitch: pitch, tanV: tanV) }
      AsyncFunction("smallPicture") { (view: PanoView, across: Int, down: Int) -> Data in view.smallPicture(across, down) }
      AsyncFunction("people") { (view: PanoView, yaw: Double, pitch: Double, promise: Promise) in view.people(yaw: yaw, pitch: pitch) { promise.resolve($0) } }
    }
  }

  /// A call's sound comes out of the loudspeaker, unless a headset is connected.
  private static func startSound() {
    let setup = RTCAudioSessionConfiguration.webRTC()
    setup.category = AVAudioSession.Category.playAndRecord.rawValue
    setup.mode = AVAudioSession.Mode.videoChat.rawValue
    setup.categoryOptions = [.allowBluetooth, .defaultToSpeaker]
    RTCAudioSessionConfiguration.setWebRTC(setup)
    let session = RTCAudioSession.sharedInstance()
    session.lockForConfiguration()
    try? session.setConfiguration(setup)
    session.unlockForConfiguration()
  }

  private static func stopSound() {
    let session = RTCAudioSession.sharedInstance()
    session.lockForConfiguration()
    try? AVAudioSession.sharedInstance().setCategory(.ambient)
    session.unlockForConfiguration()
  }

  /// A still of the largest moving picture on the screen, as a JPEG.
  @MainActor private static func snapshot(_ path: String) -> Bool {
    var pictures: [UIView] = []
    func look(_ view: UIView) {
      if view.isHidden || view.alpha < 0.05 { return }
      if view is MTKView { pictures.append(view) }
      view.subviews.forEach(look)
    }
    UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.flatMap(\.windows).filter(\.isKeyWindow).forEach(look)
    guard let largest = pictures.max(by: { $0.bounds.width * $0.bounds.height < $1.bounds.width * $1.bounds.height }), largest.bounds.width > 0 else { return false }
    var taken = false
    let picture = UIGraphicsImageRenderer(bounds: largest.bounds).image { _ in taken = largest.drawHierarchy(in: largest.bounds, afterScreenUpdates: false) }
    return taken && (try? picture.jpegData(compressionQuality: 0.92)?.write(to: URL(fileURLWithPath: path))) != nil
  }

  /// Where the sound can come out now, and where it does.
  private static func soundRoutes() -> [[String: Any]] {
    let session = AVAudioSession.sharedInstance()
    let now = session.currentRoute.outputs.first
    let headsets = (session.availableInputs ?? []).filter { $0.portType != .builtInMic }
    let elsewhere = headsets.contains { $0.uid == now?.uid || $0.portName == now?.portName }
    var all: [[String: Any]] = [
      ["id": "speaker", "name": "Speaker", "on": now?.portType == .builtInSpeaker],
      ["id": "phone", "name": "Earpiece", "on": now?.portType == .builtInReceiver && !elsewhere],
    ]
    for one in headsets { all.append(["id": one.uid, "name": one.portName, "on": now?.uid == one.uid || now?.portName == one.portName]) }
    return all
  }

  private static func setSoundRoute(_ id: String) {
    let session = AVAudioSession.sharedInstance()
    let inputs = session.availableInputs ?? []
    if id == "speaker" {
      try? session.overrideOutputAudioPort(.speaker)
    } else {
      try? session.overrideOutputAudioPort(.none)
      if id == "phone" {
        // (Without this the video chat mode would go back to the loudspeaker.)
        try? session.setMode(.voiceChat)
        try? session.setPreferredInput(inputs.first { $0.portType == .builtInMic })
      } else {
        try? session.setPreferredInput(inputs.first { $0.uid == id })
      }
    }
  }

  /// Tells which way the phone's back points: two directions along the ground, and up.
  private func startMotion() {
    guard motion.isDeviceMotionAvailable else { return }
    motion.deviceMotionUpdateInterval = 1.0 / 60
    motion.startDeviceMotionUpdates(using: .xArbitraryZVertical, to: .main) { [weak self] reading, _ in
      guard let reading else { return }
      let m = reading.attitude.rotationMatrix, g = reading.gravity
      // The matrix can be meant either way round; gravity, which the phone reports too, tells which this is.
      let worldToPhone = abs(m.m13 + g.x) + abs(m.m23 + g.y) <= abs(m.m31 + g.x) + abs(m.m32 + g.y)
      let back = worldToPhone ? (-m.m31, -m.m32, -m.m33) : (-m.m13, -m.m23, -m.m33)
      self?.sendEvent("onMotion", ["x": back.0, "y": back.1, "z": back.2])
    }
  }
}

import CoreVideo
import ExpoModulesCore
import Foundation

/// What a part for a 360 camera offers. Speaking to such a camera takes its maker's own software, which
/// is not in this repository, so the part is a framework of its own (Camera360Part.framework) that the
/// app's owner puts in when signing. It says this same protocol for itself: the two meet by its name.
@objc(Camera360Part) public protocol Camera360Part: NSObjectProtocol {
  /// How the camera is linked, in words for someone about to do it.
  var how: String { get }
  /// Starts the whole picture, laid flat. `show` gets each picture and its time in nanoseconds, `step` what
  /// is happening, `over` why the camera went away; `done` why it could not start, or nil once it runs.
  func open(width: Int, height: Int, show: @escaping (CVPixelBuffer, Int64) -> Void, step: @escaping (String) -> Void,
            over: @escaping (String) -> Void, done: @escaping (String?) -> Void)
  func close(done: @escaping () -> Void)
}

/// The 360 camera for the calls (Camera360 in src/call/sender360.ts), if this app has a part for one.
public final class Camera360Module: Module {
  private var isOpen = false

  private static let part: Camera360Part? = {
    guard let place = Bundle.main.privateFrameworksURL?.appendingPathComponent("Camera360Part.framework"),
          let bundle = Bundle(url: place), bundle.load(), let maker = bundle.principalClass as? NSObject.Type else { return nil }
    return maker.init() as? Camera360Part
  }()

  public func definition() -> ModuleDefinition {
    Name("Camera360")
    Events("onStep", "onOver")
    Constant("how") { () -> String? in Self.part?.how }
    AsyncFunction("start") { (width: Int, height: Int) async throws -> [String: Any] in
      guard let part = Self.part else { throw problem("This app has no part for a 360 camera.") }
      await self.close(part)
      let calls: NSObject? = self.appContext?.nativeModule(named: "WebRTCModule")
      guard let picture = OwnPicture(calls, width: width, height: height) else { throw problem("The call is not ready.") }
      self.isOpen = true
      let why: String? = await withCheckedContinuation { done in
        part.open(width: width, height: height, show: { picture.show($0, at: $1) },
                  step: { [weak self] in self?.sendEvent("onStep", ["words": $0]) },
                  over: { [weak self] in self?.sendEvent("onOver", ["why": $0]) },
                  done: { done.resume(returning: $0) })
      }
      if let why {
        await self.close(part)
        throw problem(why)
      }
      return picture.described
    }
    AsyncFunction("stop") { () async -> Void in if let part = Self.part { await self.close(part) } }
  }

  private func close(_ part: Camera360Part) async {
    if !isOpen { return }
    isOpen = false
    await withCheckedContinuation { (done: CheckedContinuation<Void, Never>) in part.close { done.resume() } }
  }
}

private func problem(_ why: String) -> Exception { Exception(name: "CameraProblem", description: why) }

import Foundation

/// Which way a screen looks into the 360 picture. Yaw: positive looks right. Pitch: positive looks up.
public struct Aim: Equatable, Sendable {
    public var yaw: Double
    public var pitch: Double

    public init(yaw: Double, pitch: Double) { self.yaw = yaw; self.pitch = pitch }
}

/// Direction and zoom of this screen's view, and how fingers change them.
public struct LookAround: Equatable, Sendable {
    public static let fovs = 30.0...120.0
    public static let steepest = Double.pi / 2 - 0.01

    public var aim = Aim(yaw: 0, pitch: 0)
    /// Degrees from the top of the screen to the bottom.
    public private(set) var fov = 90.0

    public init() {}

    public static func clamp(_ pitch: Double) -> Double { min(steepest, max(-steepest, pitch)) }

    public var tanV: Double { tan(fov * .pi / 360) }
    public func tanH(width: Double, height: Double) -> Double { tanV * width / max(1, height) }

    /// A drag moves the picture with the finger, so the view turns the opposite way.
    public mutating func drag(x: Double, y: Double, height: Double) {
        let radiansPerPoint = (fov * .pi / 180) / max(1, height)
        aim.yaw -= x * radiansPerPoint
        aim.pitch = Self.clamp(aim.pitch + y * radiansPerPoint)
    }

    /// [spread] is how much further apart the fingers are than a moment ago (above 1 zooms in).
    public mutating func pinch(spread: Double) {
        guard spread > 0 else { return }
        fov = min(Self.fovs.upperBound, max(Self.fovs.lowerBound, fov / spread))
    }

    public mutating func resetZoom() { fov = 90 }

    /// Glides towards where someone else has turned the view, the short way round.
    public mutating func glide(to target: Aim) {
        var turn = (target.yaw - aim.yaw).truncatingRemainder(dividingBy: 2 * .pi)
        if turn > .pi { turn -= 2 * .pi }
        if turn < -.pi { turn += 2 * .pi }
        aim.yaw += abs(turn) < 0.0005 ? turn : turn * 0.2
        aim.pitch += (target.pitch - aim.pitch) * 0.2
    }
}

/// Looking around by moving the phone: the direction its back points, as if the screen were a
/// window into the scene. Tilting the phone sideways does not tilt the picture.
public struct MotionAim: Equatable, Sendable {
    /// How much of each new reading is taken; lower is steadier but slower.
    static let smoothing = 0.35

    // Where the phone's back points, smoothed: two directions along the ground, and up.
    private var x = 0.0, y = 1.0, z = 0.0
    public private(set) var heard = false
    /// The direction that counts as straight ahead.
    public private(set) var ahead = 0.0

    public init() {}

    public var aim: Aim { Aim(yaw: atan2(x, y), pitch: asin(min(1, max(-1, z)))) }

    /// Takes a reading. The first one changes [view] so that what is on screen stays put.
    public mutating func hear(_ back: (x: Double, y: Double, z: Double), view: inout LookAround) {
        guard heard else {
            (x, y, z) = back
            heard = true
            ahead = aim.yaw
            view.aim.pitch = LookAround.clamp(view.aim.pitch - aim.pitch)
            return
        }
        x += (back.x - x) * Self.smoothing
        y += (back.y - y) * Self.smoothing
        z += (back.z - z) * Self.smoothing
    }

    /// Where the screen looks: the swiped direction plus where the phone points.
    public func looking(from view: LookAround) -> Aim {
        guard heard else { return view.aim }
        return Aim(yaw: view.aim.yaw + aim.yaw - ahead, pitch: LookAround.clamp(view.aim.pitch + aim.pitch))
    }

    /// Straight ahead becomes wherever the phone points right now.
    public mutating func recentre() { if heard { ahead = aim.yaw } }

    /// The direction of the phone's back in a frame whose third axis is up, from its attitude
    /// matrix (rows m11…m33). A matrix can be meant either way round (phone to world or world to
    /// phone); gravity, which the phone reports as well, tells which one this is.
    public static func back(matrix m: [Double], gravity g: (x: Double, y: Double, z: Double)) -> (x: Double, y: Double, z: Double) {
        let worldToPhone = abs(m[2] + g.x) + abs(m[5] + g.y)
        let phoneToWorld = abs(m[6] + g.x) + abs(m[7] + g.y)
        return worldToPhone <= phoneToWorld ? (-m[6], -m[7], -m[8]) : (-m[2], -m[5], -m[8])
    }
}

/// The strip along the top of the sharp picture: 32 light and dark blocks that say where the
/// picture was taken from (12 of direction, 11 up-down, 7 of width, and two check blocks).
public struct SharpMarker: Equatable, Sendable {
    public static let blocks = 32
    /// The share of the picture's height the strip takes.
    public static let strip = 1.0 / 40

    public var aim: Aim
    /// How far the picture reaches sideways, as a tangent.
    public var tanX: Double

    public init(aim: Aim, tanX: Double) { self.aim = aim; self.tanX = tanX }

    /// How far it reaches up and down, given the size of the whole frame.
    public func tanY(width: Double, height: Double) -> Double { tanX * height * (1 - Self.strip) / max(1, width) }

    /// Nil when the check blocks do not fit, as with an all-black picture.
    public init?(lit: [Bool]) {
        guard lit.count == Self.blocks else { return nil }
        func odd(_ range: Range<Int>) -> Bool { lit[range].filter { $0 }.count % 2 == 1 }
        func number(_ range: Range<Int>) -> Double { Double(lit[range].reduce(0) { $0 * 2 + ($1 ? 1 : 0) }) }
        guard lit[30] == !odd(0..<12), lit[31] == !odd(12..<30) else { return nil }
        aim = Aim(yaw: number(0..<12) / 4096 * 2 * .pi - .pi, pitch: number(12..<23) / 2047 * .pi - .pi / 2)
        tanX = tan((number(23..<30) + 20) * .pi / 360)
    }
}

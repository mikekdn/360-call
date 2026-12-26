import Foundation

/// The lines and curves of an SVG path, so that the app draws the very icons the web page does.
public struct SVGPath: Equatable, Sendable {
    public struct Point: Equatable, Sendable {
        public var x: Double, y: Double
        public init(_ x: Double, _ y: Double) { self.x = x; self.y = y }
        static func + (a: Point, b: Point) -> Point { Point(a.x + b.x, a.y + b.y) }
        static func - (a: Point, b: Point) -> Point { Point(a.x - b.x, a.y - b.y) }
    }

    public enum Step: Equatable, Sendable {
        case move(Point)
        case line(Point)
        case curve(Point, Point, to: Point)
        case close
    }

    public private(set) var steps: [Step] = []

    /// Nil if the text is not a path this understands (M L H V C S A Z, large and small).
    public init?(_ text: String) {
        var reader = Reader(text)
        var here = Point(0, 0), start = Point(0, 0)
        var lastHandle: Point? // the second handle of the curve before, for S
        var command: Character?
        while let next = reader.command() ?? (reader.atNumber ? command : nil) {
            command = next == "M" ? "L" : next == "m" ? "l" : next // more numbers after a move are lines
            let relative = next.isLowercase
            let base = relative ? here : Point(0, 0)
            var handle: Point?
            switch Character(next.lowercased()) {
            case "m":
                guard let p = reader.point() else { return nil }
                here = base + p; start = here
                steps.append(.move(here))
            case "l":
                guard let p = reader.point() else { return nil }
                here = base + p
                steps.append(.line(here))
            case "h":
                guard let x = reader.number() else { return nil }
                here.x = base.x + x
                steps.append(.line(here))
            case "v":
                guard let y = reader.number() else { return nil }
                here.y = base.y + y
                steps.append(.line(here))
            case "c":
                guard let a = reader.point(), let b = reader.point(), let p = reader.point() else { return nil }
                steps.append(.curve(base + a, base + b, to: base + p))
                handle = base + b; here = base + p
            case "s":
                guard let b = reader.point(), let p = reader.point() else { return nil }
                let a = lastHandle.map { here + (here - $0) } ?? here
                steps.append(.curve(a, base + b, to: base + p))
                handle = base + b; here = base + p
            case "a":
                guard let r = reader.point(), let turn = reader.number(), let large = reader.flag(), let sweep = reader.flag(),
                      let p = reader.point() else { return nil }
                let end = base + p
                steps += Self.arc(from: here, to: end, radii: r, turn: turn * .pi / 180, large: large, sweep: sweep)
                here = end
            case "z":
                steps.append(.close)
                here = start
            default: return nil
            }
            lastHandle = handle
        }
        guard reader.atEnd, !steps.isEmpty else { return nil }
    }

    /// An elliptical arc as curves (the method in the SVG specification's implementation notes).
    private static func arc(from a: Point, to b: Point, radii: Point, turn: Double, large: Bool, sweep: Bool) -> [Step] {
        var rx = abs(radii.x), ry = abs(radii.y)
        guard rx > 0, ry > 0, a != b else { return a == b ? [] : [.line(b)] }
        let c = cos(turn), s = sin(turn)
        let dx = (a.x - b.x) / 2, dy = (a.y - b.y) / 2
        let x1 = c * dx + s * dy, y1 = -s * dx + c * dy
        let stretch = x1 * x1 / (rx * rx) + y1 * y1 / (ry * ry)
        if stretch > 1 { rx *= stretch.squareRoot(); ry *= stretch.squareRoot() }
        let below = rx * rx * y1 * y1 + ry * ry * x1 * x1
        let root = max(0, (rx * rx * ry * ry - below) / below).squareRoot() * (large == sweep ? -1 : 1)
        let cx = root * rx * y1 / ry, cy = -root * ry * x1 / rx
        let middle = Point(c * cx - s * cy + (a.x + b.x) / 2, s * cx + c * cy + (a.y + b.y) / 2)
        let from = atan2((y1 - cy) / ry, (x1 - cx) / rx)
        var sweepBy = atan2((-y1 - cy) / ry, (-x1 - cx) / rx) - from
        if sweep, sweepBy < 0 { sweepBy += 2 * .pi }
        if !sweep, sweepBy > 0 { sweepBy -= 2 * .pi }
        let pieces = max(1, Int((abs(sweepBy) / (.pi / 2) - 1e-9).rounded(.up)))
        let each = sweepBy / Double(pieces)
        let reach = 4.0 / 3 * tan(each / 4)
        func place(_ x: Double, _ y: Double) -> Point { Point(c * rx * x - s * ry * y + middle.x, s * rx * x + c * ry * y + middle.y) }
        return (0..<pieces).map { n in
            let t0 = from + each * Double(n), t1 = t0 + each
            return .curve(place(cos(t0) - reach * sin(t0), sin(t0) + reach * cos(t0)),
                          place(cos(t1) + reach * sin(t1), sin(t1) - reach * cos(t1)),
                          to: n == pieces - 1 ? b : place(cos(t1), sin(t1)))
        }
    }

    private struct Reader {
        let text: [Character]
        var at = 0
        init(_ text: String) { self.text = Array(text) }

        mutating func skip() { while at < text.count, text[at] == " " || text[at] == "," || text[at] == "\n" { at += 1 } }
        var atEnd: Bool { mutating get { skip(); return at >= text.count } }
        var atNumber: Bool { mutating get { skip(); return at < text.count && (text[at].isNumber || "+-.".contains(text[at])) } }

        mutating func command() -> Character? {
            skip()
            guard at < text.count, text[at].isLetter else { return nil }
            at += 1
            return text[at - 1]
        }

        mutating func flag() -> Bool? {
            skip()
            guard at < text.count, text[at] == "0" || text[at] == "1" else { return nil }
            at += 1
            return text[at - 1] == "1"
        }

        mutating func number() -> Double? {
            skip()
            var word = "", dotted = false
            while at < text.count {
                let c = text[at]
                if c.isNumber { word.append(c) } else if (c == "-" || c == "+"), word.isEmpty { word.append(c) } else if c == ".", !dotted {
                    dotted = true
                    word.append(c)
                } else { break }
                at += 1
            }
            return Double(word.hasPrefix(".") ? "0" + word : word.replacingOccurrences(of: "-.", with: "-0."))
        }

        mutating func point() -> Point? {
            guard let x = number(), let y = number() else { return nil }
            return Point(x, y)
        }
    }
}

/// The app's sounds, made here so that no sound file is needed. Each is a whole WAV file.
public enum Tones {
    static let rate = 44100.0

    /// A soft two-note "ping" for a new chat message.
    public static func ping() -> Data {
        wav(seconds: 0.27) { t in (t < 0.09 ? 880 : 1320, 0.3 * pow(0.001 / 0.3, min(1, t / 0.26))) }
    }

    /// The short "pop" of a like held too long.
    public static func pop() -> Data {
        wav(seconds: 0.11) { t in (900 * pow(250.0 / 900, min(1, t / 0.09)), 0.5 * pow(0.001 / 0.5, min(1, t / 0.1))) }
    }

    /// Two beats and a pause, to be played over and over while someone is calling.
    public static func ring() -> Data {
        wav(seconds: 2) { t in
            let into = t < 0.4 ? t : t - 0.4
            guard into < 0.3 else { return (520, 0) }
            return (520, into < 0.03 ? 0.25 * into / 0.03 : into < 0.25 ? 0.25 : 0.25 * (0.3 - into) / 0.05)
        }
    }

    /// [voice] gives the pitch and loudness at each moment.
    private static func wav(seconds: Double, voice: (Double) -> (pitch: Double, volume: Double)) -> Data {
        let count = Int(seconds * rate)
        var file = Data()
        func add32(_ n: Int) { withUnsafeBytes(of: UInt32(n).littleEndian) { file.append(contentsOf: $0) } }
        func add16(_ n: Int) { withUnsafeBytes(of: UInt16(truncatingIfNeeded: n).littleEndian) { file.append(contentsOf: $0) } }
        file.append(contentsOf: Array("RIFF".utf8)); add32(36 + count * 2); file.append(contentsOf: Array("WAVEfmt ".utf8))
        add32(16); add16(1); add16(1); add32(Int(rate)); add32(Int(rate) * 2); add16(2); add16(16)
        file.append(contentsOf: Array("data".utf8)); add32(count * 2)
        var phase = 0.0
        for n in 0..<count {
            let (pitch, volume) = voice(Double(n) / rate)
            phase += 2 * .pi * pitch / rate
            add16(Int(sin(phase) * volume * 32767))
        }
        return file
    }
}

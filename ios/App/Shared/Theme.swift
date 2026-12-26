import CallCore
import SwiftUI

/// Colours and shapes of the web page.
enum Theme {
    static let blue = Color(hex: 0x0A84FF)
    static let go = Color(hex: 0x34C759)
    static let join = Color(hex: 0x31A24C)
    static let live = Color(hex: 0x1F7A37)
    static let end = Color(hex: 0xF02849)
    static let problem = Color(hex: 0xFF9C94)

    /// Deep navy running to purple, behind the cards and the chat.
    static let card = LinearGradient(colors: [Color(hex: 0x202A63, opacity: 0.96), Color(hex: 0x2A1B5C, opacity: 0.96)],
                                     startPoint: .topLeading, endPoint: .bottomTrailing)

    /// The colour of a person's tile goes with their place, so everyone in the call sees the same ones.
    static func color(ofPlace place: Int) -> Color {
        let all: [UInt32] = [0x0A84FF, 0x30A46C, 0xE5484D, 0xF08C00, 0x8E4EC6, 0x12A594]
        return Color(hex: all[max(0, place - 1) % all.count])
    }
}

extension Color {
    nonisolated init(hex: UInt32, opacity: Double = 1) {
        self.init(.sRGB, red: Double(hex >> 16 & 0xFF) / 255, green: Double(hex >> 8 & 0xFF) / 255, blue: Double(hex & 0xFF) / 255, opacity: opacity)
    }
}

/// The soft backdrop behind the list of rooms and an empty call.
struct Backdrop: View {
    var body: some View {
        GeometryReader { space in
            let size = max(space.size.width, space.size.height)
            ZStack {
                Color(hex: 0x10142B)
                RadialGradient(colors: [Color(hex: 0x7B2FF7), .clear], center: UnitPoint(x: 0.9, y: 0.9), startRadius: 0, endRadius: size * 0.6)
                RadialGradient(colors: [Color(hex: 0x3B4CCA), .clear], center: UnitPoint(x: 0.2, y: 0.1), startRadius: 0, endRadius: size * 0.6)
            }
        }
        .ignoresSafeArea()
    }
}

/// A picture given as an SVG path on a 24 by 24 grid.
struct PathShape: Shape {
    let steps: [SVGPath.Step]
    /// Draws it top to bottom, which turns a thumbs up into a thumbs down.
    var flipped = false

    init(_ text: String, flipped: Bool = false) {
        steps = SVGPath(text)?.steps ?? []
        self.flipped = flipped
    }

    func path(in rect: CGRect) -> Path {
        let scale = min(rect.width, rect.height) / 24
        func place(_ p: SVGPath.Point) -> CGPoint {
            CGPoint(x: rect.midX + (p.x - 12) * scale, y: rect.midY + (flipped ? 12 - p.y : p.y - 12) * scale)
        }
        var path = Path()
        for step in steps {
            switch step {
            case .move(let p): path.move(to: place(p))
            case .line(let p): path.addLine(to: place(p))
            case .curve(let a, let b, let p): path.addCurve(to: place(p), control1: place(a), control2: place(b))
            case .close: path.closeSubpath()
            }
        }
        return path
    }
}

/// The page's own drawings of the likes: chunky rounded shapes, blue, and pink for the hearts.
struct LikeIcon: View {
    let like: String
    var size: CGFloat = 24

    private static let thumb = "M3.7 10.3h1a1.5 1.5 0 0 1 1.5 1.5v7.9a1.5 1.5 0 0 1-1.5 1.5h-1a1.5 1.5 0 0 1-1.5-1.5v-7.9a1.5 1.5 0 0 1 1.5-1.5zM9 20.4v-9.3l3.5-6.6c.6-1.1 2.5-.8 2.5.8v4.3h4.5c1.3 0 2.2 1.2 1.8 2.4l-1.9 7c-.2.8-1 1.4-1.8 1.4H9z"
    private static let heart = "M12 20.3l-1.3-1.2C6 14.9 3 12.1 3 8.7 3 6 5.1 4 7.7 4c1.6 0 3.2.8 4.3 2 1.1-1.2 2.7-2 4.3-2C18.9 4 21 6 21 8.7c0 3.4-3 6.2-7.7 10.4L12 20.3z"
    private static let broken = "M10.6 5.2C9.8 4.4 8.8 4 7.7 4 5.1 4 3 6 3 8.7c0 3.3 2.9 6 7.4 10.1l.9-6.6-2.6-1.9 1.9-5.1zM13.6 4.9l-1.5 4.6 2.7 2-1.2 7.6C18.1 15 21 12.2 21 8.7 21 6 18.9 4 16.3 4c-1 0-1.9.3-2.7.9z"

    var body: some View {
        let hearted = like == "❤️" || like == "💔"
        let shape = PathShape(like == "❤️" ? Self.heart : like == "💔" ? Self.broken : Self.thumb, flipped: like == "👎")
        let color = Color(hex: hearted ? 0xFF3B6B : 0x3F5FFF)
        ZStack {
            shape.fill(color)
            shape.stroke(color, style: StrokeStyle(lineWidth: 1.3 * size / 24, lineJoin: .round))
        }
        .frame(width: size, height: size)
    }
}

/// A reaction: the app's own heart and thumb, and the phone's emoji for the faces.
struct ReactionIcon: View {
    let kind: String
    var size: CGFloat = 14

    var body: some View {
        if Likes.all.contains(kind) { LikeIcon(like: kind, size: size) } else { Text(kind).font(.system(size: size * 0.92)) }
    }
}

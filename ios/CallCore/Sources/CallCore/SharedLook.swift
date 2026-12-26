import Foundation

/// The room's shared view as this device knows it. Everyone looks the same way, and one person at
/// a time turns the view: whoever switched motion on last, or, while nobody has, whoever swiped
/// first (until they have been still for a moment). The server keeps the direction and who has the
/// controls; this decides what to tell it, and when. Times are in seconds.
public struct SharedLook: Sendable {
    /// What to tell the server beyond "still watching".
    public struct Post: Equatable, Sendable {
        public var aim: Aim?
        public var claim: Bool
        public var release: Bool

        public init(aim: Aim? = nil, claim: Bool = false, release: Bool = false) {
            self.aim = aim; self.claim = claim; self.release = release
        }
    }

    /// What follows from hearing the room's state.
    public struct Heard: Equatable, Sendable {
        /// Someone else took the controls, so this phone's motion goes off.
        public var stopMotion = false
        public var say: String?
    }

    public let viewer: String
    public private(set) var version = 0
    public private(set) var holder: LooksState.Holder?
    /// The room's direction, as last heard; nil until the server has said.
    public private(set) var aim: Aim?
    /// A swipe here has yet to be sent.
    public var turnedByMe = false

    private var sent = ""
    private var postedAt = -Double.infinity
    private var posting = false
    private var waiting: Post? // taking or giving back the controls, held up by a request in flight
    private var mineUntil = -Double.infinity
    private var claimingUntil = -Double.infinity

    public init(viewer: String) { self.viewer = viewer }

    /// A made-up name for this device, for as long as one call lasts.
    public static func makeViewer() -> String {
        String((0..<10).map { _ in "abcdefghijklmnopqrstuvwxyz0123456789".randomElement()! })
    }

    public var someoneElseSteers: Bool { holder.map { $0.id != viewer } ?? false }

    /// True from this device's own turn until the server has had time to say so itself.
    public func iSteer(now: Double) -> Bool { !someoneElseSteers && (holder != nil || now < mineUntil) }

    /// Whether this screen should glide after the room's direction rather than keep its own.
    public func follows(now: Double, touching: Bool) -> Bool {
        aim != nil && !iSteer(now: now) && !turnedByMe && !(touching && !someoneElseSteers)
    }

    public mutating func hear(_ state: LooksState, now: Double, motion: Bool) -> Heard {
        let was = holder
        version = state.version
        holder = state.holder
        aim = Aim(yaw: state.yaw, pitch: state.pitch)
        var result = Heard()
        guard someoneElseSteers, let holder else { return result }
        if motion, holder.locked || now > claimingUntil {
            result.stopMotion = true
            result.say = holder.locked ? "\(holder.name) has locked the view." : "\(holder.name) is turning the view now."
        } else if was?.id != holder.id || was?.locked != holder.locked {
            result.say = holder.locked ? "\(holder.name) has locked the view." : "\(holder.name) is turning the view."
        }
        return result
    }

    /// Switching motion on takes the controls, also from whoever has them now.
    public mutating func willClaim(now: Double) { claimingUntil = now + 4 }

    /// Asked ten times a second: what to send now, if anything. [looking] is where the screen looks.
    public mutating func tick(now: Double, looking: Aim, motion: Bool) -> Post? {
        guard !posting else { return nil }
        let place = String(format: "%.3f %.3f", looking.yaw, looking.pitch)
        if motion, !someoneElseSteers {
            // With motion on this phone holds the controls, and takes them back if the server forgot.
            if !iSteer(now: now) { return begin(Post(aim: looking, claim: true), now: now) }
            if place != sent { sent = place; return begin(Post(aim: looking), now: now) }
        } else if turnedByMe, !someoneElseSteers {
            turnedByMe = false
            sent = place
            return begin(Post(aim: looking), now: now)
        }
        turnedByMe = false
        return now - postedAt > 1 ? begin(Post(), now: now) : nil
    }

    /// Marks a post as on its way. Nil if another one is; taking or giving back the controls then
    /// waits its turn and comes out of finished().
    public mutating func begin(_ post: Post, now: Double) -> Post? {
        if posting {
            if post.claim || post.release { waiting = post }
            return nil
        }
        posting = true
        postedAt = now
        if post.claim { claimingUntil = max(claimingUntil, now + 2) }
        if post.aim != nil { mineUntil = now + 1.5 }
        return post
    }

    /// The post has been answered, or has failed. Gives the next one if one was waiting.
    public mutating func finished(now: Double) -> Post? {
        posting = false
        guard let next = waiting else { return nil }
        waiting = nil
        return begin(next, now: now)
    }
}

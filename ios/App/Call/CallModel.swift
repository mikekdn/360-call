import AVFoundation
import CallCore
import CoreMotion
import SwiftUI
import WebRTC

/// The call of one room. The phone with the 360 camera sends to "<room>". Everyone else who talks
/// or shares a camera takes a numbered place, "<room>-p1" to "<room>-p6", and sends there. Everyone
/// receives all the places but their own.
@MainActor
final class CallModel: ObservableObject, PanoramaScene {
    enum Quality { case good, weak, poor }

    /// Someone else in the call, with or without a picture.
    struct Person: Identifiable {
        let place: Int
        var name = ""
        var picture: RTCVideoTrack?
        var sound: RTCAudioTrack?
        /// Their camera is on.
        var isSeen = false
        var quality = Quality.good
        var id: Int { place }
    }

    /// Which picture fills the screen; the rest are tiles.
    enum Big: Equatable { case around, person(Int), me }

    @Published private(set) var people: [Person] = []
    @Published private(set) var big = Big.around
    /// There is a 360 picture to look around in.
    @Published private(set) var has360 = false
    /// The phone with the 360 camera is connected, perhaps with its video off.
    @Published private(set) var link360 = false
    @Published private(set) var isTalking = false
    @Published private(set) var isSharingCamera = false
    @Published private(set) var isFrontCamera = true
    @Published private(set) var soundOn = true
    @Published private(set) var motionOn = false
    @Published private(set) var myPicture: RTCVideoTrack?
    /// Goes up each time the 360 view is touched, which brings the buttons back.
    @Published private(set) var touches = 0

    let around = FrameBox()
    let sharp = FrameBox()
    let floating = FloatingPicture()

    private weak var room: RoomModel?
    private let client: RoomClient
    private var viewer: String { shared.viewer }
    private var running: [Task<Void, Never>] = []
    private var ended = false
    private var soundTurn = 0

    // Receiving.
    private var camera360: StreamWatcher?
    private var sharpWatcher: StreamWatcher?
    private var places: [Int: StreamWatcher] = [:]
    private var pictureChecks: [Int: PictureCheck] = [:]
    private var sound360: RTCAudioTrack?
    /// Held on to because a track that is let go of stops giving its picture.
    private var track360: RTCVideoTrack?
    private var sharpTrack: RTCVideoTrack?
    private var names: [Int: String] = [:]
    private var arrivedBefore: [Int: (lost: Double, got: Double)] = [:]
    /// Once someone picks the big picture themselves, the app stops choosing for them.
    private var chosen = false

    // Sending.
    private var camera: CameraSource?
    private var microphone: RTCAudioTrack?
    private var sending: PeerLink?
    private var sendingSession: URL?
    private var sendsSound = false
    private(set) var myPlace = 0
    /// Counts the tries at sending, so that an overtaken one stops.
    private var attempt = 0
    private var rejoinUntil: Date?

    // Looking.
    private var view = LookAround()
    private var shared = SharedLook(viewer: SharedLook.makeViewer())
    private var motion = MotionAim()
    private let motionManager = CMMotionManager()
    private var screen = (width: 1.0, height: 1.0)
    private var isTouching = false

    init(room: RoomModel) {
        self.room = room
        client = room.client
        floating.call = self
    }

    private var now: Double { ProcessInfo.processInfo.systemUptime }
    private func say(_ text: String) { room?.say(text) }
    private var title: String { room?.title ?? "" }
    private var myName: String { room?.app.myName ?? "" }

    // MARK: Joining and leaving

    func join(video: Bool) {
        UIApplication.shared.isIdleTimerDisabled = true
        let first = Task {
            let hears = await AVCaptureDevice.requestAccess(for: .audio)
            let sees = video ? await AVCaptureDevice.requestAccess(for: .video) : false
            guard !ended else { return }
            soundTurn = MediaEngine.startSound(microphone: hears)
            startWatching()
            if !hears { say("The microphone is not allowed, so you can only listen. Change it in the phone's Settings.") }
            isTalking = hears
            isSharingCamera = sees
            await startSending()
        }
        running = [first, Task { await followWho() }, Task { await followLooks() }, Task { await keepLooking() },
                   Task { await keepChecking() }, Task { await keepMeasuring() }]
    }

    private func startWatching() {
        let name = client.room
        camera360 = StreamWatcher(client: client, stream: Streams.camera(name), retry: 2) { [weak self] in self?.cameraChanged($0) }
        camera360?.start()
        for place in 1...Streams.places {
            let watcher = StreamWatcher(client: client, stream: Streams.place(place, in: name)) { [weak self] in self?.placeChanged(place, $0) }
            places[place] = watcher
            watcher.start()
        }
        sharpWatcher = StreamWatcher(client: client, stream: Streams.sharp(name), sound: false) { [weak self] in self?.sharpChanged($0) }
    }

    func end() {
        guard !ended else { return }
        ended = true
        attempt += 1
        running.forEach { $0.cancel() }
        camera360?.stop()
        sharpWatcher?.stop()
        places.values.forEach { $0.stop() }
        for person in people { forgetPicture(of: person) }
        closeSending()
        motionManager.stopDeviceMotionUpdates()
        floating.stop()
        UIApplication.shared.isIdleTimerDisabled = false
        let client = client, viewer = viewer, camera = camera, soundTurn = soundTurn
        Task {
            await camera?.stop()
            MediaEngine.stopSound(soundTurn)
            try? await client.leaveCall(viewer: viewer)
        }
    }

    // MARK: The 360 camera

    private func cameraChanged(_ change: StreamWatcher.Change) {
        switch change {
        case .arrived(let picture, let sound):
            track360 = picture
            picture?.add(around)
            sound?.isEnabled = soundOn
            sound360 = sound
        case .state(.connected):
            if !link360 { say("\(title): 360 camera live. Drag to look around.") }
            link360 = true
            has360 = true
        case .state(.interrupted): say("Connection interrupted. Waiting for it to come back…")
        case .state: break
        case .gone:
            say("\(title). The 360 camera stopped.")
            lose360()
        case .nobody(let problem):
            if problem == .unreachable { say("Cannot reach the media server. Retrying…") }
            lose360()
        }
        arrange()
    }

    private func lose360() {
        link360 = false
        has360 = false
        sound360 = nil
        track360 = nil
        around.clear()
    }

    private func sharpChanged(_ change: StreamWatcher.Change) {
        switch change {
        case .arrived(let picture, _):
            sharpTrack = picture
            picture?.add(sharp)
        case .gone, .nobody:
            sharpTrack = nil
            sharp.clear()
        case .state: break
        }
        floating.pictureChanged()
    }

    // MARK: The other people

    private func placeChanged(_ place: Int, _ change: StreamWatcher.Change) {
        switch change {
        case .arrived(let picture, let sound):
            sound?.isEnabled = soundOn
            people.removeAll { $0.place == place }
            people.append(Person(place: place, name: names[place] ?? "", picture: picture, sound: sound))
            let check = PictureCheck { [weak self] in self?.pictureCame(place) }
            pictureChecks[place] = check
            picture?.add(check)
        case .gone: leave(place)
        case .nobody, .state: break
        }
        arrange()
    }

    private func pictureCame(_ place: Int) {
        guard let at = people.firstIndex(where: { $0.place == place }), !people[at].isSeen else { return }
        people[at].isSeen = true
        arrange()
    }

    private func forgetPicture(of person: Person) {
        if let check = pictureChecks.removeValue(forKey: person.place) { person.picture?.remove(check) }
        arrivedBefore[person.place] = nil
    }

    private func leave(_ place: Int) {
        for person in people where person.place == place { forgetPicture(of: person) }
        people.removeAll { $0.place == place }
    }

    /// Says where this phone is, and learns who else is where.
    private func followWho() async {
        while !Task.isCancelled {
            let answer = myPlace > 0
                ? try? await client.here(myPlace, name: myName, viewer: viewer)
                : try? await client.people(viewer: viewer)
            if let answer {
                names = Dictionary(uniqueKeysWithValues: (1...Streams.places).compactMap { place in answer.name(at: place).map { (place, $0) } })
                for at in people.indices {
                    let name = names[people[at].place] ?? ""
                    if people[at].name != name { people[at].name = name }
                }
            }
            try? await Task.sleep(for: .seconds(3))
        }
    }

    /// How well each person is arriving, from what their link has lost lately.
    private func keepMeasuring() async {
        while !Task.isCancelled {
            try? await Task.sleep(for: .seconds(4))
            if Task.isCancelled { return }
            for (place, watcher) in places {
                guard watcher.isLive, let link = watcher.link else { continue }
                let now = await link.arrivals()
                let before = arrivedBefore.updateValue(now, forKey: place)
                guard let before, let at = people.firstIndex(where: { $0.place == place }) else { continue }
                let lost = max(0, now.lost - before.lost), got = max(0, now.got - before.got)
                let share = lost + got > 0 ? lost / (lost + got) : 1 // nothing arriving at all is poor
                let quality: Quality = share > 0.12 ? .poor : share > 0.03 ? .weak : .good
                if people[at].quality != quality { people[at].quality = quality }
            }
        }
    }

    // MARK: Which picture is big

    func enlarge(_ picture: Big) {
        chosen = true
        big = picture
        floating.pictureChanged()
    }

    private func canFill(_ picture: Big) -> Bool {
        switch picture {
        case .around: return has360
        case .person(let place): return people.contains { $0.place == place && $0.isSeen }
        case .me: return isSharingCamera
        }
    }

    /// Picks the big picture while nobody has: the 360 view if there is one, else someone's
    /// camera, else this phone's own.
    private func arrange() {
        if chosen, canFill(big) { return }
        chosen = false
        let someone = people.first { $0.isSeen }.map { Big.person($0.place) }
        var next = has360 ? Big.around : someone ?? (isSharingCamera ? .me : .around)
        if !has360, case .person = big, canFill(big) { next = big } // no jumping from person to person
        if big != next { big = next }
        floating.pictureChanged()
    }

    /// There is a picture that fills the screen; without one the backdrop shows.
    var hasBigPicture: Bool { canFill(big) }

    /// The picture for the small window over other apps. The 360 view cannot be drawn while the
    /// app is in the background, but the sharp picture of the part being looked at can be shown.
    var floatingTrack: RTCVideoTrack? {
        switch big {
        case .around: return sharpTrack
        case .person(let place): return people.first { $0.place == place }?.picture
        case .me: return people.first { $0.isSeen }?.picture
        }
    }

    // MARK: Sound

    func toggleSound() {
        soundOn.toggle()
        sound360?.isEnabled = soundOn
        for person in people { person.sound?.isEnabled = soundOn }
    }

    // MARK: Talking and sharing the camera

    func toggleTalking() {
        Task {
            if !isTalking {
                guard await AVCaptureDevice.requestAccess(for: .audio) else {
                    return say("The microphone is not allowed. Change it in the phone's Settings.")
                }
                if microphone == nil { soundTurn = MediaEngine.startSound(microphone: true) }
            }
            isTalking.toggle()
            // While the camera is being sent the microphone goes on and off on the same link.
            if sending != nil, isSharingCamera, sendsSound || !isTalking { microphone?.isEnabled = isTalking } else { await startSending() }
        }
    }

    func toggleCamera() {
        Task {
            if !isSharingCamera {
                guard await AVCaptureDevice.requestAccess(for: .video) else {
                    return say("The camera is not allowed. Change it in the phone's Settings.")
                }
            }
            isSharingCamera.toggle()
            await startSending()
        }
    }

    func flipCamera() {
        Task {
            guard isSharingCamera, let camera else { return }
            if await camera.start(front: !camera.isFront) { isFrontCamera = camera.isFront } else {
                isSharingCamera = false
                await startSending()
                say("Could not switch cameras, so the camera was turned off.")
            }
        }
    }

    /// Drops the outgoing link and gives the place back.
    private func closeSending() {
        sending?.close()
        sending = nil
        let session = sendingSession, freed = myPlace
        sendingSession = nil
        myPlace = 0
        guard session != nil || freed > 0 else { return }
        Task {
            // The old session goes first, so that this phone does not meet its own picture there.
            if let session { await client.end(session) }
            if freed > 0, freed != myPlace, !ended { places[freed]?.start() }
        }
    }

    private func stopSending(_ message: String) async {
        isTalking = false
        isSharingCamera = false
        rejoinUntil = nil
        await startSending()
        say(message)
    }

    /// (Re)starts the outgoing link with whatever is switched on now.
    private func startSending() async {
        attempt += 1
        let mine = attempt
        closeSending()
        if isSharingCamera {
            let camera = camera ?? CameraSource()
            self.camera = camera
            if !camera.isRunning {
                let started = await camera.start(front: isFrontCamera)
                guard mine == attempt else { return }
                isFrontCamera = camera.isFront
                if !started {
                    isSharingCamera = false
                    say("The camera could not be started.")
                }
            }
        } else {
            await camera?.stop()
            guard mine == attempt else { return }
        }
        myPicture = isSharingCamera ? camera?.track : nil
        arrange()
        guard isTalking || isSharingCamera else { return }

        // Taking a place someone is already using would cut them off, so look at every place first.
        for _ in 0..<80 where places.values.contains(where: { !$0.checked }) {
            try? await Task.sleep(for: .milliseconds(100))
            guard mine == attempt else { return }
        }
        guard let free = (1...Streams.places).first(where: { places[$0]?.isLive != true }) else {
            return await stopSending("The call is full: \(Streams.places) people are already talking or sharing.")
        }
        guard let link = PeerLink() else { return }
        link.changed = { [weak self] state in
            guard let self, mine == self.attempt, state == .connected, self.rejoinUntil != nil else { return }
            self.rejoinUntil = nil
            self.say("Back in the call.")
        }
        myPlace = free
        places[free]?.stop()
        leave(free)
        sending = link
        sendsSound = isTalking
        if isTalking {
            let track = microphone ?? {
                let factory = MediaEngine.shared.factory
                return factory.audioTrack(with: factory.audioSource(with: nil), trackId: "microphone")
            }()
            track.isEnabled = true
            microphone = track
            link.send(track)
        }
        if let picture = myPicture { link.send(picture) }
        do {
            let offer = try await link.offer()
            guard mine == attempt else { return }
            let reply = try await client.setUp(.send, stream: Streams.place(free, in: client.room), offer: offer)
            guard mine == attempt else {
                if let session = reply.session { await client.end(session) }
                return
            }
            sendingSession = reply.session
            try await link.accept(.answer, reply.answer)
            guard mine == attempt else { return }
            await link.untilOver()
            if mine == attempt { await rejoin(after: mine) }
        } catch {
            guard mine == attempt else { return }
            if rejoinUntil != nil { return await rejoin(after: mine) }
            if case CallError.server(let status, _) = error {
                await stopSending("Could not join the call (media server answered \(status)).")
            } else {
                await stopSending("Could not reach the media server to start talking.")
            }
        }
    }

    /// When this phone's own link drops it rejoins with the same choices, and keeps trying for a
    /// while before it gives up and says so.
    private func rejoin(after mine: Int) async {
        let until = rejoinUntil ?? Date().addingTimeInterval(90)
        rejoinUntil = until
        guard Date() < until else {
            return await stopSending("Your link to the call dropped. Press the microphone or camera button to rejoin.")
        }
        closeSending()
        say("Connection lost. Rejoining…")
        try? await Task.sleep(for: .seconds(3))
        if mine == attempt, !ended { await startSending() }
    }

    // MARK: Looking around

    var fov: Double { view.fov }
    var looking: Aim { motionOn ? motion.looking(from: view) : view.aim }

    func look(width: Double, height: Double, isMain: Bool) -> (aim: Aim, tanV: Double) {
        if isMain { screen = (width, height) }
        if let aim = shared.aim, shared.follows(now: now, touching: isTouching) { view.glide(to: aim) }
        return (looking, view.tanV)
    }

    func touching(_ now: Bool) {
        if now, !isTouching { touches += 1 }
        isTouching = now
    }

    func tapped() { touches += 1 }

    func dragged(x: Double, y: Double, height: Double) {
        // One person turns the view at a time; everyone else's swipes wait their turn.
        guard mayTurn() else { return }
        shared.turnedByMe = true
        view.drag(x: x, y: y, height: height)
    }

    private func mayTurn() -> Bool {
        guard shared.someoneElseSteers, let name = shared.holder?.name else { return true }
        let words = "\(name) is turning the view."
        if room?.status != words { say(words) }
        return false
    }

    /// Zoom is each person's own.
    func pinched(spread: Double) { view.pinch(spread: spread) }

    func recentre() {
        view.resetZoom()
        guard mayTurn() else { return }
        view.aim = Aim(yaw: 0, pitch: 0)
        motion.recentre()
        shared.turnedByMe = true
    }

    /// Turns the view to a saved place, for everyone.
    func look(at spot: Viewpoint) {
        guard mayTurn() else { return }
        if motionOn { setMotion(false) }
        view.aim = Aim(yaw: spot.yaw, pitch: LookAround.clamp(spot.pitch))
        shared.turnedByMe = true
        say("Looking at \(spot.name).")
    }

    func setMotion(_ on: Bool) {
        guard on != motionOn else { return }
        guard on else {
            view.aim = motion.looking(from: view) // keep looking where the phone was pointing
            motionOn = false
            motion = MotionAim()
            motionManager.stopDeviceMotionUpdates()
            // Switching motion off hands the controls back, unless someone else already has them.
            if !shared.someoneElseSteers { tellLook(.init(release: true)) }
            return
        }
        guard motionManager.isDeviceMotionAvailable else {
            return say("This phone gives no motion data, so swiping still moves the view.")
        }
        // Switching motion on takes the controls, also from whoever has them now.
        shared.willClaim(now: now)
        motion = MotionAim()
        motionOn = true
        motionManager.deviceMotionUpdateInterval = 1.0 / 60
        motionManager.startDeviceMotionUpdates(using: .xArbitraryZVertical, to: .main) { [weak self] reading, _ in
            guard let reading else { return }
            let m = reading.attitude.rotationMatrix, g = reading.gravity
            MainActor.assumeIsolated {
                guard let self, self.motionOn else { return }
                let back = MotionAim.back(matrix: [m.m11, m.m12, m.m13, m.m21, m.m22, m.m23, m.m31, m.m32, m.m33], gravity: (g.x, g.y, g.z))
                self.motion.hear(back, view: &self.view)
            }
        }
        tellLook(.init(claim: true))
    }

    /// Tells the server this phone is watching and, when it is its turn, where the view points.
    private func tellLook(_ post: SharedLook.Post) {
        if let ready = shared.begin(post, now: now) { deliver(ready) }
    }

    private func deliver(_ post: SharedLook.Post) {
        let tanV = view.tanV, tanH = view.tanH(width: screen.width, height: screen.height)
        Task {
            let state = try? await client.look(viewer: viewer, name: myName, tanH: tanH, tanV: tanV, post)
            if let state, !ended { hear(state) }
            if let next = shared.finished(now: now), !ended { deliver(next) }
        }
    }

    private func hear(_ state: LooksState) {
        let heard = shared.hear(state, now: now, motion: motionOn)
        if heard.stopMotion { setMotion(false) }
        if let words = heard.say, has360 { say(words) }
    }

    private func followLooks() async {
        while !Task.isCancelled {
            do {
                let state = try await client.followLooks(after: shared.version)
                if !Task.isCancelled { hear(state) }
            } catch { try? await Task.sleep(for: .seconds(3)) }
        }
    }

    private func keepLooking() async {
        while !Task.isCancelled {
            try? await Task.sleep(for: .milliseconds(100))
            if Task.isCancelled { return }
            // Only a screen that shows the 360 picture counts as watching it, in the app or in the small window.
            guard has360, floating.isShowing || UIApplication.shared.applicationState != .background else { continue }
            if let post = shared.tick(now: now, looking: looking, motion: motionOn && motion.heard) { deliver(post) }
        }
    }

    /// Twice a second: whether the 360 picture is a picture, and whether a sharp one is wanted.
    private func keepChecking() async {
        while !Task.isCancelled {
            try? await Task.sleep(for: .milliseconds(500))
            if Task.isCancelled { return }
            if link360, let latest = around.latest {
                let sees = !Light.isBlack(latest.frame)
                if sees != has360 {
                    has360 = sees
                    say(sees ? "\(title): 360 camera live. Drag to look around." : "\(title). The 360 camera's video is off; sound only.")
                    arrange()
                }
            }
            if has360 { sharpWatcher?.start() } else {
                sharpWatcher?.stop()
                sharpTrack = nil
                sharp.clear()
                if motionOn { setMotion(false) }
            }
        }
    }
}

/// Notices the first frame of a person's picture. WebRTC tells it on a thread of its own.
final class PictureCheck: NSObject, RTCVideoRenderer, @unchecked Sendable {
    private let came: @MainActor () -> Void
    private let lock = NSLock()
    private var told = false

    init(came: @escaping @MainActor () -> Void) { self.came = came }

    func setSize(_ size: CGSize) {}

    func renderFrame(_ frame: RTCVideoFrame?) {
        guard frame != nil else { return }
        lock.lock()
        let first = !told
        told = true
        lock.unlock()
        if first { Task { @MainActor [came] in came() } }
    }
}

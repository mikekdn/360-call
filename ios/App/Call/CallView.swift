import AVKit
import CallCore
import SwiftUI
import WebRTC

/// A person's picture, drawn by WebRTC's own view.
struct VideoView: UIViewRepresentable {
    let track: RTCVideoTrack
    /// Fills its space, cropping what does not fit; otherwise the picture is shown whole.
    var fills = true

    final class Holder {
        var track: RTCVideoTrack?
    }

    func makeCoordinator() -> Holder { Holder() }

    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView(frame: .zero)
        view.isUserInteractionEnabled = false
        view.clipsToBounds = true
        return view
    }

    func updateUIView(_ view: RTCMTLVideoView, context: Context) {
        view.videoContentMode = fills ? .scaleAspectFill : .scaleAspectFit
        guard context.coordinator.track !== track else { return }
        context.coordinator.track?.remove(view)
        context.coordinator.track = track
        track.add(view)
    }

    static func dismantleUIView(_ view: RTCMTLVideoView, coordinator: Holder) {
        coordinator.track?.remove(view)
        coordinator.track = nil
    }
}

extension View {
    /// Left and right swapped, as people expect to see themselves.
    func mirrored(_ on: Bool) -> some View { scaleEffect(x: on ? -1 : 1, y: 1) }
}

/// The phone's own list of where sound can come out: speaker, earpiece, headsets.
struct SoundOutputs: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let view = AVRoutePickerView()
        view.tintColor = .white
        view.activeTintColor = .white
        return view
    }

    func updateUIView(_ view: AVRoutePickerView, context: Context) {}
}

/// The call: one picture fills the screen, the rest are tiles along the top (down the left when
/// the phone is on its side), with round buttons that fade away after a few seconds.
struct CallView: View {
    @ObservedObject var room: RoomModel
    @ObservedObject var call: CallModel
    let showMenu: () -> Void
    let showMe: () -> Void
    let share: () -> Void

    @State private var controlsShown = true
    @State private var hideAt = Date()
    /// Where the floating tile has been dragged to.
    @State private var floatedTo = CGSize.zero
    @GestureState private var floatingBy = CGSize.zero

    private enum Tile: Identifiable, Hashable {
        case around, person(Int), me
        var id: Self { self }
    }

    private var tiles: [Tile] {
        var all: [Tile] = []
        if call.has360, call.big != .around { all.append(.around) }
        all += call.people.filter { call.big != .person($0.place) }.map { .person($0.place) }
        if call.isSharingCamera, call.big != .me { all.append(.me) }
        return all
    }

    var body: some View {
        GeometryReader { space in
            let wide = space.size.width > space.size.height
            let chatWidth = room.chatOpen && wide ? min(540, space.size.width / 2) : 0
            let chatHeight = room.chatOpen && !wide ? min(510, space.size.height * 0.6) : 0
            // In a call the open chat takes its part of the screen and the call keeps the rest.
            ZStack(alignment: .bottomTrailing) {
                ZStack {
                    bigPicture
                        .contentShape(Rectangle())
                        .onTapGesture { showControls() }
                        .ignoresSafeArea(edges: room.chatOpen ? [] : .all)
                    pictures(wide: wide)
                    buttons(wide: wide)
                }
                .padding(.trailing, chatWidth)
                .padding(.bottom, chatHeight)
                if room.chatOpen {
                    ChatView(room: room, isPanel: true, showMe: showMe)
                        .padding(8)
                        .frame(width: wide ? chatWidth : space.size.width, height: wide ? space.size.height : chatHeight)
                }
            }
        }
        .task(id: hideAt) {
            try? await Task.sleep(for: .seconds(4))
            if !Task.isCancelled, !room.chatOpen { withAnimation(.easeOut(duration: 0.3)) { controlsShown = false } }
        }
        .onChange(of: call.touches) { _, _ in showControls() }
        .statusBarHidden(!controlsShown)
    }

    private func showControls() {
        if !controlsShown { withAnimation(.easeOut(duration: 0.3)) { controlsShown = true } }
        if Date().timeIntervalSince(hideAt) > 0.5 { hideAt = Date() }
    }

    // MARK: Pictures

    @ViewBuilder
    private var bigPicture: some View {
        if call.hasBigPicture {
            switch call.big {
            case .around: PanoramaView(scene: call)
            case .person(let place):
                if let picture = call.people.first(where: { $0.place == place })?.picture { VideoView(track: picture) }
            case .me: if let picture = call.myPicture { VideoView(track: picture).mirrored(call.isFrontCamera) }
            }
        } else {
            let someone = call.link360 || !call.people.isEmpty
            ZStack {
                Backdrop()
                VStack(spacing: 18) {
                    WaitingDots()
                    Text(someone ? "Sound only" : "Waiting for participants").font(.system(size: 22, weight: .semibold))
                    Text(!someone ? room.title : call.link360 ? "The 360 camera's video is off" : "Nobody is sharing a camera").opacity(0.75)
                }
            }
        }
    }

    @ViewBuilder
    private func pictures(wide: Bool) -> some View {
        let shown = tiles
        if shown.count == 1, let only = shown.first {
            // Just two pictures: the small one floats over the large one and can be dragged.
            let size = only == .around ? CGSize(width: 160, height: 90) : wide ? CGSize(width: 150, height: 112) : CGSize(width: 112, height: 150)
            tile(only)
                .frame(width: size.width, height: size.height)
                .clipShape(RoundedRectangle(cornerRadius: 16))
                .shadow(color: .black.opacity(0.5), radius: 8, y: 4)
                .offset(x: floatedTo.width + floatingBy.width, y: floatedTo.height + floatingBy.height)
                .gesture(DragGesture(minimumDistance: 8, coordinateSpace: .global)
                    .updating($floatingBy) { value, moved, _ in moved = value.translation }
                    .onEnded { value in
                        floatedTo.width += value.translation.width
                        floatedTo.height += value.translation.height
                    })
                .padding(12)
                .padding(.trailing, wide ? 76 : 0) // clear of the buttons down that side
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
        } else if !shown.isEmpty {
            ScrollView(wide ? .vertical : .horizontal, showsIndicators: false) {
                let strip = ForEach(shown) { one in
                    tile(one).frame(width: one == .around && !wide ? 192 : 96, height: one == .around && wide ? 48 : 96).clipped()
                }
                if wide { VStack(spacing: 0) { strip }.padding(.bottom, 100) } else { HStack(spacing: 0) { strip } }
            }
            .frame(width: wide ? 96 : nil, height: wide ? nil : 96)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        }
    }

    @ViewBuilder
    private func tile(_ one: Tile) -> some View {
        switch one {
        case .around:
            PanoramaView(scene: call, isMain: false).contentShape(Rectangle()).onTapGesture { call.enlarge(.around) }
                .accessibilityLabel("The 360 camera")
        case .me:
            if let picture = call.myPicture {
                VideoView(track: picture).mirrored(call.isFrontCamera).contentShape(Rectangle()).onTapGesture { call.enlarge(.me) }
                    .accessibilityLabel("Your camera")
            }
        case .person(let place):
            if let person = call.people.first(where: { $0.place == place }) {
                PersonTile(person: person)
                    .contentShape(Rectangle())
                    // A person shown without a picture has nothing to fill the screen with.
                    .onTapGesture { if person.isSeen { call.enlarge(.person(place)) } }
            }
        }
    }

    // MARK: Buttons

    /// How far the corner's buttons keep clear of the other pictures.
    private func cornerInset(wide: Bool) -> EdgeInsets {
        guard tiles.count > 1 else { return EdgeInsets(top: 12, leading: 12, bottom: 0, trailing: 0) }
        return EdgeInsets(top: wide ? 12 : 106, leading: wide ? 106 : 12, bottom: 0, trailing: 0)
    }

    private func buttons(wide: Bool) -> some View {
        let faded = controlsShown ? 1.0 : 0
        return ZStack {
            HStack(spacing: 10) {
                RoundButton(icon: .back, label: "Back to the chat. The call keeps going.", size: 44) { room.showsChatOnly = true }.opacity(faded)
                // Unread messages turn the button blue and keep it on screen.
                RoundButton(icon: .chat, label: room.unread > 0 ? "Chat, \(room.unread) unread" : "Chat", size: 44,
                            fill: room.unread > 0 ? Theme.blue : nil, badge: room.unread) { room.chatOpen.toggle() }
                    .opacity(room.unread > 0 ? 1 : faded)
                RoundButton(icon: .share, label: "Share the link to this room", size: 44) { share() }.opacity(faded)
                if call.has360 {
                    RoundButton(icon: .motion, label: call.motionOn ? "Stop turning the view with this phone"
                                    : "Take the controls: turn the view for everyone by moving this phone",
                                size: 44, fill: call.motionOn ? Theme.blue : nil) { call.setMotion(!call.motionOn) }.opacity(faded)
                }
                Button { showMenu() } label: {
                    Text("⋯").font(.system(size: 20, weight: .bold)).frame(width: 44, height: 44).background(Circle().fill(Color.white.opacity(0.3)))
                }
                .buttonStyle(.plain)
                .opacity(faded)
                .accessibilityLabel("This room's menu")
            }
            .padding(cornerInset(wide: wide))
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)

            Group {
                if wide { VStack(spacing: 10) { bar(faded) }.padding(.trailing, 18) } else { HStack(spacing: 12) { bar(faded) }.padding(.bottom, 14) }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: wide ? .trailing : .bottom)
        }
        .simultaneousGesture(TapGesture().onEnded { showControls() })
    }

    /// A microphone, camera or sound that is switched off stays in sight.
    @ViewBuilder
    private func bar(_ faded: Double) -> some View {
        RoundButton(icon: call.isTalking ? .mic : .micOff, label: call.isTalking ? "Stop talking" : "Talk", size: 52, off: !call.isTalking) { call.toggleTalking() }
            .opacity(call.isTalking ? faded : 1)
        RoundButton(icon: call.isSharingCamera ? .camera : .cameraOff, label: call.isSharingCamera ? "Stop camera" : "Share camera", size: 52,
                    off: !call.isSharingCamera) { call.toggleCamera() }
            .opacity(call.isSharingCamera ? faded : 1)
        RoundButton(icon: call.soundOn ? .sound : .soundOff, label: call.soundOn ? "Turn sound off" : "Turn sound on", size: 52, off: !call.soundOn) { call.toggleSound() }
            .opacity(call.soundOn ? faded : 1)
        SoundOutputs()
            .frame(width: 44, height: 44)
            .background(Circle().fill(Color.white.opacity(0.3)))
            .opacity(faded)
            .accessibilityLabel("Sound output")
        if call.isSharingCamera {
            RoundButton(icon: .flip, label: "Switch between front and back camera", size: 52) { call.flipCamera() }.opacity(faded)
        }
        if call.has360 {
            RoundButton(icon: .recenter, label: "Recenter the view", size: 52) { call.recentre() }.opacity(faded)
        }
        RoundButton(icon: .endCall, label: "End call", size: 60, fill: Theme.end) { room.endCall() }.opacity(faded)
    }
}

/// Someone's tile: their picture, or the first letter of their name on their place's colour. Its
/// edge turns amber or red when their picture and sound arrive badly.
struct PersonTile: View {
    let person: CallModel.Person

    var body: some View {
        ZStack {
            Theme.color(ofPlace: person.place)
            if person.isSeen, let picture = person.picture {
                VideoView(track: picture)
            } else if let letter = person.name.trimmingCharacters(in: .whitespaces).first {
                Text(String(letter).uppercased()).font(.system(size: 40, weight: .bold))
            } else {
                PathShape(Icon.person.rawValue).fill(.white.opacity(0.85)).frame(width: 48, height: 48)
            }
        }
        .overlay {
            if person.quality != .good { Rectangle().strokeBorder(person.quality == .poor ? Theme.end : Color(hex: 0xF5B83D), lineWidth: 3) }
        }
        .accessibilityLabel(person.name.isEmpty ? "Someone in the call" : person.name)
    }
}

struct WaitingDots: View {
    @State private var lit = false

    var body: some View {
        HStack(spacing: 10) {
            ForEach(0..<3, id: \.self) { n in
                Circle().fill(.white).frame(width: 10, height: 10)
                    .opacity(lit ? 1 : 0.25)
                    .scaleEffect(lit ? 1.15 : 0.8)
                    .animation(.easeInOut(duration: 0.7).repeatForever(autoreverses: true).delay(Double(n) * 0.2), value: lit)
            }
        }
        .onAppear { lit = true }
        .accessibilityHidden(true)
    }
}

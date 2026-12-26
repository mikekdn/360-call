import AVFoundation
import SwiftUI
import UserNotifications

@main
struct App360Call: App {
    @StateObject private var app = AppModel.shared
    @Environment(\.scenePhase) private var phase

    init() {
        UNUserNotificationCenter.current().delegate = NoticeTaps.shared
        // The chat's sounds outside a call: quiet when the phone is on silent, and beside any music.
        try? AVAudioSession.sharedInstance().setCategory(.ambient)
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(app)
                .environmentObject(app.cards)
                .preferredColorScheme(.dark)
                .tint(.white)
        }
        .onChange(of: phase) { _, now in
            app.open?.isInFront(now == .active)
            if now == .background { Notices.planLook() }
            if now == .active, app.open == nil { app.refreshRooms() }
        }
        .backgroundTask(.appRefresh(Notices.lookTask)) { await Notices.look() }
    }
}

struct RootView: View {
    @EnvironmentObject private var app: AppModel
    @EnvironmentObject private var cards: Cards

    var body: some View {
        ZStack {
            Backdrop()
            if let direct = app.direct {
                DirectCallView(call: direct)
            } else if let room = app.open {
                RoomView(room: room).id(room.id)
            } else {
                RoomsView()
            }
            if let card = cards.card { CardView(card: card).id(card.id) }
        }
        .foregroundColor(.white)
    }
}

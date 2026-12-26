import BackgroundTasks
import CallCore
import UserNotifications

/// Notifications this phone makes for itself. They come while a call keeps the app running, and
/// from a short look at the rooms that iOS allows now and then when the app is closed. Being told
/// at once needs Apple's push service, which the server does not use yet.
enum Notices {
    static let lookTask = "app.x6call.look"

    static func ask() {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    static func tell(room: SavedRoom, _ text: String) {
        let notice = UNMutableNotificationContent()
        notice.title = room.title
        notice.body = text
        notice.sound = .default
        notice.userInfo = ["room": room.id]
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: UUID().uuidString, content: notice, trigger: nil), withCompletionHandler: nil)
    }

    /// Asks iOS for the next look. When it comes is up to iOS: often a quarter of an hour, or hours.
    static func planLook() {
        let look = BGAppRefreshTaskRequest(identifier: lookTask)
        look.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(look)
    }

    @MainActor
    static func look() async {
        planLook()
        let app = AppModel.shared
        // (A room whose call is going on keeps the app running, and tells of its own messages.)
        for room in app.rooms where room.notify && (app.open?.id != room.id || app.open?.call == nil) {
            app.news[room.id] = nil
            await app.look(at: room)
            guard let news = app.news[room.id], news.unread > 0, news.time > toldUpTo(room.id) else { continue }
            tell(room: room, news.unread == 1 ? news.last : "\(news.unread) new messages. \(news.last)")
            told(room.id, upTo: news.time)
        }
    }

    // The time of the newest message told about in each room, so that none is told about twice.
    private static func toldUpTo(_ room: String) -> Double {
        (UserDefaults.standard.dictionary(forKey: "told") as? [String: Double])?[room] ?? 0
    }

    static func told(_ room: String, upTo time: Double) {
        var all = UserDefaults.standard.dictionary(forKey: "told") as? [String: Double] ?? [:]
        guard time > all[room] ?? 0 else { return }
        all[room] = time
        UserDefaults.standard.set(all, forKey: "told")
    }
}

/// Opens the room a tapped notification is about.
final class NoticeTaps: NSObject, UNUserNotificationCenterDelegate {
    static let shared = NoticeTaps()

    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        let id = response.notification.request.content.userInfo["room"] as? String
        Task { @MainActor in
            let app = AppModel.shared
            if let room = app.rooms.first(where: { $0.id == id }), app.open?.call == nil { app.enter(room) }
            completionHandler()
        }
    }
}

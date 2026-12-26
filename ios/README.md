# 360 Call for iPhone

An iPhone version of 360 Call. It talks to the same server as the web page and the Android
app, so everyone meets in the same rooms.

It builds without errors in Xcode 26.3, works in Apple's iPhone simulator, and has been installed and opened on
a real iPhone through TestFlight. **Calls, sound and the camera have not been tested on a real iPhone yet.**
See "What was checked" below.

## Put it on an iPhone with a Mac

You need a Mac with Xcode 16 or later (free, from the App Store), an iPhone with iOS 17 or later,
a cable, and an Apple account.

1. Double-click `360Call.xcodeproj`. Xcode fetches the video-calling part (WebRTC) by itself. Wait
   until that is done.
2. In Xcode choose **Settings > Accounts** and add your Apple account.
3. Click **360Call** at the top of the list on the left, then the **360Call** target, then
   **Signing & Capabilities**. Choose your name under **Team**.
4. If Xcode says that the bundle identifier is not available, change `app.x6call.iphone` to
   something of your own, such as `com.yourname.call360`.
5. Plug in the iPhone and choose it at the top of the window. On the iPhone, allow
   **Settings > Privacy & Security > Developer Mode** if Xcode asks for it.
6. Press the **▶** button.
7. If the iPhone says the developer is not trusted, allow it in
   **Settings > General > VPN & Device Management**.

With a free Apple account the app stops opening after 7 days; press ▶ again to renew it.

With Apple's paid developer membership the app can go out through TestFlight instead, with no cable. The
bundle identifier in the project is only a placeholder for that: use one of your own account. App Store
Connect takes only builds made with Xcode 26 or later.

## Try it

1. Use the link to a **test room**, not one people are using: joining and ringing reach everyone in
   the room.
2. In the app press the **+** button, then **Paste a room's link**. The link opens the room, so paste
   it only into the app. The app keeps it in the iPhone's Keychain.
3. While the 360 camera is on, press the green phone button. Drag to look around, pinch to zoom.

## What is in it

- Join by link, or by server, room name and password; a list of your rooms with unread counts.
- The camera's 360 picture, with the sharp picture of the part being looked at laid on top; look around by
  swiping or by turning the phone; the view shared by everyone, and saved viewpoints.
- Chat with replies, reactions, likes, edits, pictures, videos, files, voice messages and search.
- Take part in the call with the iPhone's camera and microphone; other people as tiles.
- Ringing, sharing a room's link, the small window over other apps, and phone-to-phone calls by code.

## What is not in it yet

- Signing in with an account or with Google: rooms are joined by link, or by name and password.
- Sending from an Insta360 camera plugged into the iPhone.
- Recording a call, snapshots, sharing the screen, the camera phone's remote control and alerts, and
  phone-to-phone calls by QR code.
- Being told at once about messages while the app is closed. That needs Apple's push service and a
  change to the server. Until then iOS lets the app look now and then.
- Opening a room by tapping its link in Safari or Messages: copy the link and paste it in the app.
- Voice messages and videos recorded in some browsers (WebM) cannot be played by iPhones. They can
  still be saved.

## What was checked

| Part | How | Result |
|---|---|---|
| Talking to the server: joining, chat, files, shared view, setting up a call | 8 tests against a private copy of the server as of commit 8013fc5, with a stand-in for its video server | pass |
| Sums, wording, links, drawing the chat's rows | 17 tests | pass |
| The 360 drawing | its sums run beside the web page's own for 400,000 points | same colours |
| Building | Xcode 16.4 and 26.3, for the simulator and for a real iPhone (unsigned) | no errors |
| Joining, chat, replies, message menus, the call, the 360 picture, looking around, turning the phone | `UITests/Tour.swift` walks through them in the iPhone simulator, against a copy of the server on the same Mac with a drawn 360 picture | works |
| A real iPhone: sound, camera, microphone, turning the view by moving the phone, notifications, the small window, a real 360 camera and the sharp picture | installed and opened, nothing more | **not tested** |

Run the tests on a Mac with `cd CallCore && swift test`. The 8 that need a server are skipped unless
`CALL_TEST_SERVER` and `CALL_TEST_PASSWORD` are set. Use them only with a server and room of your own.

Look at these first on a real iPhone: sound going to the speaker, your own camera and
microphone, the small window over other apps, and turning the view by moving the phone.

## Where things are

- `App/`: the screens (`Rooms`, `Chat`), the call (`Call`), and what they share.
- `UITests/`: the walk through the app. Never point it at a room people use.
- `CallCore/`: everything that needs no iPhone: requests, view sums, the chat's bookkeeping, tests.

The room rules, wording, icons and drawing follow the web page and the Android app.

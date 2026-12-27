# 360 Call: every feature, app by app

One list for `android/` (Android), `ios/` (iPhone) and `app/` (Shared, the one app for both phones). Whoever adds or changes a feature changes its line here in the same pull request.

- **yes**: there.
- **built**: written in the shared app, not yet tried on a real phone.
- **part**: there, with what is missing.
- **no**: not there.
- **web**: in the Android app only on the web page it shows during a call.

Taken from the code on Dec 26, 2026. In the shared app, "yes" was seen working on test phones for both. One real call has been made with it, on an iPhone, with sound and picture arriving.

## Rooms and joining

| Feature | Android | iPhone | Shared |
| --- | --- | --- | --- |
| Join by server, room name and password | yes | yes | yes |
| Join by a pasted link | no | yes | yes; "Paste my invite" takes it from what was copied (built) |
| List of rooms, last message, unread count, "call in progress" | yes | yes | built |
| Renamed or deleted rooms follow by themselves | yes | yes | built |
| Leave a room | yes | yes | built |
| Changed password asks again | no | yes | built |
| Who else has the room open, under its name | yes, how many | no | built |
| Name change told in the chat | yes | yes | built |

## Accounts and admin

| Feature | Android | iPhone | Shared |
| --- | --- | --- | --- |
| Sign in by name and password, register, forgot, sign out | yes | yes | built |
| Sign in with Google | yes | yes | built, on a page of the server; the owner switches it on (admin page) |
| The account's rooms come and go by themselves | yes | yes | built |
| Admin: accounts page, and managing a room | yes | yes | built |
| A dot when accounts wait to be approved | yes | no | built |
| Create a room | yes | yes | built |

## Chat

| Feature | Android | iPhone | Shared |
| --- | --- | --- | --- |
| Text, live, older messages on scrolling up | yes | yes | yes |
| Someone joined or left the room | yes | yes | yes |
| Only the latest notice about someone is shown | yes | no | built |
| Reply, and jump to what is quoted | yes | yes | built |
| Six reactions | yes | yes | built |
| Edit, delete, copy, forward | yes | yes | built |
| Like that grows while held, choose the room's like | yes | yes | built |
| "is typing", "seen by" | yes | yes | built |
| "New messages" line, "Latest messages" button, times | yes | yes | built |
| Search, save the whole chat | yes | yes | built |
| Links that open, with the page's title | yes | yes | built |
| Send photos, videos and files up to 100 MB | yes | yes | built |
| Take a photo or a 30 second video | yes | yes | built |
| Voice messages | yes | yes | built |
| Pictures and videos shown, full screen, saved | yes | yes | built |
| Profile pictures | yes | yes | built |

## Calls

| Feature | Android | iPhone | Shared |
| --- | --- | --- | --- |
| See and hear up to six others, names on tiles | yes | yes | yes |
| Mute, camera, flip | yes | yes | yes |
| Join with voice or with video at once | yes | yes | built |
| Everyone's sound off | yes | yes | built |
| Share the phone's screen into the call | yes | no | next version |
| Let someone in the call tap and swipe on the shared phone | yes | not possible: Apple allows no app to | next version |
| Choose speaker, earpiece or headset | yes | yes | built |
| Tap a tile to make it large | yes | yes | built |
| Small picture of yourself that can be moved | yes | yes | built |
| Sound first on a weak connection, then sound only, "Try video" | yes | yes | built |
| Tile edge shows a weak connection | web | yes | built |
| Chat during the call, the call as a small picture over it | yes | yes | built |
| Ring everyone, answer or decline | yes | yes | built |
| Alone in a call: ring everyone or invite, right there | no | no | built |
| Names under the call's buttons, and a hint to drag | no | no | built |
| Ringing over the lock screen | yes | no | Android: built. iPhone: a notice only |
| Small window over other apps | yes | yes | built |
| Call goes on with the screen off or locked | yes | yes | built |
| Dark screen that saves power | yes | yes | built |
| Child lock | yes | no | built |
| Snapshot of the picture | no | yes | built |

## 360 view

| Feature | Android | iPhone | Shared |
| --- | --- | --- | --- |
| Drag, pinch, turn by moving the phone | web | yes | yes |
| One shared view, one person turns it | yes | yes | yes |
| Someone else's pan glides evenly, seen from a little further back | web | no | built |
| The camera phone's sharp picture follows its own turns at once | yes | no sending yet | built |
| Sharp picture over the small one | web | yes | yes |
| Recenter | web | yes | built |
| Viewpoints (saved directions) | yes, camera phone | yes | built |
| Lock the view | yes, camera phone | shows it | shows it. As the camera phone: built |
| Follow movement, with a smooth pan | yes, camera phone | no | built |
| Stay with people, not with a television or a fan | yes, camera phone | no | built |

## Sending from an Insta360 X6

| Feature | Android | iPhone | Shared |
| --- | --- | --- | --- |
| By cable | yes | no: Insta360 offers only Wi-Fi and Bluetooth for iPhones | Android: written, see below |
| Over the camera's Wi-Fi | no | no | iPhone: written, see below |
| Sharp view cut where people look, size fits the connection | yes | no | built |
| Baby cam by QR, without a server | yes | no | built: both phones need the shared app |

The shared app sends from any 360 camera that `Camera360` in `app/src/call/sender360.ts` describes. The part that speaks to the X6 itself needs Insta360's own files, so it is not in this repository: a build that has it shows "Send from the 360 camera" in the room's menu, and one without it does not. It has not been built or tried with a camera yet.

## Phone to phone, alerts, settings

| Feature | Android | iPhone | Shared |
| --- | --- | --- | --- |
| Phone to phone by a six digit code | yes | yes | built |
| Phone to phone by QR on the same Wi-Fi, without a server | yes | yes | built |
| Alert on sound or movement | yes | yes | built |
| Notices of messages, joining and calls in the background | yes | part: a while only | Android: built, for every room. iPhone: built, a while only |
| Notices on or off for each room | yes | yes | built |
| Name, profile picture, server | yes | yes | built |
| Shows whether the server is online | no | no | built |
| Share the room's link | yes | yes | built |
| App updates itself | yes | TestFlight | built, for what is written in TypeScript. New phone-level parts need TestFlight on the iPhone and, on Android, the new file from this repository's Releases page |
| Log with a share button | no | no | yes |
| Crash reports to the server | yes | no | built |

## On the web page only

Share a computer's screen, control a phone's shared screen, record a call.

# 360 features to bring to the iPhone app

This is for the Claude working on `ios/`. It lists what the Android app and the web page do with
the 360 picture that came **after** `IOS-APP-BRIEF.md` was written, and what would be nice to have
on iPhone. Read the brief first: the two streams, the shared view and the chat address are
explained there and are not repeated here.

**The code is the specification.** Each item names the function to read. Where this file and
the code disagree, the code wins.

- Viewer side: `viewer/index.html` (the web page does every viewer-side feature below).
- Server: `server/serve-viewer.js` (the comment above each handler gives the exact requests).
- Camera phone: `android/app/src/main/java/app/x6call/` (`MainActivity.kt`, `SharpView.kt`,
  `MotionTracker.kt`, `PeopleFinder.kt`).

## Suggested order

1. Viewpoints
2. Who is here
3. Back to the chat with the call as a small picture
4. The view lock, shown properly
5. Follow movement (last: the camera phone can already do it for everyone)

## 1. Viewpoints (saved directions)

A room keeps named directions of the 360 view ("crib", "door"). A tap turns everyone's view there.

- `GET /chat/<room>?spots=1` answers `{"spots": [{"name", "yaw", "pitch"}]}`.
- `POST /chat/<room>?spot=<name>` with `{"yaw", "pitch"}` saves or replaces one; with
  `{"remove": true}` it drops it.
- Going to a viewpoint is an ordinary turn of the shared view: post the yaw and pitch with
  `?look=` as for a swipe. It is refused like any turn when someone else holds the controls.
- Reference: `showSpots` in `viewer/index.html`; `showViewpoints` in `MainActivity.kt`.

## 2. Who is here

Two different things, both from `GET /chat/<room>?who=1` (see `handleWho` in the server):

- **In a call**, ask every 3 seconds with `&in=<your id>&as=<your name>`, and once with
  `&out=<your id>` when leaving. The answer has `names` (a name for each tile's place), `live`
  (how many devices are in the call, yours included) and `others` (a name for each other device).
  The server writes "<name> left the room" in the chat from these, so sending `out` matters.
- **On the room's chat screen**, ask every 4 seconds with `&at=<your id>&as=<your name>`. The
  answer's `around` is a name for each other device that has the room open, in the chat or in the
  call. Send `&out=<your id>` when the screen closes.
- **How it is shown:** as a count on the room's name button at the top of the chat screen: a
  small person and a number, everyone with the room open, this device included (so 1 means
  "only you"). Green when others are there, grey when alone. Nothing while the server has not
  answered. The names go in the card the button opens: "Here now: you, Ben, Anna", or "Only you
  are here.", above who is in the call. (An earlier version showed a line over the messages;
  that is gone.)
- A device with no name comes back as "Someone".
- Reference: `followWho`, `watchForCall`, `showWhoHere`, `peopleCount`, `showRoomName` in
  `viewer/index.html`; `showWhoHere` in `MainActivity.kt`.

The call screen itself does not show the count: the tiles already show who is there.

## 3. Back to the chat with the call as a small picture

In a call, a back arrow at the top left opens the room's full-screen chat. The call carries on:
its large picture becomes a small rounded one floating over the chat at the top right. A tap on
it, or the green "Back to the call" bar, returns to the call.

- On iPhone this is a natural fit for a small in-app floating view; system Picture in Picture
  for when the app is left is a separate, later step.
- Reference: `leaveToChat`, `backToCall` and the `body.start.incall .large` style in
  `viewer/index.html`; `setChatOverCall` in `MainActivity.kt`.

## 4. The view lock

The camera phone can lock the shared view, so that only it turns the view.

- `GET ?looks=` answers with `holder`: `{id, name, kept, locked}` or null. While `locked` is
  true and the holder is not you, do not send turns; show that the view is locked, and by whom.
- Without a lock, whoever swipes first holds the controls until still for about 3 seconds;
  `"claim": true` in a `?look=` post takes and keeps them, `"release": true` hands them back.
- Reference: `postLook` in `viewer/index.html`; `handleLooks` in the server.

## 5. Follow movement

The view turns by itself to where something is going on. On the web page it is in the room menu;
on the camera phone it is in the view menu, and there it works for everyone watching.

The rules, the same in both places:

- The whole 360 picture is scaled to 96×48 and compared every 400 ms. Flicker and changes of the
  whole picture (lighting) are ignored, and so is the area near the poles.
- A change of scene (a turn of more than about 35°) needs movement that has lasted 2.5 seconds.
- Each scene is shown for at least 5 seconds.
- The view stays while a **person** is moving in it, and leaves once they have been quiet for
  2 seconds. A television or a fan in view does not hold it.
- The pan is smooth: it speeds up, travels at about 35° a second and slows down before it stops.
- After anyone turns the view by hand, it keeps its hands off for 5 seconds.

People are found with Google's MediaPipe object detector (`efficientdet_lite0`, "person" only,
about once a second on a small copy of the current view). On iPhone the Vision framework's
person detection would do the same job without a download.

- Reference: `whereItMoves`, `setTracking`, `loadPeople`, `lookForPeople` in
  `viewer/index.html`; `MotionTracker.kt`, `PeopleFinder.kt`, `lookAtMovement` in
  `MainActivity.kt`.

## What changed in the streams since the brief

- While the sharp view (`<room>-v1`) is running, the whole 360 picture (`<room>`) is only a small
  preview for turning the view and for spotting movement: 960×480 at up to 0.7 Mbps (it was
  1440×720 at up to 2 Mbps). The sharp view is unchanged, up to 3 Mbps.
- With no sharp view running, the whole picture goes out at up to the size chosen in the camera
  phone's settings (1440×720 to 3840×1920, 4 to 12 Mbps) and steps down and up to fit the
  connection. So its size changes during a call: read it from the video and never assume one.
  See `fitVideoToConnection` and `PREVIEW_360_WIDTH` in `MainActivity.kt`.
- Nothing else about the two streams, the marker row on the sharp picture (`readSharp`) or the
  `look` / `looks` requests has changed.

## If the iPhone is to be the camera phone one day

That is the last step in the brief (Insta360's iPhone SDK). On top of what the brief says, the
camera phone:

- follows `GET ?looks=` to know where to cut the sharp view and how wide it must reach;
- posts its own turns as `?look=host-<device id>`;
- steps the whole 360 picture's size down and up to fit the connection when no sharp view is
  running;
- offers one menu button for the view and the screen: lock or unlock the view, the viewpoints,
  follow movement, lock the screen, low-power mode. Its icon is a 360 ring, crossed out while the
  view is locked. A phone without the 360 camera has a gear instead, with the last two.

## Other recent changes worth mirroring

Not about the 360 picture, but new since the brief and the same on Android and the web:

- **Sign-in card:** the buttons are Cancel, Forgot and Sign in; password fields hide what is
  typed and have an eye at the right end to show it.
- **The list of rooms:** a signed-in account lists only the rooms the account may open. A room
  held by its own password that the server now refuses (401: deleted, or its password changed)
  leaves the list; a server that cannot be reached removes nothing.
- **Accounts waiting to be approved:** for the owner or an admin, `GET /chat/-?home=1` (with
  the account key) answers `{home: true, waiting: <n>}`, the number of accounts waiting. While it
  is above 0, show a red dot on the settings button and the number on the way into the admin part
  ("Admin (2)"). Anyone else gets `{home: false}` and no number. The app asks when the list of
  rooms opens; the page asks about once a minute. See `showWaitingAccounts` in `MainActivity.kt`,
  `showWaiting` in `viewer/index.html`.
- **The name button on the web page** (name card, sign-in, Admin settings) now shows on the list
  of rooms at phone size too.
- **Chat's text field:** attach, camera and microphone sit behind an expand arrow, to give the
  message more room.
- **Notices in the chat:** the server writes "<name> left the room" and "is back in the room"
  itself (see `hasLeft` in the server), so an app need not, and a second copy is dropped.

# 360 Call for iPhone: brief for the developer's Claude

You are being asked to build the iPhone version of **360 Call**, an app that already exists for
Android and as a web page. This file tells you what the app is, how it talks to its server, and
what to build first. The owner (Mike) runs the server at home; you are working with a friend of
his who has a Mac.

**Read this first, then read the two reference files** named under "Where the code is". They
are the real specification. Where this brief and those files disagree, the files win.

The newer 360 features (viewpoints, who is here, the call as a small picture over the chat, the
view lock, follow movement) are described in `IOS-360-FEATURES.md`; read it after this.

## What the app is

A video-calling app for family and friends, built around an **Insta360 X6** 360 camera.

- One phone has the X6 plugged in (by USB) and sends its live 360 picture into a **room**.
- Everyone else in the room sees that picture and can **look around** in it.
- People without a 360 camera join the same room with their phone's ordinary camera and
  microphone, so it is also a normal group call, with chat.
- iPhone users use the web page today. The iPhone app should do what the page does, natively,
  and later what the Android app does with the X6.

## Where the code is

Everything is in a public repository: **https://github.com/mikekdn/360-call**

```
git clone https://github.com/mikekdn/360-call.git
```

It holds no passwords or keys (that was checked before it was published). Start with these two:

| File | Why you need it |
| --- | --- |
| `viewer/index.html` | The web client: one file, about 4,900 lines. It is the working reference for everything a viewer does: the 360 shader, WHEP/WHIP calls, chat, the shared view, phone-to-phone calls. Port its behaviour. |
| `server/serve-viewer.js` | The server, about 2,300 lines of Node. Every address the app talks to is handled here, with comments. |

Also in the repository: the Android app (`android/app/src/main/java/app/x6call/*.kt`), mainly
`MainActivity.kt`, `WhipPublisher.kt`, `ChatClient.kt`, `DirectCallActivity.kt`, `DirectCam.kt`.
It is the reference for sending from the 360 camera, and for how the native call screen behaves.

Deliberately **not** in the repository, and not to be asked for: `rooms.json` (rooms and their
passwords), the real `android/settings.gradle.kts` (it holds Insta360's repository login), and
the server's token and certificates.

What your user still needs from Mike, privately:

- **A link to a test room** (or its password). Never write it into source code or commit it.
- **Insta360's iPhone SDK** (`iOS-SDK-V1.11.3.zip`, about 614 MB), only for the last step below.
  Mike can give a private download link for it, or it can be requested from Insta360 at
  https://www.insta360.com/sdk/apply.

If you build the iPhone app in a fork or in a new folder of that repository, keep it under
`ios/` beside `android/`, `viewer/` and `server/`.

## The server

One public address, which you are given privately (it is the first part of the test room link).
It is written below as `https://SERVER`.

| Path | What it is |
| --- | --- |
| `/call/` | The web page (`viewer/index.html`). A shared link looks like `/call/#k=<key>`. |
| `/chat/<room>` | Everything that is not sound or picture: chat, who is here, the shared 360 view, room lookup. JSON over plain HTTPS, with long-held GETs for "tell me when something changes". |
| `/media/<stream>/whep` and `/whip` | WebRTC call setup (WHEP to watch, WHIP to send), passed on to a MediaMTX media server. Sound and pictures then go straight between the device and the media server over UDP (port 8189). |

**Every request from outside the home network needs the header `X-Call-Key`**, set to the room's
password or to the key from a shared link. Without it the server answers 401/404 and nothing
else. On the home network nothing is asked for.

A second header, `X-Device-Key`, is a random secret the app makes up once and keeps (Keychain).
The server turns it into a public 16-hex-character mark (`by`) that it stamps on this device's
messages, so the app can tell which messages are its own, and so the owner can remove a device
from a room. In JSON bodies the same secret is sent as `"key"`.

### Rooms

A room has a **plain name** (letters, digits, `-`, `_`; for new rooms an assigned id such as
`r5f8030ce`) that never changes and is what goes in every address, and a **display name**
("title", spaces allowed) that people see and type. Always show the title; always address the
plain name.

| Request | Purpose |
| --- | --- |
| `GET /chat/-?whichRoom=1` with `X-Call-Key: <key from a shared link>` | `{room}`: which room a shared link opens. The link itself names no room. |
| `GET /chat/-?find=<typed name>` with `X-Call-Key: <password>` | `{room, title}`: the room someone typed by its display name. 404 if wrong name or password. |
| `GET /chat/<room>?peek=<last message id read>&by=<my mark>` | `{title, last, unread}` for a list of rooms. Also how the app learns a room was renamed. |
| `GET /chat/<room>?link=1` | `{key}` to build a share link: `https://SERVER/call/#k=<key>`. |
| `POST /chat/<room>?whoami=1` `{key}` | `{by}`: this device's mark. |
| `GET /chat/-?home=1` with `X-Call-Key: <account key>` | `{home: true, waiting}` for the owner or an admin account (it used to go by Mike's home network, hence the name); `waiting` is how many accounts are waiting to be approved. Creating and managing rooms is offered only to them; an iPhone app can leave that out at first. |

### Accounts

Beside room passwords and shared links, a person can have an **account**: a name and password,
or Google sign-in. The owner approves each account on the admin page and ticks the rooms it may
open. See "Accounts" and `handleAccount` in the server; `askSignIn`, `askRegister`,
`refreshAccount` in the page.

| Request | Purpose |
| --- | --- |
| `POST /chat/-?signin=1` `{name, password}` | `{name, key, rooms}`. `key` (`u.<token>`) is then sent as `X-Call-Key` for that account's rooms. 401 wrong name or password; 403 with `pending: true` while not yet approved. |
| `GET /chat/-?google=1` then `POST /chat/-?gsignin=1` `{credential}` | The server's Google client ID, then signing in with Google's ID token; answers like `signin`. On iPhone the ID token must be issued for that (web) client ID as its audience. |
| `POST /chat/-?register=1` `{name, email, password}` | Asks for an account; nothing comes of it until the owner approves. |
| `GET /chat/-?account=1` with `X-Call-Key: <account key>` | `{name, rooms, admin}`: what the account may open now. 401 means it was signed out or removed: forget the key. Ask on start and now and then. |
| `POST /chat/-?signout=1` `{token: <account key>}` | Signs this device out. |
| `POST /chat/-?forgot=1` `{email}` | A forgotten password: a mail with a link, or the owner is told. |

Keep the account key in the Keychain. Signed in, the list of rooms is the account's `rooms`
(each `{name, title}`), kept in step with `account=1`; rooms joined by their own password or link
stay beside them until the server refuses them (401), and then leave the list.

### Sound and pictures (streams on the media server)

Stream names are built from the room's plain name:

| Stream | Who sends it | What it is |
| --- | --- | --- |
| `<room>` | The phone with the X6 | The whole 360 picture, **equirectangular** (360° wide, 180° tall), deliberately small (960×480 while the sharp view runs; its size can change during a call), plus that phone's sound. |
| `<room>-v1` | The phone with the X6 | The **sharp view**: an ordinary flat picture of just the part everyone is looking at. Video only. |
| `<room>-p1` … `<room>-p9` | Anyone else in the call | That person's own camera and microphone. Each joiner takes a free place 1–9. |

- To watch a stream: `POST /media/<stream>/whep` with an SDP offer (`Content-Type:
  application/sdp`), answer comes back as SDP. 404 means nobody is sending it.
- To send: the same with `/whip`. The session address comes back in `Location`; `DELETE` it to
  stop.
- Use Google's WebRTC build for iOS (the `WebRTC` framework / a maintained Swift package of it).
  Plain HTTP for the offer/answer, no WebSocket anywhere in this system.

### The shared 360 view

Everyone in a room looks the **same way**, and one person at a time turns the view. That is what
lets a single sharp picture serve every viewer.

- `POST /chat/<room>?look=<my viewer id>` about once a second with `{tanH, tanV, name}` (how wide
  this screen sees). Add `yaw`, `pitch` to turn the view; `claim: true` to take the controls and
  keep them (the "motion" button, turning by tilting the phone); `release: true` to give them up.
- `GET /chat/<room>?looks=<version>` waits up to 10 s and answers
  `{version, yaw, pitch, tanH, tanV, viewers, holder}`.
- The phone with the X6 always has first say and can lock the view (`host: true` in its posts).

Drawing it: a full-screen quad with a fragment shader that, for each pixel, works out the
direction it looks in from yaw, pitch and field of view, and samples the equirectangular video.
The page does exactly this in WebGL (see "equirectangular" in `index.html`); do the same in
Metal or SceneKit. When the sharp view is live and covers what this screen shows, draw that on
top; fall back to the small 360 picture while turning. Zoom (pinch) is each person's own.

### Chat

| Request | Purpose |
| --- | --- |
| `GET /chat/<room>` | The newest 50 messages, `rev`, `more`, plus room state (who is typing, seen marks, raised hands, reactions in flight). |
| `GET /chat/<room>?after=<last id>&rev=<rev>` | Held open up to 25 s; answers with new `messages` and `edits`. This is the app's main loop. |
| `GET /chat/<room>?before=<oldest id shown>` | The 50 before that, for scrolling back. |
| `POST /chat/<room>` `{name, text, key, size?, reply?, kind?}` | Send. `size` 1–3 is a held "like"; `reply` is a message id; `kind: "ring"` rings the room; `kind: "info"` is a grey note such as a name change. |
| `POST ?react=<id>` `{name, emoji}` · `?edit=<id>` `{name, key, text}` · `?delete=<id>` `{name, key}` | Reactions, and changing or deleting one's own message. |
| `POST ?file=<file name>&from=<name>[&voice=<seconds>]`, body = the file, with `X-Device-Key` | Attach a file, photo, video or voice message (100 MB limit). `GET ?get=<file id>` fetches it. |
| `POST ?typing=1` · `?seen=<id>` · `?wave=1` `{name, …}` | Typing, read marks, raise hand and quick reactions. |
| `POST ?here=<place 1–9>` `{name}` every few seconds; `GET ?who=1[&in=<my id>][&at=<my id>][&as=<my name>][&out=<my id>]` | Who is in which place; `live` is how many are in the call now (drives the green "call in progress" bar); `others` names the rest of the call and `around` everyone else with the room open. `in` says "I am in the call", `at` "I have the chat open", `out` "I have left". See `IOS-360-FEATURES.md`. |
| `POST/GET ?avatar=…`, `GET ?search=<words>`, `GET ?preview=<web address>`, `GET ?export=1`, `?spots=1` | Profile pictures, search, link previews, saving the chat, saved 360 viewpoints. |

The exact fields are in `serve-viewer.js`; each handler has a comment above it.

### Phone to phone

Two phones can also call each other directly, without the media server. The host makes a
six-digit code; the server only introduces them (`/chat/<room>?direct=<code>&part=offer|answer`),
or on the same Wi-Fi the host shows a QR code and no server is used at all. See
`handleDirect` in the server and "Phone to Phone" in the page.

## What to build, in order

1. **Join and watch.** Open a shared link or type a room name and password; ask for a display
   name once and keep it; show the start screen (chat visible, green call and video buttons top
   right); WHEP the `<room>` stream; draw the 360 picture; drag to look around, pinch to zoom.
2. **Chat.** The long-held `after`/`rev` loop, sending, likes, replies, reactions, attachments,
   timestamps, unread counts.
3. **Take part in the call.** Take a free place, WHIP the iPhone's camera and microphone to
   `<room>-p<n>`, WHEP everyone else's places, tiles for other people, mute and camera buttons.
   People start muted with the camera off.
4. **The shared view.** `look`/`looks`, the motion button (turning with the phone's gyroscope),
   the sharp view on top of the small one.
5. **Rooms list**, share button, notifications while the app is in the background, picture in
   picture.
6. **Later: sending from an X6 plugged into an iPhone.** This needs Insta360's iOS SDK, version
   1.11.3, which Mike has downloaded (`iOS-SDK-V1.11.3.zip`: frameworks plus a sample app whose
   comments cover the X6, including that its preview is H.265 10-bit and needs the preview
   renderer). Going by that sample, connecting and previewing need **no app id or secret** from
   Insta360; an id and secret are only passed to the separate "activate a camera" call, which
   this app does not need because Mike's camera is already activated. The app's `Info.plist`
   must list Insta360's external-accessory protocols (see the SDK's `doc/README_en.md`). On Android the SDK
   gives a stitched equirectangular preview that is fed into WebRTC as a custom video source and
   sent by WHIP to `<room>`, with a second, cropped flat picture to `<room>-v1`. Expect this to
   be the hardest part; do not start with it.

Match the look of the page: dark blue-violet gradient background, translucent rounded cards
(24 pt corners), pill buttons, round call buttons; the same wording.

## Things that cannot be decided here

- **Apple Developer account** (about $99 a year) is needed to put the app on other people's
  iPhones, by TestFlight or the App Store. Whose account that is, is for Mike and your user.
- **Notifications when the app is closed** need Apple's push service and a change on the server
  to send them. The server does not do this yet for Android either.
- **The bundle id and app name**: the Android app is "360 Call", `app.x6call`.
- Testing the camera side needs an X6 and an iPhone together; only Mike has the camera.

## Rules to keep

- Never put a room password, link key or device key in source code, a URL's query string, or a
  log. They go in headers or JSON bodies, and in the Keychain on the phone.
- Do not point test code at a real room while people might be in it: posting with
  `kind: "ring"` makes everyone's phone ring. Ask Mike for a scratch room.
- The server belongs to Mike and is not to be changed from your side. If the iPhone app needs
  something the server does not offer, write down what and why, for Mike.

# 360 Call, one app for both phones

An Expo app that joins rooms, chats, takes part in calls and shows the 360 view, from one code for
Android and iPhone. It installs beside the current apps and does not replace them yet: `features.md`
in the folder above says what it still lacks.

| Folder | What it is | Shared |
| --- | --- | --- |
| `src/core` | Server addresses and links, requests, chat, the shared view, follow movement | yes |
| `src/call` | WHEP/WHIP links, places, talking, camera, who turns the view | yes |
| `src/app` | The rooms on this phone, accounts, one room and its chat, files, notices | yes |
| `src/ui` | The screens | yes |
| `modules/pano-view` | Drawing the 360 view, where the sound comes out, how the phone is held, a call that goes on with the screen off | no: Kotlin and Swift |
| `test`, `e2e` | Tests, and one walk through the app for both phones | yes |

Expo SDK 57, React Native 0.86, `react-native-webrtc` 155. Expo Go cannot run it, because of the
video call library and `modules/pano-view`; it needs a build of its own.

## Running it

```
npm ci
npm run check && npm test      # types and logic
npx expo run:android           # needs Android Studio's SDK and a phone or emulator
npx expo run:ios               # needs a Mac with Xcode
```

`test/server.test.ts` also needs a private copy of the server (`e2e/bed.sh`), its address in
`CALL_TEST_SERVER` and room x6's password in `CALL_TEST_PASSWORD`. Never point it at a server that
people use. The app asks for a server, room and password; none is written in the code.

The app ID in `app.json` is a placeholder. Put your own in your own build, not here. An Android build
made here is signed with Expo's public test key, so it is for trying out only.

## The Insta360 X6

Not in this app yet. On Android it would be a second module beside `modules/pano-view`, made from
what is in `android/` today: Insta360's SDK draws its picture onto a surface, and `WhipPublisher`
and `SharpView` take it from there. In this app that surface becomes a `VideoCapturer` inside an
`AbstractVideoCaptureController`, which `react-native-webrtc` takes through
`WebRTCModule.createVideoTrack`. That library brings its own WebRTC (org.jitsi:webrtc), in place of
io.github.webrtc-sdk. Building it needs a login to Insta360's SDK, which stays out of the
repository. Insta360 offers its iPhone SDK over Wi-Fi and Bluetooth only, not by cable.

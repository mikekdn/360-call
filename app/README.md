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
npm run check && npm test      # types, phone-level parts and logic
npm run native                 # after a change to those parts: raises their number
npx expo run:android           # needs Android Studio's SDK and a phone or emulator
npx expo run:ios               # needs a Mac with Xcode
```

`test/server.test.ts` also needs a private copy of the server (`e2e/bed.sh`), its address in
`CALL_TEST_SERVER` and room x6's password in `CALL_TEST_PASSWORD`. Never point it at a server that
people use. The app asks for a server, room and password; none is written in the code.

The app ID in `app.json` is a placeholder. Put your own in your own build, not here. An Android build
made here is signed with Expo's public test key, so it is for trying out only.

## Updates

An installed app takes new code by itself, through Expo's EAS Update. It looks for some when it starts
and when it comes back on screen, but never during a call, and uses it from its next start. The list
of rooms offers to restart at once. Settings and the log say which code runs.

- **Going out:** whatever reaches `main` with its tests passed (`.github/workflows/shared-app.yml`,
  jobs `pack` and `update`). It needs the secret `EXPO_TOKEN`; without it nothing is sent.
- **Who gets it:** the apps whose `runtimeVersion` (`app.json`) is the same. That number stands for the
  phone-level parts, listed in `native.json`: libraries with Kotlin or Swift, `modules`, `plugins`, and
  the settings in `app.json`. When one changes, `npm run check` fails until `npm run native` has raised
  the number, and from then on updates reach only apps built and installed anew.
- **The Android file:** each new number puts one on the repository's Releases page, named after the
  version. Raise `version` in `app.json` along with the number, so that the files can be told apart.
- **Undoing one:** on GitHub, Actions, "Undo the last update", "Run workflow". Phones go back to the
  update before, or to the code they were installed with. Then put `main` right, since the next change
  there goes out with everything it holds. An update that crashes as it starts, a phone mostly drops
  by itself.
- **What it carries:** public code only. What a private build puts in (client IDs, app ID) stays in
  the installed app, so read such things from there (`src/app/google.ts`), not from
  `Constants.expoConfig`, which is the update's own.

## Sign in with Google

The button is always there; what it does depends on the server (`src/core/googleWay.ts`):

- **On a page of the server**, `/call/google`, in the phone's browser. The app then collects the sign-in with
  a secret that only it knows, so it needs no client ID and no link back into the app. The server's owner sets
  it up once: on the admin page, under Accounts, the client ID ("Web application"); at Google, in that
  client, the address the admin page shows as an authorized redirect URI; then "switch on for the app".
- **With the app's own client ID** (`extra.google` in a private build), where the server has no such page yet
  and both client IDs are in the same Google project.
- Otherwise it says what is missing.

`test/google.test.ts` goes through it against a copy of the server, with a stand-in for Google.

## The Insta360 X6

`src/call/sender360.ts` sends the whole 360 picture and the sharp part of it from any camera that its
`Camera360` describes; `SharpCut` in `modules/pano-view` cuts the sharp part. What speaks to an
Insta360 X6 itself needs Insta360's own files (and, on Android, the login they give a developer), so it
is kept out of this public repository:

- **Android, by cable:** a module of its own, `modules/x6-camera`, put in place only for the builds
  that have those files.
- **iPhone, over the camera's Wi-Fi:** a framework, `Camera360Part.framework`, put into the finished
  app when it is signed. `modules/pano-view/ios/Camera360.swift` says what it has to offer.

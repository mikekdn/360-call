# 360 Call: how the parts fit together

Notes for Claude, whoever it is working for. The owner and the people working on this repository
decide; this file only says how the project is laid out and where work goes.

## Where new work goes

- `app/` is the shared app: one code for Android and iPhone. New features go here, once.
- `android/` and `ios/` are the current apps, and stay in use until the owners say that the shared
  app replaces them. Until then they get fixes only.
- `server/` and `viewer/` (the web page) serve all of them. A change to the server keeps working
  with the current apps: add to what it answers, and do not rename or remove what they read.
- `features.md` lists every feature, app by app. A pull request that adds or changes one updates
  its line there.

## How work comes in

- Through a branch and a pull request, small enough to read, that says what changes for someone
  using the app. The owners merge.
- Before starting, fetch `main` and look at the open pull requests, so that two people do not write
  the same thing.
- Merging, releasing, and anything on the real server are the owners' own decisions.

## What never goes into the repository

It is public. That means no server address, room password, link key, account, API or signing key,
Google client ID, Apple team or app ID of a person, and no file of Insta360's SDK. `.gitignore`
covers the usual places. The shared app asks for the server and room on the phone; everything that
belongs to a person's own build (app ID, team, client IDs, the answer about encryption) is put in
by that person's private build. (The Expo project's ID and address in `app.json` are no secret: every
installed app asks there. The token that may send updates is one, `EXPO_TOKEN`, and is kept in GitHub's
secrets only.) Client IDs go in `app.json` under `extra.google.ios` and
`extra.google.android` there. The app can do without them: it signs in with Google on a page of the server
(`/call/google`), once the owner has switched that on there.

## Building and testing

| Part | Build | Test |
| --- | --- | --- |
| `app/` | `npm ci`, then `npx expo run:android` or `npx expo run:ios` | `npm run check && npm test`; see `app/README.md` for the tests against a server |
| `android/` | `server/publish-app.ps1`, after `settings.gradle.kts` is made from its example | on a phone |
| `ios/` | `360Call.xcodeproj` in Xcode | `CallCore` has tests of its own; see `ios/README.md` |
| `server/` | nothing to build: `node server/serve-viewer.js 8080` | the shared app's server tests |

GitHub builds `app/` for both phones on each pull request that touches it, the server or the web
page (`.github/workflows/shared-app.yml`). Trying it out is done on real phones. The check signs
nothing, and uses no secret on a pull request. Keep it on `pull_request`, never `pull_request_target`.

**What reaches `main` reaches the phones.** Once the tests pass there, the new `app/` goes to every
installed app by itself, as an update; `app/README.md`, "Updates", says how, and how to undo one. So
a change to `app/` goes through a pull request, not straight to `main`, and what an update can't bring
(a library with Kotlin or Swift, our own Kotlin and Swift, permissions and other settings in
`app.json`) needs `npm run native` and a new install. `npm run check` tells when that is so. Put such
changes together, since each means a new TestFlight version and a new Android file (which the check puts
on the Releases page).

Tests run against a private copy of the server (`app/e2e/bed.sh` starts one), never against one that
people use: joining and ringing reach everyone in a room.

## Worth knowing

- How the call, the chat and the shared 360 view work is written down in `IOS-APP-BRIEF.md` and
  `IOS-360-FEATURES.md`. Where they and the code differ, the code wins.
- In `app/`, everything that can be shared is TypeScript in `src/`. Only drawing the 360 view, where
  the sound comes out, holding the phone and keeping a call going are Kotlin and Swift, in
  `modules/pano-view`. A new feature goes there only if the phone leaves no other way.
- The app's log and crash reports carry no passwords, keys, chat text, pictures or full addresses.
  `cleaned()` in `app/src/core/log.ts` sees to that; use `log` rather than printing.

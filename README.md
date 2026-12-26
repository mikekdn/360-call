# 360 Call

Video calling built around an Insta360 X6: one phone sends the camera's live 360 picture into a
room, and everyone else in the room can look around in it. People without a 360 camera join the
same room with their phone's own camera, so it is also an ordinary group call with chat.

| Folder | What it is |
| --- | --- |
| `android/` | The Android app (Kotlin). Sends from an X6 over USB, and is a full call client. |
| `app/` | One app for Android and iPhone (Expo), being tried beside the other two. `features.md` compares all three. |
| `viewer/index.html` | The web client, one file. What iPhone and PC users open. |
| `server/serve-viewer.js` | The server (Node, no dependencies): the page, chat, rooms, and call setup passed on to MediaMTX. |
| `server/admin.html` | Room management page, answered on the home network only. |
| `server/caddy/Caddyfile`, `server/mediamtx/mediamtx.yml` | Configuration for the https front (Caddy with the DuckDNS add-on) and the media server (MediaMTX). |
| `IOS-APP-BRIEF.md` | A brief for building an iPhone client: how the call, chat and shared 360 view work. |

## Not in this repository

These are needed to run it and are deliberately left out:

- `server/rooms.json` (rooms, passwords, link keys): made on first start.
- `server/caddy/duckdns-token.txt`: one line, your own DuckDNS token.
- `android/settings.gradle.kts`: copy `settings.gradle.kts.example` and fill in the login for
  Insta360's SDK repository, which comes with Insta360's Android SDK download.
- The programs themselves: `caddy.exe` (the caddyserver.com build with the `duckdns` DNS add-on)
  in `server/caddy/`, and `mediamtx.exe` in `server/mediamtx/`.
- Insta360's SDKs. Apply at https://www.insta360.com/sdk/apply.

## Running it

```
powershell -ExecutionPolicy Bypass -File server\start-servers.ps1
```

starts the media server, the page server (port 8080) and https, each in its own window. The
configuration files are kept as templates: copy `server/caddy/Caddyfile.example` to `Caddyfile`,
`server/mediamtx/mediamtx.yml.example` to `mediamtx.yml` and `.claude/launch.json.example` to
`launch.json`, and put your own address in place of `your-name.duckdns.org`. The paths under
`C:\Users\mike\git\x6-360-call` in them are this installation's own; change them to yours. The
app takes the address it starts with from the `Caddyfile` when it is built.

Build the app with `server\publish-app.ps1`, which also copies the APK to where the server
offers it for download. The build reads room `x6`'s password from `server/rooms.json` so that
the app can join it without asking.

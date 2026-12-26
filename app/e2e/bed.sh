#!/bin/bash
# A private copy of the server on this computer, with drawn pictures in place of the 360 camera and
# of another person. Prints the room's password. Needs node, ffmpeg and mediamtx (or docker).
set -eu
here=$(cd "$(dirname "$0")" && pwd); work=$1; mkdir -p "$work"; cd "$work"
mkdir -p server-copy; cp -r "$here/../../server" "$here/../../viewer" server-copy/ # (a copy: the rooms it makes stay out of the working files)
rm -rf server-copy/server/{rooms,users,google,mail}.json server-copy/server/chats
(cd server-copy/server && exec nohup node serve-viewer.js 8080) > "$work/server.log" 2>&1 < /dev/null &
if command -v mediamtx > /dev/null; then nohup mediamtx "$here/mediamtx.yml" > "$work/media.log" 2>&1 < /dev/null &
else nohup docker run --rm --network host -v "$here/mediamtx.yml:/mediamtx.yml:ro" bluenviron/mediamtx:1.23.0 > "$work/media.log" 2>&1 < /dev/null & fi
for _ in $(seq 60); do curl -s -o /dev/null http://127.0.0.1:9997/v3/paths/list && break; sleep 1; done
# (H.264 as the Android app sends it. The computer's stand-in for the call library knows only VP8: VIDEO=vp8.)
if [ "${VIDEO:-}" = vp8 ]; then video="-c:v libvpx -deadline realtime -cpu-used 8 -g 30 -pix_fmt yuv420p"
else video="-c:v libx264 -preset ultrafast -tune zerolatency -profile:v baseline -g 30 -pix_fmt yuv420p"; fi
# The pictures are packed once and then sent round and round, so that sending them costs a slow computer next to nothing.
case "$video" in *libvpx*) kind=ivf ;; *) kind=mp4 ;; esac
pack() { local name=$1; shift; ffmpeg -hide_banner -loglevel error -y "$@" "$work/$name.$kind" > "$work/pack-$name.log" 2>&1 < /dev/null; }
send() { local name=$1 to=$2; shift 2; nohup ffmpeg -hide_banner -loglevel error -re -stream_loop -1 -i "$work/$name.$kind" "$@" -c:v copy -f rtsp -rtsp_transport tcp "rtsp://127.0.0.1:8654/$to" > "$work/$name.log" 2>&1 < /dev/null & }
# The 360 picture (as small as the camera phone sends it beside a sharp one), with a square that blinks a quarter turn to the right, and a tone.
pack around -loop 1 -framerate 15 -t 4 -i "$here/around.png" -vf "drawbox=x=1360:y=400:w=160:h=160:color=white:t=fill:enable='lt(mod(t,2),1)',scale=960:480" $video -b:v 1M
pack sharp -loop 1 -framerate 15 -t 4 -i "$here/sharp.png" $video -b:v 3M
pack person -f lavfi -t 8 -i "testsrc2=size=640x480:rate=15" $video -b:v 1M
send around x6 -f lavfi -i "sine=frequency=220:sample_rate=48000" -c:a libopus -ac 2
send sharp x6-v1
send person x6-p1 -f lavfi -i "sine=frequency=440:sample_rate=48000" -c:a libopus -ac 2
sleep 4
node -p "require('$work/server-copy/server/rooms.json').x6.password"

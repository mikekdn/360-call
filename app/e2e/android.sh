#!/bin/bash
# Starts an emulator and a private server on a GitHub Linux computer, and walks through the app.
#   e2e/android.sh <app-release.apk> <folder for pictures and logs>
set -eu
apk=$1; out=$2; cd "$(dirname "$0")/.."; mkdir -p "$out"; temp=${RUNNER_TEMP:-/tmp}
sudo rm -rf /usr/share/dotnet /opt/ghc /opt/hostedtoolcache/CodeQL /usr/local/.ghcup /usr/local/share/boost /usr/share/swift # room for the test phone
echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm4all.rules > /dev/null
sudo udevadm control --reload-rules; sudo udevadm trigger --name-match=kvm
python3 -m pip install -q --break-system-packages numpy pillow
(npm install -g --no-audit --no-fund appium@4.1.0 && appium driver install --source=npm appium-uiautomator2-driver@10.12.3) > "$out/tools.log" 2>&1
(sudo apt-get update -q && sudo apt-get install -y -q ffmpeg) >> "$out/tools.log" 2>&1
export PATH="$ANDROID_HOME/platform-tools:$PATH" ANDROID_AVD_HOME="$HOME/.android/avd"; mkdir -p "$ANDROID_AVD_HOME"
image="system-images;android-34;default;x86_64"; tools="$ANDROID_HOME/cmdline-tools/latest/bin"
(yes || true) | "$tools/sdkmanager" emulator "$image" > /dev/null
echo no | "$tools/avdmanager" create avd -n phone -k "$image" -d pixel_6 > /dev/null
# A small screen: the test phone draws every dot of it by calculation.
config="$ANDROID_AVD_HOME/phone.avd/config.ini"
sed -i -E '/^hw.lcd.(width|height|density)=/d; /^skin\./d; /^hw.device/d' "$config"
printf 'hw.lcd.width=540\nhw.lcd.height=1170\nhw.lcd.density=220\n' >> "$config"
nohup "$ANDROID_HOME/emulator/emulator" -avd phone -no-window -no-snapshot -no-boot-anim -no-audio -gpu swiftshader_indirect -camera-front emulated -camera-back emulated -memory 3072 > "$out/emulator.log" 2>&1 &
timeout 240 adb wait-for-device shell 'while [ -z "$(getprop sys.boot_completed)" ]; do sleep 1; done'
timeout 60 bash -c 'until adb shell cat /proc/loadavg | awk "{exit !(\$1 < 3)}"; do sleep 3; done' || true # (it is busy for a while after it starts)
adb shell settings put global window_animation_scale 0
adb shell settings put global hide_error_dialogs 1 # (a slow test computer's own "isn't responding")
password=$(e2e/bed.sh "$temp/bed"); echo "::add-mask::$password"
adb install -r "$apk"
nohup appium --log-level warn > "$out/appium.log" 2>&1 &
for _ in $(seq 40); do curl -s http://127.0.0.1:4723/status > /dev/null && break; sleep 1; done
adb logcat -c
timeout 480 node e2e/walk.mjs android 10.0.2.2 "$password" "$out" && ok=0 || ok=1
adb logcat -d > "$out/logcat.txt"
(adb root && sleep 3 && adb wait-for-device && adb pull /data/data/app.x6call.trial/files/log.txt "$out/applog.txt") > /dev/null 2>&1 || true
cp "$temp"/bed/*.log "$out/"
if [ $ok = 1 ]; then # what to look at first
  grep -E "FATAL|AndroidRuntime|VideoEncoder|Camera2Session|CameraCapturer|SharpCut|WebRTCModule: (getUserMedia|Using)" "$out/logcat.txt" | cut -c1-220 | tail -60
  echo "--- the app's own log"; tail -60 "$out/applog.txt" || true
  echo "--- the server"; grep -v "no stream is available" "$out/media.log" | tail -40 || true
fi
exit $ok

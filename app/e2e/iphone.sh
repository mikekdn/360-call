#!/bin/bash
# Packs an unsigned app for real iPhones, or builds the app for Apple's iPhone simulator and walks through
# it there. Needs a Mac with Xcode 26.
#   e2e/iphone.sh build|walk|archive <folder for the build> <folder for pictures and logs>
set -eu
step=$1; dd=$2; out=$3; cd "$(dirname "$0")/.."; mkdir -p "$out"; temp=${RUNNER_TEMP:-/tmp}
say() { echo "$(date +%T) $*"; }
# The newest iOS this Xcode has a simulator for. Its first start takes minutes, so it is started while the app is being built.
simulator() { xcrun simctl list devices available -j | python3 -c "import json,re,sys; d=json.load(sys.stdin)['devices']; ios=sorted((k for k in d if 'iOS-26' in k), key=lambda k: [int(n) for n in re.findall(r'\d+', k)]); print([x['udid'] for k in reversed(ios) for x in d[k] if x['name'].startswith('iPhone 1') and 'Pro' in x['name']][0])"; }
tools() { brew install mediamtx ffmpeg; python3 -m pip install -q --break-system-packages numpy pillow; npm install -g --no-audit --no-fund appium@4.1.0; appium driver install --source=npm appium-xcuitest-driver@13.15.0; appium driver run xcuitest download-wda -- --kind=sim --platform=iOS --outdir="$temp/wda" || true; }
prepare() {
  npx expo prebuild --platform ios --no-install
  (cd ios && pod install > "$out/pods.log" 2>&1) || { tail -40 "$out/pods.log"; exit 1; }
  say "building"
}
if [ "$step" = build ]; then
  # (What the walk needs is fetched meanwhile.)
  tools > "$out/tools.log" 2>&1 & fetching=$!
  xcrun simctl boot "$(simulator)"; say "simulator started"
  prepare
  work=$(ls -d ios/*.xcworkspace); name=$(basename "$work" .xcworkspace)
  xcodebuild -workspace "$work" -scheme "$name" -configuration Release -sdk iphonesimulator -destination 'generic/platform=iOS Simulator' \
    -derivedDataPath "$dd" ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGN_IDENTITY=- CODE_SIGNING_REQUIRED=NO COMPILER_INDEX_STORE_ENABLE=NO build > "$out/build.log" 2>&1 \
    || { grep -E "error:|BUILD" "$out/build.log" | sort -u | head -60; tail -30 "$out/build.log"; exit 1; }
  say built; wait $fetching || { tail -20 "$out/tools.log"; exit 1; }
  say "tools ready"; exit 0
fi
if [ "$step" = archive ]; then
  [ -d ios ] || prepare
  work=$(ls -d ios/*.xcworkspace); name=$(basename "$work" .xcworkspace)
  xcodebuild -workspace "$work" -scheme "$name" -configuration Release -destination 'generic/platform=iOS' \
    -archivePath "$out/360Call.xcarchive" CODE_SIGNING_ALLOWED=NO COMPILER_INDEX_STORE_ENABLE=NO archive > "$out/archive.log" 2>&1 \
    || { grep -E "error:|FAILED" "$out/archive.log" | sort -u | head -60; tail -30 "$out/archive.log"; exit 1; }
  tar -C "$out" -czf "$out/360Call.xcarchive.tgz" 360Call.xcarchive; rm -rf "$out/360Call.xcarchive"
  exit 0
fi
command -v appium mediamtx ffmpeg > /dev/null || tools > "$out/tools.log" 2>&1
password=$(e2e/bed.sh "$temp/bed"); echo "::add-mask::$password"
say "server ready"
id=$(simulator)
xcrun simctl boot "$id" 2> /dev/null || true # (it is on already after build)
(xcrun simctl bootstatus "$id" > "$out/boot.log" 2>&1 & waiting=$!; (sleep 420; kill $waiting 2> /dev/null) & wait $waiting) || { tail -5 "$out/boot.log"; echo "The simulator did not start."; exit 1; }
say "simulator ready"
xcrun simctl install "$id" "$(ls -d "$dd"/Build/Products/Release-iphonesimulator/*.app | head -1)"
xcrun simctl privacy "$id" grant microphone app.x6call.trial; xcrun simctl privacy "$id" grant camera app.x6call.trial || true
WDA=$(find "$temp/wda" -maxdepth 3 -name '*.app' 2> /dev/null | head -1); export WDA; say "with ${WDA:-a tool that is still to be built}"
nohup appium --log-level info --log-no-colors --keep-alive-timeout 0 > "$out/appium.log" 2>&1 &
for _ in $(seq 40); do curl -s http://127.0.0.1:4723/status > /dev/null && break; sleep 1; done
say "walking"
perl -e "alarm 1500; exec @ARGV" node e2e/walk.mjs ios http://127.0.0.1:8080 "$password" "$out" "$id" && ok=0 || ok=1
xcrun simctl io "$id" screenshot "$out/last.png" || true
xcrun simctl spawn "$id" log show --last 8m --style compact --predicate 'process CONTAINS "360Call"' 2>/dev/null | tail -c 3000000 > "$out/app.log" || true
cp "$temp"/bed/*.log "$out/"; find ~/Library/Logs/DiagnosticReports -name '360Call*' -exec cp {} "$out/" \; || true
cp "$(xcrun simctl get_app_container "$id" app.x6call.trial data)/Documents/log.txt" "$out/applog.txt" || true
if [ $ok = 1 ]; then # what to look at first
  echo "--- the app's own log"; tail -60 "$out/applog.txt" || true
  echo "--- the server"; grep -v "no stream is available" "$out/media.log" | tail -30 || true
  echo "--- the tool that presses the buttons"; cut -c1-300 "$out/appium.log" | tail -40 || true
fi
[ $ok = 0 ] || grep -iE "error|fault" "$out/app.log" | grep -v "nw_\|boringssl\|CoreAnalytics" | cut -c1-220 | tail -40 || true
exit $ok

#!/bin/zsh
# Screenshot tour on simulators: builds the app for the simulator once (Release, like the IPA),
# then runs ScreenTourUITests on an iPhone (dark and light) and an iPad (dark).
#   scripts/screen-tour.sh   → build/screens/<device>-<appearance>/NN-name.png (+ tour.mp4)
# SHOT_OUT=dir changes where the shots go; JOBS=n caps parallel compile jobs (default 3).
set -euo pipefail
export DEVELOPER_DIR=${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}
cd "$(dirname "$0")/.."

OUT=${SHOT_OUT:-$PWD/build/screens}
rm -rf "$OUT"
mkdir -p "$OUT"
FLAGS=(-workspace BitChord.xcworkspace -scheme BitChord -testPlan BitChordE2E -configuration Release
       -derivedDataPath .derived-sim -skipPackagePluginValidation -skipMacroValidation)

xcodebuild build-for-testing $FLAGS -destination 'generic/platform=iOS Simulator' \
  -jobs "${JOBS:-3}" -quiet ARCHS=arm64 ONLY_ACTIVE_ARCH=NO

# The newest iOS runtime's best match: an iPhone "Pro" (not Max), an iPad Air / Pro 11-inch.
pick() {
  xcrun simctl list devices available -j | python3 -c '
import json, re, sys
kind = sys.argv[1]
devices = json.load(sys.stdin)["devices"]
def version(key):
    return [int(n) for n in re.findall(r"\d+", key.split("iOS")[-1])]
for runtime in sorted((k for k in devices if "iOS" in k), key=version, reverse=True):
    found = [d for d in devices[runtime] if d["name"].startswith(kind)]
    if not found:
        continue
    def score(d):
        n = d["name"]
        num = re.findall(r"\d+", n)
        if kind == "iPhone":
            return ("Pro" in n and "Max" not in n, int(num[0]) if num else 0)
        return ("Air" in n or "11" in n, int(num[0]) if num else 0)
    best = max(found, key=score)
    print(best["udid"], best["name"].replace(" ", "_"), sep="\t")
    break
' "$1"
}

tour() { # udid tag appearance [video]
  local udid=$1 tag=$2 look=$3 video=${4:-}
  local dir="$OUT/$tag-$look"
  mkdir -p "$dir"
  xcrun simctl boot "$udid" 2>/dev/null || true
  xcrun simctl bootstatus "$udid" -b >/dev/null
  xcrun simctl ui "$udid" appearance "$look"
  xcrun simctl status_bar "$udid" override --time 9:41 --batteryState charged --batteryLevel 100 \
    --cellularBars 4 --wifiBars 3 2>/dev/null || true
  local rec=""
  if [ -n "$video" ]; then
    xcrun simctl io "$udid" recordVideo --codec h264 --force "$OUT/tour.mp4" &
    rec=$!
    sleep 2
  fi
  echo "== $tag $look"
  TEST_RUNNER_SHOT_DIR="$dir" xcodebuild test-without-building $FLAGS \
    -destination "platform=iOS Simulator,id=$udid" \
    -only-testing:BitChordUITests/ScreenTourUITests \
    -resultBundlePath "$OUT/$tag-$look.xcresult" 2>&1 | grep -E "Test Case|error|failed|passed" | tail -30 || true
  if [ -n "$rec" ]; then
    kill -INT "$rec" 2>/dev/null || true
    wait "$rec" 2>/dev/null || true
  fi
  # The runner could not write to the host folder: take the shots from the result bundle.
  if [ -z "$(ls "$dir"/*.png 2>/dev/null)" ]; then
    xcrun xcresulttool export attachments --path "$OUT/$tag-$look.xcresult" --output-path "$dir" || true
  fi
  ls "$dir"
}

IFS=$'\t' read -r PHONE PHONE_NAME <<< "$(pick iPhone)"
IFS=$'\t' read -r PAD PAD_NAME <<< "$(pick iPad)"
echo "iPhone: $PHONE_NAME ($PHONE)  iPad: $PAD_NAME ($PAD)"

tour "$PHONE" "$PHONE_NAME" dark video
tour "$PHONE" "$PHONE_NAME" light
xcrun simctl shutdown "$PHONE" || true
[ -n "$PAD" ] && tour "$PAD" "$PAD_NAME" dark
echo "shots in $OUT"

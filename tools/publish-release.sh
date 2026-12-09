#!/usr/bin/env bash
# Usage: tools/publish-release.sh <apk> <tag e.g. v1.10-plus14> <notes-file> [tv-apk]
# The optional TV APK (universal build) is uploaded as BitChordTV-Plus-<ver>.apk,
# which is what the TV app's in-app updater looks for.
# Force-pushes an orphan `release-upload` branch (workflow + APK + notes); the
# repo's publish-release workflow turns it into a GitHub Release. History never grows.
set -euo pipefail
apk=$1; tag=$2; notes=$3; tvapk=${4:-}
# The fork's signing certificate; an APK signed with anything else cannot
# update existing installs.
CERT_SHA256=${BITCHORD_CERT_SHA256:-}

# --- Checks before anything leaves this machine -------------------------------
sdk=$(grep -s sdk.dir local.properties | cut -d= -f2 || true)
bt=$(ls -d "${sdk:-$ANDROID_HOME}"/build-tools/* 2>/dev/null | tail -1 || true)
check_apk() { # <apk> <package>
  [ -n "$bt" ] || { echo "build-tools not found; cannot verify $1" >&2; exit 1; }
  badge=$("$bt/aapt2" dump badging "$1" 2>/dev/null | awk 'NR==1')
  echo "$badge" | grep -q "name='$2'" || { echo "$1: package is not $2" >&2; exit 1; }
  echo "$badge" | grep -q "versionName='${tag#v}'" || { echo "$1: versionName does not match tag $tag ($badge)" >&2; exit 1; }
  certs=$("$bt/apksigner" verify --print-certs "$1" 2>&1) || { echo "$1 is not signed" >&2; exit 1; }
  if [ -n "$CERT_SHA256" ] && ! echo "$certs" | grep -qi "SHA-256 digest: $CERT_SHA256"; then
    echo "$1 is signed with an unexpected certificate" >&2; exit 1
  fi
}
check_apk "$apk" com.geven.bitchordplus
[ -n "$tvapk" ] && check_apk "$tvapk" com.geven.bitchordplus.tv
# A tag is published once (ALLOW_EXISTING_TAG=1 only to fix notes, same APKs): replacing files under it would leave anyone who
# already installed the old file without the fix.
if [ -z "${ALLOW_EXISTING_TAG:-}" ] && gh release view "$tag" -R Geven2442/BitChordPlus >/dev/null 2>&1; then
  echo "Release $tag already exists; bump the version instead" >&2; exit 1
fi
# The release points at the commit the APK was built from, which must be on GitHub.
commit=$(git rev-parse HEAD)
git branch -r --contains "$commit" | grep -q "mine/main" || { echo "HEAD $commit is not pushed to mine/main" >&2; exit 1; }

d=$(mktemp -d); mkdir -p "$d/.github/workflows" "$d/releases"
cat > "$d/.github/workflows/release.yml" <<'YML'
name: publish-release
on:
  push:
    branches: [release-upload]
permissions:
  contents: write
concurrency:
  group: publish-release
  cancel-in-progress: false
jobs:
  release:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - name: Publish release from uploaded APKs
        env:
          GH_TOKEN: ${{ github.token }}
        run: |
          tag=$(cat releases/TAG)
          # APKs over 100 MB can't be pushed to git, so they arrive as releases/split/<name>/part-*; join them.
          for dir in releases/split/*/; do
            [ -d "$dir" ] || continue
            name=$(basename "$dir")
            cat "$dir"part-* > "releases/$name"
          done
          (cd releases && sha256sum -c SHA256SUMS)
          rm -rf releases/split
          if gh release view "$tag" >/dev/null 2>&1; then
            gh release upload "$tag" releases/*.apk --clobber
            gh release edit "$tag" --notes-file releases/NOTES.md
          else
            gh release create "$tag" releases/*.apk --target "$(cat releases/COMMIT)" --title "BitChord+ ${tag#v}" --notes-file releases/NOTES.md
          fi
YML
# The in-app updater only downloads assets named BitChord-*.apk.
# GitHub rejects pushed files over 100 MB, so bigger APKs are split into 48 MB parts and re-joined by the workflow.
add_apk() { # <src> <name>
  if [ "$(stat -c %s "$1")" -gt 90000000 ]; then
    mkdir -p "$d/releases/split/$2"; split -b 48M -d -a 2 "$1" "$d/releases/split/$2/part-"
  else
    cp "$1" "$d/releases/$2"
  fi
}
add_apk "$apk" "BitChord-Plus-${tag#v}.apk"; [ -n "$tvapk" ] && add_apk "$tvapk" "BitChordTV-Plus-${tag#v}.apk"
echo "$tag" > "$d/releases/TAG"; cp "$notes" "$d/releases/NOTES.md"; echo "$commit" > "$d/releases/COMMIT"
# Hashes of the whole APKs, checked after the workflow rejoins any split ones.
( cd "$(dirname "$apk")" && sha256sum "$(basename "$apk")" | sed "s|  .*|  BitChord-Plus-${tag#v}.apk|" ) > "$d/releases/SHA256SUMS"
[ -n "$tvapk" ] && ( cd "$(dirname "$tvapk")" && sha256sum "$(basename "$tvapk")" | sed "s|  .*|  BitChordTV-Plus-${tag#v}.apk|" ) >> "$d/releases/SHA256SUMS"
cd "$d" && git init -q -b release-upload && git add -A \
  && git -c user.name=Geven2442 -c user.email=noreply@users.noreply.github.com commit -q -m "release upload $tag" \
  && git remote add origin https://github.com/Geven2442/BitChordPlus.git && git push -f origin release-upload

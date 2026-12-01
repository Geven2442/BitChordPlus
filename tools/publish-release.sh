#!/usr/bin/env bash
# Usage: tools/publish-release.sh <apk> <tag e.g. v1.10-plus14> <notes-file> [tv-apk]
# The optional TV APK (universal build) is uploaded as BitChordTV-Plus-<ver>.apk,
# which is what the TV app's in-app updater looks for.
# Force-pushes an orphan `release-upload` branch (workflow + APK + notes); the
# repo's publish-release workflow turns it into a GitHub Release. History never grows.
set -euo pipefail
apk=$1; tag=$2; notes=$3; tvapk=${4:-}
d=$(mktemp -d); mkdir -p "$d/.github/workflows" "$d/releases"
cat > "$d/.github/workflows/release.yml" <<'YML'
name: publish-release
on:
  push:
    branches: [release-upload]
permissions:
  contents: write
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
          rm -rf releases/split
          if gh release view "$tag" >/dev/null 2>&1; then
            gh release upload "$tag" releases/*.apk --clobber
            gh release edit "$tag" --notes-file releases/NOTES.md
          else
            gh release create "$tag" releases/*.apk --target main --title "BitChord+ ${tag#v}" --notes-file releases/NOTES.md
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
echo "$tag" > "$d/releases/TAG"; cp "$notes" "$d/releases/NOTES.md"
cd "$d" && git init -q -b release-upload && git add -A \
  && git -c user.name=Geven2442 -c user.email=noreply@users.noreply.github.com commit -q -m "release upload $tag" \
  && git remote add origin https://github.com/Geven2442/BitChordPlus.git && git push -f origin release-upload

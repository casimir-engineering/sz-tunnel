#!/bin/zsh
# Builds a release of SZ Tunnel and, with --publish, puts it on GitHub, where the app's updater finds it.
#
#   ./release.sh 3.1.5            dry run: bumps the version, builds dist/3.1.5/, prints what it would publish
#   ./release.sh 3.1.5 --publish  the same, then commits the version, pushes and creates the GitHub release v3.1.5
#
# Notes go in release-notes/<version>.md: a few "- " highlight bullets (shown in the app's update window and
# notification, under 500 characters), a line with only "---", then the detailed notes. See
# shenzhen-apps/docs/RELEASE-NOTES.md for what belongs in them.
#
# What it builds: the debug variant (com.intuition.sztunnel.debug, signed with ~/.android/debug.keystore), because
# that is the app people have installed. The release variant has another package name and no signing key, so it
# could never install over it. An update only installs when it is signed with the same key as the installed app,
# so the build stops unless the APK carries the certificate below (this Mac's debug key).
set -e
cd "${0:A:h}"
export ANDROID_HOME=$HOME/Library/Android/sdk JAVA_HOME=/opt/homebrew/opt/openjdk@17
PATH=$JAVA_HOME/bin:$PATH
BT=$ANDROID_HOME/build-tools/36.0.0
CERT=3cba6bd5760eed14ae08b4c911b49aea18a8ae17d61722554b67f9c2c12e04ad

version=$1; publish=$2
[[ -n $version ]] || { echo "usage: ./release.sh <version> [--publish]"; exit 1; }
[[ $version =~ ^[0-9]+(\.[0-9]+)*$ ]] || { echo "version must be numbers and dots, like 3.1.5"; exit 1; }
notes=release-notes/$version.md
[[ -f $notes ]] || { echo "missing $notes"; exit 1; }

# The updater is how every later fix reaches people: never publish one that hasn't passed its end-to-end check.
updater_fp=$(cat ui/src/main/java/com/intuition/updates/*.java | shasum -a 256 | cut -d' ' -f1)
[[ $updater_fp == "$(cat updater-tested.sha256 2>/dev/null)" ]] || {
  echo "The updater changed since its last end-to-end check: run tools/updater-e2e/run.sh first."; exit 1; }
grep -qE '^[[:space:]]*---[[:space:]]*$' $notes || { echo "$notes needs a line with only --- under the highlights"; exit 1; }
highlights=$(awk '/^[[:space:]]*---[[:space:]]*$/{exit} {print}' $notes)
[[ -n ${highlights//[[:space:]]/} ]] || { echo "$notes has no highlights above ---"; exit 1; }
(( ${#highlights} <= 500 )) || { echo "highlights are ${#highlights} characters; keep them under 500"; exit 1; }

current=$(sed -nE 's/^amneziawgVersionName=(.*)$/\1/p' gradle.properties)
code=$(sed -nE 's/^amneziawgVersionCode=([0-9]+)$/\1/p' gradle.properties)
if [[ $current != $version ]]; then
  code=$((code + 1))
  sed -i '' -E "s/^amneziawgVersionCode=[0-9]+$/amneziawgVersionCode=$code/; s/^amneziawgVersionName=.*$/amneziawgVersionName=$version/" gradle.properties
  echo "version $current -> $version (code $code)"
fi

./gradlew :ui:assembleDebug -q
built=ui/build/outputs/apk/debug/ui-debug.apk
signer=$($BT/apksigner verify --print-certs $built | sed -nE 's/^Signer #1 certificate SHA-256 digest: //p; s/^V2 Signer: certificate SHA-256 digest: //p' | head -1)
[[ $signer == $CERT ]] || { echo "$built is signed with $signer, not the key the installed app uses ($CERT); build on the Mac that holds it"; exit 1; }

out=dist/$version; mkdir -p $out
apk=SZTunnel.apk   # same name every release: the README's download button points at it
cp $built $out/$apk
(cd $out && shasum -a 256 $apk > SHA256SUMS.txt)
echo "built $out/$apk (code $code)"; cat $out/SHA256SUMS.txt

if [[ $publish == --publish ]]; then
  git diff --quiet gradle.properties && git ls-files --error-unmatch $notes >/dev/null 2>&1 \
    || { git add gradle.properties $notes; git commit -qm "SZ Tunnel $version"; }
  git push -q
  gh release create v$version $out/$apk $out/SHA256SUMS.txt --repo casimir-engineering/sz-tunnel --notes-file $notes --title "SZ Tunnel $version"
else
  echo "dry run: would commit the version and notes, push, and run"
  echo "  gh release create v$version $out/$apk $out/SHA256SUMS.txt --notes-file $notes --title \"SZ Tunnel $version\""
fi

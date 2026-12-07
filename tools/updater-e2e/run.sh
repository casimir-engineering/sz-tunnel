#!/bin/zsh
# End-to-end check of the in-app updater, through the real app on an emulator (about 10 minutes).
# Run it whenever src .../com/intuition/updates changes, in either app. On success it records the updater's
# fingerprint in updater-tested.sha256 (here and in sz-cast when its copy is identical); release.sh in both apps
# refuses to publish an updater that differs from the recorded one, which costs it well under a second.
#
# What it drives, with three test versions 9.0.1 → 9.0.2 → 9.0.3 served by a local stand-in for GitHub:
#   1. update through the window, then "Check for updates" in the new version says newest (never "Installing")
#   2. a newer release appears while the app runs: found and installed, twice in a row, without restarting
#   3. cancel at Android's confirmation, then Install works
#   4. the daily check notifies, survives the update, and notifies again in the new version
set -e
here=${0:A:h}; repo=${here:h:h}; cast=${repo:h}/sz-cast
SDK=$HOME/Library/Android/sdk; ADB=$SDK/platform-tools/adb
export ANDROID_HOME=$SDK JAVA_HOME=/opt/homebrew/opt/openjdk@17
fingerprint() { cat $1/*.java | shasum -a 256 | cut -d' ' -f1; }

work=$(mktemp -d "${TMPDIR:-/tmp}/updater-e2e.XXXXXX")
cd $repo
for v in 9.0.1:901 9.0.2:902 9.0.3:903; do
  n=${v%:*}; c=${v#*:}
  ./gradlew :ui:assembleDebug -q -PamneziawgVersionName=$n -PamneziawgVersionCode=$c
  mkdir -p $work/b$n
  cp ui/build/outputs/apk/debug/ui-debug.apk $work/b$n/sz-tunnel-$n.apk
  (cd $work/b$n && shasum -a 256 sz-tunnel-$n.apk > SHA256SUMS.txt && printf -- "- Test release $n\n\n---\n\ndetails\n" > notes.md)
done
./gradlew :ui:assembleDebug -q   # leave the normal build behind

started=
if ! $ADB devices | grep -q '^emulator-5580'; then
  ANDROID_SDK_ROOT=$SDK $SDK/emulator/emulator -avd kbd_api35 -no-window -no-audio -no-snapshot-save -no-boot-anim -port 5580 >/dev/null 2>&1 &
  started=1
  until [[ "$($ADB -s emulator-5580 shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; do sleep 3; done
fi
python3 -I $here/mock.py $work 8765 casimir-engineering/sz-tunnel &
mock=$!
trap "kill $mock 2>/dev/null; [[ -n $started ]] && $ADB -s emulator-5580 emu kill >/dev/null 2>&1" EXIT
print -n http://127.0.0.1:8765 > $work/update-api.txt
export UPDATE_API_FILE=$work/update-api.txt

python3 -I $here/e2e.py $work
fp=$(fingerprint ui/src/main/java/com/intuition/updates)
echo $fp > updater-tested.sha256
echo "recorded $fp in updater-tested.sha256"
if [[ -d $cast/src/com/intuition/updates && $(fingerprint $cast/src/com/intuition/updates) == $fp ]]; then
  echo $fp > $cast/updater-tested.sha256
  echo "sz-cast's copy is identical: recorded there too"
fi

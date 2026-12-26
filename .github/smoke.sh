#!/bin/bash
# Edits and exports a pretend X3 recording on an emulator, and saves what it looks like.
PKG=com.wellsey.swivel; OUT=smoke; mkdir -p $OUT
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb root; sleep 3; adb wait-for-device
adb shell settings put global hide_error_dialogs 1; sleep 20
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
dump() { rm -f "$OUT/ui.xml"; adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml "$OUT/ui.xml" >/dev/null 2>&1; }
find_it() { grep -oE "(text|content-desc)=\"$1\"[^>]*bounds=\"[^\"]*\"" "$OUT/ui.xml" | tail -1 | sed -E 's/.*bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]"/\1 \2 \3 \4/'; }
tap() { for _ in 1 2 3; do dump; b=$(find_it "$1"); if [ -n "$b" ]; then set -- $b; adb shell input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 )); sleep 2; return; fi; sleep 2; done; echo "MISSING on screen: $1"; }
shot() { sleep "${2:-2}"; adb exec-out screencap -p > "$OUT/$1.png"; }
adb logcat -c; adb logcat -b crash -c

adb shell am start -n $PKG/.MainActivity; shot 01-empty 4
D=/data/data/$PKG/files; adb push .github/sample /data/local/tmp/
adb shell "mkdir -p $D; cp /data/local/tmp/sample/* $D/; chown -R \$(stat -c %u:%g /data/data/$PKG) $D; restorecon -R $D; ls -laZ $D"
N=20260816_141502
adb shell am start -n $PKG/.EditorActivity --es id ${N}_007 --eu main file://$D/VID_${N}_00_007.insv --eu second file://$D/VID_${N}_10_007.insv --eu small file://$D/LRV_${N}_11_007.insv
shot 02-editor 6
dump; [ -n "$(find_it 'Add point')" ] || { echo 'MISSING: the editor did not open'; adb logcat -d | grep -iE 'swivel|MediaExtractor|MediaCodec' | tail -40; exit 0; }
adb shell input swipe 700 700 400 700 400; shot 03-dragged 1
tap "Add point"; adb shell input swipe 850 1960 350 1960 900; sleep 3
adb shell input swipe 300 700 700 600 400; shot 04-second-point 1
adb shell input swipe 500 1960 700 1960 900; shot 04b-between 3
tap "Play"; shot 05-playing 1; sleep 5; shot 06-played 1
tap "Tiny planet"; shot 07-planet 2; tap "Undo"
tap "Shape"; tap "16:9"; shot 08-wide 2
tap "Steady"; tap "Lock direction"; shot 09-steady 1
tap "Join"; shot 10-join 1; tap "Trim"; shot 11-trim 1
tap "Record a move"; adb shell input swipe 300 700 800 700 2500; tap "Stop"; shot 12-move 2
tap "Export"; shot 13-sizes 1; tap "1080p[^\"]*"; shot 14-exporting 2
for _ in $(seq 60); do dump; [ -n "$(find_it 'Saved to your gallery')$(find_it "That didn[^\"]*")" ] && break; sleep 3; done
shot 15-exported 1
adb pull /sdcard/Movies/Swivel "$OUT/video"; for f in $OUT/video/*.mp4; do
  ffprobe -v error -show_entries stream=codec_name,width,height,nb_frames,duration -of csv "$f"
  ffmpeg -v error -y -ss 1 -i "$f" -frames:v 1 $OUT/16-frame1.png; ffmpeg -v error -y -ss 4 -i "$f" -frames:v 1 $OUT/17-frame4.png; done
tap "Keep editing"; shot 18-back 3
adb logcat -d -s AndroidRuntime:E MediaCodec:E | tail -40
adb logcat -d -b crash > "$OUT/crash.txt"; if [ -s $OUT/crash.txt ]; then echo "=== CRASH ==="; cat $OUT/crash.txt; else echo "No crashes"; fi
exit 0

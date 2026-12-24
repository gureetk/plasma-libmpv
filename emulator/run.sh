#!/bin/bash
# run.sh <old|new> [abi]: installs the check, for one kind of processor if it's named, and runs it.
v=$1; abi=$2
echo "$(adb shell getprop ro.build.fingerprint), takes $(adb shell getprop ro.product.cpu.abilist)"
adb install -t ${abi:+--abi $abi} apk/*.apk || exit 1
adb logcat -G 16M; adb logcat -c
timeout 480 adb shell am instrument -w -r -e tag "$v" ${ONLY:+-e only $ONLY} ca.gureet.plasma.player.mpv.test/ca.gureet.plasma.player.mpv.Check | tail -12
adb logcat -d -v time > log.txt
echo "################ $v"
grep MPVCHECK log.txt | sed -E 's/^[^)]*\): //'
echo "################ crashes and warnings"
grep -E "F/DEBUG|F/libc|Fatal signal|E/AndroidRuntime|UnsatisfiedLinkError|FORTIFY" log.txt | cut -c1-220 | head -70
grep -E "[EWF]/(mpv|ffmpeg|MediaCodec|ACodec|CCodec|AudioTrack|BufferQueue|Surface|libEGL|linker)" log.txt | sed -E 's/^[0-9: .-]+//; s/\( *[0-9]+\)//' | cut -c1-170 | sort | uniq -c | sort -rn | head -25
if [ -n "$ONLY" ]; then
  echo "################ what mpv said around it"
  sed -n '/taking the surface away/,$p' log.txt | grep -E "MPVCHECK|/mpv|MediaCodec|BufferQueue" | grep -v "mpv_get_property\|playlist\|cache:" | sed -E 's/^[0-9-]+ //; s/\( *[0-9]+\)//' | cut -c1-210 | head -260
fi
grep -q "DONE" log.txt

#!/bin/bash
# run.sh <old|new> [abi]: installs the check, for one kind of processor if it's named, and runs it.
v=$1; abi=$2
echo "$(adb shell getprop ro.build.fingerprint), takes $(adb shell getprop ro.product.cpu.abilist)"
adb install -t ${abi:+--abi $abi} apk/*.apk || exit 1
adb logcat -G 16M; adb logcat -c
timeout ${LIMIT:-480} adb shell am instrument -w -r -e tag "$v" ${ONLY:+-e only $ONLY} ${DECODING:+-e decoding $DECODING} ca.gureet.plasma.player.mpv.test/ca.gureet.plasma.player.mpv.Check | tail -12
adb logcat -d -v time > log.txt
echo "################ $v"
grep MPVCHECK log.txt | sed -E 's/^[^)]*\): //'
echo "################ crashes and warnings"
grep -E "F/DEBUG|F/libc|Fatal signal|E/AndroidRuntime|UnsatisfiedLinkError|FORTIFY" log.txt | cut -c1-220 | head -70
grep -E "[EWF]/(mpv|ffmpeg|MediaCodec|ACodec|CCodec|AudioTrack|BufferQueue|Surface|libEGL|linker)" log.txt | sed -E 's/^[0-9: .-]+//; s/\( *[0-9]+\)//' | cut -c1-170 | sort | uniq -c | sort -rn | head -25
if [ "$ONLY" = surface ]; then
  echo "################ what mpv said around it"
  sed -n '/taking the surface away/,$p' log.txt | grep -E "MPVCHECK|/mpv|MediaCodec|BufferQueue" | grep -v "mpv_get_property\|playlist\|cache:" | sed -E 's/^[0-9-]+ //; s/\( *[0-9]+\)//' | cut -c1-210 | head -260
fi
if ! grep -q "DONE" log.txt; then
  # It stands still: where, thread by thread
  pid=$(adb shell pidof ca.gureet.plasma.player.mpv.test | tr -d '\r')
  echo "################ it didn't finish; process $pid"
  adb root; sleep 3; adb wait-for-device
  adb shell debuggerd -b $pid > stacks.txt 2>&1
  adb shell kill -3 $pid; sleep 3
  adb shell 'cat /data/anr/$(ls -t /data/anr | head -1)' > java.txt 2>&1
  wc -l stacks.txt java.txt
  python3 emulator/stacks.py stacks.txt
  echo "################ its Java threads"
  awk 'BEGIN{RS="";ORS="\n\n"} /"main"|Instr:|mpv|MediaCodec|plasma/' java.txt | cut -c1-200 | head -150
  echo "################ the last it said"
  grep -E "MPVCHECK|/mpv|MediaCodec|ACodec|CCodec|BufferQueue|Codec2" log.txt | grep -v "mpv_get_property\|playlist\|cache:" | cut -c1-230 | tail -90
fi
grep -q "DONE" log.txt

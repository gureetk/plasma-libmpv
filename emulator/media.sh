#!/bin/bash -e
# media.sh <folder>: the check's videos, test pictures and tones only.
mkdir -p "$1" && cd "$1"
STEREO="aevalsrc=exprs='0.25*sin(2*PI*440*t)|0.25*sin(2*PI*554*t)':channel_layout=stereo:sample_rate=48000"
SURR="aevalsrc=exprs='0.2*sin(2*PI*440*t)|0.2*sin(2*PI*554*t)|0.2*sin(2*PI*660*t)|0.2*sin(2*PI*55*t)|0.2*sin(2*PI*330*t)|0.2*sin(2*PI*392*t)':channel_layout=5.1:sample_rate=48000"
F="ffmpeg -y -hide_banner -loglevel error -nostdin"
G="-pix_fmt yuv420p -g 50 -keyint_min 50 -sc_threshold 0"
$F -f lavfi -i testsrc2=size=640x360:rate=25:duration=120 -f lavfi -i "$STEREO:duration=120" -c:v libx264 -preset ultrafast $G -b:v 800k -c:a aac -b:a 128k -f mpegts live.ts &
$F -f lavfi -i testsrc2=size=320x180:rate=25:duration=120 -f lavfi -i "$STEREO:duration=120" -c:v libx264 -preset ultrafast $G -b:v 200k -c:a aac -b:a 64k -f mpegts low.ts &
$F -f lavfi -i testsrc2=size=1280x720:rate=25:duration=60 -f lavfi -i "$STEREO:duration=60" -c:v libx264 -preset veryfast -bf 2 $G -b:v 3M -c:a aac -b:a 128k -f mpegts hd.ts &
$F -f lavfi -i testsrc2=size=720x576:rate=50:duration=40 -f lavfi -i "$STEREO:duration=40" -vf interlace=scan=tff -c:v mpeg2video -b:v 4M -g 12 -flags +ilme+ildct -top 1 -c:a mp2 -b:a 192k -f mpegts i50.ts &
$F -f lavfi -i testsrc2=size=640x360:rate=25:duration=30 -f lavfi -i "$STEREO:duration=30" -c:v libx265 -preset ultrafast -x265-params log-level=error -pix_fmt yuv420p -g 50 -b:v 800k -c:a aac -b:a 128k -f mpegts hevc.ts &
wait
$F -i live.ts -f lavfi -i "$SURR:duration=60" -map 0:v -map 1:a -c:v copy -c:a ac3 -b:a 448k -t 60 -f mpegts ac3.ts &
$F -i live.ts -f lavfi -i "$SURR:duration=60" -map 0:v -map 1:a -c:v copy -c:a eac3 -b:a 384k -t 60 -f mpegts eac3.ts &
mkdir -p hls && $F -i live.ts -c copy -f hls -hls_time 2 -hls_list_size 0 -hls_segment_filename hls/seg_%03d.ts hls/index.m3u8 &
$F -i live.ts -c copy -bsf:a aac_adtstoasc -movflags +faststart movie.mp4 &
printf '1\n00:00:00,500 --> 00:00:50,000\nA line of subtitles, in words\n' > s.srt
$F -i live.ts -i low.ts -i s.srt -map 0:v -map 0:a -map 1:a -map 2 -c:v copy -c:a copy -c:s srt -metadata:s:a:0 language=eng -metadata:s:a:1 language=fre -metadata:s:s:0 language=eng -t 60 tracks.mkv &
wait
ls -la . hls | grep -v seg_

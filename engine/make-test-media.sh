#!/usr/bin/env bash
# Makes the clips that EndToEndTest needs. usage: make-test-media.sh <any video with sound> <output dir>
set -euo pipefail
in=$(realpath "$1"); mkdir -p "$2"; cd "$2"; f="ffmpeg -v error -nostdin -y"
$f -ss 5 -t 8 -i "$in" -vf scale=1280:-2 -c:v libx264 -crf 14 -g 48 -c:a aac -b:a 192k -metadata creation_time=2024-05-06T07:08:09Z -metadata location="+30.0444+031.2357/" bbb.mp4
$f -display_rotation 90 -i bbb.mp4 -c copy rot.mp4
printf '1\n00:00:01,000 --> 00:00:03,000\nHello\n' > s.srt
$f -i bbb.mp4 -i s.srt -map 0:v -map 0:a -map 0:a -map 1 -c copy -c:s srt -metadata:s:a:1 language=ara multi.mkv
$f -t 3 -i bbb.mp4 -vf format=yuv420p10le -c:v libx265 -x265-params log-level=error:colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc -color_primaries bt2020 -color_trc arib-std-b67 -colorspace bt2020nc -tag:v hvc1 -c:a copy hdr.mp4
$f -t 3 -i bbb.mp4 -vf "scale=720:576,setsar=16/15" -an sar.mp4
head -c 300000 bbb.mp4 > broken.mp4
# Optional, for the HDR tests: hlg.mp4, hdr10plus.mp4, dolby81.mp4, dolby84.mp4 and dolby5.mp4, two or three seconds each.
# Real phone clips do. Tests skip the ones that are missing.

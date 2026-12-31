#!/usr/bin/env bash
# Makes about fifty small, awkward videos for ManyVideosTest. usage: make-many-media.sh <folder from make-test-media.sh> <output dir>
# Needs an ffmpeg with all the usual encoders. Files it can't make are skipped.
in=$(realpath "$1")/bbb.mp4; mkdir -p "$2"; cd "$2"; F=${FFMPEG:-ffmpeg}
m(){ local out=$1; shift; "$F" -v error -nostdin -y "$@" "$out" 2>/dev/null || { rm -f "$out"; echo "skipped $out"; }; }
s="-ss 1 -t 3 -i $in"; v="-vf scale=640:360"
# containers and codecs
m mpeg2.ts $s $v -c:v mpeg2video -q:v 3 -c:a mp2
m mpeg4.avi $s $v -c:v mpeg4 -q:v 3 -c:a libmp3lame
m wmv.wmv $s $v -c:v wmv2 -q:v 3 -c:a wmav2
m flash.flv $s $v -c:v flv1 -q:v 3 -c:a libmp3lame -ar 44100
m vp8.webm $s $v -c:v libvpx -b:v 1M -c:a libvorbis
m vp9.webm $s $v -c:v libvpx-vp9 -b:v 1M -cpu-used 8 -c:a libopus
m av1.mp4 $s $v -c:v libsvtav1 -preset 12 -c:a aac
m hevc.mkv $s $v -c:v libx265 -preset ultrafast -c:a flac
m prores.mov $s $v -c:v prores_ks -profile:v 3 -c:a pcm_s16le
m dnxhr.mov $s $v -c:v dnxhd -profile:v dnxhr_sq -pix_fmt yuv422p -c:a pcm_s24le
m mjpeg.avi $s $v -c:v mjpeg -q:v 3 -c:a pcm_s16le
m raw.avi -ss 1 -t 0.6 -i $in -vf scale=320:180 -c:v rawvideo -pix_fmt yuv420p -an
m theora.ogv $s $v -c:v libtheora -q:v 7 -c:a libvorbis
m old-phone.3gp $s -vf scale=352:288 -c:v h263 -b:v 300k -c:a aac -ar 16000 -ac 1
m animated.gif -ss 1 -t 2 -i $in -vf scale=320:180,fps=12
m lossless.mkv $s $v -c:v ffv1 -c:a flac
# pixel formats
m ten-bit-h264.mp4 $s $v -c:v libx264 -preset ultrafast -pix_fmt yuv420p10le -c:a aac
m yuv444.mp4 $s $v -c:v libx264 -preset ultrafast -pix_fmt yuv444p -c:a aac
m yuv422.mp4 $s $v -c:v libx264 -preset ultrafast -pix_fmt yuv422p -c:a aac
m full-range.mp4 $s $v,format=yuvj420p -c:v libx264 -preset ultrafast -color_range pc -c:a aac
m gray.mkv $s $v,format=gray -c:v ffv1 -an
m rgb.mkv $s $v,format=bgr0 -c:v ffv1 -an
m alpha.webm $s $v,format=rgba,colorchannelmixer=aa=0.5,format=yuva420p -c:v libvpx-vp9 -b:v 1M -cpu-used 8 -an
# shapes
m odd-size.mkv $s -vf scale=639:361:flags=neighbor,format=yuv444p -c:v ffv1 -an
m tiny.mkv $s -vf scale=34:18 -c:v ffv1 -an
m tall.mp4 $s -vf crop=160:720 -c:v libx264 -preset ultrafast -c:a aac
m wide.mp4 $s -vf crop=1280:80 -c:v libx264 -preset ultrafast -c:a aac
m four-k.mp4 -ss 1 -t 1.5 -i $in -vf scale=3840:2160 -c:v libx264 -preset ultrafast -crf 20 -c:a aac
m wide-pixels.mpg $s -vf scale=720:576,setsar=64/45 -c:v mpeg2video -q:v 3 -c:a mp2
m interlaced.ts $s -vf scale=720:576,interlace -c:v mpeg2video -flags +ilme+ildct -q:v 3 -c:a mp2
# timing
m very-short.mp4 -ss 1 -i $in -frames:v 3 $v -c:v libx264 -preset ultrafast -an
m one-frame.mp4 -ss 1 -i $in -frames:v 1 $v -c:v libx264 -preset ultrafast -an
m half-second.mp4 -ss 1 -t 0.5 -i $in $v -c:v libx264 -preset ultrafast -c:a aac
m slow-motion-240.mp4 -ss 1 -t 2 -i $in -vf scale=640:360,setpts=PTS/8,fps=240 -c:v libx264 -preset ultrafast -an
m one-fps.mp4 -i $in -vf scale=640:360,fps=1 -c:v libx264 -preset ultrafast -c:a aac
m variable-rate.mp4 $s -vf "scale=640:360,select='if(lt(t,2.5),not(mod(n,5)),1)'" -fps_mode vfr -c:v libx264 -preset ultrafast -c:a aac
m starts-late.ts $s $v -c:v libx264 -preset ultrafast -c:a aac -output_ts_offset 3600
m sound-longer.mp4 -f lavfi -i sine=d=6 $s -map 1:v -map 0:a $v -c:v libx264 -preset ultrafast -c:a aac
# content
m still.mp4 -loop 1 -t 5 -i <("$F" -v error -ss 2 -i $in -frames:v 1 -f image2pipe -c:v png -) -vf scale=640:360 -c:v libx264 -preset ultrafast -an
[ -s still.mp4 ] || m still.mp4 -f lavfi -i color=c=teal:s=640x360:d=5 -c:v libx264 -preset ultrafast
m black.mp4 -f lavfi -i color=c=black:s=640x360:d=4 -c:v libx264 -preset ultrafast
m noise.mp4 -f lavfi -i nullsrc=s=640x360:d=3,geq=random\(1\)*255:128:128 -c:v libx264 -preset ultrafast -crf 25
m pattern.mp4 -f lavfi -i testsrc2=s=1280x720:d=4 -c:v libx264 -preset ultrafast
m cuts.mp4 -f lavfi -i "testsrc2=s=640x360:d=1[a];mandelbrot=s=640x360:r=25,trim=duration=1[b];color=white:s=640x360:d=1[c];[a][b][c]concat=n=3" -c:v libx264 -preset ultrafast
m fades.mp4 $s -vf scale=640:360,fade=in:0:24,fade=out:48:24 -c:v libx264 -preset ultrafast -c:a aac
m already-small.mp4 $s -vf scale=320:180 -c:v libx264 -preset slow -crf 38 -c:a aac -b:a 32k
# sound and extras
m surround.mkv -f lavfi -i "sine=d=3,pan=5.1|c0=c0|c1=c0|c2=c0|c3=c0|c4=c0|c5=c0" $s -map 1:v -map 0:a $v -c:v libx264 -preset ultrafast -c:a ac3
m silent.mp4 $s $v -an -c:v libx264 -preset ultrafast
m cover-art.mp4 $s -f lavfi -i color=red:s=300x300:d=0.04 -map 0:v -map 0:a -map 1:v $v -c:v:0 libx264 -preset ultrafast -c:v:1 mjpeg -disposition:v:1 attached_pic -c:a aac
for r in 90 180 270; do m turned-$r.mp4 -display_rotation $r -i tall.mp4 -c copy; done
# damaged
"$F" -v error -y $s $v -c:v libx264 -preset ultrafast -c:a aac cut-off.mkv && head -c $(($(stat -c %s cut-off.mkv) * 2 / 3)) cut-off.mkv > x && mv x cut-off.mkv
"$F" -v error -y $s $v -c:v libx264 -preset ultrafast -c:a aac scratched.ts && python3 -c "
import random;random.seed(1);b=bytearray(open('scratched.ts','rb').read())
for i in range(40):b[random.randrange(20000,len(b))]^=255
open('scratched.ts','wb').write(b)"
: > empty.mp4; echo "not a video" > text.mp4
"$F" -v error -y -ss 1 -t 2 -i $in -vn -c:a aac only-sound.m4a
ls | wc -l

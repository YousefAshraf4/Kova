# Engine

`build-android.sh` compiles FFmpeg into one program per processor type. Copy the result to
`androidApp/src/main/jniLibs/<abi>/libffmpeg.so`.

Each [release](https://github.com/YousefAshraf4/Kova/releases) has these sources in one file, `kova-<version>-engine-source.tar.xz`, exactly as used
for its engine, without the patch below. Or get them yourself, one folder each:

| Folder | From | Version |
|---|---|---|
| ffmpeg | github.com/FFmpeg/FFmpeg | n8.1.4 |
| x264 | github.com/mirror/x264 | 31e19f92f00c (stable branch) |
| x265 | bitbucket.org/multicoreware/x265_git | 4.2 |
| vpx | github.com/webmproject/libvpx | v1.17.0 |
| opus | github.com/xiph/opus | v1.6.1 |
| dav1d | github.com/videolan/dav1d | 1.6.0 |
| svt | gitlab.com/AOMediaCodec/SVT-AV1 | v4.3.0 |
| zimg | github.com/sekrit-twc/zimg (with submodules) | release-3.0.6 |
| vmaf | github.com/Netflix/vmaf | v3.2.1 |

Apply `patches/ffmpeg-hdr.patch` to FFmpeg first (`git apply`). It does four things that FFmpeg 8.1 doesn't:

- lets Android's own encoders take 10-bit pictures and passes the HDR10 brightness limits to them
- lets Android's decoders hand over 10-bit pictures
- ends the program right after its work on Android, because the chip's threads crash the usual clean-up
- writes HDR10+ data into H.265 and AV1 made by x265 and SVT-AV1

x265 is built twice, for 8 and 10 bits, and linked into one library.

Needs NDK r28 or newer, cmake, ninja, meson, nasm, xxd, autoconf, automake, libtool and pkg-config.
The build takes under ten minutes for one processor type on four cores.

## What each technique gained

Six clips of two seconds, three quality levels each. The numbers are the change in file size at the same score,
by VMAF and by XPSNR. Time is processor time. These are averages over few clips, so a percent or two means nothing.

| x265, against superfast | VMAF | XPSNR | Time |
|---|---|---|---|
| Blocks of 64 instead of 32 | -8% | -10% | 0.9x |
| Finer splits inside blocks (tu depth 2) | -3% | -3% | 1.0x |
| Full cost comparison of modes (rd 3) | -5% | -7% | 1.1x |
| More reference frames, more merge candidates, finer motion search | 0% | 0 to -1% | 1.0 to 1.1x |
| Adaptive quantisation 2 at 0.6 | +1% | -3% | 1.1x |
| Longer look-ahead with more B-frames | +7% | 0% | 1.5x |
| Motion compensated denoising | +2% | 0% | 1.9x |
| Light denoising first | +2% | +9% | 1.1x |
| **Kova Fast**: blocks 64, tu 2 | -11% | -12% | 1.2x |
| **Kova Balanced**: and rd 3, adaptive quantisation 0.3 | -13% | -15% | 1.5x |
| x265's own veryfast | +7% | -12% | 1.7x |
| x265's own medium | -4% | -20% | 2.2x |
| **Kova Best**, against Kova Balanced: slow, 3 B-frames, no psy-rdoq, adaptive quantisation 0.3 | -12% | -13% | 2.5x |

| x264, against veryfast | VMAF | XPSNR |
|---|---|---|
| Adaptive quantisation at 0.5 (**Kova Fast**) | -13% | +2% |
| fast | -14% | -13% |
| fast, adaptive quantisation 0.4, psy-rd 0.6 (**Kova Balanced**, and small pictures) | -30% | -17% |
| slow | -24% | -22% |
| slow with the same two changes (**Kova Best**) | -36% | -23% |

At the quality that "Same quality" needs (0.7.0), with 10 bits per colour and VMAF v1:

| x265, against Kova Fast in 8 bits | Size at the same score | Processor time |
|---|---|---|
| Kova Fast, 10 bits | -22% | 1.3x |
| Kova Balanced's older recipe, 10 bits | -24% | 1.7x |
| **medium with Kova Best's changes**, 10 bits (Balanced) | about -30% | about 1.7x |
| x265's own medium, 10 bits | -23% | 2.1x |
| **Kova Best**, 10 bits | -37% | about 5x |
| SVT-AV1 preset 6, for comparison | -48% | 1.1x |

AV1 saves the most, but iPhones before the 15 Pro and many TVs can't play it. So Kova picks it by itself only where the phone's own chip plays it.

x265 crashes on pictures with a side under 64 pixels, so those are written as H.264.

## Test with the same parts as the phone

The Android engine leaves out hundreds of encoders and muxers. A test on an ffmpeg that has everything can pass while the
phone fails: that is how videos with subtitles inside went unnoticed until 0.6.0. So test with a desktop ffmpeg that was
configured with the same `--enable-encoder` and `--enable-muxer` lists, and point `KOVA_FFMPEG` at it.
`build-android.sh` now stops when a name in those lists doesn't exist.

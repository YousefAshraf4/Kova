# What Kova builds on

Kova itself is under the [GPL, version 3](LICENSE). It contains or uses the work below. The licence texts are in [licenses](licenses).

## The video engine

The app contains one program, `libffmpeg.so`, built from these with `engine/build-android.sh`. Exact versions are in
[engine/README.md](engine/README.md), and each release comes with their full source.

| Part | Licence | Text |
|---|---|---|
| [FFmpeg](https://ffmpeg.org), changed by `engine/patches/ffmpeg-hdr.patch` | LGPL 2.1 or later with GPL parts. This build switches those on, and version 3 with them, so the whole program is under the GPL, version 3 or later | [GPL 3](LICENSE), [LGPL 2.1](licenses/LGPL-2.1-ffmpeg.txt) |
| [x264](https://www.videolan.org/developers/x264.html) | GPL 2 or later | [text](licenses/GPL-2.0-x264-x265.txt) |
| [x265](https://www.x265.org), by MulticoreWare | GPL 2 or later | [text](licenses/GPL-2.0-x264-x265.txt) |
| [SVT-AV1](https://gitlab.com/AOMediaCodec/SVT-AV1) | BSD 3-Clause Clear and BSD 2-Clause | [text](licenses/SVT-AV1.txt), [older parts](licenses/SVT-AV1-BSD2.txt), [patents](licenses/SVT-AV1-patents.txt), [fastfeat](licenses/fastfeat.txt), [safestringlib](licenses/safestringlib.txt) |
| [libvpx](https://chromium.googlesource.com/webm/libvpx) | BSD 3-Clause | [text](licenses/libvpx.txt), [patents](licenses/libvpx-patents.txt) |
| [Opus](https://opus-codec.org) | BSD 3-Clause | [text](licenses/opus.txt) |
| [dav1d](https://code.videolan.org/videolan/dav1d) | BSD 2-Clause | [text](licenses/dav1d.txt) |
| [zimg](https://github.com/sekrit-twc/zimg) | WTFPL | [text](licenses/zimg.txt) |
| [VMAF](https://github.com/Netflix/vmaf), by Netflix | BSD 2-Clause plus Patent | [text](licenses/VMAF.txt) |

## In the app

| Part | Licence | Text |
|---|---|---|
| [SSIMULACRA 2](https://github.com/cloudinary/ssimulacra2), by Jon Sneyers, Cloudinary. `Look.kt` is a Kotlin version of its method and uses its numbers | BSD 3-Clause | [text](licenses/SSIMULACRA2.txt) |
| [Kotlin](https://kotlinlang.org), kotlinx.coroutines, kotlinx.serialization, [Compose Multiplatform](https://github.com/JetBrains/compose-multiplatform), Material icons, AndroidX | Apache 2.0 | [text](licenses/Apache-2.0.txt) |
| [Archivo](https://github.com/Omnibus-Type/Archivo), the typeface | SIL Open Font License 1.1 | [text](licenses/Archivo-OFL.txt) |

## Patents

Copyright licences don't cover patents. H.264, H.265 and some HDR formats are covered by patents in some countries, and selling or
distributing a product that uses them may need a licence there.

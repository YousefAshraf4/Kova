# How Kova works

Notes for developers, with the measurements behind the choices. The numbers come from computers and a few test files. Video chips in
real phones have not been measured.

## The method

Kova doesn't invent a file format. It writes ordinary H.264, H.265, AV1 and VP9, so any player opens the result.
What is its own is how it gets there:

1. **Recipes.** x264 and x265 come with presets that bundle dozens of techniques. We measured about 50 combinations
   on six clips and kept the parts that paid for themselves. `Planner.recipe` holds the result and `engine/README.md` the numbers.
   For AV1, most variations of SVT-AV1 did worse than its own settings. Only a mild variance boost helped, and only Balanced uses it.
2. **Chip or software, decided per video.** On speed Fast, the video chip and the software recipe both compress the same
   few seconds. The scores set the chip's bitrate. When software is at least 15% smaller and the whole video would take it
   under a minute, software does the job.
3. **Checks.** Every result is opened and measured before it is saved. Anything wrong with the chip's work is redone in software.

Six lossless clips of three seconds (five filmed with phones or cameras, one animation), software only:

| Setting | 0.3.0 | 0.5.0 | Size | VMAF, higher is better |
|---|---|---|---|---|
| Balanced quality, speed Fast | 2.69 MB | 2.43 MB | 9% less | 89.3 to 88.9 |
| High quality, speed Fast | 4.61 MB | 4.21 MB | 9% less | 95.3 to 95.1 |
| Balanced quality, speed Balanced | 3.61 MB | 3.18 MB | 12% less | 93.0 to 93.4 |
| Balanced quality, speed Best | 3.67 MB | 3.15 MB | 14% less | 94.2 to 94.4 |
| Small, speed Fast | 1.10 MB | 1.06 MB | 3% less | 75.9 to 78.0 |

Best takes about twice as long as before. The other speeds take about the same. Small leaves out two clips whose frame
rate changes. Version 0.3.0 was itself 33% smaller than 0.2.0 at Balanced. Real video chips have not been measured.

`ManyVideosTest` compresses 56 awkward videos (old formats, odd sizes, variable frame rates, 4K, damaged files) with up to
ten settings each, and decodes every result from start to end.

## Balanced

The default for videos. The aim: a clearly smaller file than an ordinary compressor makes from the same video, and no blocky pictures.
The ordinary compressor here is x264 at half the width and height, preset medium, crf 28.

- 1080p becomes 720p, 4K becomes 1080p, 720p becomes 540p. Smaller videos keep their size.
- **AV1 where the phone's chip plays it** (`Hardware.playsAv1`), 10 bits, with a mild variance boost for dim areas.
  Older phones can't open AV1, so on other devices, for MOV and for the Small preset, x264 and x265 are used.
- **No blocky pictures.** 0.9.0 had single blocky pictures in fast movement and after cuts, which its average scores hid. Now groups of pictures are short
  (`hierarchical-levels=3`), and `scdet` marks each cut so that a fresh picture starts there (`-force_key_frames scd_metadata`).
  Measure the worst pictures as well as the mean, from close up (the 3d0h model).
- **The yardstick** (`Planner.QuickTrial.yardstick`). A few seconds of the video are first compressed with those ordinary settings. The same seconds with Kova's settings have to take 84% of that or less (`BELOW_YARD`). If not, the strength is raised
  by as much as that takes, within limits (`fit`). Small is held against a third of the size at crf 30, Same quality against full size at crf 25.
- **Pace.** SVT-AV1 preset 8. Preset 6 when even that is done in half a minute, 9 when 8 would take over 30 seconds and over 80% of the video's length.
- **The video chip reads the original** when it is no slower and the yardstick comes out as the same file, byte for byte. Afterwards the pictures are
  counted, and if any got lost, software does it all again.
- **The chip hardly ever writes.** Chips keep a steady rate, so hard scenes turn blocky. It needs a trial that asked for it, which only happens when software would
  take over 90 seconds and three times the video's length (15 minutes and five times in Same quality).

Whole files on four computer cores. VMAF v1 from close up (three screen heights), the mean and the worst picture. The first is 98 MB of 1080p phone footage (44 seconds), the others last 4 to 8 seconds:

| | Ordinary x264 | Kova | Size | Mean | Worst picture |
|---|---|---|---|---|---|
| Phone mix, 1080p | 4992 KB | 4271 KB | 14% less | 78.4 to 83.1 | 61.4 to 69.3 |
| Mix with cuts | 863 KB | 745 KB | 14% less | 78.2 to 86.4 | 64.6 to 75.6 |
| Street, fine detail | 400 KB | 340 KB | 15% less | 81.3 to 83.3 | 73.1 to 72.1 |
| Animation | 465 KB | 381 KB | 18% less | 80.4 to 84.4 | 76.2 to 77.4 |
| Pixel, noisy | 265 KB | 208 KB | 21% less | 73.5 to 89.2 | 64.0 to 83.1 |
| Samsung, 720p portrait | 169 KB | 144 KB | 15% less | 72.4 to 88.2 | 66.5 to 82.6 |
| Indoor, 720p | 179 KB | 147 KB | 18% less | 73.7 to 83.9 | 71.2 to 77.7 |
| Portrait, 604p | 90 KB | 85 KB | 5% less | 74.1 to 87.2 | 63.8 to 79.0 |

The mix took 29 seconds, 5 of them for the trial, against 14. `ManyVideosTest` ran just before the last change to `fit`. Same quality against x264 medium at full size and crf 25: 3 to 15% smaller on the videos measured, with the mean and the
worst picture both higher. Real phones have not been measured.

## Same quality

The default for photos, a choice for videos: as small as possible while nobody can see a difference. "Same" means what people
see, not that every bit is equal. A result that keeps every bit would be larger than the original, not smaller.

A fixed strength can't do this, because each video and photo needs a different one. So Kova measures.

**Videos** (`Planner.Trial`, `Compressor.sameLook`). Up to five short pieces are compressed and rated against the original
with [VMAF v1](https://github.com/Netflix/vmaf) by Netflix, which is built into the engine. It judges detail, colour and
visible steps in smooth areas, as seen from three screen heights away (two and a half for 4K). Kova raises or lowers the strength until the loss is at most 2 of 100 points on average,
4 for the weakest piece and 6 for the weakest pictures. Flaws that the original already has are taken off first. Then the
whole video is compressed with that strength and no cap on the bitrate. If the pieces come out no smaller than the
original, Kova stops there and keeps the original.

- Size, frame rate and sound stay as they are. The sound is copied, not compressed again.
- Colours are stored with 10 bits when the phone's chip can play that. At the same score this alone saves about 20%.
- The video chip only writes when software would take over 15 minutes and five times the video's length. The chip's bitrate is
  found the same way, and it is only used when it can hold the look and still saves 15%.

**Photos** (`Look`, `Mosaic`, `PhotoCompressor.study`). Pieces from all over the photo are compressed and compared with
[SSIMULACRA 2](https://github.com/cloudinary/ssimulacra2). The target is an average of 90, which its authors describe as visually lossless:
an average person can't tell the two apart in a flicker test at full size. No piece may fall under 87. `Look` is written anew in
Kotlin after the published method (BSD licence, copyright Jon Sneyers, Cloudinary) and agrees with the Rust version to within 0.3 points.
The rounding steps for this mode were tuned with the same score, which took another 17% off.

`SameLab` and `SamePhotoLab` (in the tests) compress files this way and print the scores of the whole result.

## Photos

| Original | What Kova does |
|---|---|
| JPEG | Rounds the stored picture data again, more coarsely, without ever turning it into pixels. So nothing blurs or shifts, and one save's worth of loss is all there is. For every block it searches the cheapest way to write it (`JpegWriter`). |
| HEIC | Compresses each tile again with x265 and puts it back in the same file. Depth, HDR layer and camera notes stay. |
| PNG, WebP, BMP | Becomes a JPEG when that is smaller and nothing is see-through. Otherwise a PNG is packed tighter without loss. |
| GIF, RAW, TIFF, AVIF, moving pictures | Refused with a message |

On seven test pictures, the new JPEGs are 7% smaller than standard progressive JPEGs at the same VMAF score, 11% at the
same MS-SSIM and 6% at the same XPSNR. HEIC results are another 25 to 40% smaller than Kova's JPEGs at the same scores,
so a HEIC stays a HEIC unless the format is set to JPEG. Every result is decoded once more before it is saved, and a
result that saves less than 2% is thrown away and the original kept. A 200 megapixel photo fits in 512 MB of memory.

`ManyPhotosTest` runs every photo in a folder through six settings and checks that the original file did not change.

## What the camera wrote

Place, date, camera, lens, maker notes, XMP and colour profile are copied byte for byte. Only fields that describe the
file itself change: size, compression, and the pixel size when it was made smaller. For MP4 and MOV, `Mp4Notes` copies the
original blocks into the new file, because ffmpeg knows only some of them. Checked with ExifTool on 40 camera JPEGs, real
iPhone, Samsung and Xiaomi HEICs, and videos carrying iPhone, Samsung and GoPro style notes. For MKV and WebM, ffmpeg
carries over what it knows.

Android takes the place out of everything a picker hands over, and replaces the name with a number. With the user's
permission Kova opens the same file through the gallery instead (`Originals.kt`). Without it, compressing still works,
and the result says that the place is missing.

The original is only ever read. It is deleted only through "Delete original", which asks first, and then Android asks again.

## HDR

| Video | Software | Video chip that takes 10 bits |
|---|---|---|
| HLG, HDR10 | Kept | Kept |
| HDR10+ | Kept | Kept as HDR10 |
| Dolby Vision 8.1, 8.4 | Kept in MP4, plain HDR in MKV and MOV | Kept as HDR10 or HLG |
| Dolby Vision 7 | Kept as HDR10 (not tested) | Kept as HDR10 |
| Dolby Vision 5 | Refused with a message | Refused |

H.264 and VP9 can't hold HDR here, so those convert it.

## Pause and background

`Gate` pauses the queue. It is part of the coroutine's context, so previews still work meanwhile. ffmpeg is frozen with SIGSTOP and goes on
with SIGCONT, so no work is lost. Breaks don't count for the stall watchdog, the time left or "Done in". Windows has no such signal: there, a pause starts after the current step.

`QueueService` keeps Android awake while the queue runs, and lets it sleep during a pause. Android 15 and later stop background work after six hours; Kova
then pauses and says so. Some phone makers stop apps earlier, so Kova offers to ask for an exemption from battery saving.

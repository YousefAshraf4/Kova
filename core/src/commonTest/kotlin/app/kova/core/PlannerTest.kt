package app.kova.core

import kotlin.test.*

class PlannerTest {
    @Test fun matchFollowsTrimAndSpeed() {
        val m = Match(listOf(0.0..4.0, 10.0..20.0), 2.0)
        assertEquals(2.0, m.sourceAt(1.0)); assertEquals(12.0, m.sourceAt(3.0)); assertEquals(20.0, m.sourceAt(99.0)); assertEquals(0.0, m.sourceAt(-1.0))
    }

    private val info = MediaInfo(60.0, 120_000_000, 1920, 1080, true, 30.0, "h264", 15800, 0, null,
        listOf(AudioStream("aac", 192, 2, null)), emptyList())
    private val planner = Planner()
    private fun Plan.last() = passes.last().args
    private fun Plan.value(flag: String) = last().let { it[it.indexOf(flag) + 1] }

    @Test fun targetSizeBudgetsForTheOutputLength() {
        val base = Settings(mode = SizeMode.TARGET_SIZE, targetMb = 10.0, effort = Effort.BALANCED)
        val normal = planner.plan(info, base)
        assertTrue(normal.estimatedBytes in 9_000_000..10_000_000, "${normal.estimatedBytes}")
        assertEquals(2, normal.passes.size)
        // Twice as fast is half as long, so each second gets about twice the bits.
        val fast = planner.plan(info, base.copy(playbackSpeed = 2.0))
        assertTrue(fast.videoKbps > normal.videoKbps * 1.9)
        val trimmed = planner.plan(info, base, Edit(start = 10.0, end = 25.0))
        assertTrue(trimmed.videoKbps > normal.videoKbps * 3.5)
    }

    @Test fun tightTargetsLowerTheResolutionInsteadOfTurningToBlocks() {
        val p = planner.plan(info, Settings(mode = SizeMode.TARGET_SIZE, targetMb = 4.0))
        assertTrue(p.height < 720, "${p.width}x${p.height}")
        assertFailsWith<CompressionException> { planner.plan(info.copy(durationSec = 7200.0), Settings(mode = SizeMode.TARGET_SIZE, targetMb = 5.0)) }
    }

    @Test fun neverSpendsMoreThanTheSource() {
        val small = info.copy(videoKbps = 900)
        for (c in VideoCodec.entries) {
            val p = planner.plan(small, Settings(autoCodec = false, codec = c, quality = 100))
            assertTrue(p.videoKbps < 900, "$c ${p.videoKbps}")
        }
        val fit = planner.plan(small, Settings(mode = SizeMode.TARGET_SIZE, targetMb = 100.0))
        assertTrue(fit.videoKbps < 900)
    }

    @Test fun neverEnlarges() {
        val p = planner.plan(info, Settings(shortSide = 2160, maxFps = 60))
        assertEquals(1920 to 1080, p.width to p.height)
        assertEquals(30.0, p.fps)
        assertFalse("scale=" in p.value("-vf"))
    }

    @Test fun portraitUsesTheShortSide() {
        val p = planner.plan(info.copy(width = 1080, height = 1920), Settings(shortSide = 720))
        assertEquals(720 to 1280, p.width to p.height)
    }

    @Test fun sizesAreAlwaysEven() {
        for (side in 121..400 step 7) {
            val p = planner.plan(info.copy(width = 1919, height = 1079), Settings(shortSide = side), Edit(crop = Crop(.13f, .07f, .77f, .91f)))
            assertTrue(p.width % 2 == 0 && p.height % 2 == 0)
        }
    }

    @Test fun removingTheMiddleJoinsTwoRanges() {
        val p = planner.plan(info, Settings(), Edit(start = 10.0, end = 20.0, removeSelection = true))
        assertEquals(50.0, p.outputSeconds)
        assertEquals(2, p.last().count { it == Tokens.INPUT })
        // Removing from the very start leaves one range.
        assertEquals(1, planner.plan(info, Settings(), Edit(start = 0.0, end = 20.0, removeSelection = true)).last().count { it == Tokens.INPUT })
        assertFailsWith<CompressionException> { planner.plan(info, Settings(), Edit(start = 0.0, end = 60.0, removeSelection = true)) }
    }

    @Test fun soundFollowsTheSpeed() {
        for (speed in listOf(0.25, 0.4, 0.5, 1.5, 2.0, 3.0, 4.0)) {
            val steps = Regex("atempo=([\\d.]+)").findAll(planner.plan(info, Settings(playbackSpeed = speed)).value("-af")!!).map { it.groupValues[1].toDouble() }.toList()
            assertTrue(steps.all { it in 0.5..2.0 }, "$speed: $steps")
            assertEquals(speed, steps.reduce(Double::times), 0.00001)
        }
        assertFalse(planner.plan(info, Settings()).last().any { "atempo" in it })
    }

    @Test fun hardwareIsUsedOnlyWhereItWorks() {
        val hw = Planner(Hardware(mapOf(VideoCodec.H264 to ChipEncoder("h264_mediacodec", 1920, 3000), VideoCodec.AV1 to ChipEncoder("av1_mediacodec", 512))))
        val chosen = Planner.Finding(useChip = true); val old = Settings(autoCodec = false, codec = VideoCodec.H264)
        fun codec(s: Settings, i: MediaInfo = info) = hw.plan(i, s, finding = chosen).value("-c:v")
        assertEquals("h264_mediacodec", codec(old))
        assertEquals("libsvtav1", codec(old.copy(codec = VideoCodec.AV1)))
        assertEquals("3000k", hw.plan(info, old.copy(quality = 100), finding = chosen).value("-b:v"))
        assertEquals("libx264", hw.plan(info, old, allowHardware = false, finding = chosen).value("-c:v"))
        assertEquals("libx264", codec(old.copy(effort = Effort.SMALLEST)))
        assertEquals("libx265", codec(old.copy(codec = VideoCodec.H265)))
        assertEquals("libx264", codec(old, info.copy(width = 3840, height = 2160)))
        assertEquals("libx264", codec(old.copy(splitSeconds = 10)))
        assertEquals("libx264", codec(old.copy(container = Container.MKV)))
        // Nothing goes to the chip without a trial that asked for it.
        assertEquals("libx264", hw.plan(info, old).value("-c:v")); assertEquals("libx264", hw.plan(info, old.copy(mode = SizeMode.TARGET_SIZE)).value("-c:v"))
    }

    @Test fun chipsThatIgnoreTheBitrateAreSkippedForSmallPictures() {
        val chip = Planner(Hardware(mapOf(VideoCodec.H264 to ChipEncoder("h264_mediacodec"))))
        // Software is slow here, so only the refusal can decide against the chip.
        fun find(s: Settings, soft: Double, hard: Double, overshoot: Double): Pair<Planner.Trial, Planner.Finding?> {
            val trial = chip.trial(info, s, Edit())!!
            return trial to chip.conclude(trial, log(soft, hard), (trial.chipKbps * overshoot * 125 * trial.seconds).toLong(), 200.0)
        }
        val small = Settings(quality = 30, shortSide = 480, maxFps = 30, playsEverywhere = true); val large = Settings(autoCodec = false, codec = VideoCodec.H264)
        find(small, 32.0, 36.5, 2.4).let { (_, f) -> assertFalse(f!!.useChip) }
        find(small, 32.0, 36.5, 1.0).let { (trial, f) -> assertTrue(f!!.useChip); assertTrue(f.chipKbps!! < trial.chipKbps / 2) }
        find(large, 32.0, 36.5, 2.4).let { (_, f) -> assertTrue(f!!.useChip) }
        find(small, 35.0, 32.0, 1.0).let { (trial, f) -> assertEquals(trial.chipKbps * 2.0, f!!.chipKbps!!.toDouble(), 1.0) }
        assertNull(chip.conclude(chip.trial(info, small, Edit())!!, "nothing useful", 1, 1.0))
        assertNull(chip.trial(info, small.copy(effort = Effort.BALANCED), Edit()))
        assertNull(planner.trial(info, small, Edit()))
    }

    private fun log(soft: Double, hard: Double) = "[xpsnr@software @ 0x1] XPSNR  y: $soft  u: 1\n[xpsnr@chip @ 0x2] XPSNR  y: $hard  u: 1"

    @Test fun softwareGivesWayOnlyWhenItTakesFarTooLong() {
        val chip = Planner(Hardware(mapOf(VideoCodec.H265 to ChipEncoder("hevc_mediacodec"))))
        fun useChip(softSeconds: Double): Boolean {
            val trial = chip.trial(info, Settings(), Edit())!!
            return chip.conclude(trial, log(35.0, 35.0), (trial.chipKbps * 125 * trial.seconds).toLong(), softSeconds)!!.useChip
        }
        // The video is ten times as long as the trial.
        assertFalse(useChip(3.0)); assertFalse(useChip(29.0)); assertTrue(useChip(31.0))
    }

    @Test fun largePicturesGetAShorterTrial() {
        val chip = Planner(Hardware(mapOf(VideoCodec.H265 to ChipEncoder("hevc_mediacodec"))))
        assertEquals(6.0, chip.trial(info, Settings(), Edit())!!.seconds, 1e-6)
        assertEquals(2.0, chip.trial(info.copy(width = 3840, height = 2160), Settings(), Edit())!!.seconds, 1e-6)
    }

    @Test fun verySmallPicturesAvoidH265() {
        fun codec(w: Int, h: Int) = planner.plan(info.copy(width = w, height = h), Settings(autoCodec = false, codec = VideoCodec.H265)).value("-c:v")
        assertEquals("libx264", codec(34, 18)); assertEquals("libx264", codec(640, 62)); assertEquals("libx265", codec(64, 64))
        assertEquals("libx264", planner.plan(info, Settings(), Edit(crop = Crop(0f, 0f, 1f, .05f))).value("-c:v"))
    }

    @Test fun aSinglePictureIsAVideoToo() {
        assertEquals(0.04, planner.plan(info.copy(durationSec = 0.04), Settings()).outputSeconds)
        assertFailsWith<CompressionException> { planner.plan(info, Settings(cutStart = 40.0, cutEnd = 30.0)) }
    }

    @Test fun codecIsChosenForTheJob() {
        val hdr = info.copy(hdrTransfer = "smpte2084", hdr10Plus = true, videoCodec = "hevc")
        assertEquals(VideoCodec.H265, planner.plan(info, Settings()).codec)
        assertEquals(VideoCodec.H264, planner.plan(info, Preset.SMALL.applyTo(Settings())).codec)
        assertNull(planner.plan(hdr, Preset.SMALL.applyTo(Settings())).hdr)
        assertNull(planner.plan(hdr, Settings(keepHdr = false)).hdr)
        assertEquals("HDR10+", planner.plan(hdr, Settings()).hdr)
        fun chips(tenBit: Boolean) = Planner(Hardware(mapOf(VideoCodec.H264 to ChipEncoder("h264_mediacodec"), VideoCodec.H265 to ChipEncoder("hevc_mediacodec", tenBit = tenBit))))
        chips(true).plan(hdr, Settings(), finding = Planner.Finding(useChip = true)).let { assertEquals("HDR10", it.hdr); assertEquals("hevc_mediacodec", it.value("-c:v")); assertTrue("p010le" in it.value("-vf")) }
        chips(false).plan(hdr, Settings(), finding = Planner.Finding(useChip = true)).let { assertEquals("HDR10+", it.hdr); assertEquals("libx265", it.value("-c:v")) }
        assertEquals("hevc_mediacodec", chips(false).plan(info, Settings(), finding = Planner.Finding(useChip = true)).value("-c:v"))
        // WebM decides the codec, not the other way round.
        assertEquals(VideoCodec.AV1, planner.plan(info, Settings(container = Container.WEBM)).codec)
    }

    @Test fun incompatibleContainerFallsBackToMp4() {
        assertEquals(Container.MP4, planner.plan(info, Settings(autoCodec = false, codec = VideoCodec.H264, container = Container.WEBM)).container)
    }

    @Test fun presetsAreRecognisedAfterOtherChanges() {
        for (p in Preset.entries - Preset.CUSTOM) assertEquals(p, Preset.of(p.applyTo(Settings(autoCodec = false, codec = VideoCodec.H265, rotation = 90))))
        assertEquals(Preset.CUSTOM, Preset.of(Preset.SMALL.applyTo(Settings()).copy(maxFps = 24)))
    }

    @Test fun balancedLowersTheResolutionByItself() {
        val s = Preset.BALANCED.applyTo(Settings())
        fun size(w: Int, h: Int, extra: Settings = s) = planner.plan(info.copy(width = w, height = h), extra).let { it.width to it.height }
        assertEquals(1280 to 720, size(1920, 1080)); assertEquals(720 to 1280, size(1080, 1920)); assertEquals(1920 to 1080, size(3840, 2160))
        assertEquals(1280 to 720, size(2560, 1440)); assertEquals(960 to 540, size(1280, 720)); assertEquals(854 to 480, size(854, 480)); assertEquals(640 to 360, size(640, 360))
        assertEquals(1920 to 1080, size(1920, 1080, s.copy(shortSide = 1080)))
    }

    @Test fun balancedUsesWhatItsTrialFound() {
        val s = Preset.BALANCED.applyTo(Settings())
        val chip = Planner(Hardware(mapOf(VideoCodec.H265 to ChipEncoder("hevc_mediacodec"), VideoCodec.H264 to ChipEncoder("h264_mediacodec")), decoders = mapOf("h264" to "h264_mediacodec")))
        assertEquals("libx264", chip.plan(info, s).value("-c:v"))
        val t = chip.quickTrial(info, s, Edit())!!
        assertEquals(listOf(VideoCodec.H264, VideoCodec.H265), t.codecs); assertEquals(VideoCodec.H265, t.chip); assertEquals("h264_mediacodec", t.reader)
        assertEquals(4.2, t.seconds, 1e-6)
        assertFalse(t.slow(1.0)); assertTrue(t.slow(5.0))
        assertTrue(t.better(1000, 1.0, 800, 1.5)); assertFalse(t.better(1000, 1.0, 900, 1.0)); assertFalse(t.better(1000, 1.0, 800, 5.0)); assertFalse(t.better(1000, 1.0, 0, 1.0))
        val soft = t.software(VideoCodec.H265, 375_000, true, 31.0, Planner.Pace.USUAL)
        assertEquals(571, soft.kbps)
        chip.plan(info, s, finding = soft, decoder = soft.reader).let { p -> assertEquals("h264_mediacodec", p.value("-c:v")); assertTrue("libx265" in p.last()); assertTrue(p.usesDecoder) }
        assertFalse(t.conclude(soft, 700_000, 1200, 1_260_000, log(35.0, 35.0)).useChip)
        t.conclude(soft, 700_000, 1200, 630_000, log(35.0, 35.0)).let { f -> assertTrue(f.useChip); assertEquals("hevc_mediacodec", chip.plan(info, s, finding = f).value("-c:v")) }
        // Leaving pictures out on purpose would hide it when the chip loses some.
        assertNull(chip.quickTrial(info, s.copy(maxFps = 15), Edit())!!.reader); assertNull(chip.quickTrial(info, s, Edit(start = 5.0))!!.reader)
        assertNull(chip.quickTrial(info.copy(hdrTransfer = "smpte2084"), s, Edit())!!.reader)
        assertEquals(listOf(VideoCodec.H265), chip.quickTrial(info.copy(hdrTransfer = "arib-std-b67"), s, Edit())!!.codecs)
        assertNull(chip.quickTrial(info, Settings(), Edit()))
    }

    @Test fun balancedStaysBelowAnOrdinaryCompressor() {
        val new = Planner(Hardware(playsAv1 = true)); val s = Preset.BALANCED.applyTo(Settings())
        assertEquals("libsvtav1", new.plan(info, s).value("-c:v")); assertEquals("libx264", planner.plan(info, s).value("-c:v"))
        assertEquals("libsvtav1", new.plan(info, Preset.SAME.applyTo(s)).value("-c:v"))
        assertEquals("libx264", new.plan(info, s.copy(container = Container.MOV)).value("-c:v"))
        val t = new.quickTrial(info, s, Edit())!!
        assertEquals(listOf(VideoCodec.AV1, VideoCodec.H264, VideoCodec.H265), t.codecs); assertTrue(t.yardstick().joinToString(" ").contains("scale=960:540"))
        assertEquals(47.0 to 500L, t.fit(VideoCodec.AV1, Planner.Pace.USUAL, 500, 1000))
        t.fit(VideoCodec.AV1, Planner.Pace.USUAL, 1000, 1000).let { (crf, size) -> assertEquals(52.0, crf); assertTrue(size <= 840) }
        assertEquals(59.0, t.fit(VideoCodec.AV1, Planner.Pace.USUAL, 9000, 1000).first)
        assertEquals("56", new.plan(info, s, finding = Planner.Finding(crf = 56.0, codec = VideoCodec.AV1)).value("-crf"))
        assertEquals("9", new.plan(info, s, finding = Planner.Finding(pace = Planner.Pace.SWIFT, codec = VideoCodec.AV1)).value("-preset"))
        val small = new.quickTrial(info, Preset.SMALL.applyTo(s), Edit())!!
        assertEquals(listOf(VideoCodec.H264), small.codecs); assertTrue(small.yardstick().joinToString(" ").contains("scale=640:360"))
        assertTrue(new.quickTrial(info, s.copy(shortSide = 1080), Edit())!!.yardstick().none { "scale=960" in it })
    }

    @Test fun numbersNeverUseExponents() {
        assertEquals("0.00001", Planner.num(0.00001))
        assertEquals("29.97003", Planner.num(29.97003))
        assertEquals("12", Planner.num(12.0))
        assertEquals("-0.5", Planner.num(-0.5))
    }

    @Test fun clocks() {
        assertEquals(3723.5, parseClock("1:02:03.5")); assertNull(parseClock("a")); assertNull(parseClock("1:2:3:4"))
        assertEquals("1:02:03", clock(3723.0)); assertEquals("0:05", clock(5.0))
    }

    @Test fun probeReadsPhoneVideo() {
        val log = """
Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'fd:':
  Duration: 00:01:02.50, start: 0.000000, bitrate: 20153 kb/s
  Stream #0:0[0x1](eng): Video: hevc (Main 10) (hvc1 / 0x31637668), yuv420p10le(tv, bt2020nc/bt2020/arib-std-b67), 3840x2160, 19800 kb/s, 59.94 fps, 60 tbr, 90k tbn (default)
      Side data:
        displaymatrix: rotation of -90.00 degrees
  Stream #0:1[0x2](eng): Audio: aac (LC) (mp4a / 0x6134706D), 48000 Hz, stereo, fltp, 256 kb/s (default)
  Stream #0:2[0x3](eng): Data: none (mett / 0x7474656D)
At least one output file must be specified"""
        val i = Probe.parse(log, 157_000_000)
        assertEquals(2160 to 3840, i.width to i.height)
        assertEquals(62.5, i.durationSec); assertEquals(59.94, i.fps); assertEquals("hevc", i.videoCodec)
        assertEquals("arib-std-b67", i.hdrTransfer); assertEquals(19800, i.videoKbps)
        assertEquals(listOf(AudioStream("aac", 256, 2, "eng")), i.audio)
    }

    @Test fun probeSkipsCoverArtAndRejectsAudio() {
        val cover = "  Stream #0:0: Video: mjpeg (Baseline), yuvj420p, 600x600, 90k tbr (attached pic)\n"
        assertFailsWith<CompressionException> { Probe.parse(cover, 1) }
        val i = Probe.parse(cover + "  Stream #0:1: Video: h264 (High), yuv420p, 720x576 [SAR 16:15 DAR 4:3], 25 fps", 1)
        assertEquals(1, i.videoIndex); assertEquals(768 to 576, i.width to i.height); assertFalse(i.squarePixels)
    }

    @Test fun sameLookKeepsEverythingButTheSize() {
        val s = Preset.SAME.applyTo(Settings())
        val p = planner.plan(info, s, finding = Planner.Finding(crf = 21.5, kbps = 3000))
        assertEquals("21.5", p.value("-crf")); assertEquals("copy", p.value("-c:a")); assertEquals(info.width to info.height, p.width to p.height)
        assertTrue("vbv" !in p.value("-x265-params")); assertTrue("yuv420p10le" in p.value("-vf"))
        // A device that can't show 10 bits gets 8, unless the original has more itself.
        val old = Planner(Hardware(playsDeep = false))
        assertTrue(old.plan(info, s).value("-vf").endsWith("format=yuv420p")); assertTrue("yuv420p10le" in old.plan(info.copy(deep = true), s).value("-vf"))
        assertEquals("aac", planner.plan(info, s, copySound = false).value("-c:a"))
        assertEquals("aac", planner.plan(info, s, Edit(start = 1.0)).value("-c:a"))
    }

    @Test fun sameLookIsMeasuredEvenWithoutAChip() {
        val t = planner.trial(info, Preset.SAME.applyTo(Settings()), Edit())!!
        assertFalse(t.chipPossible); assertEquals(6.0, t.seconds, 1e-6)
        val rows = (0 until 40).joinToString("\n") { "${it * 3},1.0,${if (it < 8) 90 else 99}," }
        val r = t.rating("Frame,cambi,vmaf_v1.0.16_3d0h,\n$rows")!!
        assertEquals(97.2, r.mean, 1e-6); assertEquals(93.0, r.piece, 1e-6); assertEquals(90.0, r.low, 1e-6)
        assertNull(t.rating("")); assertNull(t.rating("Frame,psnr\n1,2"))
        val perfect = Planner.Rating(100.0, 100.0, 100.0)
        assertTrue(r.excess(perfect) > 0); assertTrue(Planner.Rating(98.5, 97.5, 96.0).excess(perfect) < 0)
        assertTrue(Planner.Rating(98.5, 95.0, 96.0).excess(perfect) > 0, "one bad piece is enough")
    }
}

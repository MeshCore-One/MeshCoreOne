package one.meshcore.meshseq

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import uniffi.mc1_ffi.FfiCancelToken
import uniffi.mc1_ffi.encodeBase91
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshSeqSynthParityTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `pickup and swing passes start at zero and do not drift across loops`() {
        val aligned = MeshSeqCodec.TEXT_PREFIX + encodeBase91(
            byteArrayOf(0x44, 0x50, 0x15, 60, 0, 1, 0x0B, 0x01, 0x01, 0x00, 5, 1, 2, 8, 1, 50),
        )
        val shortened = MeshSeqCodec.TEXT_PREFIX + encodeBase91(
            byteArrayOf(0x44, 0x50, 0x1D, 5, 60, 0, 1, 0x0A, 0x01, 0x01, 5, 1, 2, 8, 1, 50),
        )
        assertPassAndLoop(aligned, expectStraightSpan = true)
        assertPassAndLoop(shortened, expectStraightSpan = false)
    }

    @Test
    fun `rendered songs match the frozen WebKit reference`() {
        val fixture = loadSynthReference()
        assertTrue(fixture.songs.isNotEmpty())
        val misses = songMisses(fixture)
        val worst = misses.sortedByDescending { it.excess }.take(ParityLimits.REPORTED_MISSES)
        val summary = worst.joinToString("\n") { it.message }
        assertTrue(misses.isEmpty(), "${misses.size} mismatches\n$summary")
    }

    @Test
    fun `ringtone demo renders finite non-silent audio within clipping ceiling`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val plan = assertNotNull(MeshSeqSynth.prepare(ringtone))
        var stream: MeshSeqSynth.Stream? = null
        try {
            assertTrue(plan.isPlayable)
            assertTrue(plan.passDurationSeconds > 0.0)

            val active = plan.createStream(looping = false)
            stream = active
            var chunkCount = 0
            var maxAbs = 0f
            var sumSquares = 0.0
            var allFinite = true

            while (chunkCount <= 20) {
                val chunk = active.renderChunk(frameCount = 44100, looping = false) ?: break
                chunkCount += 1
                for (sample in chunk) {
                    if (!sample.isFinite()) allFinite = false
                    maxAbs = maxOf(maxAbs, abs(sample))
                    sumSquares += sample.toDouble() * sample.toDouble()
                }
            }

            assertTrue(allFinite)
            assertTrue(chunkCount > 0)
            assertTrue(sumSquares > 0.01)
            assertTrue(maxAbs <= 0.9201f)
            assertTrue(active.isFinished)
        } finally {
            stream?.close()
            plan.close()
        }
    }

    @Test
    fun `chunked streaming matches single pass across chunk and loop boundaries`() {
        val echoDrops = MeshSeqCodec.TEXT_PREFIX + encodeBase91(byteArrayOf(0x44, 0x50, 0x01, 48, 102, 1, 0x6D))
        val plan = assertNotNull(MeshSeqSynth.prepare(echoDrops))
        try {
            val oneShot = plan.createStream(looping = true)
            val continuous = try {
                oneShot.renderChunk(frameCount = 88200, looping = true) ?: FloatArray(0)
            } finally {
                oneShot.close()
            }

            val chunked = plan.createStream(looping = true)
            val combined = try {
                val partA = chunked.renderChunk(frameCount = 44100, looping = true) ?: FloatArray(0)
                val partB = chunked.renderChunk(frameCount = 44100, looping = true) ?: FloatArray(0)
                partA + partB
            } finally {
                chunked.close()
            }

            assertEquals(88200, continuous.size)
            assertEquals(continuous.size, combined.size)
            var maxDiff = 0f
            for (i in continuous.indices) {
                maxDiff = maxOf(maxDiff, abs(continuous[i] - combined[i]))
            }
            assertTrue(maxDiff < 1e-6f)
        } finally {
            plan.close()
        }
    }

    @Test
    fun `looping stream honors maxOutputSeconds and startTimeSeconds`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val plan = assertNotNull(MeshSeqSynth.prepare(ringtone))
        try {
            val sampleRate = 16000.0
            val maxSeconds = 1.5
            val expectedFrames = (maxSeconds * sampleRate).roundToInt()
            val stream = plan.createStream(
                sampleRate = sampleRate,
                looping = true,
                startTimeSeconds = 0.5,
                maxOutputSeconds = maxSeconds,
            )
            try {
                val reusable = FloatArray(8000)
                var renderedFrames = 0
                while (true) {
                    val bytes = stream.renderChunkF32Le(frameCount = 8000, looping = true) ?: break
                    assertEquals(0, bytes.size % Float.SIZE_BYTES)
                    val unpacked = MeshSeqSynth.unpackSamplesF32Le(bytes, reusable)
                    assertEquals(bytes.size / Float.SIZE_BYTES, unpacked)
                    for (i in 0 until unpacked) {
                        val sample = reusable[i]
                        assertTrue(sample.isFinite() && abs(sample) <= 0.9201f)
                    }
                    renderedFrames += unpacked
                }
                assertEquals(expectedFrames, renderedFrames)
                assertTrue(stream.isFinished)
                assertNull(stream.renderChunk(frameCount = 1024, looping = true))
            } finally {
                stream.close()
            }
        } finally {
            plan.close()
        }
    }

    @Test
    fun `cancelled token aborts prepare cleanly`() {
        val cancel = FfiCancelToken()
        try {
            cancel.cancel()
            assertNull(MeshSeqSynth.prepare("sq1:#fKAyc7W0pXd1Em&+\"uJPY\"", cancel = cancel))
        } finally {
            cancel.close()
        }
    }

    @Test
    fun `zero-duration or invalid sequence returns null without NaN or hang`() {
        val zeroDuration = MeshSeqCodec.TEXT_PREFIX + encodeBase91(byteArrayOf(0x44, 0x50, 0x80.toByte()))
        assertNull(MeshSeqSynth.prepare(zeroDuration))
        assertNull(MeshSeqSynth.prepare("sq1:invalid!"))

        val plan = assertNotNull(MeshSeqSynth.prepare("sq1:#fKAyc7W0pXd1Em&+\"uJPY\""))
        try {
            val capped = plan.createStream(maxOutputSeconds = 0.0)
            try {
                assertTrue(capped.isFinished)
                assertNull(capped.renderChunk(frameCount = 44100, looping = false))
            } finally {
                capped.close()
            }
        } finally {
            plan.close()
        }
    }

    @Test
    fun `extension 10 fast arp renders finite non-silent audio`() {
        val fastArpText = "sq1:*t#BM5X/?*YhdzTc*TsaYJu_itcEuC?B=O,+<VPB\u007Bt!#)@^K#FVBDH9FvD"
        val plan = assertNotNull(MeshSeqSynth.prepare(fastArpText))
        try {
            assertTrue(plan.isPlayable)
            val stream = plan.createStream(looping = false)
            try {
                val chunk = stream.renderChunk(frameCount = 22050, looping = false) ?: FloatArray(0)
                assertEquals(22050, chunk.size)
                assertTrue(chunk.any { abs(it) > 1e-4f })
                assertTrue(chunk.all { it.isFinite() && abs(it) <= 0.9201f })
            } finally {
                stream.close()
            }
        } finally {
            plan.close()
        }
    }

    private fun assertPassAndLoop(text: String, expectStraightSpan: Boolean) {
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(text)).summary
        val plan = assertNotNull(MeshSeqSynth.prepare(text))
        try {
            if (expectStraightSpan) {
                assertTrue(abs(plan.passDurationSeconds - summary.durationSeconds) < ParityLimits.PASS_EQUALITY_SECONDS)
            } else {
                assertTrue(
                    abs(plan.passDurationSeconds - summary.durationSeconds) > ParityLimits.PASS_SEPARATION_SECONDS,
                )
            }

            val sampleRate = MeshSeqSynth.DEFAULT_SAMPLE_RATE.toDouble()
            val rendered = renderReference(
                plan = plan,
                sampleRate = sampleRate,
                seconds = plan.passDurationSeconds * ParityLimits.LOOP_PASS_COUNT,
                loop = true,
            )
            val onset = onsetSeconds(rendered, sampleRate, ParityLimits.LOOP_ONSET_AMPLITUDE.toDouble())
            val firstPeak = peakTime(
                samples = rendered,
                sampleRate = sampleRate,
                start = 0.0,
                duration = ParityLimits.LOOP_PEAK_WINDOW_SECONDS,
            )
            val secondPeak = peakTime(
                rendered,
                sampleRate,
                start = plan.passDurationSeconds,
                duration = ParityLimits.LOOP_PEAK_WINDOW_SECONDS,
            )
            assertTrue((onset ?: 1.0) < ParityLimits.LOOP_FIRST_ONSET_SECONDS)
            assertNotNull(firstPeak)
            assertNotNull(secondPeak)
            assertTrue(abs((secondPeak - firstPeak) - plan.passDurationSeconds) < ParityLimits.LOOP_DRIFT_SECONDS)
        } finally {
            plan.close()
        }
    }

    private fun songMisses(fixture: SynthReferenceFile): List<ParityMiss> {
        val misses = ArrayList<ParityMiss>()
        for (entry in fixture.songs) {
            val plan = MeshSeqSynth.prepare(entry.text)
            if (plan == null) {
                misses.add(ParityMiss(1.0, "${entry.name} failed to prepare"))
                continue
            }
            try {
                val passDelta = abs(plan.passDurationSeconds - entry.passSeconds)
                if (passDelta > ParityLimits.SONG_PASS_SECONDS) {
                    misses.add(
                        ParityMiss(
                            passDelta,
                            "${entry.name} pass ${plan.passDurationSeconds} vs ${entry.passSeconds}",
                        ),
                    )
                }
                val rendered = renderReference(
                    plan = plan,
                    sampleRate = fixture.songSampleRate,
                    seconds = fixture.songCaptureSeconds,
                    loop = false,
                )
                val headroomShiftDB = 20.0 * log10(maxOf(entry.headroom, ParityLimits.AMPLITUDE_FLOOR))
                val onset = onsetSeconds(rendered, fixture.songSampleRate, fixture.onsetThreshold * entry.headroom)
                if (onset != null) {
                    val onsetDelta = abs(onset - entry.onsetSeconds)
                    if (onsetDelta > ParityLimits.SONG_ONSET_SECONDS) {
                        misses.add(ParityMiss(onsetDelta, "${entry.name} onset $onset vs ${entry.onsetSeconds}"))
                    }
                } else {
                    misses.add(ParityMiss(1.0, "${entry.name} produced no onset"))
                }
                val windows = windowRMSDB(rendered, fixture.songSampleRate, fixture.songWindowSeconds)
                if (windows.size != entry.windowRMSDB.size) {
                    misses.add(
                        ParityMiss(
                            abs(windows.size - entry.windowRMSDB.size).toDouble(),
                            "${entry.name} windows ${windows.size} vs ${entry.windowRMSDB.size}",
                        ),
                    )
                }
                for ((index, pair) in windows.zip(entry.windowRMSDB).withIndex()) {
                    val expectedDB = pair.second + headroomShiftDB
                    if (pair.first < ParityLimits.SKIPPED_WINDOW_DB && expectedDB < ParityLimits.SKIPPED_WINDOW_DB) {
                        continue
                    }
                    val limit = if (minOf(pair.first, expectedDB) < ParityLimits.QUIET_COMPARISON_DB) {
                        ParityLimits.QUIET_SONG_WINDOW_DB
                    } else {
                        ParityLimits.SONG_WINDOW_DB
                    }
                    val delta = abs(pair.first - expectedDB)
                    if (delta > limit) {
                        misses.add(
                            ParityMiss(
                                delta - limit,
                                "${entry.name} window $index ${pair.first} vs $expectedDB",
                            ),
                        )
                    }
                }
            } finally {
                plan.close()
            }
        }
        return misses
    }

    private fun renderReference(
        plan: MeshSeqSynth.Plan,
        sampleRate: Double,
        seconds: Double,
        loop: Boolean,
    ): FloatArray {
        val stream = plan.createStream(sampleRate = sampleRate, looping = loop)
        try {
            val target = ceil(seconds * sampleRate).toInt()
            val output = FloatArray(target)
            var writtenTotal = 0
            while (writtenTotal < target && !stream.isFinished) {
                val frames = minOf(8192, target - writtenTotal)
                val chunk = stream.renderChunk(frameCount = frames, looping = loop) ?: break
                chunk.copyInto(output, destinationOffset = writtenTotal)
                writtenTotal += chunk.size
            }
            return output
        } finally {
            stream.close()
        }
    }

    private fun onsetSeconds(samples: FloatArray, sampleRate: Double, threshold: Double): Double? {
        val limit = threshold.toFloat()
        for (index in samples.indices) {
            if (abs(samples[index]) >= limit) return index.toDouble() / sampleRate
        }
        return null
    }

    private fun peakTime(samples: FloatArray, sampleRate: Double, start: Double, duration: Double): Double? {
        val begin = maxOf(0, (start * sampleRate).roundToInt())
        val end = minOf(samples.size, begin + maxOf(1, (duration * sampleRate).roundToInt()))
        if (begin >= end) return null
        var best = begin
        var bestMag = 0f
        for (index in begin until end) {
            val mag = abs(samples[index])
            if (mag > bestMag) {
                bestMag = mag
                best = index
            }
        }
        if (bestMag < ParityLimits.LOOP_ONSET_AMPLITUDE) return null
        return best.toDouble() / sampleRate
    }

    private fun windowRMSDB(samples: FloatArray, sampleRate: Double, windowSeconds: Double): List<Double> {
        val width = maxOf(1, (windowSeconds * sampleRate).roundToInt())
        val windows = ArrayList<Double>()
        var start = 0
        while (start + width <= samples.size) {
            var sum = 0.0
            for (idx in start until (start + width)) {
                val value = samples[idx].toDouble()
                sum += value * value
            }
            windows.add(20.0 * log10(maxOf(sqrt(sum / width.toDouble()), ParityLimits.AMPLITUDE_FLOOR)))
            start += width
        }
        return windows
    }

    private fun loadSynthReference(): SynthReferenceFile {
        val file = resolveFixturesDir().resolve("meshseq-synth-reference.json")
        return json.decodeFromString(SynthReferenceFile.serializer(), file.readText())
    }

    private fun resolveFixturesDir(): File {
        System.getProperty("mc1.servicesFixturesDir")?.let { prop ->
            val dir = File(prop)
            if (dir.isDirectory) return dir
        }
        var current: File? = File(System.getProperty("user.dir")).canonicalFile
        while (current != null) {
            val candidate = current.resolve("MC1Services/Tests/MC1ServicesTests/Fixtures")
            if (candidate.isDirectory) return candidate
            current = current.parentFile
        }
        error("Could not locate MC1Services/Tests/MC1ServicesTests/Fixtures from user.dir")
    }

    private data class ParityMiss(val excess: Double, val message: String)

    private object ParityLimits {
        const val PASS_EQUALITY_SECONDS = 0.000_001
        const val PASS_SEPARATION_SECONDS = 0.01
        const val LOOP_PASS_COUNT = 2.25
        const val LOOP_ONSET_AMPLITUDE = 0.02f
        const val LOOP_FIRST_ONSET_SECONDS = 0.005
        const val LOOP_DRIFT_SECONDS = 0.002
        const val LOOP_PEAK_WINDOW_SECONDS = 0.02
        const val SONG_PASS_SECONDS = 0.001
        const val SONG_ONSET_SECONDS = 0.02
        const val SONG_WINDOW_DB = 3.5
        const val QUIET_COMPARISON_DB = -40.0
        const val QUIET_SONG_WINDOW_DB = 8.0
        const val SKIPPED_WINDOW_DB = -55.0
        const val REPORTED_MISSES = 12
        const val AMPLITUDE_FLOOR = 1e-12
    }

    @Serializable
    private data class SynthReferenceFile(
        val onsetThreshold: Double,
        val songSampleRate: Double,
        val songCaptureSeconds: Double,
        val songWindowSeconds: Double,
        val songs: List<SongMetric>,
    ) {
        @Serializable
        data class SongMetric(
            val name: String,
            val text: String,
            val headroom: Double,
            val passSeconds: Double,
            val onsetSeconds: Double,
            val windowRMSDB: List<Double>,
        )
    }
}

package one.meshcore.meshseq

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import uniffi.mc1_ffi.encodeBase91
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshSeqSynthParityTest {
    @Test
    fun `pickup and swing passes start at zero and do not drift across loops`() = runTest {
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
    fun `ringtone demo renders finite non-silent audio within clipping ceiling`() = runTest {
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
                val chunk = active.renderChunk(frameCount = 44100) ?: break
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
    fun `chunked streaming matches single pass across chunk and loop boundaries`() = runTest {
        val echoDrops = MeshSeqCodec.TEXT_PREFIX + encodeBase91(byteArrayOf(0x44, 0x50, 0x01, 48, 102, 1, 0x6D))
        val plan = assertNotNull(MeshSeqSynth.prepare(echoDrops))
        try {
            val oneShot = plan.createStream(looping = true)
            val continuous = try {
                oneShot.renderChunk(frameCount = 88200) ?: FloatArray(0)
            } finally {
                oneShot.close()
            }

            val chunked = plan.createStream(looping = true)
            val combined = try {
                val partA = chunked.renderChunk(frameCount = 44100) ?: FloatArray(0)
                val partB = chunked.renderChunk(frameCount = 44100) ?: FloatArray(0)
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
    fun `renderChunkInto streams into reusable buffer and honors setLooping mid-pass`() = runTest {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val plan = assertNotNull(MeshSeqSynth.prepare(ringtone))
        try {
            val sampleRate = 16000.0
            val sentinel = -9.0f
            val buffer = FloatArray(1024) { sentinel }

            val referenceStream = plan.createStream(sampleRate = sampleRate, looping = false)
            var singlePassFrames = 0
            val expectedFirst = try {
                val first = assertNotNull(referenceStream.renderChunk(frameCount = 512))
                singlePassFrames = first.size
                while (!referenceStream.isFinished) {
                    val count = referenceStream.renderChunkInto(destination = buffer)
                    if (count == 0) break
                    singlePassFrames += count
                }
                first
            } finally {
                referenceStream.close()
            }
            buffer.fill(sentinel)

            val stream = plan.createStream(sampleRate = sampleRate, looping = true)
            try {
                val firstCount = stream.renderChunkInto(destination = buffer, frameCount = 512)
                assertEquals(512, firstCount)
                for (i in 0 until 512) {
                    assertEquals(expectedFirst[i], buffer[i])
                }
                for (i in 512 until buffer.size) {
                    assertEquals(sentinel, buffer[i])
                }

                val passFrames = (plan.passDurationSeconds * sampleRate).roundToInt()
                var totalFrames = firstCount
                var maxAbs = 0f
                var enteredSecondPass = false
                val maxAllowedFrames = passFrames + singlePassFrames + 4096

                while (!stream.isFinished && totalFrames < maxAllowedFrames) {
                    val count = stream.renderChunkInto(destination = buffer)
                    if (count == 0) break
                    for (i in 0 until count) {
                        val sample = buffer[i]
                        assertTrue(sample.isFinite() && abs(sample) <= 0.9201f)
                        maxAbs = maxOf(maxAbs, abs(sample))
                    }
                    totalFrames += count
                    if (!enteredSecondPass && totalFrames > passFrames + 512) {
                        enteredSecondPass = true
                        assertFalse(stream.isFinished)
                        stream.setLooping(false)
                    }
                }

                assertTrue(enteredSecondPass)
                assertTrue(stream.isFinished)
                assertTrue(maxAbs > 1e-3f)
                assertTrue(
                    totalFrames >= passFrames * 2 && totalFrames <= passFrames + singlePassFrames + buffer.size,
                    "Expected totalFrames=$totalFrames to finish pass 1 " +
                        "(passFrames=$passFrames, singlePassFrames=$singlePassFrames)",
                )
                assertEquals(0, stream.renderChunkInto(destination = buffer))
            } finally {
                stream.close()
            }
            stream.setLooping(true)
        } finally {
            plan.close()
        }
    }

    @Test
    fun `looping stream honors maxOutputSeconds and startTimeSeconds`() = runTest {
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
                    val bytes = stream.renderChunkF32Le(frameCount = 8000) ?: break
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
                assertNull(stream.renderChunk(frameCount = 1024))
            } finally {
                stream.close()
            }
        } finally {
            plan.close()
        }
    }

    @Test
    fun `cancelled coroutine aborts prepare cleanly`() = runTest {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val activePlan = assertNotNull(MeshSeqSynth.prepare(ringtone))
        try {
            assertTrue(activePlan.isPlayable)
        } finally {
            activePlan.close()
        }

        val cancelledJob = Job().apply { cancel() }
        assertFailsWith<CancellationException> {
            withContext(cancelledJob) {
                MeshSeqSynth.prepare(ringtone)
            }
        }
    }

    @Test
    fun `zero-duration or invalid sequence returns null without NaN or hang`() = runTest {
        val zeroDuration = MeshSeqCodec.TEXT_PREFIX + encodeBase91(byteArrayOf(0x44, 0x50, 0x80.toByte()))
        assertNull(MeshSeqSynth.prepare(zeroDuration))
        assertNull(MeshSeqSynth.prepare("sq1:invalid!"))

        val plan = assertNotNull(MeshSeqSynth.prepare("sq1:#fKAyc7W0pXd1Em&+\"uJPY\""))
        try {
            val capped = plan.createStream(maxOutputSeconds = 0.0)
            try {
                assertTrue(capped.isFinished)
                assertNull(capped.renderChunk(frameCount = 44100))
            } finally {
                capped.close()
            }
        } finally {
            plan.close()
        }
    }

    @Test
    fun `extension 10 fast arp renders finite non-silent audio`() = runTest {
        val fastArpText = "sq1:*t#BM5X/?*YhdzTc*TsaYJu_itcEuC?B=O,+<VPB\u007Bt!#)@^K#FVBDH9FvD"
        val plan = assertNotNull(MeshSeqSynth.prepare(fastArpText))
        try {
            assertTrue(plan.isPlayable)
            val stream = plan.createStream(looping = false)
            try {
                val chunk = stream.renderChunk(frameCount = 22050) ?: FloatArray(0)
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

    private suspend fun assertPassAndLoop(text: String, expectStraightSpan: Boolean) {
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
                val chunk = stream.renderChunk(frameCount = frames) ?: break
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

    private object ParityLimits {
        const val PASS_EQUALITY_SECONDS = 0.000_001
        const val PASS_SEPARATION_SECONDS = 0.01
        const val LOOP_PASS_COUNT = 2.25
        const val LOOP_ONSET_AMPLITUDE = 0.02f
        const val LOOP_FIRST_ONSET_SECONDS = 0.005
        const val LOOP_DRIFT_SECONDS = 0.002
        const val LOOP_PEAK_WINDOW_SECONDS = 0.02
    }
}

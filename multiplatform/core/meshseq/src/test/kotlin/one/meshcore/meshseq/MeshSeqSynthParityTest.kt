package one.meshcore.meshseq

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import one.meshcore.meshseq.synth.MeshSeqBiquad
import one.meshcore.meshseq.synth.MeshSeqInstrumentRecipe
import one.meshcore.meshseq.synth.MeshSeqInstrumentTables
import one.meshcore.meshseq.synth.MeshSeqRenderPlan
import one.meshcore.meshseq.synth.MeshSeqSynthConstants
import one.meshcore.meshseq.synth.MeshSeqSynthStream
import one.meshcore.meshseq.synth.MeshSeqWaveTableBank
import one.meshcore.meshseq.synth.MeshSeqWaveform
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshSeqSynthParityTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `harmonic wavetables peak at unity`() {
        assertTrue(MeshSeqWaveTableBank.harmonicTables.isNotEmpty())
        for ((index, table) in MeshSeqWaveTableBank.harmonicTables) {
            val peak = table.dropLast(1).maxOfOrNull { abs(it) } ?: 0f
            assertTrue(abs(peak - 1f) < ParityLimits.HARMONIC_PEAK, "instrument $index peak $peak")
        }
    }

    @Test
    fun `lowpass and highpass interpret Q in decibels`() {
        val sampleRate = MeshSeqSynthConstants.DEFAULT_SAMPLE_RATE
        val frequency = 1000.0
        val q = 12.0
        for (kind in listOf(MeshSeqBiquad.Kind.LOWPASS, MeshSeqBiquad.Kind.HIGHPASS)) {
            val resonant = steadyGain(
                kind = kind,
                frequency = frequency,
                q = q,
                tone = frequency,
                sampleRate = sampleRate,
            )
            assertTrue(abs(resonant - q) < ParityLimits.BIQUAD_GAIN_DB)
            assertTrue(abs(resonant - ParityLimits.LINEAR_RESONANT_GAIN_DB) > ParityLimits.BIQUAD_GAIN_SEPARATION_DB)
        }

        val bandSide = steadyGain(
            kind = MeshSeqBiquad.Kind.BANDPASS,
            frequency = frequency,
            q = q,
            tone = ParityLimits.BANDPASS_PROBE_FREQUENCY,
            sampleRate = sampleRate,
        )
        assertTrue(abs(bandSide - ParityLimits.LINEAR_BANDPASS_PROBE_DB) < ParityLimits.BIQUAD_GAIN_DB)
        assertTrue(abs(bandSide - ParityLimits.DECIBEL_BANDPASS_PROBE_DB) > ParityLimits.BIQUAD_GAIN_SEPARATION_DB)

        val lowpass = MeshSeqBiquad(
            kind = MeshSeqBiquad.Kind.LOWPASS,
            frequency = frequency,
            q = 0.0,
            sampleRate = sampleRate,
        )
        val highpass = MeshSeqBiquad(
            kind = MeshSeqBiquad.Kind.HIGHPASS,
            frequency = frequency,
            q = 0.0,
            sampleRate = sampleRate,
        )
        var lowpassOut = 0f
        var highpassOut = 0f
        repeat(ParityLimits.BIQUAD_SETTLE_SAMPLES) {
            lowpassOut = lowpass.process(1f)
            highpassOut = highpass.process(1f)
        }
        assertTrue(abs(lowpassOut - 1f) < ParityLimits.BIQUAD_STEADY_STATE)
        assertTrue(abs(highpassOut) < ParityLimits.BIQUAD_STEADY_STATE)
    }

    @Test
    fun `pickup and swing passes start at zero and do not drift across loops`() {
        val aligned = makePickupSwingSong(customBarSteps = null, noteLength = 4)
        val shortened = makePickupSwingSong(customBarSteps = 5, noteLength = 3)
        assertPassOrigin(aligned, expectStraightSpan = true)
        assertPassOrigin(shortened, expectStraightSpan = false)
        assertLoopOnsets(aligned)
        assertLoopOnsets(shortened)
    }

    @Test
    fun `rendered audio matches the frozen WebKit reference`() {
        val fixture = loadSynthReference()
        assertSineSpectrum(fixture)
        assertEquals(MeshSeqInstrumentTables.INSTRUMENT_COUNT, fixture.instruments.size)
        assertEquals(MeshSeqDrumPattern.SOUND_COUNT, fixture.drums.size)

        val misses = ArrayList<ParityMiss>()
        val instMargins = ObservedMargins()
        misses.addAll(instrumentMisses(fixture.instruments, fixture, instMargins))
        val drumMargins = ObservedMargins()
        misses.addAll(drumMisses(fixture, drumMargins))
        val songMargins = ObservedSongMargins()
        misses.addAll(songMisses(fixture, songMargins))

        println(
            "SYNTH_MARGINS inst(rms=${instMargins.maxRmsDB}, peak=${instMargins.maxPeakDB}, " +
                "band=${instMargins.maxBand}) drum(rms=${drumMargins.maxRmsDB}, " +
                "peak=${drumMargins.maxPeakDB}, band=${drumMargins.maxBand}) " +
                "song(pass=${songMargins.maxPass}, headroomDB=${songMargins.maxHeadroomDB}, " +
                "onset=${songMargins.maxOnset}, winDB=${songMargins.maxWindowDB})",
        )

        val worst = misses.sortedByDescending { it.excess }.take(ParityLimits.REPORTED_MISSES)
        val summary = worst.joinToString("\n") { it.message }
        assertTrue(misses.isEmpty(), "${misses.size} mismatches\n$summary")
    }

    @Test
    fun `ringtone demo renders finite non-silent audio within clipping ceiling`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val prepared = assertNotNull(MeshSeqRenderPlan.prepare(ringtone))
        assertTrue(prepared.plan.isPlayable)
        assertTrue(prepared.trimGain > 0f && prepared.trimGain <= 1.0f)

        val stream = MeshSeqSynthStream(plan = prepared.plan, loop = false, trimGain = prepared.trimGain)
        var chunkCount = 0
        var maxAbs = 0f
        var sumSquares = 0.0
        var allFinite = true

        while (chunkCount <= 20) {
            val chunk = stream.renderNextChunk(frameCount = 44100) ?: break
            chunkCount += 1
            for (sample in chunk) {
                if (!sample.isFinite()) allFinite = false
                val mag = abs(sample)
                if (mag > maxAbs) maxAbs = mag
                sumSquares += sample.toDouble() * sample.toDouble()
            }
        }

        assertTrue(allFinite)
        assertTrue(chunkCount > 0)
        assertTrue(sumSquares > 0.01)
        assertTrue(maxAbs <= 0.9201f)
    }

    @Test
    fun `all 128 GM instruments and all 8 drums produce finite non-silent samples`() {
        for (instrument in 0 until MeshSeqInstrumentTables.INSTRUMENT_COUNT) {
            val song = MeshSeqSong(
                stepsPerQuarter = 4,
                bpm = 120,
                voices = listOf(
                    MeshSeqVoice(
                        lowestNote = 60,
                        instrument = instrument,
                        notes = listOf(MeshSeqNote(startStep = 0, lengthSteps = 4, pitch = 60)),
                    ),
                ),
            )
            val stream = MeshSeqSynthStream(plan = MeshSeqRenderPlan(song), loop = false, trimGain = 1.0f)
            val chunk = stream.renderNextChunk(frameCount = 2205) ?: FloatArray(0)
            assertTrue(chunk.isNotEmpty(), "Instrument $instrument produced empty chunk")
            assertTrue(chunk.all { it.isFinite() }, "Instrument $instrument produced non-finite sample")
            val peak = chunk.maxOf { abs(it) }
            assertTrue(peak > 1e-4f, "Instrument $instrument was silent")
        }

        for (drumSound in 0 until MeshSeqDrumPattern.SOUND_COUNT) {
            val hits = List(MeshSeqDrumPattern.SOUND_COUNT) { if (it == drumSound) listOf(0) else emptyList() }
            val song = MeshSeqSong(
                stepsPerQuarter = 4,
                bpm = 120,
                drums = MeshSeqDrums(bars = 1, patterns = listOf(MeshSeqDrumPattern(hitsBySound = hits))),
            )
            val stream = MeshSeqSynthStream(plan = MeshSeqRenderPlan(song), loop = false, trimGain = 1.0f)
            val chunk = stream.renderNextChunk(frameCount = 2205) ?: FloatArray(0)
            assertTrue(chunk.isNotEmpty(), "Drum $drumSound produced empty chunk")
            assertTrue(chunk.all { it.isFinite() }, "Drum $drumSound produced non-finite sample")
            val peak = chunk.maxOf { abs(it) }
            assertTrue(peak > 1e-4f, "Drum $drumSound was silent")
        }
    }

    @Test
    fun `chunked streaming matches single pass across chunk and loop boundaries`() {
        val song = MeshSeqSong(
            stepsPerQuarter = 4,
            bpm = 120,
            voices = listOf(
                MeshSeqVoice(
                    lowestNote = 48,
                    instrument = 102,
                    notes = listOf(MeshSeqNote(startStep = 0, lengthSteps = 8, pitch = 60)),
                ),
            ),
        )
        val plan = MeshSeqRenderPlan(song)
        val oneShot = MeshSeqSynthStream(plan = plan, loop = true, trimGain = 0.8f)
        val continuous = oneShot.renderNextChunk(frameCount = 88200) ?: FloatArray(0)

        val chunked = MeshSeqSynthStream(plan = plan, loop = true, trimGain = 0.8f)
        val partA = chunked.renderNextChunk(frameCount = 44100) ?: FloatArray(0)
        val partB = chunked.renderNextChunk(frameCount = 44100) ?: FloatArray(0)
        val combined = partA + partB

        assertEquals(continuous.size, combined.size)
        var maxDiff = 0f
        for (i in continuous.indices) {
            maxDiff = maxOf(maxDiff, abs(continuous[i] - combined[i]))
        }
        assertTrue(maxDiff < 1e-6f)
    }

    @Test
    fun `chunked drum streaming matches single pass across pickup and high-swing boundaries`() {
        val cases = listOf(
            DrumChunkCase(14, 81, 7, 100, listOf(21), 44100.0, 44100),
            DrumChunkCase(14, 81, 7, 100, listOf(21), 16000.0, 16000),
            DrumChunkCase(14, 81, 7, 100, listOf(0, 7, 14, 21, 28, 35), 16000.0, 16000),
            DrumChunkCase(14, 120, 3, 90, listOf(0, 5, 13, 21, 27, 41), 16000.0, 8000),
            DrumChunkCase(10, 95, 5, 100, listOf(0, 5, 10, 15, 20, 25), 16000.0, 4000),
            DrumChunkCase(8, 130, 2, 100, listOf(0, 4, 8, 12, 16, 20), 16000.0, 5333),
            DrumChunkCase(4, 120, 1, 85, listOf(0, 2, 4, 6, 8, 10), 16000.0, 3200),
        )

        for (testCase in cases) {
            val hits = List(MeshSeqDrumPattern.SOUND_COUNT) { sound ->
                when (sound) {
                    0 -> testCase.hitSteps
                    1 -> testCase.hitSteps.filter { it > 0 }
                    else -> emptyList()
                }
            }
            val song = MeshSeqSong(
                stepsPerQuarter = testCase.spq,
                bpm = testCase.bpm,
                pickupSteps = testCase.pickup,
                swingAmount = testCase.swing,
                drums = MeshSeqDrums(bars = 2, patterns = listOf(MeshSeqDrumPattern(hitsBySound = hits))),
            )
            val plan = MeshSeqRenderPlan(song)
            val totalFrames = testCase.chunkFrames * 3

            val oneShot = MeshSeqSynthStream(
                plan = plan,
                sampleRate = testCase.sampleRate,
                loop = true,
                trimGain = 1.0f,
            )
            val continuous = oneShot.renderNextChunk(frameCount = totalFrames) ?: FloatArray(0)

            val chunked = MeshSeqSynthStream(
                plan = plan,
                sampleRate = testCase.sampleRate,
                loop = true,
                trimGain = 1.0f,
            )
            val combined = ArrayList<Float>(totalFrames)
            var firstChunkPeak = 0f
            for (chunkIndex in 0 until 3) {
                val chunk = chunked.renderNextChunk(frameCount = testCase.chunkFrames) ?: FloatArray(0)
                if (chunkIndex == 0) {
                    firstChunkPeak = chunk.maxOfOrNull { abs(it) } ?: 0f
                }
                for (s in chunk) combined.add(s)
            }

            assertEquals(totalFrames, continuous.size)
            assertContentEquals(continuous, combined.toFloatArray(), "spq=${testCase.spq} pickup=${testCase.pickup}")
            assertTrue(firstChunkPeak > 1e-4f, "First chunk missed drum onset for spq=${testCase.spq}")
        }
    }

    @Test
    fun `dense 10-voice and 8-drum fast sequence stays within polyphony cap`() {
        val voices = (0 until MeshSeqSong.MAX_VOICES).map { v ->
            val notes = (0 until 64).map { step ->
                MeshSeqNote(startStep = step, lengthSteps = 8, pitch = 48 + (v * 3 + step) % 24)
            }
            MeshSeqVoice(lowestNote = 48, instrument = v * 11, notes = notes)
        }
        val fullPattern = (0 until 64).toList()
        val drums = MeshSeqDrums(
            bars = 1,
            patterns = listOf(MeshSeqDrumPattern(hitsBySound = List(MeshSeqDrumPattern.SOUND_COUNT) { fullPattern })),
        )
        val song = MeshSeqSong(stepsPerQuarter = 15, bpm = 295, voices = voices, drums = drums)
        val plan = MeshSeqRenderPlan(song)
        val headroom = plan.estimateHeadroomGain()
        assertTrue(headroom < 1.0f && headroom > 0.0f)

        val stream = MeshSeqSynthStream(plan = plan, sampleRate = 16000.0, loop = true, trimGain = headroom)
        val chunk = stream.renderNextChunk(frameCount = 8000) ?: FloatArray(0)

        assertEquals(8000, chunk.size)
        assertTrue(stream.activeVoiceCount <= MeshSeqSynthConstants.MAX_ACTIVE_VOICES)
        assertTrue(stream.activeDrumCount <= MeshSeqSynthConstants.MAX_ACTIVE_DRUMS)
        assertTrue(chunk.all { it.isFinite() && abs(it) <= 0.9201f })
    }

    @Test
    fun `zero-duration song returns nil without NaN or hang`() {
        val song = MeshSeqSong(stepsPerQuarter = 4, bpm = 120)
        val plan = MeshSeqRenderPlan(song)
        assertFalse(plan.isPlayable)
        assertEquals(1.0f, plan.estimateHeadroomGain())

        val stream = MeshSeqSynthStream(plan)
        assertTrue(stream.isFinished)
        assertNull(stream.renderNextChunk(frameCount = 44100))
    }

    @Test
    fun `extension 10 fast arp collapses group to held segments suppresses glide and renders distinct audio`() {
        val song = MeshSeqCodec.decodeSong(
            "sq1:*t#BM5X/?*YhdzTc*TsaYJu_itcEuC?B=O,+<VPB\u007Bt!#)@^K#FVBDH9FvD",
        )
        val glideVoices = song.voices.mapIndexed { idx, voice ->
            if (idx in 1..3) voice.copy(glide = true) else voice
        }
        val glideSong = song.copy(voices = glideVoices)

        val plan = MeshSeqRenderPlan(glideSong)
        val voice1Count = song.voices[0].notes.size
        assertEquals(voice1Count + 6, plan.notes.size)
        val arpNotes = plan.notes.filter { it.fastArp != null }
        assertEquals(6, arpNotes.size)
        assertTrue(arpNotes.all { it.fromPitch == null && it.fastArp?.stepSeconds == 0.02 })

        val fastStream = MeshSeqSynthStream(plan = MeshSeqRenderPlan(song), loop = false, trimGain = 1.0f)
        val fastChunk = fastStream.renderNextChunk(frameCount = 22050) ?: FloatArray(0)
        assertEquals(22050, fastChunk.size)
        assertTrue(fastChunk.any { abs(it) > 1e-4f })
        assertTrue(fastChunk.all { it.isFinite() && abs(it) <= 0.9201f })

        val chordVoices = song.voices.mapIndexed { idx, voice ->
            if (idx == 1) voice.copy(fastArpMs = null) else voice
        }
        val chordSong = song.copy(voices = chordVoices)
        val chordStream = MeshSeqSynthStream(plan = MeshSeqRenderPlan(chordSong), loop = false, trimGain = 1.0f)
        val chordChunk = chordStream.renderNextChunk(frameCount = 22050) ?: FloatArray(0)
        assertNotEquals(fastChunk.toList(), chordChunk.toList())

        val noiseVoices = song.voices.mapIndexed { idx, voice ->
            if (idx == 1) voice.copy(instrument = 122) else voice
        }
        val noiseSong = song.copy(voices = noiseVoices)
        val noiseStream = MeshSeqSynthStream(plan = MeshSeqRenderPlan(noiseSong), loop = false, trimGain = 1.0f)
        val noiseChunk = noiseStream.renderNextChunk(frameCount = 8820) ?: FloatArray(0)
        assertEquals(8820, noiseChunk.size)
        assertTrue(noiseChunk.any { abs(it) > 1e-4f })
        assertTrue(noiseChunk.all { it.isFinite() && abs(it) <= 0.9201f })
    }

    private fun makePickupSwingSong(customBarSteps: Int?, noteLength: Int): MeshSeqSong {
        val hits = List(MeshSeqDrumPattern.SOUND_COUNT) { if (it == 0) listOf(0) else emptyList() }
        return MeshSeqSong(
            stepsPerQuarter = 4,
            bpm = 120,
            customBarSteps = customBarSteps,
            pickupSteps = 2,
            swingAmount = 50,
            voices = listOf(
                MeshSeqVoice(
                    lowestNote = 60,
                    instrument = 0,
                    notes = listOf(MeshSeqNote(startStep = 0, lengthSteps = noteLength, pitch = 60)),
                ),
            ),
            drums = MeshSeqDrums(bars = 1, patterns = listOf(MeshSeqDrumPattern(hitsBySound = hits))),
        )
    }

    private fun assertPassOrigin(song: MeshSeqSong, expectStraightSpan: Boolean) {
        val plan = MeshSeqRenderPlan(song)
        val straight = song.totalSteps.toDouble() * song.stepDurationSeconds
        val swungSpan = (song.swungStep(song.totalSteps) - plan.swungOriginSteps) * song.stepDurationSeconds
        assertEquals(straight, song.durationSeconds)
        assertEquals(swungSpan, plan.passDurationSeconds)
        assertEquals(0.0, plan.notes.firstOrNull()?.startSeconds)
        if (expectStraightSpan) {
            assertTrue(abs(plan.passDurationSeconds - straight) < ParityLimits.PASS_EQUALITY_SECONDS)
        } else {
            assertTrue(abs(plan.passDurationSeconds - straight) > ParityLimits.PASS_SEPARATION_SECONDS)
        }
    }

    private fun assertLoopOnsets(song: MeshSeqSong) {
        val plan = MeshSeqRenderPlan(song)
        val sampleRate = MeshSeqSynthConstants.DEFAULT_SAMPLE_RATE
        val rendered = renderReference(
            song = song,
            sampleRate = sampleRate,
            seconds = plan.passDurationSeconds * ParityLimits.LOOP_PASS_COUNT,
            loop = true,
        )
        val onset = onsetSeconds(rendered, sampleRate, ParityLimits.LOOP_ONSET_AMPLITUDE.toDouble())
        val firstPeak = peakTime(rendered, sampleRate, start = 0.0, duration = ParityLimits.LOOP_PEAK_WINDOW_SECONDS)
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
    }

    private fun assertSineSpectrum(fixture: SynthReferenceFile) {
        val frames = ceil(fixture.captureSeconds * fixture.sampleRate).toInt()
        val radians = 2.0 * PI * fixture.sineCheck.frequency / fixture.sampleRate
        val samples = FloatArray(frames) { sin(radians * it.toDouble()).toFloat() }
        val metrics = computeSpectrumMetrics(
            samples = samples,
            sampleRate = fixture.sampleRate,
            fftSize = fixture.fftSize,
            offsetSeconds = fixture.fftOffsetSeconds,
            edges = fixture.bandEdgesHz,
        )
        assertTrue(abs(metrics.rmsDB - fixture.sineCheck.rmsDB) < ParityLimits.SINE_RMS_DB)
        assertEquals(fixture.sineCheck.bands.size, metrics.bands.size)
        for ((actual, expected) in metrics.bands.zip(fixture.sineCheck.bands)) {
            assertTrue(abs(actual - expected) < ParityLimits.SINE_BAND)
        }
    }

    private fun instrumentMisses(
        entries: List<SynthReferenceFile.InstrumentMetric>,
        fixture: SynthReferenceFile,
        margins: ObservedMargins,
    ): List<ParityMiss> {
        val misses = ArrayList<ParityMiss>()
        for (entry in entries) {
            val recipe = MeshSeqInstrumentTables.recipe(entry.index)
            if (entry.noise != recipe.isPitchedNoise) {
                misses.add(ParityMiss(1.0, "instrument ${entry.index} noise flag"))
            }
            val rendered = renderReference(
                song = instrumentSong(entry.index, fixture),
                sampleRate = fixture.sampleRate,
                seconds = fixture.captureSeconds,
                loop = false,
            )
            val metrics = computeSpectrumMetrics(
                samples = rendered,
                sampleRate = fixture.sampleRate,
                fftSize = fixture.fftSize,
                offsetSeconds = fixture.fftOffsetSeconds,
                edges = fixture.bandEdgesHz,
            )
            val limits = levelLimits(recipe, entry.noise)
            val label = "instrument ${entry.index} ${recipe.waveform::class.simpleName}"
            recordLevel(misses, label, metrics, entry.rmsDB, entry.peakDB, entry.bands, limits, margins)
        }
        return misses
    }

    private fun drumMisses(fixture: SynthReferenceFile, margins: ObservedMargins): List<ParityMiss> {
        val misses = ArrayList<ParityMiss>()
        for (entry in fixture.drums) {
            val rendered = renderReference(
                song = drumSong(entry.index, fixture),
                sampleRate = fixture.sampleRate,
                seconds = fixture.captureSeconds,
                loop = false,
            )
            val metrics = computeSpectrumMetrics(
                samples = rendered,
                sampleRate = fixture.sampleRate,
                fftSize = fixture.fftSize,
                offsetSeconds = fixture.fftOffsetSeconds,
                edges = fixture.bandEdgesHz,
            )
            val limits = if (entry.index in ParityLimits.TONAL_DRUM_SOUNDS) ParityLimits.TONAL else ParityLimits.NOISE
            recordLevel(misses, "drum ${entry.index}", metrics, entry.rmsDB, entry.peakDB, entry.bands, limits, margins)
        }
        return misses
    }

    private fun songMisses(fixture: SynthReferenceFile, margins: ObservedSongMargins): List<ParityMiss> {
        val misses = ArrayList<ParityMiss>()
        for (entry in fixture.songs) {
            val song = MeshSeqCodec.decodeSong(entry.text)
            val plan = MeshSeqRenderPlan(song)
            val passDelta = abs(plan.passDurationSeconds - entry.passSeconds)
            margins.maxPass = maxOf(margins.maxPass, passDelta)
            if (passDelta > ParityLimits.SONG_PASS_SECONDS) {
                misses.add(
                    ParityMiss(
                        passDelta,
                        "${entry.name} pass ${plan.passDurationSeconds} vs ${entry.passSeconds}",
                    ),
                )
            }
            val headroom = plan.estimateHeadroomGain().toDouble()
            if (entry.headroom > 0.0 && headroom > 0.0) {
                val decibels = abs(20.0 * log10(headroom / entry.headroom))
                margins.maxHeadroomDB = maxOf(margins.maxHeadroomDB, decibels)
                if (decibels > ParityLimits.SONG_HEADROOM_DB) {
                    misses.add(ParityMiss(decibels, "${entry.name} headroom $headroom vs ${entry.headroom}"))
                }
            } else {
                misses.add(ParityMiss(1.0, "${entry.name} headroom $headroom vs ${entry.headroom}"))
            }
            val rendered = renderReference(
                song = song,
                sampleRate = fixture.songSampleRate,
                seconds = fixture.songCaptureSeconds,
                loop = false,
            )
            val onset = onsetSeconds(rendered, fixture.songSampleRate, fixture.onsetThreshold)
            if (onset != null) {
                val onsetDelta = abs(onset - entry.onsetSeconds)
                margins.maxOnset = maxOf(margins.maxOnset, onsetDelta)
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
                if (pair.first < ParityLimits.SKIPPED_WINDOW_DB && pair.second < ParityLimits.SKIPPED_WINDOW_DB) {
                    continue
                }
                val limit = if (minOf(pair.first, pair.second) < ParityLimits.QUIET_COMPARISON_DB) {
                    ParityLimits.QUIET_SONG_WINDOW_DB
                } else {
                    ParityLimits.SONG_WINDOW_DB
                }
                val delta = abs(pair.first - pair.second)
                margins.maxWindowDB = maxOf(margins.maxWindowDB, delta)
                if (delta > limit) {
                    misses.add(ParityMiss(delta - limit, "${entry.name} window $index ${pair.first} vs ${pair.second}"))
                }
            }
        }
        return misses
    }

    private fun recordLevel(
        misses: MutableList<ParityMiss>,
        label: String,
        actual: SpectrumMetrics,
        expectedRMS: Double,
        expectedPeak: Double,
        expectedBands: List<Double>,
        limits: LevelLimits,
        margins: ObservedMargins,
    ) {
        val rmsDelta = abs(actual.rmsDB - expectedRMS)
        margins.maxRmsDB = maxOf(margins.maxRmsDB, rmsDelta)
        if (rmsDelta > limits.rmsDB) {
            misses.add(ParityMiss(rmsDelta - limits.rmsDB, "$label rms ${actual.rmsDB} vs $expectedRMS"))
        }
        val peakDelta = abs(actual.peakDB - expectedPeak)
        margins.maxPeakDB = maxOf(margins.maxPeakDB, peakDelta)
        if (peakDelta > limits.peakDB) {
            misses.add(ParityMiss(peakDelta - limits.peakDB, "$label peak ${actual.peakDB} vs $expectedPeak"))
        }
        for ((index, pair) in actual.bands.zip(expectedBands).withIndex()) {
            val delta = abs(pair.first - pair.second)
            margins.maxBand = maxOf(margins.maxBand, delta)
            if (delta > limits.band) {
                misses.add(ParityMiss(delta - limits.band, "$label band $index ${pair.first} vs ${pair.second}"))
            }
        }
    }

    private fun instrumentSong(index: Int, fixture: SynthReferenceFile): MeshSeqSong {
        val step = 60.0 / fixture.tempoBPM.toDouble() / fixture.stepsPerQuarter.toDouble()
        val length = maxOf(1, (fixture.noteSeconds / step).roundToInt())
        return MeshSeqSong(
            stepsPerQuarter = fixture.stepsPerQuarter,
            bpm = fixture.tempoBPM,
            voices = listOf(
                MeshSeqVoice(
                    lowestNote = fixture.midiNote,
                    instrument = index,
                    notes = listOf(MeshSeqNote(startStep = 0, lengthSteps = length, pitch = fixture.midiNote)),
                ),
            ),
            drums = MeshSeqDrums(bars = 1, patterns = listOf(MeshSeqDrumPattern())),
        )
    }

    private fun drumSong(sound: Int, fixture: SynthReferenceFile): MeshSeqSong {
        val hits = List(MeshSeqDrumPattern.SOUND_COUNT) { if (it == sound) listOf(0) else emptyList() }
        val step = 60.0 / fixture.tempoBPM.toDouble() / fixture.stepsPerQuarter.toDouble()
        val bar = MeshSeqSong.STANDARD_BEATS_PER_BAR * fixture.stepsPerQuarter
        val stepsNeeded = ceil(fixture.captureSeconds / step).toInt() + 1
        val bars = maxOf(1, (stepsNeeded + bar - 1) / bar)
        return MeshSeqSong(
            stepsPerQuarter = fixture.stepsPerQuarter,
            bpm = fixture.tempoBPM,
            drums = MeshSeqDrums(bars = bars, patterns = listOf(MeshSeqDrumPattern(hitsBySound = hits))),
        )
    }

    private fun levelLimits(recipe: MeshSeqInstrumentRecipe, noise: Boolean): LevelLimits {
        if (noise) return ParityLimits.NOISE
        return when (recipe.waveform) {
            is MeshSeqWaveform.Sawtooth, is MeshSeqWaveform.Square -> ParityLimits.POLY_BLEP
            is MeshSeqWaveform.Sine, is MeshSeqWaveform.Triangle, is MeshSeqWaveform.Harmonics -> ParityLimits.TONAL
        }
    }

    private fun renderReference(song: MeshSeqSong, sampleRate: Double, seconds: Double, loop: Boolean): FloatArray {
        val stream = MeshSeqSynthStream(
            plan = MeshSeqRenderPlan(song),
            sampleRate = sampleRate,
            loop = loop,
            trimGain = 1.0f,
            applySoftClip = false,
        )
        val target = ceil(seconds * sampleRate).toInt()
        val output = FloatArray(target)
        var writtenTotal = 0
        while (writtenTotal < target && !stream.isFinished) {
            val frames = minOf(8192, target - writtenTotal)
            val chunk = stream.renderNextChunk(frameCount = frames) ?: break
            chunk.copyInto(output, destinationOffset = writtenTotal)
            writtenTotal += chunk.size
        }
        return output
    }

    private fun steadyGain(
        kind: MeshSeqBiquad.Kind,
        frequency: Double,
        q: Double,
        tone: Double,
        sampleRate: Double,
    ): Double {
        val filter = MeshSeqBiquad(kind = kind, frequency = frequency, q = q, sampleRate = sampleRate)
        val radians = 2.0 * PI * tone / sampleRate
        val total = sampleRate.roundToInt()
        val measured = 4000
        var sum = 0.0
        var inputSum = 0.0
        for (index in 0 until total) {
            val input = sin(radians * index.toDouble())
            val output = filter.process(input.toFloat()).toDouble()
            if (index >= total - measured) {
                sum += output * output
                inputSum += input * input
            }
        }
        if (inputSum <= 0.0) return ParityLimits.SKIPPED_WINDOW_DB
        return 20.0 * log10(maxOf(sqrt(sum / inputSum), ParityLimits.AMPLITUDE_FLOOR))
    }

    private fun computeSpectrumMetrics(
        samples: FloatArray,
        sampleRate: Double,
        fftSize: Int,
        offsetSeconds: Double,
        edges: List<Double>,
    ): SpectrumMetrics = SpectrumMetrics(
        rmsDB = rmsDB(samples),
        peakDB = peakDB(samples),
        bands = bandFractions(samples, sampleRate, fftSize, offsetSeconds, edges),
    )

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

    private fun rmsDB(samples: FloatArray): Double {
        if (samples.isEmpty()) return decibels(ParityLimits.AMPLITUDE_FLOOR)
        var sum = 0.0
        for (sample in samples) {
            val value = sample.toDouble()
            sum += value * value
        }
        return decibels(sqrt(sum / samples.size.toDouble()))
    }

    private fun peakDB(samples: FloatArray): Double {
        var peak = 0.0
        for (sample in samples) {
            peak = maxOf(peak, abs(sample.toDouble()))
        }
        return decibels(peak)
    }

    private fun decibels(amplitude: Double): Double = 20.0 * log10(maxOf(amplitude, ParityLimits.AMPLITUDE_FLOOR))

    private fun bandFractions(
        samples: FloatArray,
        sampleRate: Double,
        fftSize: Int,
        offsetSeconds: Double,
        edges: List<Double>,
    ): List<Double> {
        if (fftSize <= 1 || samples.isEmpty()) return List(edges.size + 1) { 0.0 }
        val real = DoubleArray(fftSize)
        val imag = DoubleArray(fftSize)
        val offset = floor(offsetSeconds * sampleRate).toInt().coerceIn(0, samples.size - 1)
        val window = hannWindow(fftSize)
        for (index in 0 until fftSize) {
            val sampleIndex = offset + index
            val sample = if (sampleIndex < samples.size) samples[sampleIndex].toDouble() else 0.0
            real[index] = sample * window[index]
        }
        fftTransform(real, imag)
        val energy = DoubleArray(edges.size + 1)
        for (bin in 1 until (fftSize / 2)) {
            val frequency = (bin.toDouble() * sampleRate) / fftSize.toDouble()
            val power = real[bin] * real[bin] + imag[bin] * imag[bin]
            var band = edges.size
            for ((edgeIndex, edge) in edges.withIndex()) {
                if (frequency < edge) {
                    band = edgeIndex
                    break
                }
            }
            energy[band] += power
        }
        val total = energy.sum()
        if (total <= 0.0) return energy.toList()
        return energy.map { it / total }
    }

    private fun hannWindow(length: Int): DoubleArray {
        val denom = (length - 1).toDouble()
        return DoubleArray(length) { index ->
            0.5 * (1.0 - cos((2.0 * PI * index.toDouble()) / denom))
        }
    }

    private fun fftTransform(real: DoubleArray, imag: DoubleArray) {
        val length = real.size
        var index = 1
        var reversed = 0
        while (index < length) {
            var bit = length shr 1
            while ((reversed and bit) != 0) {
                reversed = reversed xor bit
                bit = bit shr 1
            }
            reversed = reversed xor bit
            if (index < reversed) {
                val tr = real[index]
                real[index] = real[reversed]
                real[reversed] = tr
                val ti = imag[index]
                imag[index] = imag[reversed]
                imag[reversed] = ti
            }
            index += 1
        }
        var size = 2
        while (size <= length) {
            val angle = (-2.0 * PI) / size.toDouble()
            val stepReal = cos(angle)
            val stepImag = sin(angle)
            val half = size shr 1
            var start = 0
            while (start < length) {
                var twiddleReal = 1.0
                var twiddleImag = 0.0
                for (offset in 0 until half) {
                    val evenReal = real[start + offset]
                    val evenImag = imag[start + offset]
                    val oddIndex = start + offset + half
                    val mixedReal = real[oddIndex] * twiddleReal - imag[oddIndex] * twiddleImag
                    val mixedImag = real[oddIndex] * twiddleImag + imag[oddIndex] * twiddleReal
                    real[oddIndex] = evenReal - mixedReal
                    imag[oddIndex] = evenImag - mixedImag
                    real[start + offset] = evenReal + mixedReal
                    imag[start + offset] = evenImag + mixedImag
                    val nextReal = twiddleReal * stepReal - twiddleImag * stepImag
                    twiddleImag = twiddleReal * stepImag + twiddleImag * stepReal
                    twiddleReal = nextReal
                }
                start += size
            }
            size = size shl 1
        }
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

    private data class DrumChunkCase(
        val spq: Int,
        val bpm: Int,
        val pickup: Int,
        val swing: Int,
        val hitSteps: List<Int>,
        val sampleRate: Double,
        val chunkFrames: Int,
    )

    private data class ObservedMargins(
        var maxRmsDB: Double = 0.0,
        var maxPeakDB: Double = 0.0,
        var maxBand: Double = 0.0,
    )

    private data class ObservedSongMargins(
        var maxPass: Double = 0.0,
        var maxHeadroomDB: Double = 0.0,
        var maxOnset: Double = 0.0,
        var maxWindowDB: Double = 0.0,
    )

    private data class ParityMiss(val excess: Double, val message: String)

    private data class LevelLimits(val rmsDB: Double, val peakDB: Double, val band: Double)

    private data class SpectrumMetrics(val rmsDB: Double, val peakDB: Double, val bands: List<Double>)

    private object ParityLimits {
        val TONAL = LevelLimits(rmsDB = 1.5, peakDB = 2.5, band = 0.08)
        val POLY_BLEP = LevelLimits(rmsDB = 2.0, peakDB = 2.5, band = 0.08)
        val NOISE = LevelLimits(rmsDB = 4.0, peakDB = 6.0, band = 0.15)
        val TONAL_DRUM_SOUNDS = setOf(0, 5, 6)
        const val HARMONIC_PEAK = 1e-5f
        const val BIQUAD_GAIN_DB = 0.5
        const val BIQUAD_GAIN_SEPARATION_DB = 4.0
        const val LINEAR_RESONANT_GAIN_DB = 21.6
        const val BANDPASS_PROBE_FREQUENCY = 1200.0
        const val LINEAR_BANDPASS_PROBE_DB = -13.1
        const val DECIBEL_BANDPASS_PROBE_DB = -5.0
        const val BIQUAD_STEADY_STATE = 0.02f
        const val BIQUAD_SETTLE_SAMPLES = 8000
        const val PASS_EQUALITY_SECONDS = 0.000_001
        const val PASS_SEPARATION_SECONDS = 0.01
        const val LOOP_PASS_COUNT = 2.25
        const val LOOP_ONSET_AMPLITUDE = 0.02f
        const val LOOP_FIRST_ONSET_SECONDS = 0.005
        const val LOOP_DRIFT_SECONDS = 0.002
        const val LOOP_PEAK_WINDOW_SECONDS = 0.02
        const val SINE_RMS_DB = 0.05
        const val SINE_BAND = 0.001
        const val SONG_PASS_SECONDS = 0.001
        const val SONG_HEADROOM_DB = 3.0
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
        val sampleRate: Double,
        val noteSeconds: Double,
        val captureSeconds: Double,
        val fftSize: Int,
        val fftOffsetSeconds: Double,
        val bandEdgesHz: List<Double>,
        val onsetThreshold: Double,
        val songSampleRate: Double,
        val songCaptureSeconds: Double,
        val songWindowSeconds: Double,
        val midiNote: Int,
        val tempoBPM: Int,
        val stepsPerQuarter: Int,
        val sineCheck: SineCheck,
        val instruments: List<InstrumentMetric>,
        val drums: List<DrumMetric>,
        val songs: List<SongMetric>,
    ) {
        @Serializable
        data class SineCheck(val frequency: Double, val rmsDB: Double, val bands: List<Double>)

        @Serializable
        data class InstrumentMetric(
            val index: Int,
            val noise: Boolean,
            val rmsDB: Double,
            val peakDB: Double,
            val bands: List<Double>,
        )

        @Serializable
        data class DrumMetric(val index: Int, val rmsDB: Double, val peakDB: Double, val bands: List<Double>)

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

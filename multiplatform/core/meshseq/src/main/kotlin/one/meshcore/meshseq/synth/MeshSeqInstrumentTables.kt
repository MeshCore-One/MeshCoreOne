package one.meshcore.meshseq.synth

private typealias Recipe = MeshSeqInstrumentRecipe
private typealias Env = MeshSeqRecipeEnvelope
private typealias Flt = MeshSeqRecipeFilter
private typealias Pitch = MeshSeqRecipePitchMod
private typealias Nz = MeshSeqRecipeNoise
private typealias Fx = MeshSeqRecipeEffects

private fun harm(vararg amps: Float): MeshSeqWaveform.Harmonics = MeshSeqWaveform.Harmonics(amps.toList())

private fun osc(ratio: Float, level: Float, detuneCents: Float = 0f): MeshSeqExtraOscillator =
    MeshSeqExtraOscillator(ratio = ratio, level = level, detuneCents = detuneCents)

object MeshSeqInstrumentTables {
    const val DEFAULT_VOICE_INDEX = 81
    const val INSTRUMENT_COUNT = 128

    val voicePhaseOffsets: DoubleArray = doubleArrayOf(
        0.0,
        0.5,
        0.25,
        0.75,
        0.125,
        0.625,
        0.375,
        0.875,
        0.0625,
        0.5625,
    )

    fun level(instrument: Int): Float {
        val index = if (instrument in instrumentLevels.indices) instrument else DEFAULT_VOICE_INDEX
        return instrumentLevels[index]
    }

    fun recipe(instrument: Int): MeshSeqInstrumentRecipe {
        val index = if (instrument in recipes.indices) instrument else DEFAULT_VOICE_INDEX
        return recipes[index]
    }

    val instrumentLevels: FloatArray = floatArrayOf(
        0.458f, 0.488f, 0.485f, 0.596f, 0.326f, 0.352f, 0.486f, 0.323f,
        0.435f, 0.495f, 0.416f, 0.398f, 0.52f, 0.647f, 0.52f, 0.528f,
        0.256f, 0.261f, 0.33f, 0.454f, 0.336f, 0.498f, 0.327f, 0.526f,
        0.488f, 0.437f, 0.404f, 0.409f, 0.558f, 0.278f, 0.167f, 0.564f,
        0.438f, 0.328f, 0.427f, 0.262f, 0.439f, 0.37f, 0.341f, 0.297f,
        0.297f, 0.302f, 0.333f, 0.423f, 0.433f, 0.423f, 0.366f, 0.507f,
        0.769f, 0.498f, 0.446f, 0.253f, 0.587f, 0.367f, 0.232f, 1.191f,
        0.309f, 0.311f, 0.302f, 1.015f, 0.241f, 0.595f, 0.414f, 0.534f,
        0.312f, 0.312f, 0.295f, 0.261f, 0.339f, 0.304f, 0.319f, 0.197f,
        0.212f, 0.218f, 0.223f, 0.209f, 0.21f, 0.232f, 0.197f, 0.202f,
        0.127f, 0.22f, 0.236f, 0.169f, 0.22f, 0.216f, 0.386f, 0.439f,
        0.357f, 0.435f, 0.595f, 0.52f, 0.284f, 0.349f, 0.339f, 0.161f,
        0.356f, 0.509f, 0.382f, 0.367f, 0.559f, 0.208f, 0.192f, 0.198f,
        0.372f, 0.6f, 0.473f, 0.437f, 0.456f, 0.458f, 0.297f, 0.352f,
        0.364f, 0.73f, 0.583f, 0.723f, 0.437f, 0.508f, 0.497f, 0.63f,
        2.702f, 1.473f, 0.63f, 0.205f, 0.375f, 1.248f, 0.889f, 0.684f,
    )

    val recipes: List<MeshSeqInstrumentRecipe> = recipesFirstHalf + recipesSecondHalf
}

private val recipesFirstHalf: List<Recipe> = listOf(
    Recipe(
        harm(1f, 0.5f, 0.33f, 0.22f, 0.15f, 0.1f, 0.07f),
        envelope = Env(0.002f, 0.8f, 0f, 0.15f),
        filter = Flt(8f, envAmount = 2f, envTime = 0.3f),
    ),
    Recipe(
        harm(1f, 0.7f, 0.5f, 0.42f, 0.33f, 0.26f, 0.2f, 0.15f),
        listOf(osc(1f, 0.3f, 4f)),
        Env(0.002f, 0.5f, 0f, 0.1f),
        Flt(14f, envAmount = 2f, envTime = 0.15f),
    ),
    Recipe(
        harm(1f, 0.6f, 0.4f, 0.3f, 0.2f),
        listOf(osc(1f, 0.5f, 7f)),
        Env(0.002f, 0.9f, 0.05f, 0.15f),
        Flt(6f, envAmount = 3f, envTime = 0.25f),
    ),
    Recipe(harm(1f, 0.6f, 0.45f, 0.3f, 0.2f, 0.12f), listOf(osc(1f, 1f, 24f)), Env(0.002f, 0.6f, 0f, 0.1f), Flt(9f)),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(1f, 0.4f, 3f)),
        Env(0.002f, 1.1f, 0.08f, 0.2f),
        effects = Fx(tremoloRateHz = 4.5f, tremoloDepth = 0.3f, fmRatio = 1f, fmIndex = 3.2f, fmDecay = 0.45f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(1f, 0.6f, 4f)),
        Env(0.002f, 0.9f, 0.05f, 0.2f),
        effects = Fx(fmRatio = 14f, fmIndex = 1.6f, fmDecay = 0.12f),
    ),
    Recipe(
        harm(0.6f, 1f, 0.85f, 0.7f, 0.6f, 0.5f, 0.42f, 0.36f, 0.3f, 0.25f),
        envelope = Env(0.003f, 0.45f, 0f, 0.08f),
        filter = Flt(14f),
    ),
    Recipe(
        MeshSeqWaveform.Square,
        envelope = Env(0.001f, 0.22f, 0f, 0.04f),
        filter = Flt(3f, resonance = 7f, envAmount = 4f, envTime = 0.07f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        envelope = Env(0.002f, 0.55f, 0f, 0.2f),
        effects = Fx(fmRatio = 4f, fmIndex = 1.1f, fmDecay = 0.3f),
    ),
    Recipe(MeshSeqWaveform.Sine, listOf(osc(2.76f, 0.5f), osc(5.4f, 0.25f)), Env(0.001f, 0.9f, 0f, 0.3f)),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(4f, 0.3f)),
        Env(0.001f, 0.45f, 0f, 0.15f),
        effects = Fx(partialRatio = 8f, partialLevel = 0.25f, partialDecay = 0.05f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(4f, 0.15f)),
        Env(0.002f, 1.6f, 0f, 0.4f),
        effects = Fx(tremoloRateHz = 5.5f, tremoloDepth = 0.55f),
    ),
    Recipe(MeshSeqWaveform.Sine, listOf(osc(4f, 0.4f), osc(10f, 0.1f)), Env(0.001f, 0.25f, 0f, 0.1f)),
    Recipe(MeshSeqWaveform.Sine, listOf(osc(3f, 0.5f), osc(6f, 0.25f)), Env(0.001f, 0.12f, 0f, 0.06f)),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(2f, 0.6f), osc(3f, 0.5f), osc(4.2f, 0.4f), osc(5.4f, 0.3f)),
        Env(0.002f, 2f, 0f, 0.6f),
    ),
    Recipe(
        harm(1f, 0.7f, 0.6f, 0.5f, 0.4f, 0.3f),
        listOf(osc(1f, 0.7f, 6f), osc(2.01f, 0.4f)),
        Env(0.001f, 0.7f, 0f, 0.15f),
        Flt(10f, envAmount = 4f, envTime = 0.05f),
    ),
    Recipe(harm(1f, 1f, 0.8f, 0f, 0.6f, 0f, 0f, 0.5f), envelope = Env(0.005f, 0.1f, 1f, 0.05f)),
    Recipe(
        harm(1f, 0.8f, 0.5f),
        envelope = Env(0.003f, 0.1f, 0.9f, 0.04f),
        effects = Fx(partialRatio = 3f, partialLevel = 0.9f, partialDecay = 0.15f),
    ),
    Recipe(
        harm(1f, 1f, 1f, 0.5f, 0.8f, 0.4f, 0.3f, 0.6f),
        envelope = Env(0.004f, 0.1f, 1f, 0.06f),
        effects = Fx(tremoloRateHz = 6.5f, tremoloDepth = 0.3f, drive = 1.5f),
    ),
    Recipe(
        harm(1f, 0.5f, 1f, 0.3f, 0.7f, 0.2f, 0.5f, 0.4f),
        listOf(osc(0.5f, 0.6f), osc(2f, 0.4f)),
        Env(0.08f, 0.3f, 1f, 0.5f),
    ),
    Recipe(
        harm(1f, 0.8f, 0.6f, 0.5f, 0.4f, 0.3f),
        envelope = Env(0.05f, 0.2f, 0.9f, 0.15f),
        filter = Flt(4f),
        effects = Fx(tremoloRateHz = 4f, tremoloDepth = 0.12f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 1f, 10f)),
        Env(0.04f, 0.2f, 0.9f, 0.1f),
        Flt(5f),
        effects = Fx(tremoloRateHz = 6f, tremoloDepth = 0.15f),
    ),
    Recipe(
        harm(1f, 0.95f, 0.8f, 0.7f, 0.55f, 0.45f, 0.4f, 0.3f, 0.25f, 0.2f, 0.15f),
        envelope = Env(0.025f, 0.2f, 0.9f, 0.08f),
        filter = Flt(7f, resonance = 2.5f),
        pitchMod = Pitch(5f, 12f, 0.25f),
        noise = Nz(0.05f, 0.3f, 4f),
        effects = Fx(drive = 1.5f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 1f, -12f), osc(2f, 0.5f, 8f)),
        Env(0.03f, 0.2f, 0.9f, 0.1f),
        Flt(4f),
    ),
    Recipe(
        MeshSeqWaveform.Triangle,
        envelope = Env(0.002f, 0.6f, 0f, 0.1f),
        filter = Flt(4f, envAmount = 3f, envTime = 0.1f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 0.4f, 5f)),
        Env(0.002f, 0.7f, 0f, 0.1f),
        Flt(6f, envAmount = 4f, envTime = 0.08f),
    ),
    Recipe(
        harm(1f, 0.7f, 0.5f, 0.35f, 0.2f, 0.12f),
        envelope = Env(0.003f, 0.55f, 0.25f, 0.1f),
        filter = Flt(2.2f, resonance = 2f, envAmount = 2f, envTime = 0.06f),
        noise = Nz(0.12f, 0.02f, 5f),
    ),
    Recipe(harm(1f, 0.3f, 0.5f, 0.2f, 0.3f, 0.1f), envelope = Env(0.002f, 0.8f, 0.1f, 0.1f), filter = Flt(5f)),
    Recipe(harm(1f, 0.6f, 0.4f), envelope = Env(0.001f, 0.12f, 0f, 0.04f), filter = Flt(2f, resonance = 1f)),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 0.8f, 10f), osc(2f, 0.3f)),
        Env(0.003f, 0.5f, 0.7f, 0.1f),
        Flt(6f),
        effects = Fx(drive = 3f),
    ),
    Recipe(
        MeshSeqWaveform.Square,
        listOf(osc(1.4983f, 0.6f)),
        Env(0.003f, 0.5f, 0.8f, 0.1f),
        Flt(5f),
        effects = Fx(drive = 6f),
    ),
    Recipe(MeshSeqWaveform.Sine, listOf(osc(2f, 1f), osc(4f, 0.4f)), Env(0.002f, 0.9f, 0f, 0.2f)),
    Recipe(MeshSeqWaveform.Triangle, envelope = Env(0.01f, 0.6f, 0.1f, 0.08f), filter = Flt(2f)),
    Recipe(harm(1f, 0.6f, 0.3f, 0.1f), envelope = Env(0.008f, 0.7f, 0.4f, 0.08f), filter = Flt(2.5f)),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.002f, 0.5f, 0.3f, 0.06f),
        filter = Flt(4f, envAmount = 2f, envTime = 0.05f),
    ),
    Recipe(harm(1f, 0.3f), envelope = Env(0.03f, 0.4f, 0.7f, 0.1f), pitchMod = Pitch(5f, 8f, 0.3f, -0.5f, 0.06f)),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.001f, 0.3f, 0.2f, 0.05f),
        filter = Flt(6f, envAmount = 6f, envTime = 0.04f),
        noise = Nz(0.25f, 0.02f, 6f),
    ),
    Recipe(
        MeshSeqWaveform.Square,
        envelope = Env(0.001f, 0.25f, 0.15f, 0.05f),
        filter = Flt(5f, resonance = 4f, envAmount = 5f, envTime = 0.03f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.002f, 0.3f, 0.5f, 0.06f),
        filter = Flt(2f, resonance = 6f, envAmount = 6f, envTime = 0.12f),
    ),
    Recipe(
        MeshSeqWaveform.Square,
        listOf(osc(1f, 0.8f, 12f)),
        Env(0.003f, 0.4f, 0.6f, 0.08f),
        Flt(3f, resonance = 3f, envAmount = 3f, envTime = 0.2f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.05f, 0.3f, 0.9f, 0.15f),
        filter = Flt(6f),
        pitchMod = Pitch(6f, 20f, 0.2f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.09f, 0.3f, 0.9f, 0.18f),
        filter = Flt(3.5f),
        pitchMod = Pitch(5f, 12f, 0.3f),
        noise = Nz(0.04f, 0.3f, 4f),
    ),
    Recipe(
        harm(1f, 0.8f, 0.7f, 0.5f, 0.4f, 0.3f, 0.2f),
        envelope = Env(0.12f, 0.3f, 0.9f, 0.2f),
        filter = Flt(2.2f, resonance = 1.5f),
        pitchMod = Pitch(4.6f, 14f, 0.35f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(0.5f, 0.3f)),
        Env(0.15f, 0.3f, 0.9f, 0.2f),
        Flt(1.5f),
        Pitch(4.2f, 7f, 0.3f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.05f, 0.3f, 0.9f, 0.15f),
        filter = Flt(4f),
        effects = Fx(tremoloRateHz = 12f, tremoloDepth = 0.7f),
    ),
    Recipe(harm(1f, 0.6f, 0.3f, 0.2f), envelope = Env(0.001f, 0.25f, 0f, 0.05f), filter = Flt(3f)),
    Recipe(
        harm(1f, 0.4f, 0.2f, 0.1f),
        listOf(osc(2f, 0.2f)),
        Env(0.002f, 1.3f, 0f, 0.3f),
        Flt(8f, envAmount = 3f, envTime = 0.05f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(1.5f, 0.5f), osc(2f, 0.3f)),
        Env(0.002f, 0.9f, 0f, 0.3f),
        pitchMod = Pitch(bendSemitones = 0.4f, bendTime = 0.08f),
        noise = Nz(0.3f, 0.06f, 2f),
    ),
    Recipe(MeshSeqWaveform.Sawtooth, listOf(osc(1f, 1f, 9f), osc(1f, 1f, -9f)), Env(0.25f, 0.3f, 0.9f, 0.4f), Flt(4f)),
    Recipe(MeshSeqWaveform.Sawtooth, listOf(osc(1f, 1f, 5f), osc(1f, 1f, -5f)), Env(0.05f, 0.3f, 0.9f, 0.4f), Flt(3f)),
    Recipe(MeshSeqWaveform.Sawtooth, listOf(osc(1f, 1f, 14f)), Env(0.15f, 0.3f, 0.9f, 0.3f), Flt(5f)),
    Recipe(
        MeshSeqWaveform.Square,
        listOf(osc(1f, 1f, 12f)),
        Env(0.04f, 0.3f, 0.9f, 0.35f),
        Flt(3f),
        effects = Fx(tremoloRateHz = 3f, tremoloDepth = 0.15f),
    ),
    Recipe(
        harm(1f, 0.8f, 0.9f, 0.6f, 0.4f, 0.5f, 0.3f, 0.2f),
        listOf(osc(1f, 1f, 8f)),
        Env(0.2f, 0.3f, 0.9f, 0.3f),
        Flt(3f),
        Pitch(5f, 10f, 0.3f),
    ),
    Recipe(
        harm(1f, 0.3f, 0.1f, 0.05f),
        listOf(osc(1f, 1f, 6f)),
        Env(0.2f, 0.3f, 0.9f, 0.3f),
        pitchMod = Pitch(5f, 8f, 0.3f),
    ),
    Recipe(
        MeshSeqWaveform.Square,
        listOf(osc(1f, 0.7f, 9f)),
        Env(0.06f, 0.3f, 0.9f, 0.2f),
        Flt(3f, resonance = 10f),
        Pitch(5.5f, 14f, 0.15f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1.5f, 0.7f), osc(2f, 0.8f), osc(0.5f, 0.6f)),
        Env(0.002f, 0.25f, 0f, 0.1f),
        Flt(8f),
        noise = Nz(0.4f, 0.08f, 4f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.03f, 0.3f, 0.85f, 0.08f),
        filter = Flt(4f, envAmount = 3f, envTime = 0.06f),
        pitchMod = Pitch(5.5f, 10f, 0.3f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.05f, 0.3f, 0.85f, 0.1f),
        filter = Flt(2.5f, envAmount = 2f, envTime = 0.1f),
        pitchMod = Pitch(bendSemitones = -1f, bendTime = 0.05f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.06f, 0.3f, 0.9f, 0.1f),
        filter = Flt(1.5f, envAmount = 1.5f, envTime = 0.1f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.02f, 0.3f, 0.85f, 0.08f),
        filter = Flt(3f, isBandpass = true, resonance = 4f),
    ),
    Recipe(
        harm(1f, 0.5f, 0.3f, 0.15f),
        envelope = Env(0.08f, 0.3f, 0.9f, 0.15f),
        filter = Flt(2f),
        pitchMod = Pitch(4.5f, 6f, 0.4f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 1f, 10f), osc(0.5f, 0.5f)),
        Env(0.05f, 0.3f, 0.85f, 0.1f),
        Flt(3.5f, envAmount = 2.5f, envTime = 0.08f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 1f, 15f)),
        Env(0.01f, 0.3f, 0.8f, 0.1f),
        Flt(2f, resonance = 3f, envAmount = 5f, envTime = 0.25f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 1f, -12f), osc(0.5f, 0.35f)),
        Env(0.03f, 0.4f, 0.8f, 0.15f),
        Flt(2.2f, resonance = 1.8f, envAmount = -0.75f, envTime = 0.12f),
    ),
)

private val recipesSecondHalf: List<Recipe> = listOf(
    Recipe(
        harm(1f, 0.9f, 0.8f, 0.6f, 0.5f, 0.4f, 0.3f),
        envelope = Env(0.03f, 0.3f, 0.9f, 0.08f),
        filter = Flt(6f),
        pitchMod = Pitch(5.8f, 16f, 0.15f),
        noise = Nz(0.03f, 0.3f, 4f),
        effects = Fx(drive = 1.3f),
    ),
    Recipe(
        harm(1f, 0.8f, 0.7f, 0.5f, 0.35f, 0.25f),
        envelope = Env(0.03f, 0.3f, 0.9f, 0.1f),
        filter = Flt(5f),
        pitchMod = Pitch(5.5f, 16f, 0.25f),
        noise = Nz(0.03f, 0.3f, 3f),
    ),
    Recipe(
        harm(1f, 0.9f, 0.6f, 0.5f, 0.4f, 0.3f, 0.25f),
        envelope = Env(0.035f, 0.3f, 0.9f, 0.1f),
        filter = Flt(4f),
        pitchMod = Pitch(5.2f, 14f, 0.25f),
        noise = Nz(0.05f, 0.3f, 3f),
        effects = Fx(drive = 1.2f),
    ),
    Recipe(
        harm(1f, 0.9f, 0.7f, 0.5f, 0.4f),
        envelope = Env(0.04f, 0.3f, 0.9f, 0.1f),
        filter = Flt(2f),
        pitchMod = Pitch(4.5f, 10f, 0.3f),
        noise = Nz(0.06f, 0.3f, 2f),
        effects = Fx(drive = 1.8f),
    ),
    Recipe(
        harm(0.2f, 1f, 1f, 0.7f, 0.5f, 0.3f, 0.2f),
        envelope = Env(0.03f, 0.3f, 0.9f, 0.08f),
        filter = Flt(7f, resonance = 3f),
        pitchMod = Pitch(5.5f, 10f, 0.2f),
    ),
    Recipe(harm(0.8f, 1f, 0.5f, 0.25f, 0.1f), envelope = Env(0.04f, 0.3f, 0.9f, 0.1f), pitchMod = Pitch(5f, 9f, 0.25f)),
    Recipe(
        harm(0.3f, 1f, 1f, 0.9f, 0.7f, 0.5f, 0.4f),
        envelope = Env(0.04f, 0.3f, 0.9f, 0.1f),
        filter = Flt(2f, resonance = 2f),
        noise = Nz(0.04f, 0.3f, 2f),
        effects = Fx(drive = 1.5f),
    ),
    Recipe(
        harm(1f, 0f, 0.5f, 0f, 0.3f, 0f, 0.15f, 0f, 0.1f),
        envelope = Env(0.03f, 0.3f, 0.9f, 0.08f),
        filter = Flt(5f),
    ),
    Recipe(
        harm(1f, 0.15f),
        envelope = Env(0.02f, 0.3f, 0.9f, 0.06f),
        pitchMod = Pitch(6f, 12f, 0.2f),
        noise = Nz(0.08f, 0.5f, 4f),
    ),
    Recipe(
        harm(1f, 0.25f, 0.1f),
        envelope = Env(0.05f, 0.3f, 0.9f, 0.1f),
        pitchMod = Pitch(5f, 10f, 0.3f),
        noise = Nz(0.1f, 0.5f, 3f),
    ),
    Recipe(harm(1f, 0.3f, 0.2f, 0.05f), envelope = Env(0.02f, 0.3f, 0.9f, 0.06f), noise = Nz(0.05f, 0.04f, 5f)),
    Recipe(MeshSeqWaveform.Sine, envelope = Env(0.06f, 0.3f, 0.9f, 0.12f), noise = Nz(0.2f, 0.5f, 2f)),
    Recipe(
        MeshSeqWaveform.Sine,
        envelope = Env(0.08f, 0.3f, 0.8f, 0.15f),
        filter = Flt(1.5f),
        noise = Nz(0.3f, 0.6f, 1.2f),
    ),
    Recipe(
        harm(1f, 0.3f),
        envelope = Env(0.1f, 0.3f, 0.9f, 0.15f),
        pitchMod = Pitch(4f, 20f, 0.2f, -0.8f, 0.15f),
        noise = Nz(0.25f, 0.4f, 2f),
    ),
    Recipe(MeshSeqWaveform.Sine, envelope = Env(0.01f, 0.3f, 0.95f, 0.05f), pitchMod = Pitch(6f, 25f, 0.1f)),
    Recipe(harm(1f, 0.1f, 0.05f), envelope = Env(0.03f, 0.3f, 0.9f, 0.08f), pitchMod = Pitch(5f, 6f, 0.3f)),
    Recipe(MeshSeqWaveform.Square, envelope = Env(0.003f, 0.3f, 1f, 0.02f)),
    Recipe(MeshSeqWaveform.Sawtooth, envelope = Env(0.003f, 0.3f, 1f, 0.03f)),
    Recipe(
        harm(1f, 0.5f, 0.2f),
        envelope = Env(0.01f, 0.3f, 0.95f, 0.05f),
        pitchMod = Pitch(5.5f, 8f, 0.2f),
        noise = Nz(0.08f, 0.5f, 3f),
    ),
    Recipe(
        MeshSeqWaveform.Square,
        envelope = Env(0.005f, 0.3f, 0.9f, 0.05f),
        filter = Flt(4f),
        noise = Nz(0.5f, 0.04f, 4f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 0.6f, 8f)),
        Env(0.003f, 0.3f, 0.9f, 0.05f),
        Flt(6f),
        effects = Fx(drive = 3f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.02f, 0.3f, 0.9f, 0.08f),
        filter = Flt(2f, resonance = 10f),
        pitchMod = Pitch(5f, 12f, 0.2f),
    ),
    Recipe(MeshSeqWaveform.Sawtooth, listOf(osc(1.4983f, 0.8f)), Env(0.003f, 0.3f, 1f, 0.03f), Flt(5f)),
    Recipe(MeshSeqWaveform.Sawtooth, listOf(osc(0.5f, 0.8f)), Env(0.003f, 0.3f, 1f, 0.03f), Flt(5f)),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(2f, 0.4f), osc(3f, 0.2f)),
        Env(0.015f, 0.5f, 0.8f, 0.6f),
        effects = Fx(fmRatio = 2f, fmIndex = 1.2f, fmDecay = 0.8f),
    ),
    Recipe(MeshSeqWaveform.Sawtooth, listOf(osc(1f, 1f, 8f)), Env(0.05f, 0.5f, 0.9f, 0.6f), Flt(1.5f)),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 1f, 12f), osc(1f, 1f, -12f)),
        Env(0.1f, 0.5f, 0.8f, 0.5f),
        Flt(3f, envAmount = 2f, envTime = 0.5f),
    ),
    Recipe(
        harm(1f, 0.8f, 0.9f, 0.6f, 0.4f, 0.5f, 0.3f),
        listOf(osc(1f, 1f, 7f)),
        Env(0.06f, 0.5f, 0.9f, 0.7f),
        pitchMod = Pitch(4f, 8f, 0.5f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.06f, 0.5f, 0.9f, 0.5f),
        filter = Flt(2f, envAmount = 1.5f, envTime = 0.8f),
        pitchMod = Pitch(3f, 6f, 0.5f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(2.01f, 0.6f), osc(3.47f, 0.4f), osc(5.3f, 0.3f)),
        Env(0.025f, 0.5f, 0.9f, 0.7f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(2f, 0.5f), osc(4f, 0.25f)),
        Env(0.05f, 0.5f, 0.9f, 0.8f),
        effects = Fx(tremoloRateHz = 3f, tremoloDepth = 0.3f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.03f, 0.5f, 0.9f, 0.6f),
        filter = Flt(1f, resonance = 3.5f, envAmount = 6f, envTime = 1.2f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        envelope = Env(0.005f, 0.4f, 0.3f, 0.3f),
        noise = Nz(0.3f, 0.3f, 3f),
        effects = Fx(fmRatio = 7.1f, fmIndex = 3f, fmDecay = 0.05f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(1f, 1f, 10f), osc(0.5f, 0.6f, -6f)),
        Env(0.06f, 0.5f, 0.9f, 0.9f),
        Flt(2f),
        Pitch(2f, 8f, 0.4f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(3f, 0.3f)),
        Env(0.002f, 1f, 0.1f, 0.4f),
        effects = Fx(fmRatio = 7f, fmIndex = 2f, fmDecay = 0.4f),
    ),
    Recipe(
        MeshSeqWaveform.Triangle,
        listOf(osc(2f, 0.5f)),
        Env(0.035f, 0.5f, 0.9f, 0.6f),
        Flt(3f),
        effects = Fx(tremoloRateHz = 2f, tremoloDepth = 0.4f),
    ),
    Recipe(MeshSeqWaveform.Sawtooth, listOf(osc(2f, 0.5f), osc(4f, 0.25f)), Env(0.2f, 0.5f, 0.9f, 0.6f), Flt(10f)),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.2f, 0.5f, 0.9f, 0.5f),
        filter = Flt(2f, resonance = 12f),
        pitchMod = Pitch(3f, 60f, 0f),
    ),
    Recipe(
        MeshSeqWaveform.Square,
        envelope = Env(0.005f, 0.4f, 0.5f, 0.2f),
        filter = Flt(3f),
        effects = Fx(echoDelay = 0.18f, echoFeedback = 0.45f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        envelope = Env(0.02f, 0.5f, 0.8f, 0.4f),
        pitchMod = Pitch(bendSemitones = 2f, bendTime = 0.3f),
        effects = Fx(fmRatio = 0.5f, fmIndex = 6f, fmDecay = 0.6f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(2f, 0.3f, 3f)),
        Env(0.002f, 1.2f, 0.1f, 0.3f),
        Flt(8f, resonance = 5f, envAmount = 4f, envTime = 0.2f),
        Pitch(bendSemitones = 0.3f, bendTime = 0.1f),
    ),
    Recipe(
        harm(1f, 0.85f, 0.9f, 0.6f, 0.7f, 0.5f, 0.5f, 0.4f, 0.35f, 0.3f, 0.25f, 0.2f),
        envelope = Env(0.008f, 0.3f, 0f, 0.05f),
        filter = Flt(9f, resonance = 2.5f),
        pitchMod = Pitch(bendSemitones = 0.12f, bendTime = 0.03f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.001f, 0.3f, 0f, 0.05f),
        filter = Flt(6f, resonance = 6f),
        noise = Nz(0.25f, 0.02f, 8f),
    ),
    Recipe(
        harm(1f, 0.4f),
        envelope = Env(0.002f, 0.7f, 0f, 0.2f),
        pitchMod = Pitch(bendSemitones = 0.5f, bendTime = 0.02f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        envelope = Env(0.001f, 0.5f, 0f, 0.2f),
        effects = Fx(fmRatio = 5.4f, fmIndex = 1.5f, fmDecay = 0.05f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        listOf(osc(0.5f, 0.4f), osc(1f, 0.5f, 6f)),
        Env(0.02f, 0.3f, 1f, 0.1f),
        Flt(6f, resonance = 2f),
    ),
    Recipe(
        MeshSeqWaveform.Sawtooth,
        envelope = Env(0.03f, 0.3f, 0.9f, 0.08f),
        filter = Flt(7f),
        pitchMod = Pitch(6.5f, 25f, 0.05f, -0.3f, 0.04f),
        noise = Nz(0.05f, 0.2f, 5f),
    ),
    Recipe(
        harm(0.3f, 1f, 1f, 0.8f, 0.6f, 0.5f),
        envelope = Env(0.03f, 0.3f, 0.9f, 0.08f),
        filter = Flt(6f),
        pitchMod = Pitch(6f, 20f, 0.1f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        envelope = Env(0.001f, 0.8f, 0f, 0.3f),
        effects = Fx(fmRatio = 8f, fmIndex = 2f, fmDecay = 0.3f),
    ),
    Recipe(MeshSeqWaveform.Triangle, listOf(osc(2.3f, 0.5f)), Env(0.001f, 0.2f, 0f, 0.08f)),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(2f, 0.5f), osc(3.9f, 0.3f)),
        Env(0.002f, 0.5f, 0f, 0.2f),
        pitchMod = Pitch(bendSemitones = 0.2f, bendTime = 0.02f),
    ),
    Recipe(MeshSeqWaveform.Sine, listOf(osc(2.6f, 0.5f)), Env(0.001f, 0.06f, 0f, 0.03f)),
    Recipe(
        MeshSeqWaveform.Sine,
        envelope = Env(0.001f, 0.5f, 0f, 0.2f),
        pitchMod = Pitch(bendSemitones = 1f, bendTime = 0.05f),
        noise = Nz(0.5f, 0.05f, 2f),
    ),
    Recipe(
        MeshSeqWaveform.Sine,
        listOf(osc(1.6f, 0.3f)),
        Env(0.001f, 0.35f, 0f, 0.15f),
        pitchMod = Pitch(bendSemitones = 0.5f, bendTime = 0.1f),
    ),
    Recipe(
        MeshSeqWaveform.Triangle,
        envelope = Env(0.001f, 0.3f, 0f, 0.1f),
        pitchMod = Pitch(bendSemitones = 1f, bendTime = 0.2f),
    ),
    Recipe(
        envelope = Env(0.01f, 0.3f, 1f, 0.05f, isReverse = true),
        filter = Flt(12f),
        noise = Nz(isPitchedNoise = true),
    ),
    Recipe(
        envelope = Env(0.002f, 0.1f, 0f, 0.05f),
        filter = Flt(2f, isBandpass = true, resonance = 2f),
        pitchMod = Pitch(bendSemitones = 1f, bendTime = 0.08f),
        noise = Nz(isPitchedNoise = true),
    ),
    Recipe(
        envelope = Env(0.05f, 0.3f, 0.8f, 0.15f),
        filter = Flt(1f, isBandpass = true, resonance = 1f),
        noise = Nz(isPitchedNoise = true),
    ),
    Recipe(
        envelope = Env(0.06f, 0.5f, 0.9f, 0.6f),
        filter = Flt(4f),
        noise = Nz(isPitchedNoise = true),
        effects = Fx(tremoloRateHz = 0.3f, tremoloDepth = 0.6f),
    ),
    Recipe(MeshSeqWaveform.Sine, envelope = Env(0.005f, 0.3f, 0.9f, 0.05f), pitchMod = Pitch(12f, 200f, 0f, 5f, 0.05f)),
    Recipe(
        MeshSeqWaveform.Square,
        listOf(osc(1.25f, 0.6f)),
        Env(0.005f, 0.3f, 0.9f, 0.05f),
        Flt(4f),
        effects = Fx(tremoloRateHz = 20f, tremoloDepth = 1f),
    ),
    Recipe(
        envelope = Env(0.1f, 0.3f, 0.9f, 0.2f),
        filter = Flt(1f),
        noise = Nz(isPitchedNoise = true),
        effects = Fx(tremoloRateHz = 12f, tremoloDepth = 1f),
    ),
    Recipe(
        envelope = Env(0.05f, 0.3f, 0.9f, 0.3f),
        filter = Flt(3f, isBandpass = true, resonance = 0.7f),
        noise = Nz(isPitchedNoise = true),
        effects = Fx(tremoloRateHz = 17f, tremoloDepth = 0.8f),
    ),
    Recipe(envelope = Env(0.001f, 0.3f, 0f, 0.1f), filter = Flt(6f), noise = Nz(isPitchedNoise = true)),
)

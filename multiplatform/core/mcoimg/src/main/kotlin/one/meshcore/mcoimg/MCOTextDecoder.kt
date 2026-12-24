package one.meshcore.mcoimg

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TEXT_VERSION = 1
private const val BITS_PER_BYTE = 8
private const val BYTE_MASK = 0xFF
private const val SHORT_BITS = 3
private const val HEADER_ESCAPE = 7
private const val MAX_READ_BITS = 31
private const val TEXT_MODELS_RESOURCE = "/one/meshcore/mcoimg/text_models.json"
private const val LANGUAGE_BITS = 3
private const val LANGUAGE_ESCAPE = 7
private const val GLOBAL_LANGUAGE_NONE = 255
private const val SYMBOL_BITS = 5
private const val EXTENDED_BITS = 3
private const val BYTE_BITS = 8
private const val RAW_PADDING_BITS = 4
private const val PREDICTION_COUNT = 4
private const val SPACE_RUNE = 0x20
private const val LINE_FEED_RUNE = 0x0A
private const val MAXIMUM_PREFIX_LENGTH = 6
private const val TOP4_RANK_THREE = 3
private const val TOKEN_TOP4 = 0
private const val TOKEN_PRIMARY = 1
private const val TOKEN_PUNCTUATION = 2
private const val TOKEN_EXTENSION = 3
private const val TOKEN_SHIFT = 4
private const val TOKEN_SWITCH_LANGUAGE = 5
private const val EXT_SET_LANGUAGE = 0
private const val EXT_RESET = 1
private const val EXT_RAW_UTF8 = 2
private const val EXT_TOGGLE_CAPITALS = 3
private const val MAX_UNICODE_SCALAR = 0x10FFFF
private const val SURROGATE_START = 0xD800
private const val SURROGATE_END = 0xDFFF
private const val SUPPLEMENTARY_OFFSET = 0x10000
private const val HIGH_SURROGATE_BASE = 0xD800
private const val LOW_SURROGATE_BASE = 0xDC00
private const val LOW_SURROGATE_MASK = 0x3FF
private const val SURROGATE_SHIFT = 10

internal class MCOTextDecoder(data: ByteArray, bitLength: Int) {
    private enum class Context { START, PUNCTUATION, SYMBOL }

    private val reader = MCOTextBitReader(data, bitLength)
    private var languageA = 0
    private var languageB: Int? = null
    private var language = 0
    private var context = Context.START
    private var previous: Int? = null
    private var shift = false
    private var capitals = false
    private val output = StringBuilder()

    fun decode(): String {
        if (reader.headerField() != TEXT_VERSION) throw MCOImageCodecException.Unsupported
        val generation = reader.headerField()
        val first = reader.read(LANGUAGE_BITS)
        val second = reader.read(LANGUAGE_BITS)
        if (first == LANGUAGE_ESCAPE && second == 1) {
            requireDamaged(reader.read(RAW_PADDING_BITS) == 0 && reader.remaining % BYTE_BITS == 0)
            return decodeUtf8(reader.remaining / BYTE_BITS)
        }
        decodeLanguagePair(first, second)
        if (generation != MCOTextModels.GENERATION) throw MCOImageCodecException.Unsupported
        language = languageA
        while (reader.remaining > 0) {
            decodeToken()
        }
        requireDamaged(!shift)
        return output.toString()
    }

    private fun decodeLanguagePair(first: Int, second: Int) {
        if (first == LANGUAGE_ESCAPE) {
            requireDamaged(second == 0)
            languageA = reader.read(BYTE_BITS)
            val partner = reader.read(BYTE_BITS)
            languageB = if (partner == GLOBAL_LANGUAGE_NONE) null else partner
        } else {
            languageA = first
            languageB = if (second == LANGUAGE_ESCAPE) null else second
        }
        val b = languageB
        requireDamaged(languageA in MCOTextModels.all.indices && (b == null || b in MCOTextModels.all.indices))
    }

    private fun decodeToken() {
        val model = MCOTextModels.all[language]
        when (tokenPrefix()) {
            TOKEN_TOP4 -> decodeTop4(model)
            TOKEN_PRIMARY -> {
                val index = reader.read(SYMBOL_BITS)
                requireDamaged(index in model.primary.indices)
                emit(model.primary[index], model)
            }
            TOKEN_PUNCTUATION -> decodePunctuation()
            TOKEN_EXTENSION -> {
                val index = reader.read(SYMBOL_BITS)
                requireDamaged(index in model.extensionSymbols.indices)
                emit(model.extensionSymbols[index], model)
            }
            TOKEN_SHIFT -> {
                requireDamaged(!shift)
                shift = true
            }
            TOKEN_SWITCH_LANGUAGE -> {
                requireNoShift()
                val partner = languageB
                requireDamaged(partner != null && (language == languageA || language == partner))
                language = if (language == languageA) partner!! else languageA
                reset()
            }
            else -> decodeExtended()
        }
    }

    private fun decodeTop4(model: MCOTextModel) {
        val rank = top4Rank()
        val symbolIndex =
            when (context) {
                Context.START -> model.start[rank]
                Context.PUNCTUATION -> model.punctuationStart[rank]
                Context.SYMBOL -> {
                    val prev = previous ?: throw MCOImageCodecException.Damaged
                    val index = model.symbols.indexOf(prev)
                    if (index < 0) throw MCOImageCodecException.Damaged
                    model.top4[index * PREDICTION_COUNT + rank]
                }
            }
        emit(model.symbols[symbolIndex], model)
    }

    private fun decodePunctuation() {
        requireNoShift()
        val rune = MCOTextModels.punctuation[reader.read(SYMBOL_BITS)]
        appendCodePoint(rune)
        when (rune) {
            LINE_FEED_RUNE -> reset()
            SPACE_RUNE -> if (context != Context.SYMBOL) reset()
            else -> {
                context = Context.PUNCTUATION
                previous = null
            }
        }
    }

    private fun tokenPrefix(): Int {
        for (count in 0 until MAXIMUM_PREFIX_LENGTH) {
            if (!reader.bit()) return count
        }
        return MAXIMUM_PREFIX_LENGTH
    }

    private fun top4Rank(): Int = when {
        !reader.bit() -> 0
        !reader.bit() -> 1
        reader.bit() -> TOP4_RANK_THREE
        else -> 2
    }

    private fun decodeExtended() {
        requireNoShift()
        when (reader.read(EXTENDED_BITS)) {
            EXT_SET_LANGUAGE -> {
                val next = reader.read(BYTE_BITS)
                if (next !in MCOTextModels.all.indices) throw MCOImageCodecException.Damaged
                language = next
                reset()
            }
            EXT_RESET -> reset()
            EXT_RAW_UTF8 -> {
                val count = reader.read(SYMBOL_BITS) + 1
                output.append(decodeUtf8(count))
                reset()
            }
            EXT_TOGGLE_CAPITALS -> capitals = !capitals
            else -> throw MCOImageCodecException.Damaged
        }
    }

    private fun emit(rune: Int, model: MCOTextModel) {
        val uppercase = model.uppercase[rune]
        if (shift && uppercase == null) throw MCOImageCodecException.Damaged
        val resolved = if (uppercase != null && capitals != shift) uppercase else rune
        appendCodePoint(resolved)
        context = Context.SYMBOL
        previous = rune
        shift = false
    }

    private fun appendCodePoint(rune: Int) {
        if (rune < 0 || rune > MAX_UNICODE_SCALAR || rune in SURROGATE_START..SURROGATE_END) {
            throw MCOImageCodecException.Damaged
        }
        if (rune <= Char.MAX_VALUE.code) {
            output.append(rune.toChar())
        } else {
            val offset = rune - SUPPLEMENTARY_OFFSET
            output.append((HIGH_SURROGATE_BASE + (offset ushr SURROGATE_SHIFT)).toChar())
            output.append((LOW_SURROGATE_BASE + (offset and LOW_SURROGATE_MASK)).toChar())
        }
    }

    private fun decodeUtf8(count: Int): String {
        if (count > reader.remaining / BYTE_BITS) throw MCOImageCodecException.Damaged
        val bytes = ByteArray(count) { reader.read(BYTE_BITS).toByte() }
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw MCOImageCodecException.Damaged
        }
    }

    private fun requireNoShift() {
        if (shift) throw MCOImageCodecException.Damaged
    }

    private fun reset() {
        context = Context.START
        previous = null
    }
}

internal class MCOTextBitReader(data: ByteArray, bitLength: Int) {
    private val bytes = data.copyOf()
    private val limit: Int
    var offset: Int = 0
        private set

    init {
        if (bitLength < 0 || bitLength > data.size * BITS_PER_BYTE) {
            throw MCOImageCodecException.Damaged
        }
        limit = bitLength
    }

    val remaining: Int
        get() = limit - offset

    fun read(count: Int): Int {
        if (count < 0 || count > MAX_READ_BITS || count > remaining) {
            throw MCOImageCodecException.Damaged
        }
        var value = 0
        repeat(count) {
            val byte = bytes[offset / BITS_PER_BYTE].toInt() and BYTE_MASK
            val bit = (byte ushr (BITS_PER_BYTE - 1 - (offset % BITS_PER_BYTE))) and 1
            value = (value shl 1) or bit
            offset += 1
        }
        return value
    }

    fun bit(): Boolean = read(1) != 0

    fun headerField(): Int {
        val value = read(SHORT_BITS)
        return if (value == HEADER_ESCAPE) HEADER_ESCAPE + read(BITS_PER_BYTE) else value
    }
}

internal object MCOTextCodec {
    fun decode(data: ByteArray, bitLength: Int): String = MCOTextDecoder(data, bitLength).decode()
}

internal class MCOTextModel(
    val primary: IntArray,
    val extensionSymbols: IntArray,
    val start: IntArray,
    val punctuationStart: IntArray,
    val top4: IntArray,
    val uppercase: Map<Int, Int>,
) {
    val symbols: IntArray = primary + extensionSymbols
}

@Serializable
private data class MCOTextModelBundleDto(
    val generation: Int,
    val punctuation: IntArray,
    val models: List<MCOTextModelDto>,
)

@Serializable
private data class MCOTextModelDto(
    val primary: IntArray,
    val extensionSymbols: IntArray,
    val start: IntArray,
    val punctuationStart: IntArray,
    val top4: IntArray,
    val uppercasePairs: List<Int>,
)

internal object MCOTextModels {
    const val GENERATION = 0

    private val bundle: MCOTextModelBundleDto by lazy {
        val stream = checkNotNull(MCOTextModels::class.java.getResourceAsStream(TEXT_MODELS_RESOURCE)) {
            "Missing classpath resource: $TEXT_MODELS_RESOURCE"
        }
        val json = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        Json.decodeFromString<MCOTextModelBundleDto>(json)
    }

    val all: List<MCOTextModel> by lazy {
        bundle.models.map { dto ->
            MCOTextModel(
                primary = dto.primary,
                extensionSymbols = dto.extensionSymbols,
                start = dto.start,
                punctuationStart = dto.punctuationStart,
                top4 = dto.top4,
                uppercase = dto.uppercasePairs.chunked(2).associate { (lower, upper) -> lower to upper },
            )
        }
    }

    val punctuation: IntArray by lazy { bundle.punctuation }
}

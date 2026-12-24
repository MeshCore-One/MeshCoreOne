package one.meshcore.trace

fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this == null && other == null -> true
    this == null || other == null -> false
    else -> contentEquals(other)
}

// Trace hop width is power-of-2 (1 shl mode: 1/2/4/8B); routing width is linear (mode + 1).
// They agree at modes 0 and 1 and diverge at mode 2 (trace 4 vs routing 3); never conflate.

val VALID_TRACE_HASH_SIZES: List<Int> = listOf(1, 2, 4, 8)

const val MIN_TRACE_HASH_MODE: Int = 0

const val MAX_TRACE_HASH_MODE: Int = 3

fun traceHashSize(mode: Int): Int = 1 shl mode

fun effectiveTraceMode(override: Int?, devicePathHashMode: Int?): Int =
    (override ?: devicePathHashMode ?: MIN_TRACE_HASH_MODE).coerceIn(MIN_TRACE_HASH_MODE, MAX_TRACE_HASH_MODE)

fun routingHashSize(mode: Int): Int = mode + 1

fun traceHashModeForSize(size: Int): Int = size.countTrailingZeroBits()

fun inferredTraceHashMode(input: String): Int? {
    val tokens = input.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val widths = tokens.map { token ->
        if (token.length % 2 == 0 && token.all { it.isHexDigit() }) token.length / 2 else null
    }
    val uniform = widths.firstOrNull()
    return when {
        uniform == null -> null
        widths.any { it != uniform } -> null
        uniform !in VALID_TRACE_HASH_SIZES -> null
        else -> traceHashModeForSize(uniform)
    }
}

internal fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

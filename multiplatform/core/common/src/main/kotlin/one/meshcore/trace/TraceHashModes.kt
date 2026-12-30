package one.meshcore.trace

import androidx.compose.runtime.Immutable

fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this == null && other == null -> true
    this == null || other == null -> false
    else -> contentEquals(other)
}

private const val MAX_PATH_BYTES = 64
private const val MAX_ONE_BYTE_HOPS = 63

@Immutable
enum class RoutingHashWidth(val byteCount: Int, val wireMode: Int) {
    ONE_BYTE(byteCount = 1, wireMode = 0),
    TWO_BYTE(byteCount = 2, wireMode = 1),
    THREE_BYTE(byteCount = 3, wireMode = 2),
    ;

    val maxHops: Int
        get() = when (this) {
            ONE_BYTE -> MAX_ONE_BYTE_HOPS
            TWO_BYTE -> MAX_PATH_BYTES / 2
            THREE_BYTE -> MAX_PATH_BYTES / 3
        }

    fun matchingTraceHashWidth(): TraceHashWidth? = when (this) {
        ONE_BYTE -> TraceHashWidth.ONE_BYTE
        TWO_BYTE -> TraceHashWidth.TWO_BYTE
        THREE_BYTE -> null
    }

    companion object {
        fun fromByteCount(byteCount: Int): RoutingHashWidth? = entries.firstOrNull { it.byteCount == byteCount }

        fun fromWireMode(mode: Int): RoutingHashWidth? = entries.firstOrNull { it.wireMode == mode }
    }
}

@Immutable
enum class TraceHashWidth(val byteCount: Int, val wireFlags: Int) {
    ONE_BYTE(byteCount = 1, wireFlags = 0),
    TWO_BYTE(byteCount = 2, wireFlags = 1),
    FOUR_BYTE(byteCount = 4, wireFlags = 2),
    EIGHT_BYTE(byteCount = 8, wireFlags = 3),
    ;

    companion object {
        fun fromByteCount(byteCount: Int): TraceHashWidth? = entries.firstOrNull { it.byteCount == byteCount }

        fun fromWireFlags(flags: Int): TraceHashWidth? = entries.firstOrNull { it.wireFlags == flags }
    }
}

fun effectiveTraceHashWidth(override: TraceHashWidth?, deviceRoutingWidth: RoutingHashWidth?): TraceHashWidth =
    override ?: deviceRoutingWidth?.matchingTraceHashWidth() ?: TraceHashWidth.ONE_BYTE

// Trace hop width is power-of-2 (1 shl mode: 1/2/4/8B); routing width is linear (mode + 1).
// They agree at modes 0 and 1 and diverge at mode 2 (trace 4 vs routing 3); never conflate.

val VALID_TRACE_HASH_SIZES: List<Int> = listOf(1, 2, 4, 8)

const val MIN_TRACE_HASH_MODE: Int = 0

const val MAX_TRACE_HASH_MODE: Int = 3

fun traceHashSize(mode: Int): Int = 1 shl mode

fun effectiveTraceMode(override: Int?, devicePathHashMode: Int?): Int {
    if (override != null) return override.coerceIn(MIN_TRACE_HASH_MODE, MAX_TRACE_HASH_MODE)
    val routing = devicePathHashMode?.let(RoutingHashWidth::fromWireMode)
    return (routing?.matchingTraceHashWidth() ?: TraceHashWidth.ONE_BYTE).wireFlags
}

fun routingHashSize(mode: Int): Int = mode + 1

fun traceHashModeForSize(size: Int): Int = size.countTrailingZeroBits()

fun inferredTraceHashWidth(input: String): TraceHashWidth? =
    inferredUniformHexWidth(input)?.let(TraceHashWidth::fromByteCount)

fun inferredTraceHashMode(input: String): Int? =
    inferredUniformHexWidth(input)?.takeIf { it in VALID_TRACE_HASH_SIZES }?.let(::traceHashModeForSize)

private fun inferredUniformHexWidth(input: String): Int? {
    val tokens = input.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val widths = tokens.map { token ->
        if (token.length % 2 == 0 && token.all { it.isHexDigit() }) token.length / 2 else null
    }
    val uniform = widths.firstOrNull() ?: return null
    return if (widths.any { it != uniform }) null else uniform
}

internal fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

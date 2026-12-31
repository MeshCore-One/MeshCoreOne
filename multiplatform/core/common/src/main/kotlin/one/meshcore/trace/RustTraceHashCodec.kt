package one.meshcore.trace

import androidx.compose.runtime.Immutable
import uniffi.mc1_ffi.maxHopsForTraceHashWidth
import uniffi.mc1_ffi.routingHashWidthMatchingTrace
import uniffi.mc1_codecs.RoutingHashWidth as RustRoutingHashWidth
import uniffi.mc1_codecs.TraceHashWidth as RustTraceHashWidth
import uniffi.mc1_ffi.effectiveTraceHashWidth as ffiEffectiveTraceHashWidth
import uniffi.mc1_ffi.effectiveTraceMode as ffiEffectiveTraceMode
import uniffi.mc1_ffi.formatTraceHexPath as ffiFormatTraceHexPath
import uniffi.mc1_ffi.inferredTraceHashMode as ffiInferredTraceHashMode
import uniffi.mc1_ffi.inferredTraceHashWidth as ffiInferredTraceHashWidth
import uniffi.mc1_ffi.parseTraceHexPath as ffiParseTraceHexPath
import uniffi.mc1_ffi.routingHashSize as ffiRoutingHashSize
import uniffi.mc1_ffi.traceHashModeForSize as ffiTraceHashModeForSize
import uniffi.mc1_ffi.traceHashSize as ffiTraceHashSize

fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this == null && other == null -> true
    this == null || other == null -> false
    else -> contentEquals(other)
}

@Immutable
enum class RoutingHashWidth(val byteCount: Int, val wireMode: Int) {
    ONE_BYTE(byteCount = 1, wireMode = 0),
    TWO_BYTE(byteCount = 2, wireMode = 1),
    THREE_BYTE(byteCount = 3, wireMode = 2),
    ;

    val maxHops: Int
        get() = when (this) {
            ONE_BYTE -> 63
            TWO_BYTE -> 32
            THREE_BYTE -> 21
        }

    internal fun toFfi(): RustRoutingHashWidth = when (this) {
        ONE_BYTE -> RustRoutingHashWidth.ONE_BYTE
        TWO_BYTE -> RustRoutingHashWidth.TWO_BYTE
        THREE_BYTE -> RustRoutingHashWidth.THREE_BYTE
    }

    fun matchingTraceHashWidth(): TraceHashWidth? = routingHashWidthMatchingTrace(toFfi())?.let(TraceHashWidth::fromFfi)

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

    val maxHops: Int
        get() = maxHopsForTraceHashWidth(toFfi()).toInt()

    internal fun toFfi(): RustTraceHashWidth = when (this) {
        ONE_BYTE -> RustTraceHashWidth.ONE_BYTE
        TWO_BYTE -> RustTraceHashWidth.TWO_BYTE
        FOUR_BYTE -> RustTraceHashWidth.FOUR_BYTE
        EIGHT_BYTE -> RustTraceHashWidth.EIGHT_BYTE
    }

    companion object {
        internal fun fromFfi(value: RustTraceHashWidth): TraceHashWidth = when (value) {
            RustTraceHashWidth.ONE_BYTE -> ONE_BYTE
            RustTraceHashWidth.TWO_BYTE -> TWO_BYTE
            RustTraceHashWidth.FOUR_BYTE -> FOUR_BYTE
            RustTraceHashWidth.EIGHT_BYTE -> EIGHT_BYTE
        }

        fun fromByteCount(byteCount: Int): TraceHashWidth? = entries.firstOrNull { it.byteCount == byteCount }

        fun fromWireFlags(flags: Int): TraceHashWidth? = entries.firstOrNull { it.wireFlags == flags }
    }
}

fun effectiveTraceHashWidth(override: TraceHashWidth?, deviceRoutingWidth: RoutingHashWidth?): TraceHashWidth =
    TraceHashWidth.fromFfi(
        ffiEffectiveTraceHashWidth(
            overrideWidth = override?.toFfi(),
            deviceRoutingWidth = deviceRoutingWidth?.toFfi(),
        ),
    )

val VALID_TRACE_HASH_SIZES: List<Int> = listOf(1, 2, 4, 8)
const val MIN_TRACE_HASH_MODE: Int = 0
const val MAX_TRACE_HASH_MODE: Int = 3

fun traceHashSize(mode: Int): Int = ffiTraceHashSize(mode.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte())?.toInt()
    ?: throw IllegalArgumentException("Invalid trace hash mode: $mode")

fun effectiveTraceMode(override: Int?, devicePathHashMode: Int?): Int = ffiEffectiveTraceMode(
    overrideMode = override?.coerceIn(0, UByte.MAX_VALUE.toInt())?.toUByte(),
    devicePathHashMode = devicePathHashMode?.coerceIn(0, UByte.MAX_VALUE.toInt())?.toUByte(),
).toInt()

fun routingHashSize(mode: Int): Int = ffiRoutingHashSize(mode.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte())?.toInt()
    ?: throw IllegalArgumentException("Invalid routing hash mode: $mode")

fun traceHashModeForSize(size: Int): Int =
    ffiTraceHashModeForSize(size.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte())?.toInt()
        ?: throw IllegalArgumentException("Invalid trace hash size: $size")

fun inferredTraceHashWidth(input: String): TraceHashWidth? =
    ffiInferredTraceHashWidth(input)?.let(TraceHashWidth::fromFfi)

fun inferredTraceHashMode(input: String): Int? = ffiInferredTraceHashMode(input)?.toInt()

fun parseTraceHexPath(input: String, hashWidth: TraceHashWidth): ByteArray? =
    ffiParseTraceHexPath(input = input, hashWidth = hashWidth.toFfi())

fun formatTraceHexPath(path: ByteArray, hashWidth: TraceHashWidth, uppercase: Boolean = true): String =
    ffiFormatTraceHexPath(path = path, hashWidth = hashWidth.toFfi(), uppercase = uppercase)

internal fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

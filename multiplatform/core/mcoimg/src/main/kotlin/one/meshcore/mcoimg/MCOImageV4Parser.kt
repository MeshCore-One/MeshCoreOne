package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import kotlin.math.abs
import kotlin.math.sqrt

internal class MCOImageV4Parser(data: ByteArray) {
    enum class Opcode(val rawValue: Int) {
        END(0),
        FILL(1),
        STROKE(2),
        STROKE_WIDTH(3),
        DOT(4),
        LINE(5),
        RECTANGLE(6),
        ELLIPSE(7),
        RECTANGLE_AXIS(8),
        PATH(9),
        PATH_DELTA(10),
        WAVE(11),
        REPEAT_LAST(12),
        ELLIPSE_AXIS(13),
        REPEAT_SHORT(14),
        EXTENDED(15),
        ;

        companion object {
            fun fromRaw(rawValue: Int): Opcode = entries.first { it.rawValue == rawValue }
        }
    }

    object Field {
        const val OPCODE_BITS = 4
        const val MODE_BITS = 2
        const val PROFILE_BITS = 4
        const val BYTE_BITS = 8
        const val SHORT_SELECTOR_BITS = 2
        val SHORT_WIDTHS = intArrayOf(3, 4, 5, 6)
        const val SMALL_DIMENSION_BITS = 5
        const val MEDIUM_DIMENSION_BITS = 6
        const val SMALL_DIMENSION_MAXIMUM = 32
        const val MEDIUM_DIMENSION_MAXIMUM = 64
        const val MAXIMUM_OVERSCAN = 16
        const val OVERSCAN_DIVISOR = 8
        const val DEFAULT_STROKE_WIDTH = 1
        const val INITIAL_TEXT_ALIGNMENT = 0
        const val TEXT_SIZE_PERCENT = 12
        const val PERCENT_DIVISOR = 100
        const val TARGET_FLAG = 1
        const val REPLY_FLAG = 2
        const val KNOWN_TAIL_FLAGS = TARGET_FLAG or REPLY_FLAG
        const val MAXIMUM_EXPANDED_FIGURES = 4096
        const val MAXIMUM_EXPANDED_TEXT_FIGURES = 64
        const val MAXIMUM_EXPANDED_TEXT_UTF16 = 1024
        const val MAXIMUM_GROUP_DEPTH = 64
        const val MODE_SQUARE = 0
        const val MODE_SMALL_RECT = 1
        const val MODE_MEDIUM_RECT = 2
        const val SHIFT_TWO_BYTES = 16
        const val SHIFT_THREE_BYTES = 24
    }

    class StreamState(var style: MCOImageV4Style, var alignment: Int, var fontSize: Int)

    val reader = MCOImageV4BitReader(data)
    var width = 0
        private set
    var height = 0
        private set
    var profile = 0
        private set
    var mode = 0
        private set
    var xBits = 0
        private set
    var yBits = 0
        private set
    var scalarBits = 0
        private set
    var colorBits = 0
        private set
    var remainingFigures = Field.MAXIMUM_EXPANDED_FIGURES
    var remainingTextFigures = Field.MAXIMUM_EXPANDED_TEXT_FIGURES
    var remainingTextUtf16 = Field.MAXIMUM_EXPANDED_TEXT_UTF16
    var groupDepth = 0

    fun decode(): MCOImageV4Document {
        mode = reader.read(Field.MODE_BITS)
        if (mode > 1) throw MCOImageCodecException.Unsupported
        profile = reader.read(Field.PROFILE_BITS)
        val (w, h) = readDimensions()
        width = w
        height = h
        xBits = bits(width + 2 * margin(width) - 1)
        yBits = bits(height + 2 * margin(height) - 1)
        scalarBits = bits(maxOf(width, height) - 1)
        colorBits = bits(MCOImagePalette.count(profile) - 1)
        val background = if (reader.bit()) optionalColor() else MCOImagePalette.WHITE
        val state =
            StreamState(
                style =
                MCOImageV4Style(
                    fillColor = null,
                    strokeColor = MCOImagePalette.black(profile),
                    strokeWidth = Field.DEFAULT_STROKE_WIDTH,
                ),
                alignment = Field.INITIAL_TEXT_ALIGNMENT,
                fontSize = maxOf(1, width * Field.TEXT_SIZE_PERCENT / Field.PERCENT_DIVISOR),
            )
        val figures = stream(count = null, state = state)
        if (mode == 1 && figures.none { it is MCOImageFigure.Raster }) {
            throw MCOImageCodecException.Damaged
        }
        reader.finishByte()
        val (targetName, replyTimestamp) = readTailMetadata()
        return MCOImageV4Document(
            width = width,
            height = height,
            profile = profile,
            backgroundColor = background,
            figures = figures,
            targetName = targetName,
            replyTimestamp = replyTimestamp,
        )
    }

    private fun readTailMetadata(): Pair<String?, Long?> {
        if (reader.remaining <= 0) return null to null
        val flags = reader.read(Field.BYTE_BITS)
        requireDamaged((flags and Field.KNOWN_TAIL_FLAGS.inv()) == 0)
        val targetName = if ((flags and Field.TARGET_FLAG) != 0) readTailTargetName() else null
        val replyTimestamp = if ((flags and Field.REPLY_FLAG) != 0) readReplyTimestamp() else null
        requireDamaged(reader.remaining == 0)
        return targetName to replyTimestamp
    }

    private fun readTailTargetName(): String {
        val count = reader.varUInt()
        requireDamaged(count > 0)
        return try {
            reader.data(count).decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw MCOImageCodecException.Damaged
        }
    }

    private fun readReplyTimestamp(): Long {
        val b0 = reader.read(Field.BYTE_BITS).toLong()
        val b1 = reader.read(Field.BYTE_BITS).toLong() shl Field.BYTE_BITS
        val b2 = reader.read(Field.BYTE_BITS).toLong() shl Field.SHIFT_TWO_BYTES
        val b3 = reader.read(Field.BYTE_BITS).toLong() shl Field.SHIFT_THREE_BYTES
        return b0 or b1 or b2 or b3
    }

    fun stream(count: Int?, state: StreamState): List<MCOImageFigure> {
        val figures = ArrayList<MCOImageFigure>()
        val history = ArrayList<MCOImageFigure>()
        while (count == null || figures.size < count) {
            val opcode = Opcode.fromRaw(reader.read(Field.OPCODE_BITS))
            if (opcode == Opcode.END) {
                if (count != null) throw MCOImageCodecException.Damaged
                return figures
            }
            val next = decodeOpcode(opcode, history, nested = count != null, state = state)
            if (count != null && next.size > count - figures.size) {
                throw MCOImageCodecException.Damaged
            }
            for (figure in next) {
                validate(figure)
                figures.add(figure)
                if (figure !is MCOImageFigure.Raster) {
                    history.add(figure)
                }
            }
        }
        return figures
    }

    private fun decodeOpcode(
        opcode: Opcode,
        history: List<MCOImageFigure>,
        nested: Boolean,
        state: StreamState,
    ): List<MCOImageFigure> = when (opcode) {
        Opcode.FILL -> {
            state.style = state.style.copy(fillColor = optionalColor())
            emptyList()
        }
        Opcode.STROKE -> {
            state.style = state.style.copy(strokeColor = optionalColor())
            emptyList()
        }
        Opcode.STROKE_WIDTH -> {
            state.style = state.style.copy(strokeWidth = reader.read(scalarBits) + 1)
            emptyList()
        }
        Opcode.REPEAT_LAST,
        Opcode.REPEAT_SHORT,
        -> {
            val previous = history.lastOrNull() ?: throw MCOImageCodecException.Damaged
            val delta = translation(short = opcode == Opcode.REPEAT_SHORT)
            consume(previous)
            listOf(previous.translated(delta.x, delta.y, state.style))
        }
        Opcode.EXTENDED -> decodeExtended(history, nested, state)
        else -> {
            consume(1)
            listOf(decodeFigure(opcode, state.style))
        }
    }

    private fun readDimensions(): Pair<Int, Int> = when (reader.read(Field.MODE_BITS)) {
        Field.MODE_SQUARE -> {
            val side = reader.read(Field.MEDIUM_DIMENSION_BITS) + 1
            side to side
        }
        Field.MODE_SMALL_RECT -> {
            val w = reader.read(Field.SMALL_DIMENSION_BITS) + 1
            val h = reader.read(Field.SMALL_DIMENSION_BITS) + 1
            if (w == h) throw MCOImageCodecException.Damaged
            w to h
        }
        Field.MODE_MEDIUM_RECT -> {
            val w = reader.read(Field.MEDIUM_DIMENSION_BITS) + 1
            val h = reader.read(Field.MEDIUM_DIMENSION_BITS) + 1
            if (w == h || (w <= Field.SMALL_DIMENSION_MAXIMUM && h <= Field.SMALL_DIMENSION_MAXIMUM)) {
                throw MCOImageCodecException.Damaged
            }
            w to h
        }
        else -> {
            val rectangle = reader.bit()
            val w = reader.read(Field.BYTE_BITS) + 1
            val h = if (rectangle) reader.read(Field.BYTE_BITS) + 1 else w
            if (maxOf(w, h) <= Field.MEDIUM_DIMENSION_MAXIMUM || (rectangle && w == h)) {
                throw MCOImageCodecException.Damaged
            }
            w to h
        }
    }

    fun optionalColor(): Int? = if (reader.bit()) color() else null

    fun color(): Int = MCOImagePalette.refFromStored(reader.read(colorBits), profile)

    fun point(): MCOImageV4Point = MCOImageV4Point(coordinate(width, xBits), coordinate(height, yBits))

    fun coordinate(size: Int, bits: Int): Int {
        val code = reader.read(bits)
        val overscan = margin(size)
        if (code >= size + 2 * overscan) throw MCOImageCodecException.Damaged
        return code - overscan
    }

    fun translation(short: Boolean): MCOImageV4Point {
        val shortBits = if (short) Field.SHORT_WIDTHS[reader.read(Field.SHORT_SELECTOR_BITS)] else null
        return MCOImageV4Point(
            x = reader.signed(shortBits ?: (xBits + 1)),
            y = reader.signed(shortBits ?: (yBits + 1)),
        )
    }

    fun margin(size: Int): Int =
        minOf(Field.MAXIMUM_OVERSCAN, maxOf(1, (size + Field.OVERSCAN_DIVISOR - 1) / Field.OVERSCAN_DIVISOR))

    fun consume(count: Int) {
        if (count > remainingFigures) throw MCOImageCodecException.Unsupported
        remainingFigures -= count
    }

    fun consume(figure: MCOImageFigure, copies: Int = 1) {
        val cost = figure.expandedCost(
            maxFigures = remainingFigures,
            maxTextFigures = remainingTextFigures,
            maxTextUtf16 = remainingTextUtf16,
        )
        if (cost.figures > 0 && copies > remainingFigures / cost.figures) {
            throw MCOImageCodecException.Unsupported
        }
        if (cost.textFigures > 0 && copies > remainingTextFigures / cost.textFigures) {
            throw MCOImageCodecException.Unsupported
        }
        if (cost.textUtf16 > 0 && copies > remainingTextUtf16 / cost.textUtf16) {
            throw MCOImageCodecException.Unsupported
        }
        remainingFigures -= copies * cost.figures
        remainingTextFigures -= copies * cost.textFigures
        remainingTextUtf16 -= copies * cost.textUtf16
    }

    companion object {
        fun bits(maximum: Int): Int = maxOf(1, Int.SIZE_BITS - maximum.countLeadingZeroBits())
    }
}

private const val STYLE_FILL_MASK = 1
private const val STYLE_STROKE_MASK = 2
private const val STYLE_WIDTH_MASK = 4
private const val STYLE_MASK_BITS = 3
private const val REPEAT_BACK_DISTANCE_BITS = 3
private const val REPEAT_BACK_MINIMUM_DISTANCE = 2
private const val TEXT_COMMAND = 0
private const val MIXED_MODE = 1
private const val POINT_PAIR_COUNT = 2
private const val POINT_TRIPLE_COUNT = 3

private enum class ExtendedOpcode(val rawValue: Int) {
    LINE_DELTA(0),
    LINE_AXIS_DELTA(1),
    AREA_DELTA(2),
    WAVE_DELTA(3),
    PATH_ORTHOGONAL(4),
    PATH_BOUNDS(5),
    PATH_BOUNDS_DELTA(6),
    LINE_AXIS(7),
    ELLIPSE_DEPTH(8),
    REPEAT_BACK(9),
    DOTS(10),
    STYLE(11),
    REPEAT_COLORS(12),
    GROUP(13),
    RASTER(14),
    ESCAPE(15),
    ;

    companion object {
        fun fromRaw(rawValue: Int): ExtendedOpcode = entries.first { it.rawValue == rawValue }
    }
}

internal fun MCOImageV4Parser.decodeExtended(
    history: List<MCOImageFigure>,
    nested: Boolean,
    state: MCOImageV4Parser.StreamState,
): List<MCOImageFigure> {
    val opcode = ExtendedOpcode.fromRaw(reader.read(MCOImageV4Parser.Field.OPCODE_BITS))
    when (opcode) {
        ExtendedOpcode.STYLE,
        ExtendedOpcode.REPEAT_BACK,
        ExtendedOpcode.REPEAT_COLORS,
        ExtendedOpcode.DOTS,
        ExtendedOpcode.GROUP,
        ExtendedOpcode.ESCAPE,
        -> Unit
        else -> consume(1)
    }
    return dispatchExtended(opcode, history, nested, state)
}

private fun MCOImageV4Parser.dispatchExtended(
    opcode: ExtendedOpcode,
    history: List<MCOImageFigure>,
    nested: Boolean,
    state: MCOImageV4Parser.StreamState,
): List<MCOImageFigure> = when (opcode) {
    ExtendedOpcode.STYLE -> {
        decodeExtendedStyle(state)
        emptyList()
    }
    ExtendedOpcode.LINE_DELTA -> {
        val points = pointSequence(POINT_PAIR_COUNT)
        listOf(MCOImageFigure.Line(points[0], points[1], state.style))
    }
    ExtendedOpcode.LINE_AXIS_DELTA -> listOf(decodeLineAxisDelta(state.style))
    ExtendedOpcode.LINE_AXIS -> listOf(decodeLineAxis(state.style))
    ExtendedOpcode.AREA_DELTA -> {
        val ellipse = reader.bit()
        val points = pointSequence(POINT_TRIPLE_COUNT)
        listOf(
            if (ellipse) {
                MCOImageFigure.Ellipse(points[0], points[1], points[2], state.style)
            } else {
                MCOImageFigure.Rectangle(points[0], points[1], points[2], state.style)
            },
        )
    }
    ExtendedOpcode.WAVE_DELTA -> {
        val closed = reader.bit()
        val d = depth()
        val points = pointSequence(POINT_PAIR_COUNT)
        listOf(MCOImageFigure.Wave(points[0], points[1], depth = d, closed = closed, state.style))
    }
    ExtendedOpcode.ELLIPSE_DEPTH -> {
        val first = point()
        val second = point()
        val third = ellipseThird(first, second, depth())
        listOf(MCOImageFigure.Ellipse(first, second, third, state.style))
    }
    ExtendedOpcode.REPEAT_BACK -> decodeRepeatBack(history, state.style)
    ExtendedOpcode.REPEAT_COLORS -> repeatedColors(history, state)
    ExtendedOpcode.DOTS -> dots(state.style)
    ExtendedOpcode.PATH_ORTHOGONAL -> listOf(orthogonalPath(state.style))
    ExtendedOpcode.PATH_BOUNDS -> listOf(boundsPath(delta = false, state.style))
    ExtendedOpcode.PATH_BOUNDS_DELTA -> listOf(boundsPath(delta = true, state.style))
    ExtendedOpcode.ESCAPE -> {
        if (reader.read(MCOImageV4Parser.Field.OPCODE_BITS) != TEXT_COMMAND) {
            throw MCOImageCodecException.Unsupported
        }
        val textFigure = decodeTextFigure(state)
        consume(textFigure)
        listOf(textFigure)
    }
    ExtendedOpcode.RASTER -> {
        if (mode != MIXED_MODE || nested) throw MCOImageCodecException.Damaged
        listOf(decodeRasterFigure())
    }
    ExtendedOpcode.GROUP -> decodeGroup(state)
}

private fun MCOImageV4Parser.decodeExtendedStyle(state: MCOImageV4Parser.StreamState) {
    val mask = reader.read(STYLE_MASK_BITS)
    if (mask == 0) throw MCOImageCodecException.Damaged
    var fill = state.style.fillColor
    var stroke = state.style.strokeColor
    var width = state.style.strokeWidth
    if ((mask and STYLE_FILL_MASK) != 0) fill = optionalColor()
    if ((mask and STYLE_STROKE_MASK) != 0) stroke = optionalColor()
    if ((mask and STYLE_WIDTH_MASK) != 0) width = reader.read(scalarBits) + 1
    state.style = MCOImageV4Style(fillColor = fill, strokeColor = stroke, strokeWidth = width)
}

private fun MCOImageV4Parser.decodeLineAxisDelta(style: MCOImageV4Style): MCOImageFigure.Line {
    val vertical = reader.bit()
    val bits = MCOImageV4Parser.Field.SHORT_WIDTHS[reader.read(MCOImageV4Parser.Field.SHORT_SELECTOR_BITS)]
    val start = point()
    val delta = reader.signed(bits)
    val end = start.translated(x = if (vertical) 0 else delta, y = if (vertical) delta else 0)
    return MCOImageFigure.Line(start, end, style)
}

private fun MCOImageV4Parser.decodeLineAxis(style: MCOImageV4Style): MCOImageFigure.Line {
    val vertical = reader.bit()
    val first = coordinate(size = if (vertical) width else height, bits = if (vertical) xBits else yBits)
    val start = coordinate(size = if (vertical) height else width, bits = if (vertical) yBits else xBits)
    val end = coordinate(size = if (vertical) height else width, bits = if (vertical) yBits else xBits)
    return MCOImageFigure.Line(
        MCOImageV4Point(x = if (vertical) first else start, y = if (vertical) start else first),
        MCOImageV4Point(x = if (vertical) first else end, y = if (vertical) end else first),
        style,
    )
}

private fun MCOImageV4Parser.decodeRepeatBack(
    history: List<MCOImageFigure>,
    style: MCOImageV4Style,
): List<MCOImageFigure> {
    val distance = reader.read(REPEAT_BACK_DISTANCE_BITS) + 1
    if (distance < REPEAT_BACK_MINIMUM_DISTANCE || distance > history.size) {
        throw MCOImageCodecException.Damaged
    }
    val delta = translation(short = reader.bit())
    val previous = history[history.size - distance]
    consume(previous)
    return listOf(previous.translated(delta.x, delta.y, style))
}

private fun MCOImageV4Parser.decodeGroup(state: MCOImageV4Parser.StreamState): List<MCOImageFigure> {
    val count = reader.compact() + 1
    if (groupDepth >= MCOImageV4Parser.Field.MAXIMUM_GROUP_DEPTH) {
        throw MCOImageCodecException.Unsupported
    }
    groupDepth += 1
    try {
        val nestedState =
            MCOImageV4Parser.StreamState(
                style = state.style,
                alignment = state.alignment,
                fontSize = state.fontSize,
            )
        val figures = stream(count = count, state = nestedState)
        return listOf(MCOImageFigure.Group(figures, state.style))
    } finally {
        groupDepth -= 1
    }
}

private fun MCOImageV4Parser.repeatedColors(
    history: List<MCOImageFigure>,
    state: MCOImageV4Parser.StreamState,
): List<MCOImageFigure> {
    var previous = history.lastOrNull() ?: throw MCOImageCodecException.Damaged
    val stroke = reader.bit()
    val delta = translation(short = reader.bit())
    val count = reader.compact() + 2
    val hasColors = reader.bit()
    if (hasColors && count - 1 > reader.remaining) throw MCOImageCodecException.Damaged
    consume(previous, copies = count)
    val baseStyle = state.style
    var currentStyle = state.style
    val figures = ArrayList<MCOImageFigure>(count)
    for (index in 0 until count) {
        if (index > 0 && hasColors) {
            val nextColor = optionalColor()
            currentStyle =
                if (stroke) {
                    baseStyle.copy(strokeColor = nextColor)
                } else {
                    baseStyle.copy(fillColor = nextColor)
                }
        }
        val figure = previous.translated(delta.x, delta.y, currentStyle)
        validate(figure)
        figures.add(figure)
        previous = figure
    }
    state.style = currentStyle
    return figures
}

private fun ellipseThird(first: MCOImageV4Point, second: MCOImageV4Point, depth: Int): MCOImageV4Point {
    val dx = (second.x - first.x).toLong()
    val dy = (second.y - first.y).toLong()
    val squared = dx * dx + dy * dy
    val length = sqrt(squared.toDouble()).toLong()
    if (length <= 0L || length * length != squared) throw MCOImageCodecException.Damaged
    val denominator = 2L * length
    val numeratorX = (first.x + second.x).toLong() * length - 2L * dy * depth
    val numeratorY = (first.y + second.y).toLong() * length + 2L * dx * depth
    if (numeratorX % denominator != 0L || numeratorY % denominator != 0L) {
        throw MCOImageCodecException.Damaged
    }
    return MCOImageV4Point(x = (numeratorX / denominator).toInt(), y = (numeratorY / denominator).toInt())
}

private const val CLOSED_PATH_MIN_POINTS = 3

internal fun MCOImageV4Parser.validate(point: MCOImageV4Point) {
    val marginX = margin(width)
    val marginY = margin(height)
    val validX = point.x in -marginX until (width + marginX)
    val validY = point.y in -marginY until (height + marginY)
    requireDamaged(validX && validY)
}

internal fun MCOImageV4Parser.validate(figure: MCOImageFigure) {
    val maxDimension = maxOf(width, height)
    requireDamaged(figure.style.strokeWidth in MCOImageV4Parser.Field.DEFAULT_STROKE_WIDTH..maxDimension)
    when (figure) {
        is MCOImageFigure.Dot -> {
            validate(figure.point)
            requireDamaged(figure.style.strokeColor != null)
        }
        is MCOImageFigure.Line -> {
            validate(figure.start)
            validate(figure.end)
        }
        is MCOImageFigure.Rectangle -> validateCornerQuad(figure.first, figure.second, figure.third)
        is MCOImageFigure.Ellipse -> validateCornerQuad(figure.first, figure.second, figure.third)
        is MCOImageFigure.Path -> {
            val minimumPoints = if (figure.closed) CLOSED_PATH_MIN_POINTS else 2
            requireDamaged(figure.points.size >= minimumPoints)
            figure.points.forEach(::validate)
        }
        is MCOImageFigure.Wave -> {
            validate(figure.start)
            validate(figure.end)
            requireDamaged(figure.depth != 0 && abs(figure.depth) <= maxDimension)
        }
        is MCOImageFigure.Text -> validateText(figure, maxDimension)
        is MCOImageFigure.Group -> figure.figures.forEach(::validate)
        is MCOImageFigure.Raster -> validate(figure.origin)
    }
}

private fun MCOImageV4Parser.validateText(figure: MCOImageFigure.Text, maxDimension: Int) {
    validate(figure.origin)
    val areaWidth = figure.width
    requireDamaged(areaWidth == null || areaWidth in 1..width)
    requireDamaged(figure.fontSize in 1..maxDimension)
}

private fun MCOImageV4Parser.validateCornerQuad(
    first: MCOImageV4Point,
    second: MCOImageV4Point,
    third: MCOImageV4Point,
) {
    validate(first)
    validate(second)
    validate(third)
    if (first == second || first == third || second == third) {
        throw MCOImageCodecException.Damaged
    }
}

@Immutable
data class MCOImageV4Point(val x: Int, val y: Int) {
    fun translated(x: Int, y: Int): MCOImageV4Point = MCOImageV4Point(x = this.x + x, y = this.y + y)
}

@Immutable
data class MCOImageV4Style(val fillColor: Int?, val strokeColor: Int?, val strokeWidth: Int)

object MCOImageWireBudget {
    const val MAXIMUM_CHANNEL_DATA_BYTES = 165
}

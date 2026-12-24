package one.meshcore.mcoimg

private const val TEXT_MASK_BITS = 3
private const val TEXT_WIDTH_MASK = 1
private const val TEXT_ALIGNMENT_MASK = 2
private const val TEXT_FONT_MASK = 4
private const val TEXT_ALIGNMENT_BITS = 2
private const val TEXT_ALIGNMENT_COUNT = 3
private const val RASTER_HEADER_BITS = 4
private const val MINIMUM_RASTER_PAYLOAD = 2

internal fun MCOImageV4Parser.decodeFigure(opcode: MCOImageV4Parser.Opcode, style: MCOImageV4Style): MCOImageFigure =
    when (opcode) {
        MCOImageV4Parser.Opcode.DOT -> MCOImageFigure.Dot(point(), style)
        MCOImageV4Parser.Opcode.LINE -> MCOImageFigure.Line(point(), point(), style)
        MCOImageV4Parser.Opcode.RECTANGLE,
        MCOImageV4Parser.Opcode.ELLIPSE,
        -> {
            val first = point()
            val second = point()
            val third = point()
            if (opcode == MCOImageV4Parser.Opcode.RECTANGLE) {
                MCOImageFigure.Rectangle(first, second, third, style)
            } else {
                MCOImageFigure.Ellipse(first, second, third, style)
            }
        }
        MCOImageV4Parser.Opcode.RECTANGLE_AXIS,
        MCOImageV4Parser.Opcode.ELLIPSE_AXIS,
        -> {
            val swapped = reader.bit()
            val first = point()
            val second = point()
            val third =
                if (swapped) {
                    MCOImageV4Point(x = second.x, y = first.y)
                } else {
                    MCOImageV4Point(x = first.x, y = second.y)
                }
            if (opcode == MCOImageV4Parser.Opcode.RECTANGLE_AXIS) {
                MCOImageFigure.Rectangle(first, second, third, style)
            } else {
                MCOImageFigure.Ellipse(first, second, third, style)
            }
        }
        MCOImageV4Parser.Opcode.PATH,
        MCOImageV4Parser.Opcode.PATH_DELTA,
        -> path(delta = opcode == MCOImageV4Parser.Opcode.PATH_DELTA, style = style)
        MCOImageV4Parser.Opcode.WAVE -> {
            val closed = reader.bit()
            val first = point()
            val second = point()
            MCOImageFigure.Wave(first, second, depth = depth(), closed = closed, style = style)
        }
        else -> throw MCOImageCodecException.Damaged
    }

internal fun MCOImageV4Parser.depth(): Int {
    val negative = reader.bit()
    val magnitude = reader.read(scalarBits) + 1
    return if (negative) -magnitude else magnitude
}

internal fun MCOImageV4Parser.pointSequence(count: Int): List<MCOImageV4Point> {
    val bits = MCOImageV4Parser.Field.SHORT_WIDTHS[reader.read(MCOImageV4Parser.Field.SHORT_SELECTOR_BITS)]
    val points = ArrayList<MCOImageV4Point>(count)
    points.add(point())
    for (index in 1 until count) {
        val previous = points[index - 1]
        val next = previous.translated(x = reader.signed(bits), y = reader.signed(bits))
        validate(next)
        points.add(next)
    }
    return points
}

internal fun MCOImageV4Parser.decodeTextFigure(state: MCOImageV4Parser.StreamState): MCOImageFigure.Text {
    val origin = point()
    val mask = reader.read(TEXT_MASK_BITS)
    val areaWidth = if ((mask and TEXT_WIDTH_MASK) != 0) reader.read(xBits) + 1 else null
    if ((mask and TEXT_ALIGNMENT_MASK) != 0) state.alignment = reader.read(TEXT_ALIGNMENT_BITS)
    if (state.alignment >= TEXT_ALIGNMENT_COUNT) throw MCOImageCodecException.Damaged
    if ((mask and TEXT_FONT_MASK) != 0) state.fontSize = reader.read(scalarBits) + 1
    val bitLength = reader.compact()
    if (bitLength > reader.remaining) throw MCOImageCodecException.Damaged
    val bytes = ByteArray((bitLength + MCOImageV4Parser.Field.BYTE_BITS - 1) / MCOImageV4Parser.Field.BYTE_BITS)
    for (index in 0 until bitLength) {
        if (reader.bit()) {
            val byteIndex = index / MCOImageV4Parser.Field.BYTE_BITS
            val maskBit = 1 shl (MCOImageV4Parser.Field.BYTE_BITS - 1 - (index % MCOImageV4Parser.Field.BYTE_BITS))
            bytes[byteIndex] = (bytes[byteIndex].toInt() or maskBit).toByte()
        }
    }
    val value = MCOTextCodec.decode(bytes, bitLength)
    return MCOImageFigure.Text(
        origin = origin,
        width = areaWidth,
        alignment = state.alignment,
        fontSize = state.fontSize,
        text = value,
        style = state.style,
    )
}

internal fun MCOImageV4Parser.decodeRasterFigure(): MCOImageFigure.Raster {
    val origin = point()
    val header = (reader.read(RASTER_HEADER_BITS) shl RASTER_HEADER_BITS) or profile
    val count = reader.compact()
    if (count < MINIMUM_RASTER_PAYLOAD) throw MCOImageCodecException.Damaged
    val payload = reader.data(count)
    val body = ByteArray(1 + payload.size)
    body[0] = header.toByte()
    payload.copyInto(body, destinationOffset = 1)
    val image = MCOImageV3Codec.decodeBodyWithoutPacketNonce(body)
    if (image.profile != profile) throw MCOImageCodecException.Damaged
    return MCOImageFigure.Raster(origin = origin, image = image)
}

private const val CLOSED_PATH_MIN_POINTS = 3

internal fun MCOImageV4Parser.path(delta: Boolean, style: MCOImageV4Style): MCOImageFigure.Path {
    val closed = reader.bit()
    val shortBits =
        if (delta) {
            MCOImageV4Parser.Field.SHORT_WIDTHS[reader.read(MCOImageV4Parser.Field.SHORT_SELECTOR_BITS)]
        } else {
            null
        }
    val count = reader.compact() + if (closed) CLOSED_PATH_MIN_POINTS else 2
    val points = ArrayList<MCOImageV4Point>()
    points.add(point())
    while (points.size < count) {
        val next =
            if (shortBits != null) {
                val previous = points[points.size - 1]
                val x = if (reader.bit()) coordinate(width, xBits) else previous.x + reader.signed(shortBits)
                val y = if (reader.bit()) coordinate(height, yBits) else previous.y + reader.signed(shortBits)
                val point = MCOImageV4Point(x, y)
                validate(point)
                point
            } else {
                point()
            }
        points.add(next)
    }
    return MCOImageFigure.Path(points, closed = closed, style = style)
}

internal fun MCOImageV4Parser.orthogonalPath(style: MCOImageV4Style): MCOImageFigure.Path {
    val closed = reader.bit()
    val bits = MCOImageV4Parser.Field.SHORT_WIDTHS[reader.read(MCOImageV4Parser.Field.SHORT_SELECTOR_BITS)]
    val count = reader.compact() + if (closed) CLOSED_PATH_MIN_POINTS else 2
    val points = ArrayList<MCOImageV4Point>()
    points.add(point())
    while (points.size < count) {
        val previous = points[points.size - 1]
        val vertical = reader.bit()
        val delta = reader.signed(bits)
        val next = previous.translated(x = if (vertical) 0 else delta, y = if (vertical) delta else 0)
        validate(next)
        points.add(next)
    }
    return MCOImageFigure.Path(points, closed = closed, style = style)
}

internal fun MCOImageV4Parser.boundsPath(delta: Boolean, style: MCOImageV4Style): MCOImageFigure.Path {
    val closed = reader.bit()
    val shortBits =
        if (delta) {
            MCOImageV4Parser.Field.SHORT_WIDTHS[reader.read(MCOImageV4Parser.Field.SHORT_SELECTOR_BITS)]
        } else {
            null
        }
    val count = reader.compact() + if (closed) CLOSED_PATH_MIN_POINTS else 2
    val origin = point()
    val boundsWidth = reader.read(xBits) + 1
    val boundsHeight = reader.read(yBits) + 1
    validate(origin.translated(x = boundsWidth - 1, y = boundsHeight - 1))
    val localXBits = MCOImageV4Parser.bits(boundsWidth - 1)
    val localYBits = MCOImageV4Parser.bits(boundsHeight - 1)
    val points = ArrayList<MCOImageV4Point>()
    while (points.size < count) {
        val next =
            if (shortBits != null && points.isNotEmpty()) {
                points[points.size - 1].translated(x = reader.signed(shortBits), y = reader.signed(shortBits))
            } else {
                MCOImageV4Point(x = reader.read(localXBits), y = reader.read(localYBits))
            }
        val inLocalBounds = next.x in 0 until boundsWidth && next.y in 0 until boundsHeight
        requireDamaged(inLocalBounds)
        points.add(next)
    }
    return MCOImageFigure.Path(points.map { origin.translated(it.x, it.y) }, closed = closed, style = style)
}

internal fun MCOImageV4Parser.dots(style: MCOImageV4Style): List<MCOImageFigure> {
    val delta = reader.bit()
    val shortBits =
        if (delta) {
            MCOImageV4Parser.Field.SHORT_WIDTHS[reader.read(MCOImageV4Parser.Field.SHORT_SELECTOR_BITS)]
        } else {
            null
        }
    val count = reader.compact() + 2
    val minimumStepBits = if (shortBits != null) 2 * shortBits else xBits + yBits
    if (count - 1 > reader.remaining / minimumStepBits) throw MCOImageCodecException.Damaged
    consume(count)
    val points = ArrayList<MCOImageV4Point>(count)
    points.add(point())
    while (points.size < count) {
        val next =
            if (shortBits != null) {
                val moved = points[points.size - 1].translated(
                    x = reader.signed(shortBits),
                    y = reader.signed(shortBits),
                )
                validate(moved)
                moved
            } else {
                point()
            }
        points.add(next)
    }
    return points.map { MCOImageFigure.Dot(it, style) }
}

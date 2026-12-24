package one.meshcore.chat.mcoimg

import android.graphics.Paint
import android.graphics.Typeface
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.mcoimg.MCOImageTextRenderer.drawV4Text
import one.meshcore.core.resources.R
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.mcoimg.MCOImageFigure
import one.meshcore.mcoimg.MCOImagePalette
import one.meshcore.mcoimg.MCOImageRaster
import one.meshcore.mcoimg.MCOImageTransport
import one.meshcore.mcoimg.MCOImageV4Point
import one.meshcore.mcoimg.MCOImageV4Style
import one.meshcore.mcoimg.MCOImageWireBudget
import one.meshcore.ui.icons.AppIcons
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val STROKE_MITER_LIMIT = 4f
private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8
private const val BYTE_MASK = 0xFF
private const val OPAQUE_ALPHA_MASK = 0xFF shl 24
private const val HALF = 2f

@Composable
internal fun MCOImageRenderer(content: MCOImageContent, modifier: Modifier = Modifier) {
    val cachedRootBitmap = remember(content) {
        (content as? MCOImageContent.Raster)?.let { buildRasterImageBitmap(it.image) }
    }
    Canvas(modifier = modifier) {
        when (content) {
            is MCOImageContent.Raster -> {
                val bitmap = cachedRootBitmap ?: return@Canvas
                drawScaledContent(content.image.width, content.image.height) {
                    drawRasterBitmap(bitmap, Offset.Zero, content.image.width, content.image.height)
                }
            }

            is MCOImageContent.Document -> {
                val document = content.document
                drawScaledContent(document.width, document.height) {
                    document.backgroundColor?.let { background ->
                        drawRect(
                            color = mcoPaletteColor(background, profile = document.profile),
                            topLeft = Offset.Zero,
                            size = Size(document.width.toFloat(), document.height.toFloat()),
                        )
                    }
                    for (figure in document.figures) {
                        drawFigure(
                            figure = figure,
                            profile = document.profile,
                            canvasWidth = document.width,
                            canvasHeight = document.height,
                        )
                    }
                }
            }

            MCOImageContent.Unsupported,
            MCOImageContent.Damaged,
            -> Unit
        }
    }
}

private inline fun DrawScope.drawScaledContent(
    logicalWidth: Int,
    logicalHeight: Int,
    crossinline block: DrawScope.() -> Unit,
) {
    if (logicalWidth <= 0 || logicalHeight <= 0) return
    if (size.width <= 0f || size.height <= 0f) return
    val scale = min(size.width / logicalWidth.toFloat(), size.height / logicalHeight.toFloat())
    val translateX = (size.width - logicalWidth * scale) / HALF
    val translateY = (size.height - logicalHeight * scale) / HALF
    withTransform({
        translate(left = translateX, top = translateY)
        scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
    }) {
        clipRect(
            left = 0f,
            top = 0f,
            right = logicalWidth.toFloat(),
            bottom = logicalHeight.toFloat(),
        ) {
            block()
        }
    }
}

internal fun DrawScope.drawRaster(image: MCOImageRaster, origin: Offset = Offset.Zero) {
    val bitmap = buildRasterImageBitmap(image) ?: return
    drawRasterBitmap(bitmap, origin, image.width, image.height)
}

internal fun DrawScope.drawRasterBitmap(bitmap: ImageBitmap, origin: Offset, width: Int, height: Int) {
    drawImage(
        image = bitmap,
        srcOffset = IntOffset.Zero,
        srcSize = IntSize(bitmap.width, bitmap.height),
        dstOffset = IntOffset(origin.x.roundToInt(), origin.y.roundToInt()),
        dstSize = IntSize(width, height),
        filterQuality = FilterQuality.None,
    )
}

internal fun buildRasterImageBitmap(image: MCOImageRaster): ImageBitmap? {
    if (image.width <= 0 || image.height <= 0 || image.pixels.size != image.width * image.height) {
        return null
    }
    val argb = IntArray(image.pixels.size)
    image.pixels.forEachIndexed { index, reference ->
        if (reference != image.transparentColor) {
            val rgb = MCOImagePalette.color(reference, profile = image.profile)
            argb[index] = OPAQUE_ALPHA_MASK or
                (((rgb shr RED_SHIFT) and BYTE_MASK) shl RED_SHIFT) or
                (((rgb shr GREEN_SHIFT) and BYTE_MASK) shl GREEN_SHIFT) or
                (rgb and BYTE_MASK)
        }
    }
    return android.graphics.Bitmap.createBitmap(
        argb,
        image.width,
        image.height,
        android.graphics.Bitmap.Config.ARGB_8888,
    ).asImageBitmap().also { check(it.config == ImageBitmapConfig.Argb8888) }
}

private fun DrawScope.drawFigure(figure: MCOImageFigure, profile: Int, canvasWidth: Int, canvasHeight: Int) {
    when (figure) {
        is MCOImageFigure.Dot -> drawDot(figure, profile)
        is MCOImageFigure.Line -> {
            val path = Path().apply {
                val start = MCOImageGeometry.point(figure.start)
                val end = MCOImageGeometry.point(figure.end)
                moveTo(start.x, start.y)
                lineTo(end.x, end.y)
            }
            strokePath(path, figure.style, profile)
        }

        is MCOImageFigure.Rectangle -> {
            val path = MCOImageGeometry.rectangle(figure.first, figure.second, figure.third)
            paintPath(path, closed = true, style = figure.style, profile = profile)
        }

        is MCOImageFigure.Ellipse -> {
            val geometry = MCOImageGeometry.ellipse(figure.first, figure.second, figure.third) ?: return
            paintPath(geometry.path, closed = geometry.closed, style = figure.style, profile = profile)
        }

        is MCOImageFigure.Path -> drawPolyline(figure, profile)
        is MCOImageFigure.Wave -> {
            val path = MCOImageGeometry.wave(figure.start, figure.end, depth = figure.depth) ?: return
            paintPath(path, closed = figure.closed, style = figure.style, profile = profile)
        }

        is MCOImageFigure.Text -> {
            drawV4Text(
                text = figure.text,
                origin = figure.origin,
                width = figure.width,
                alignment = figure.alignment,
                fontSize = figure.fontSize,
                style = figure.style,
                profile = profile,
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight,
            )
        }

        is MCOImageFigure.Group -> {
            for (child in figure.figures) {
                drawFigure(child, profile = profile, canvasWidth = canvasWidth, canvasHeight = canvasHeight)
            }
        }

        is MCOImageFigure.Raster -> {
            val origin = figure.origin
            drawRaster(figure.image, Offset(origin.x.toFloat(), origin.y.toFloat()))
        }
    }
}

private fun DrawScope.drawDot(figure: MCOImageFigure.Dot, profile: Int) {
    val stroke = figure.style.strokeColor ?: return
    val center = MCOImageGeometry.point(figure.point)
    val radius = figure.style.strokeWidth.toFloat() / HALF
    drawCircle(
        color = mcoPaletteColor(stroke, profile = profile),
        radius = radius,
        center = center,
    )
}

private fun DrawScope.drawPolyline(figure: MCOImageFigure.Path, profile: Int) {
    val first = figure.points.firstOrNull() ?: return
    val path = Path().apply {
        val origin = MCOImageGeometry.point(first)
        moveTo(origin.x, origin.y)
        for (index in 1 until figure.points.size) {
            val next = MCOImageGeometry.point(figure.points[index])
            lineTo(next.x, next.y)
        }
    }
    paintPath(path, closed = figure.closed, style = figure.style, profile = profile)
}

private fun DrawScope.paintPath(path: Path, closed: Boolean, style: MCOImageV4Style, profile: Int) {
    style.fillColor?.let { fill ->
        val fillPath = Path().apply {
            addPath(path)
            close()
        }
        drawPath(path = fillPath, color = mcoPaletteColor(fill, profile = profile))
    }
    val strokeTarget = if (closed) {
        Path().apply {
            addPath(path)
            close()
        }
    } else {
        path
    }
    strokePath(strokeTarget, style, profile)
}

private fun DrawScope.strokePath(path: Path, style: MCOImageV4Style, profile: Int) {
    val strokeColor = style.strokeColor ?: return
    drawPath(
        path = path,
        color = mcoPaletteColor(strokeColor, profile = profile),
        style = Stroke(
            width = style.strokeWidth.toFloat(),
            miter = STROKE_MITER_LIMIT,
            cap = StrokeCap.Square,
            join = StrokeJoin.Miter,
        ),
    )
}

@StringRes
fun MCOImageContent.accessibilityLabelRes(): Int = when (this) {
    is MCOImageContent.Raster,
    is MCOImageContent.Document,
    -> R.string.chats_mcoimg_image

    MCOImageContent.Unsupported -> R.string.chats_mcoimg_unsupported
    MCOImageContent.Damaged -> R.string.chats_mcoimg_damaged
}

private const val MAX_DISPLAY_SIDE_DP = 220f
private val PLACEHOLDER_GAP = 8.dp
private val PLACEHOLDER_ICON_SIZE = 20.dp

@Composable
internal fun MCOImageView(content: MCOImageContent, modifier: Modifier = Modifier) {
    when (content) {
        is MCOImageContent.Raster,
        is MCOImageContent.Document,
        -> {
            val size = remember(content) {
                MCOImageGeometry.displaySizeDp(content, MAX_DISPLAY_SIDE_DP)
            }
            val label = stringResource(R.string.chats_mcoimg_image)
            MCOImageRenderer(
                content = content,
                modifier = modifier
                    .size(width = size.width.dp, height = size.height.dp)
                    .clip(MaterialTheme.shapes.small)
                    .semantics { contentDescription = label },
            )
        }

        MCOImageContent.Unsupported -> {
            MCOImageErrorLabel(
                text = stringResource(R.string.chats_mcoimg_unsupported),
                icon = AppIcons.ImageNotSupported,
                modifier = modifier,
            )
        }

        MCOImageContent.Damaged -> {
            MCOImageErrorLabel(
                text = stringResource(R.string.chats_mcoimg_damaged),
                icon = AppIcons.BrokenImage,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun MCOImageErrorLabel(text: String, @DrawableRes icon: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PLACEHOLDER_GAP),
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(PLACEHOLDER_ICON_SIZE),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

enum class PixelPaintTool(@param:StringRes val labelRes: Int, val icon: Int) {
    BRUSH(labelRes = R.string.chats_mcoimg_tool_brush, icon = AppIcons.Brush),
    ERASER(labelRes = R.string.chats_mcoimg_tool_eraser, icon = AppIcons.InkEraser),
    FILL(labelRes = R.string.chats_mcoimg_tool_fill, icon = AppIcons.FormatColorFill),
}

enum class PixelPaintTransport {
    DIRECT,
    CHANNEL_TEXT,
    CHANNEL_DATA,
    ;

    val isChannel: Boolean
        get() = this != DIRECT

    val byteLimit: Int
        get() = when (this) {
            DIRECT -> ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES
            CHANNEL_TEXT -> ChatConstants.MAX_CHANNEL_MESSAGE_TOTAL_LENGTH_BYTES
            CHANNEL_DATA -> MCOImageWireBudget.MAXIMUM_CHANNEL_DATA_BYTES
        }

    fun encodedByteCount(text: String, senderName: String): Int = when (this) {
        DIRECT -> text.encodeToByteArray().size
        CHANNEL_TEXT -> senderName.encodeToByteArray().size +
            ChatConstants.CHANNEL_SENDER_PREFIX_SEPARATOR_UTF8_COUNT +
            text.encodeToByteArray().size
        CHANNEL_DATA -> MCOImageTransport.encode(text = text, senderName = senderName).size
    }

    companion object {
        fun resolve(isChannel: Boolean, supportsChannelData: Boolean): PixelPaintTransport = when {
            !isChannel -> DIRECT
            supportsChannelData -> CHANNEL_DATA
            else -> CHANNEL_TEXT
        }
    }
}

internal object MCOImageGeometry {
    const val CELL_CENTER = 0.5f
    private const val HALF = 2f
    private const val DEGREES_PER_RADIAN = 180.0 / PI

    data class EllipseGeometry(val path: Path, val closed: Boolean)

    fun point(point: MCOImageV4Point): Offset =
        Offset(x = point.x.toFloat() + CELL_CENTER, y = point.y.toFloat() + CELL_CENTER)

    fun rectangle(first: MCOImageV4Point, second: MCOImageV4Point, third: MCOImageV4Point): Path {
        val p1 = point(first)
        val p2 = point(second)
        val p3 = point(third)
        return Path().apply {
            moveTo(p1.x, p1.y)
            lineTo(p3.x, p3.y)
            lineTo(p2.x, p2.y)
            lineTo(p1.x + p2.x - p3.x, p1.y + p2.y - p3.y)
        }
    }

    fun ellipse(first: MCOImageV4Point, second: MCOImageV4Point, third: MCOImageV4Point): EllipseGeometry? {
        val p1 = point(first)
        val p2 = point(second)
        val p3 = point(third)
        val dx = p2.x - p1.x
        val dy = p2.y - p1.y
        val length = hypot(dx, dy)
        if (length <= 0f) return null
        val centerX = (p1.x + p2.x) / HALF
        val centerY = (p1.y + p2.y) / HALF
        val minor = abs((p3.x - centerX) * -dy / length + (p3.y - centerY) * dx / length)
        if (minor < CELL_CENTER) {
            val line = Path().apply {
                moveTo(p1.x, p1.y)
                lineTo(p2.x, p2.y)
            }
            return EllipseGeometry(path = line, closed = false)
        }
        val oval = Path().apply {
            addOval(Rect(left = -length / HALF, top = -minor, right = length / HALF, bottom = minor))
        }
        val degrees = (atan2(dy.toDouble(), dx.toDouble()) * DEGREES_PER_RADIAN).toFloat()
        val matrix = Matrix().apply {
            translate(x = centerX, y = centerY)
            rotateZ(degrees)
        }
        oval.transform(matrix)
        return EllipseGeometry(path = oval, closed = true)
    }

    fun wave(start: MCOImageV4Point, end: MCOImageV4Point, depth: Int): Path? {
        val p1 = point(start)
        val p2 = point(end)
        val dx = p2.x - p1.x
        val dy = p2.y - p1.y
        val length = hypot(dx, dy)
        if (length <= 0f) return null
        val offsetScale = depth.toFloat() * HALF
        val controlX = (p1.x + p2.x) / HALF - dy / length * offsetScale
        val controlY = (p1.y + p2.y) / HALF + dx / length * offsetScale
        return Path().apply {
            moveTo(p1.x, p1.y)
            quadraticTo(controlX, controlY, p2.x, p2.y)
        }
    }

    fun displaySizeDp(content: MCOImageContent, maximumSideDp: Float): Size {
        val (width, height) = when (content) {
            is MCOImageContent.Raster -> content.image.width to content.image.height
            is MCOImageContent.Document -> content.document.width to content.document.height
            MCOImageContent.Unsupported,
            MCOImageContent.Damaged,
            -> return Size.Zero
        }
        val largest = max(width, height)
        if (largest <= 0) return Size.Zero
        val scale = maximumSideDp / largest.toFloat()
        return Size(width = width * scale, height = height * scale)
    }
}

internal object MCOImageTextRenderer {
    private const val LINE_HEIGHT_SCALE = 1.2f
    private const val LEFT_ALIGNMENT = 0
    private const val CENTER_ALIGNMENT = 1
    private const val HALF = 2f
    private const val MIN_WIDTH = 1

    fun DrawScope.drawV4Text(
        text: String,
        origin: MCOImageV4Point,
        width: Int?,
        alignment: Int,
        fontSize: Int,
        style: MCOImageV4Style,
        profile: Int,
        canvasWidth: Int,
        canvasHeight: Int,
    ) {
        if (style.fillColor == null && style.strokeColor == null) return
        val anchor = MCOImageGeometry.point(origin)
        if (anchor.y >= canvasHeight.toFloat()) return
        val resolvedWidth = width ?: max(MIN_WIDTH, min(canvasWidth, canvasWidth - origin.x))
        val widthFloat = resolvedWidth.toFloat()
        val paint = Paint().apply {
            isAntiAlias = true
            typeface = Typeface.DEFAULT
            textSize = fontSize.toFloat()
        }
        val lineHeight = fontSize.toFloat() * LINE_HEIGHT_SCALE
        val lines = wrappedLines(
            text = text,
            width = widthFloat,
            paint = paint,
            originY = anchor.y,
            lineHeight = lineHeight,
            canvasHeight = canvasHeight.toFloat(),
        )
        style.fillColor?.let { fill ->
            drawRect(
                color = mcoPaletteColor(fill, profile = profile),
                topLeft = anchor,
                size = Size(width = widthFloat, height = lineHeight * lines.size),
            )
        }
        val stroke = style.strokeColor ?: return
        paint.color = mcoPaletteColor(stroke, profile = profile).toArgb()
        val metrics = paint.fontMetrics
        val baselineOffset = -metrics.ascent
        val native = drawContext.canvas.nativeCanvas
        lines.forEachIndexed { index, line ->
            if (line.isEmpty()) return@forEachIndexed
            val xOffset = when (alignment) {
                LEFT_ALIGNMENT -> 0f
                CENTER_ALIGNMENT -> (widthFloat - paint.measureText(line)) / HALF
                else -> widthFloat - paint.measureText(line)
            }
            val y = anchor.y + index * lineHeight + baselineOffset
            native.drawText(line, anchor.x + xOffset, y, paint)
        }
    }

    internal fun wrappedLines(
        text: String,
        width: Float,
        paint: Paint,
        originY: Float = 0f,
        lineHeight: Float = paint.textSize * LINE_HEIGHT_SCALE,
        canvasHeight: Float = Float.POSITIVE_INFINITY,
    ): List<String> {
        val lines = ArrayList<String>()
        val paragraphs = text.split('\n')
        var paragraphIndex = 0
        while (paragraphIndex < paragraphs.size && originY + lines.size * lineHeight < canvasHeight) {
            appendWrappedParagraph(
                paragraph = paragraphs[paragraphIndex],
                width = width,
                paint = paint,
                originY = originY,
                lineHeight = lineHeight,
                canvasHeight = canvasHeight,
                lines = lines,
            )
            paragraphIndex += 1
        }
        return lines
    }

    private fun appendWrappedParagraph(
        paragraph: String,
        width: Float,
        paint: Paint,
        originY: Float,
        lineHeight: Float,
        canvasHeight: Float,
        lines: MutableList<String>,
    ) {
        if (paragraph.isEmpty()) {
            lines.add("")
            return
        }
        var offset = 0
        val length = paragraph.length
        while (offset < length && originY + lines.size * lineHeight < canvasHeight) {
            val measured = paint.breakText(paragraph, offset, length, true, width, null)
            val step = safeLineStep(paragraph, offset, length, measured)
            lines.add(paragraph.substring(offset, offset + step))
            offset += step
        }
    }

    private fun safeLineStep(paragraph: String, offset: Int, length: Int, measuredCount: Int): Int {
        if (measuredCount <= 0) {
            return Character.charCount(paragraph.codePointAt(offset)).coerceAtMost(length - offset)
        }
        var step = minOf(measuredCount, length - offset)
        val end = offset + step
        if (end < length &&
            Character.isHighSurrogate(paragraph[end - 1]) &&
            Character.isLowSurrogate(paragraph[end])
        ) {
            step = if (step > 1) {
                step - 1
            } else {
                Character.charCount(paragraph.codePointAt(offset)).coerceAtMost(length - offset)
            }
        }
        return step
    }
}

internal fun mcoPaletteColor(reference: Int, profile: Int): Color {
    val rgb = one.meshcore.mcoimg.MCOImagePalette.color(reference, profile = profile)
    return Color(
        red = (rgb shr RED_SHIFT) and BYTE_MASK,
        green = (rgb shr GREEN_SHIFT) and BYTE_MASK,
        blue = rgb and BYTE_MASK,
        alpha = OPAQUE_ALPHA,
    )
}

private const val OPAQUE_ALPHA = 0xFF

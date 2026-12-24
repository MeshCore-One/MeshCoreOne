package one.meshcore.map.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.DisplayMetrics
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.toPath
import one.meshcore.map.MapPinPalette
import one.meshcore.map.MapPinShape
import one.meshcore.map.MapPoint
import one.meshcore.map.PinStyle
import one.meshcore.map.mapPinHopBadge
import one.meshcore.map.mapPinShape
import kotlin.math.roundToInt
import android.graphics.Color as AndroidColor

internal class MapPinSprites(val density: Float) {
    fun shapeBitmap(shape: MapPinShape): Bitmap = teardrop.standardPin(
        StandardPin(
            fill = shape.fill.toAndroidColor(),
            glyph = shape.glyph,
        ),
    )

    fun letterPinBitmap(fillColor: Int, letter: String): Bitmap = teardrop.standardPin(
        StandardPin(fill = fillColor, letter = letter),
    )

    fun ringedRepeaterBitmap(ringColor: Int): Bitmap = teardrop.standardPin(
        StandardPin(
            fill = MapPinPalette.REPEATER.toAndroidColor(),
            glyph = PinGlyph.CELL_TOWER,
            ringColor = ringColor,
        ),
    )

    fun hopPinBitmap(badge: Int?, ringed: Boolean): Bitmap = teardrop.standardPin(
        StandardPin(
            fill = MapPinPalette.REPEATER.toAndroidColor(),
            glyph = PinGlyph.CELL_TOWER,
            badge = badge,
            ringColor = if (ringed) AndroidColor.WHITE else null,
        ),
    )

    fun heroPinBitmap(): Bitmap = teardrop.standardPin(
        StandardPin(
            fill = MapPinPalette.DROPPED.toAndroidColor(),
            centerDot = true,
        ),
    )

    fun obstructionBitmap(): Bitmap {
        val side = canvasKit.pxI(OBSTRUCTION_DP)
        val bitmap = canvasKit.newBitmap(side, side)
        val canvas = Canvas(bitmap)
        val center = side / 2f
        val casing = canvasKit.strokePaint(AndroidColor.WHITE, canvasKit.px(OBSTRUCTION_CASING_DP))
        val stroke = canvasKit.strokePaint(MapLibreChrome.ERROR.toAndroidColor(), canvasKit.px(OBSTRUCTION_STROKE_DP))
        canvasKit.drawObstructionArms(canvas, center, canvasKit.px(OBSTRUCTION_ARM_DP), casing)
        canvasKit.drawObstructionArms(canvas, center, canvasKit.px(OBSTRUCTION_ARM_DP), stroke)
        return bitmap
    }

    fun crosshairBitmap(): Bitmap {
        val capInset = canvasKit.px(CROSSHAIR_CASING_DP) / 2f
        val size = canvasKit.px(CROSSHAIR_SPAN_DP) + capInset * 2f
        val topPadding = canvasKit.px(CROSSHAIR_BADGE_DP) + canvasKit.px(CROSSHAIR_BADGE_GAP_DP)
        val width = size.roundToInt()
        val height = (
            topPadding + size + canvasKit.px(CROSSHAIR_BADGE_GAP_DP) + canvasKit.px(CROSSHAIR_BADGE_DP)
            ).roundToInt()
        val bitmap = canvasKit.newBitmap(width, height)
        val canvas = Canvas(bitmap)
        val cx = size / 2f
        val cy = topPadding + size / 2f
        val fill = MapPinPalette.PURPLE.toAndroidColor()
        canvasKit.drawCrosshairArms(
            canvas,
            cx,
            cy,
            canvasKit.strokePaint(AndroidColor.WHITE, canvasKit.px(CROSSHAIR_CASING_DP)),
        )
        canvasKit.drawCrosshairArms(canvas, cx, cy, canvasKit.strokePaint(fill, canvasKit.px(CROSSHAIR_STROKE_DP)))
        val badgeTop = topPadding + size + canvasKit.px(CROSSHAIR_BADGE_GAP_DP)
        val badgeR = canvasKit.px(CROSSHAIR_BADGE_DP) / 2f
        val badgeRect = RectF(cx - badgeR, badgeTop, cx + badgeR, badgeTop + canvasKit.px(CROSSHAIR_BADGE_DP))
        canvas.drawRoundRect(
            badgeRect,
            canvasKit.px(CROSSHAIR_BADGE_CORNER_DP),
            canvasKit.px(CROSSHAIR_BADGE_CORNER_DP),
            canvasKit.fillPaint(fill),
        )
        canvasKit.drawCenteredText(
            CenteredLabel(
                canvas = canvas,
                text = LOS_RADIO_LETTER,
                cx = cx,
                cy = badgeRect.centerY(),
                textSize = canvasKit.px(CROSSHAIR_BADGE_TEXT_DP),
                color = AndroidColor.WHITE,
            ),
        )
        return bitmap
    }

    fun locationDotBitmap(fillRgb: Int, isDark: Boolean): Bitmap {
        val side = canvasKit.pxI(LOCATION_DOT_DP)
        val bitmap = canvasKit.newBitmap(side, side)
        val canvas = Canvas(bitmap)
        val center = side / 2f
        val radius = canvasKit.px(LOCATION_DOT_DIAMETER_DP) / 2f
        val casingColor = if (isDark) {
            AndroidColor.argb(LOCATION_DOT_DARK_CASING_ALPHA, COLOR_CHANNEL_MAX, COLOR_CHANNEL_MAX, COLOR_CHANNEL_MAX)
        } else {
            AndroidColor.WHITE
        }
        canvas.drawCircle(center, center, radius, canvasKit.fillPaint(opaqueColor(fillRgb)))
        canvas.drawCircle(
            center,
            center,
            radius,
            canvasKit.strokePaint(casingColor, canvasKit.px(LOCATION_DOT_STROKE_DP)),
        )
        return bitmap
    }

    fun repeaterDotBitmap(selected: Boolean): Bitmap {
        val diameterDp = if (selected) REPEATER_DOT_SELECTED_DIAMETER_DP else REPEATER_DOT_DIAMETER_DP
        val casingDp = if (selected) REPEATER_DOT_SELECTED_CASING_DP else REPEATER_DOT_CASING_DP
        val alpha = if (selected) COLOR_CHANNEL_MAX else REPEATER_DOT_FILL_ALPHA
        val fill = MapPinPalette.REPEATER
        val fillColor = AndroidColor.argb(alpha, fill.r, fill.g, fill.b)
        return dotBitmap(
            diameterDp = diameterDp,
            fillColor = fillColor,
            casingColor = AndroidColor.WHITE,
            casingWidthDp = casingDp,
            hasShadow = selected,
        )
    }

    fun radioDotBitmap(): Bitmap = dotBitmap(
        diameterDp = RADIO_DOT_DIAMETER_DP,
        fillColor = MapPinPalette.BLUE.toAndroidColor(),
        casingColor = AndroidColor.WHITE,
        casingWidthDp = LOCATION_DOT_STROKE_DP,
        hasShadow = true,
    )

    private fun dotBitmap(
        diameterDp: Float,
        fillColor: Int,
        casingColor: Int,
        casingWidthDp: Float,
        hasShadow: Boolean,
    ): Bitmap {
        val paddingDp = if (hasShadow) DOT_SHADOW_PAD_DP else casingWidthDp
        val side = canvasKit.pxI(diameterDp + paddingDp * 2f)
        val bitmap = canvasKit.newBitmap(side, side)
        val canvas = Canvas(bitmap)
        val center = side / 2f
        val radius = canvasKit.px(diameterDp) / 2f
        if (hasShadow) {
            val shadow = canvasKit.fillPaint(fillColor).apply {
                setShadowLayer(
                    canvasKit.px(SHADOW_BLUR_DP),
                    0f,
                    canvasKit.px(DOT_SHADOW_OFFSET_DP),
                    AndroidColor.argb(SHADOW_ALPHA, 0, 0, 0),
                )
            }
            canvas.drawCircle(center, center, radius, shadow)
        }
        canvas.drawCircle(center, center, radius, canvasKit.fillPaint(fillColor))
        if (casingWidthDp > 0f) {
            canvas.drawCircle(
                center,
                center,
                radius,
                canvasKit.strokePaint(casingColor, canvasKit.px(casingWidthDp)),
            )
        }
        return bitmap
    }

    fun transparentBitmap(): Bitmap = canvasKit.newBitmap(1, 1)

    fun pillBitmap(): Bitmap {
        val side = canvasKit.pxI(PILL_SIZE_DP)
        val bitmap = canvasKit.newBitmap(side, side)
        val canvas = Canvas(bitmap)
        val margin = canvasKit.px(PILL_MARGIN_DP)
        val rect = RectF(margin, margin, side - margin, side - margin)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(PILL_FILL_ALPHA, COLOR_CHANNEL_MAX, COLOR_CHANNEL_MAX, COLOR_CHANNEL_MAX)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, canvasKit.px(PILL_CORNER_DP), canvasKit.px(PILL_CORNER_DP), fill)
        return bitmap
    }

    fun labelBitmap(text: String): Bitmap {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.BLACK
            textSize = canvasKit.px(LABEL_TEXT_DP)
            typeface = Typeface.DEFAULT_BOLD
        }
        val metrics = paint.fontMetrics
        val textWidth = paint.measureText(text)
        val textHeight = metrics.descent - metrics.ascent
        val padH = canvasKit.px(LABEL_PAD_HORIZONTAL_DP)
        val padV = canvasKit.px(LABEL_PAD_VERTICAL_DP)
        val shadowPad = canvasKit.px(LABEL_SHADOW_PAD_DP)
        val corner = canvasKit.px(LABEL_CORNER_DP)
        val pillWidth = textWidth + padH * 2f
        val pillHeight = textHeight + padV * 2f
        val bitmap = canvasKit.newBitmap(
            (pillWidth + shadowPad * 2f).roundToInt(),
            (pillHeight + shadowPad * 2f).roundToInt(),
        )
        val canvas = Canvas(bitmap)
        val pill = RectF(shadowPad, shadowPad, shadowPad + pillWidth, shadowPad + pillHeight)
        val shadow = canvasKit.fillPaint(AndroidColor.WHITE).apply {
            setShadowLayer(
                canvasKit.px(LABEL_SHADOW_BLUR_DP),
                0f,
                canvasKit.px(LABEL_SHADOW_OFFSET_DP),
                AndroidColor.argb(LABEL_SHADOW_ALPHA, 0, 0, 0),
            )
        }
        canvas.drawRoundRect(pill, corner, corner, shadow)
        canvas.drawRoundRect(
            pill,
            corner,
            corner,
            canvasKit.fillPaint(
                AndroidColor.argb(PILL_FILL_ALPHA, COLOR_CHANNEL_MAX, COLOR_CHANNEL_MAX, COLOR_CHANNEL_MAX),
            ),
        )
        canvas.drawText(text, pill.left + padH, pill.top + padV - metrics.ascent, paint)
        return bitmap
    }

    private data class StandardPin(
        val fill: Int,
        val glyph: PinGlyph? = null,
        val letter: String? = null,
        val badge: Int? = null,
        val ringColor: Int? = null,
        val centerDot: Boolean = false,
    )

    private val canvasKit = CanvasKit()
    private val teardrop = TeardropPin()

    private data class CenteredLabel(
        val canvas: Canvas,
        val text: String,
        val cx: Float,
        val cy: Float,
        val textSize: Float,
        val color: Int,
    )

    private inner class CanvasKit {
        fun drawObstructionArms(canvas: Canvas, center: Float, arm: Float, paint: Paint) {
            canvas.drawLine(center - arm, center - arm, center + arm, center + arm, paint)
            canvas.drawLine(center + arm, center - arm, center - arm, center + arm, paint)
        }

        fun drawCrosshairArms(canvas: Canvas, cx: Float, cy: Float, paint: Paint) {
            val outer = px(CROSSHAIR_OUTER_DP)
            val gap = px(CROSSHAIR_GAP_DP)
            canvas.drawLine(cx, cy - outer, cx, cy - gap, paint)
            canvas.drawLine(cx, cy + gap, cx, cy + outer, paint)
            canvas.drawLine(cx - outer, cy, cx - gap, cy, paint)
            canvas.drawLine(cx + gap, cy, cx + outer, cy, paint)
        }

        fun drawCenteredText(label: CenteredLabel) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = label.color
                this.textSize = label.textSize
                textAlign = Paint.Align.CENTER
                typeface = Typeface.DEFAULT_BOLD
            }
            val baseline = label.cy - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
            label.canvas.drawText(label.text, label.cx, baseline, paint)
        }

        fun newBitmap(width: Int, height: Int): Bitmap {
            val bitmap = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            bitmap.density = (density * DisplayMetrics.DENSITY_DEFAULT).roundToInt()
            return bitmap
        }

        fun px(dp: Float): Float = dp * density

        fun pxI(dp: Float): Int = (dp * density).roundToInt().coerceAtLeast(1)

        fun fillPaint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }

        fun strokePaint(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = width
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
    }

    private inner class TeardropPin {
        fun standardPin(pin: StandardPin): Bitmap {
            val circle = canvasKit.px(CIRCLE_DP)
            val triangle = canvasKit.px(TRIANGLE_DP)
            val overlap = canvasKit.px(TRIANGLE_OVERLAP_DP)
            val ringPadding = if (pin.ringColor != null) canvasKit.px(RING_PADDING_DP) else 0f
            val ringSize = if (pin.ringColor != null) canvasKit.px(RING_SIZE_DP) else 0f
            val badgeRoom = if (pin.badge != null) canvasKit.px(BADGE_ROOM_DP) else 0f
            val width = maxOf(circle, ringSize, badgeRoom)
            val height = circle + triangle - overlap + ringPadding
            val bitmap = canvasKit.newBitmap(width.roundToInt(), height.roundToInt())
            val canvas = Canvas(bitmap)
            val cx = width / 2f
            val circleTop = ringPadding
            val circleRect = RectF(cx - circle / 2f, circleTop, cx + circle / 2f, circleTop + circle)

            if (pin.ringColor != null) {
                val ring = canvasKit.strokePaint(pin.ringColor, canvasKit.px(RING_STROKE_DP))
                val radius = ringSize / 2f - canvasKit.px(RING_STROKE_DP) / 2f
                canvas.drawCircle(cx, circleRect.centerY(), radius, ring)
            }

            val shadow = canvasKit.fillPaint(pin.fill).apply {
                setShadowLayer(
                    canvasKit.px(SHADOW_BLUR_DP),
                    0f,
                    canvasKit.px(SHADOW_OFFSET_DP),
                    AndroidColor.argb(SHADOW_ALPHA, 0, 0, 0),
                )
            }
            canvas.drawOval(circleRect, shadow)
            canvas.drawOval(circleRect, canvasKit.fillPaint(pin.fill))
            drawCenter(canvas, circleRect, pin)

            val triangleTop = circleRect.bottom - overlap
            val pointer = Path().apply {
                moveTo(cx - triangle / 2f, triangleTop)
                lineTo(cx + triangle / 2f, triangleTop)
                lineTo(cx, triangleTop + triangle)
                close()
            }
            canvas.drawPath(pointer, canvasKit.fillPaint(pin.fill))

            if (pin.badge != null) {
                drawHopBadge(canvas, circleRect, pin.badge)
            }
            return bitmap
        }

        fun drawCenter(canvas: Canvas, circleRect: RectF, pin: StandardPin) {
            when {
                pin.glyph != null -> drawGlyph(canvas, circleRect, pin.glyph)
                pin.letter != null -> canvasKit.drawCenteredText(
                    CenteredLabel(
                        canvas = canvas,
                        text = pin.letter,
                        cx = circleRect.centerX(),
                        cy = circleRect.centerY(),
                        textSize = canvasKit.px(LETTER_TEXT_DP),
                        color = AndroidColor.WHITE,
                    ),
                )
                pin.centerDot -> {
                    val dot = canvasKit.px(CENTER_DOT_DP)
                    canvas.drawCircle(
                        circleRect.centerX(),
                        circleRect.centerY(),
                        dot / 2f,
                        canvasKit.fillPaint(AndroidColor.WHITE),
                    )
                }
            }
        }

        fun drawHopBadge(canvas: Canvas, circleRect: RectF, badge: Int) {
            val size = canvasKit.px(HOP_BADGE_DP)
            val badgeRect = RectF(
                circleRect.right + canvasKit.px(HOP_BADGE_OVERHANG_DP) - size,
                circleRect.top,
                circleRect.right + canvasKit.px(HOP_BADGE_OVERHANG_DP),
                circleRect.top + size,
            )
            canvas.drawOval(badgeRect, canvasKit.fillPaint(MapPinPalette.BLUE.toAndroidColor()))
            canvas.drawOval(
                badgeRect,
                canvasKit.strokePaint(AndroidColor.WHITE, canvasKit.px(HOP_BADGE_STROKE_DP)),
            )
            canvasKit.drawCenteredText(
                CenteredLabel(
                    canvas = canvas,
                    text = badge.toString(),
                    cx = badgeRect.centerX(),
                    cy = badgeRect.centerY(),
                    textSize = canvasKit.px(HOP_BADGE_TEXT_DP),
                    color = AndroidColor.WHITE,
                ),
            )
        }

        fun drawGlyph(canvas: Canvas, circle: RectF, glyph: PinGlyph) {
            val size = canvasKit.px(GLYPH_DP)
            val dst = RectF(
                circle.centerX() - size / 2f,
                circle.centerY() - size / 2f,
                circle.centerX() + size / 2f,
                circle.centerY() + size / 2f,
            )
            val paint = canvasKit.fillPaint(AndroidColor.WHITE)
            val scaleX = dst.width() / GLYPH_VIEWPORT_SIZE
            val scaleY = dst.height() / GLYPH_VIEWPORT_SIZE
            canvas.save()
            canvas.translate(dst.left, dst.top)
            canvas.scale(scaleX, scaleY)
            canvas.drawPath(glyph.androidPath, paint)
            canvas.restore()
        }
    }
}

private enum class PinGlyph(val pathData: String) {
    PERSON(
        "M367,433Q320,386,320,320Q320,254,367,207Q414,160,480,160Q546,160,593,207Q640,254,640,320Q640," +
            "386,593,433Q546,480,480,480Q414,480,367,433ZM160,800L160,688Q160,654,177.5,625.5Q195,597," +
            "224,582Q286,551,350,535.5Q414,520,480,520Q546,520,610,535.5Q674,551,736,582Q765,597,782.5," +
            "625.5Q800,654,800,688L800,800L160,800Z",
    ),
    CELL_TOWER(
        "M196,684Q139,624,109.5,551Q80,478,80,400Q80,322,109.5,249Q139,176,196,116L244,164Q196,212,172," +
            "274.5Q148,337,148,400Q148,463,172,525.5Q196,588,244,636L196,684ZM292,588Q253,549,232.5,500" +
            "Q212,451,212,400Q212,349,232.5,300Q253,251,292,212L340,260Q310,287,295,324Q280,361,280,400" +
            "Q280,436,295,473Q310,510,340,540L292,588ZM280,880L415,475Q399,461,389.5,442Q380,423,380,400" +
            "Q380,358,409,329Q438,300,480,300Q522,300,551,329Q580,358,580,400Q580,423,570.5,442Q561,461" +
            ",545,475L680,880L600,880L574,800L387,800L360,880L280,880ZM413,720L547,720L480,520L413,720Z" +
            "M668,588L620,540Q650,513,665,476Q680,439,680,400Q680,364,665,327Q650,290,620,260L668,212Q" +
            "707,251,726,300Q745,349,748,400Q748,451,727.5,500Q707,549,668,588ZM764,684L716,636Q764," +
            "588,788,525.5Q812,463,812,400Q812,337,788,274.5Q764,212,716,164L764,116Q821,176,850.5,249" +
            "Q880,322,880,400Q880,478,852,551Q824,624,764,684Z",
    ),
    GROUPS(
        "M0,720L0,657Q0,614,44,587Q88,560,160,560Q173,560,185,560.5Q197,561,208,563Q194,584,187,607Q180," +
            "630,180,655L180,720L0,720ZM240,720L240,655Q240,623,257.5,596.5Q275,570,307,550Q339,530," +
            "383.5,520Q428,510,480,510Q533,510,577.5,520Q622,530,654,550Q686,570,703,596.5Q720,623,720," +
            "655L720,720L240,720ZM780,720L780,655Q780,629,773.5,606Q767,583,754,563Q765,561,776.5,560.5" +
            "Q788,560,800,560Q872,560,916,586.5Q960,613,960,657L960,720L780,720ZM160,520Q127,520,103.5" +
            ",496.5Q80,473,80,440Q80,406,103.5,383Q127,360,160,360Q194,360,217,383Q240,406,240,440Q240," +
            "473,217,496.5Q194,520,160,520ZM800,520Q767,520,743.5,496.5Q720,473,720,440Q720,406,743.5," +
            "383Q767,360,800,360Q834,360,857,383Q880,406,880,440Q880,473,857,496.5Q834,520,800,520ZM480" +
            ",480Q430,480,395,445Q360,410,360,360Q360,309,395,274.5Q430,240,480,240Q531,240,565.5,274.5" +
            "Q600,309,600,360Q600,410,565.5,445Q531,480,480,480Z",
    ),
    SENSOR(
        "M360,600L360,360L600,360L600,600L360,600ZM360,840L360,760L280,760Q247,760,223.5,736.5Q200,713," +
            "200,680L200,600L120,600L120,520L200,520L200,440L120,440L120,360L200,360L200,280Q200,247," +
            "223.5,223.5Q247,200,280,200L360,200L360,120L440,120L440,200L520,200L520,120L600,120L600,200" +
            "L680,200Q713,200,736.5,223.5Q760,247,760,280L760,360L840,360L840,440L760,440L760,520L840," +
            "520L840,600L760,600L760,680Q760,713,736.5,736.5Q713,760,680,760L600,760L600,840L520,840L520" +
            ",760L440,760L440,840L360,840ZM680,680Q680,680,680,680Q680,680,680,680L680,280Q680,280,680," +
            "280Q680,280,680,280L280,280Q280,280,280,280Q280,280,280,280L280,680Q280,680,280,680Q280," +
            "680,280,680L680,680Z",
    ),
    LOCATION(
        "M536.5,456.5Q560,433,560,400Q560,367,536.5,343.5Q513,320,480,320Q447,320,423.5,343.5Q400,367,400," +
            "400Q400,433,423.5,456.5Q447,480,480,480Q513,480,536.5,456.5ZM480,880Q319,743,239.5,625.5Q" +
            "160,508,160,408Q160,258,256.5,169Q353,80,480,80Q607,80,703.5,169Q800,258,800,408Q800,508," +
            "720.5,625.5Q641,743,480,880Z",
    ),
    ;

    val androidPath: Path by lazy {
        addPathNodes(pathData).toPath().asAndroidPath().apply {
            fillType = Path.FillType.WINDING
        }
    }
}

private const val GLYPH_VIEWPORT_SIZE = 960f

private val MapPinShape.fill: MapLibreChrome.PinRgb
    get() = when (this) {
        MapPinShape.CHAT_TEARDROP -> MapPinPalette.CHAT
        MapPinShape.REPEATER_DIAMOND -> MapPinPalette.REPEATER
        MapPinShape.ROOM_HEXAGON -> MapPinPalette.ROOM
        MapPinShape.SENSOR -> MapPinPalette.SENSOR
        MapPinShape.DROPPED_PIN -> MapPinPalette.DROPPED
    }

private val MapPinShape.glyph: PinGlyph
    get() = when (this) {
        MapPinShape.CHAT_TEARDROP -> PinGlyph.PERSON
        MapPinShape.REPEATER_DIAMOND -> PinGlyph.CELL_TOWER
        MapPinShape.ROOM_HEXAGON -> PinGlyph.GROUPS
        MapPinShape.SENSOR -> PinGlyph.SENSOR
        MapPinShape.DROPPED_PIN -> PinGlyph.LOCATION
    }

private fun opaqueColor(rgb: Int): Int = AndroidColor.rgb(
    (rgb shr (Byte.SIZE_BITS * 2)) and COLOR_CHANNEL_MAX,
    (rgb shr Byte.SIZE_BITS) and COLOR_CHANNEL_MAX,
    rgb and COLOR_CHANNEL_MAX,
)

private const val COLOR_CHANNEL_MAX = 255
private const val LOCATION_DOT_DARK_CASING_ALPHA = 217
private const val PILL_FILL_ALPHA = 217
private const val PILL_SIZE_DP = 20f
private const val PILL_CORNER_DP = 8f
private const val PILL_MARGIN_DP = 1f

private const val LABEL_TEXT_DP = 12f
private const val LABEL_PAD_HORIZONTAL_DP = 6f
private const val LABEL_PAD_VERTICAL_DP = 4f
private const val LABEL_CORNER_DP = 4f
private const val LABEL_SHADOW_PAD_DP = 1f
private const val LABEL_SHADOW_BLUR_DP = 1f
private const val LABEL_SHADOW_OFFSET_DP = 0.5f
private const val LABEL_SHADOW_ALPHA = 38

private const val CIRCLE_DP = 36f
private const val TRIANGLE_DP = 10f
private const val TRIANGLE_OVERLAP_DP = 3f
private const val RING_PADDING_DP = 4f
private const val RING_SIZE_DP = 44f
private const val RING_STROKE_DP = 3f
private const val BADGE_ROOM_DP = 48f
private const val HOP_BADGE_DP = 20f
private const val HOP_BADGE_OVERHANG_DP = 4f
private const val HOP_BADGE_STROKE_DP = 2f
private const val HOP_BADGE_TEXT_DP = 13f
private const val GLYPH_DP = 22f
private const val LETTER_TEXT_DP = 14f
private const val CENTER_DOT_DP = 12f
private const val SHADOW_BLUR_DP = 4f
private const val SHADOW_OFFSET_DP = 2f
private const val SHADOW_ALPHA = 76
private const val OBSTRUCTION_DP = 26f
private const val OBSTRUCTION_ARM_DP = 9f
private const val OBSTRUCTION_CASING_DP = 6f
private const val OBSTRUCTION_STROKE_DP = 2.5f
private const val CROSSHAIR_SPAN_DP = 44f
private const val CROSSHAIR_CASING_DP = 6f
private const val CROSSHAIR_STROKE_DP = 2f
private const val CROSSHAIR_GAP_DP = 4f
private const val CROSSHAIR_OUTER_DP = 22f
private const val CROSSHAIR_BADGE_DP = 20f
private const val CROSSHAIR_BADGE_GAP_DP = 2f
private const val CROSSHAIR_BADGE_CORNER_DP = 9f
private const val CROSSHAIR_BADGE_TEXT_DP = 11f
private const val LOS_RADIO_LETTER = "R"
private const val LOCATION_DOT_DP = 20f
private const val LOCATION_DOT_DIAMETER_DP = 14f
private const val LOCATION_DOT_STROKE_DP = 2f
private const val REPEATER_DOT_DIAMETER_DP = 8f
private const val REPEATER_DOT_CASING_DP = 1f
private const val REPEATER_DOT_FILL_ALPHA = 140
private const val REPEATER_DOT_SELECTED_DIAMETER_DP = 14f
private const val REPEATER_DOT_SELECTED_CASING_DP = 1.5f
private const val RADIO_DOT_DIAMETER_DP = 14f
private const val DOT_SHADOW_PAD_DP = 6f
private const val DOT_SHADOW_OFFSET_DP = 1.5f

internal fun MapPinSprites.pathPointBitmap(point: MapPoint): Bitmap? {
    if (point.pinStyle == PinStyle.BADGE) return null
    val badge = mapPinHopBadge(point.pinStyle, point.hopIndex)
    return when (point.pinStyle) {
        PinStyle.POINT_A -> letterPinBitmap(MapPinPalette.BLUE.toAndroidColor(), LOS_ENDPOINT_A)
        PinStyle.POINT_B -> letterPinBitmap(MapPinPalette.GREEN.toAndroidColor(), LOS_ENDPOINT_B)
        PinStyle.REPEATER_HOP -> hopPinBitmap(badge, ringed = false)
        PinStyle.REPEATER_RING_WHITE -> hopPinBitmap(badge, ringed = true)
        PinStyle.REPEATER_RING_BLUE -> ringedRepeaterBitmap(MapPinPalette.BLUE.toAndroidColor())
        PinStyle.REPEATER_RING_GREEN -> ringedRepeaterBitmap(MapPinPalette.GREEN.toAndroidColor())
        PinStyle.CROSSHAIR -> crosshairBitmap()
        PinStyle.OBSTRUCTION -> obstructionBitmap()
        PinStyle.LOCATION_FIX_LATEST -> heroPinBitmap()
        PinStyle.REPEATER_DOT -> repeaterDotBitmap(selected = false)
        PinStyle.REPEATER_DOT_SELECTED -> repeaterDotBitmap(selected = true)
        PinStyle.RADIO_DOT -> radioDotBitmap()
        else -> point.pinStyle.mapPinShape()?.let { shapeBitmap(it) }
    }
}

internal fun MapLibreChrome.PinRgb.toAndroidColor(): Int = Color.rgb(r, g, b)

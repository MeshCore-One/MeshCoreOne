package one.meshcore.map.ui

import one.meshcore.map.LatLng
import one.meshcore.map.MapPinPalette
import one.meshcore.map.MapPoint
import one.meshcore.map.PinStyle
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MapPinSpriteAndroidHostTest {
    @Test
    fun hopBadgedRepeaterIsLargerThanTheBaseRepeaterPin() {
        val sprites = MapPinSprites(SPRITE_DENSITY)
        val hop = assertNotNull(sprites.pathPointBitmap(repeater(PinStyle.REPEATER_HOP, HOP_BADGE)))
        val base = assertNotNull(sprites.pathPointBitmap(repeater(PinStyle.REPEATER, hopIndex = null)))
        assertTrue(hop.width > MIN_SPRITE_PX)
        assertTrue(hop.height > MIN_SPRITE_PX)
        assertNotEquals(hop.width to hop.height, base.width to base.height)
    }

    @Test
    fun longerNameDrawsAWiderPill() {
        val sprites = MapPinSprites(SPRITE_DENSITY)
        val short = sprites.labelBitmap("A")
        val long = sprites.labelBitmap("Ridge Repeater")
        assertTrue(long.width > short.width)
        assertTrue(short.height > 0)
    }

    @Test
    fun radioDotUsesPaletteBlueCenter() {
        val sprites = MapPinSprites(SPRITE_DENSITY)
        val dot = assertNotNull(sprites.pathPointBitmap(repeater(PinStyle.RADIO_DOT, hopIndex = null)))
        assertEquals(MapPinPalette.BLUE.toAndroidColor(), dot.getPixel(dot.width / 2, dot.height / 2))
    }

    private fun repeater(style: PinStyle, hopIndex: Int?) = MapPoint(
        id = "repeater",
        coordinate = LatLng(SPRITE_LATITUDE, SPRITE_LONGITUDE),
        pinStyle = style,
        label = null,
        isClusterable = false,
        hopIndex = hopIndex,
    )
}

private const val SPRITE_DENSITY = 1f
private const val HOP_BADGE = 3
private const val MIN_SPRITE_PX = 1
private const val SPRITE_LATITUDE = 37.0
private const val SPRITE_LONGITUDE = -122.0

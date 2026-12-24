package one.meshcore.map.ui

import one.meshcore.map.MapPinIcon
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MapStyleImageRetentionAndroidHostTest {
    @Test
    fun pinAndPillStayAndOsmSpriteGoes() {
        assertFalse(MapPinLayers.canRemoveUnusedStyleImage(MapPinIcon.REPEATER))
        assertFalse(MapPinLayers.canRemoveUnusedStyleImage(ICON_PILL))
        assertTrue(MapPinLayers.canRemoveUnusedStyleImage(labelSpriteName("Ridge")))
        assertTrue(MapPinLayers.canRemoveUnusedStyleImage("osm-sprite"))
    }
}

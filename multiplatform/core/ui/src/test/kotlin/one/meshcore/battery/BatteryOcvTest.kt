package one.meshcore.battery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BatteryOcvTest {
    private val liIon = OCVPreset.LI_ION.ocvArray

    @Test
    fun percentageMapsLiIonAndLinearFallbackBoundsAndMidpoints() {
        listOf(4500 to 100, 4190 to 100, 3720 to 50, 3100 to 0, 2800 to 0).forEach { (mv, expected) ->
            assertEquals(expected, BatteryOcv.percentage(mv, liIon), "liIon mv=$mv")
        }
        val mid = BatteryOcv.percentage(4120, liIon)
        assertTrue(mid in 94..96, "Expected ~95%, got $mid")

        val linearCases = listOf(
            4500 to 100,
            4200 to 100,
            3900 to 75,
            3600 to 50,
            3300 to 25,
            3180 to 15,
            3100 to 8,
            3060 to 5,
            3000 to 0,
            2500 to 0,
        )
        linearCases.forEach { (mv, expected) ->
            assertEquals(expected, BatteryOcv.percentage(mv, emptyList()), "linear mv=$mv")
        }
    }

    @Test
    fun activeArrayAndEditorStateResolveNamedCustomAndFallbackCurves() {
        val custom = listOf(4000, 3900, 3800, 3700, 3600, 3500, 3400, 3300, 3200, 3100, 3000)
        val customState = BatteryOcv.loadEditorState(OCVPreset.CUSTOM.rawValue, BatteryOcv.encodeCustomArray(custom))
        assertEquals(OCVPreset.CUSTOM, customState.preset)
        assertEquals(custom, customState.values)

        val liFePo4State = BatteryOcv.loadEditorState(OCVPreset.LI_FE_PO4.rawValue, null)
        assertEquals(OCVPreset.LI_FE_PO4, liFePo4State.preset)
        assertEquals(OCVPreset.LI_FE_PO4.ocvArray, liFePo4State.values)

        val customActive = listOf(4200, 4100, 4000, 3900, 3800, 3700, 3600, 3500, 3400, 3300, 3200)
        assertEquals(OCVPreset.LI_ION.ocvArray, BatteryOcv.activeArray(null, null))
        assertEquals(OCVPreset.LI_FE_PO4.ocvArray, BatteryOcv.activeArray(OCVPreset.LI_FE_PO4.rawValue, null))
        assertEquals(
            customActive,
            BatteryOcv.activeArray(OCVPreset.CUSTOM.rawValue, BatteryOcv.encodeCustomArray(customActive)),
        )
        assertEquals(OCVPreset.LI_ION.ocvArray, BatteryOcv.activeArray(OCVPreset.CUSTOM.rawValue, "invalid"))
    }

    @Test
    fun presetInvariantsPointsCategoriesAndCatalogsAreConsistent() {
        for (preset in OCVPreset.entries) {
            assertEquals(OCVPreset.POINT_COUNT, preset.ocvArray.size, preset.rawValue)
            assertTrue(preset.displayName.isNotEmpty(), preset.rawValue)
            if (preset == OCVPreset.CUSTOM) continue
            for (index in 0 until preset.ocvArray.lastIndex) {
                assertTrue(preset.ocvArray[index] > preset.ocvArray[index + 1], "${preset.rawValue} at $index")
            }
            for (value in preset.ocvArray) {
                assertTrue(value in OCVPreset.VALID_MILLIVOLT_RANGE, "${preset.rawValue} $value")
            }
        }

        assertEquals(
            listOf(4190, 4050, 3990, 3890, 3800, 3720, 3630, 3530, 3420, 3300, 3100),
            OCVPreset.LI_ION.ocvArray,
        )
        assertEquals(
            listOf(4160, 4020, 3940, 3870, 3810, 3760, 3740, 3720, 3680, 3620, 2990),
            OCVPreset.WIS_MESH_TAG.ocvArray,
        )
        assertEquals(
            listOf(7950, 7850, 7750, 7580, 7440, 7310, 7150, 7005, 6860, 6685, 6000),
            OCVPreset.LILY_GO_T_BEAM_1W.ocvArray,
        )
        assertEquals(
            listOf(4080, 3990, 3935, 3880, 3825, 3770, 3715, 3660, 3605, 3550, 3500),
            OCVPreset.THINK_NODE_M6.ocvArray,
        )
        assertEquals(
            listOf(4200, 3986, 3922, 3812, 3734, 3645, 3527, 3420, 3281, 3150, 2986),
            OCVPreset.SEEED_SOLAR_NODE.ocvArray,
        )
        val thinkNodeM1M5 = listOf(4200, 4077, 4028, 3946, 3873, 3807, 3734, 3652, 3562, 3464, 3300)
        assertEquals(thinkNodeM1M5, OCVPreset.THINK_NODE_M1.ocvArray)
        assertEquals(thinkNodeM1M5, OCVPreset.THINK_NODE_M5.ocvArray)
        assertEquals(
            listOf(4200, 4080, 3980, 3920, 3870, 3820, 3790, 3750, 3700, 3600, 3100),
            OCVPreset.THINK_NODE_M9.ocvArray,
        )
        assertEquals(
            listOf(4050, 4010, 3990, 3930, 3870, 3820, 3740, 3630, 3550, 3450, 3100),
            OCVPreset.MUZI_BASE.ocvArray,
        )
        assertEquals(
            listOf(4290, 4118, 4002, 3889, 3798, 3728, 3677, 3643, 3594, 3500, 3100),
            OCVPreset.MESH_TRACKER_X1.ocvArray,
        )

        assertEquals(
            setOf(
                OCVPreset.LI_ION,
                OCVPreset.LI_FE_PO4,
                OCVPreset.LEAD_ACID,
                OCVPreset.ALKALINE,
                OCVPreset.NI_MH,
                OCVPreset.LTO,
            ),
            OCVPreset.batteryChemistryPresets.toSet(),
        )
        assertEquals(OCVPresetCategory.BATTERY_CHEMISTRY, OCVPreset.LI_ION.category)
        assertEquals(OCVPresetCategory.DEVICE_SPECIFIC, OCVPreset.TRACKER_T1000_E.category)
        assertEquals(OCVPresetCategory.DEVICE_SPECIFIC, OCVPreset.CUSTOM.category)

        assertTrue(OCVPreset.nodePresets.containsAll(listOf(OCVPreset.LI_ION, OCVPreset.SEEED_SOLAR_NODE)))
        assertTrue(OCVPreset.nodePresets.none { it == OCVPreset.CUSTOM })
        assertTrue(OCVPreset.selectablePresets.none { it == OCVPreset.CUSTOM })
        assertEquals(OCVPreset.entries.size - 1, OCVPreset.selectablePresets.size)
        assertTrue(
            OCVPreset.selectablePresets.containsAll(
                listOf(
                    OCVPreset.LI_ION,
                    OCVPreset.THINK_NODE_M6,
                    OCVPreset.THINK_NODE_M1,
                    OCVPreset.THINK_NODE_M5,
                    OCVPreset.THINK_NODE_M9,
                    OCVPreset.MUZI_BASE,
                    OCVPreset.MESH_TRACKER_X1,
                ),
            ),
        )
    }

    @Test
    fun manufacturerLookupIsExactCaseSensitive() {
        val cases = listOf(
            "Seeed Tracker T1000-e" to OCVPreset.TRACKER_T1000_E,
            "Seeed Wio Tracker L1" to OCVPreset.SEEED_WIO_TRACKER,
            "Seeed SenseCap Solar" to OCVPreset.SEEED_SOLAR_NODE,
            "RAK WisMesh Tag" to OCVPreset.WIS_MESH_TAG,
            "LilyGo T-Beam 1W" to OCVPreset.LILY_GO_T_BEAM_1W,
            "Elecrow ThinkNode M6" to OCVPreset.THINK_NODE_M6,
            "Elecrow ThinkNode-M1" to OCVPreset.THINK_NODE_M1,
            "Elecrow ThinkNode M5" to OCVPreset.THINK_NODE_M5,
            "Elecrow ThinkNode M9" to OCVPreset.THINK_NODE_M9,
            "Muzi Base Uno" to OCVPreset.MUZI_BASE,
            "Muzi Base Duo" to OCVPreset.MUZI_BASE,
            "Seeed SenseCAP MeshTracker X1" to OCVPreset.MESH_TRACKER_X1,
            "Generic ESP32" to null,
            "Heltec MeshPocket" to null,
            "" to null,
            "seeed tracker t1000-e" to null,
            "SEEED TRACKER T1000-E" to null,
        )
        cases.forEach { (name, expected) ->
            assertEquals(expected, OCVPreset.presetForManufacturer(name), name)
        }
    }

    @Test
    fun validationAndGridErrorsCoverAscendingOutOfRangeAndIndexPercents() {
        assertNull(BatteryOcv.validationError(liIon))

        val ascending = listOf(4190, 4050, 4100, 3890, 3800, 3720, 3630, 3530, 3420, 3300, 3100)
        assertEquals(OcvCurveError.NotDescending, BatteryOcv.validationError(ascending))
        assertTrue(BatteryOcvGrid.fieldHasError(1, ascending))
        assertTrue(BatteryOcvGrid.fieldHasError(2, ascending))

        val equalAdjacent = liIon.toMutableList().also { it[3] = it[2] }
        assertEquals(OcvCurveError.NotDescending, BatteryOcv.validationError(equalAdjacent))

        val wrongSize = liIon.dropLast(1)
        assertEquals(OcvCurveError.NotDescending, BatteryOcv.validationError(wrongSize))

        val outOfRangeBottom = liIon.toMutableList().also { it[10] = 50 }
        assertEquals(OcvCurveError.OutOfRange(0), BatteryOcv.validationError(outOfRangeBottom))
        val outOfRangeMid = liIon.toMutableList().also { it[5] = 50 }
        assertEquals(OcvCurveError.OutOfRange(50), BatteryOcv.validationError(outOfRangeMid))
        val outOfRangeTop = liIon.toMutableList().also { it[0] = 100_000 }
        assertEquals(OcvCurveError.OutOfRange(100), BatteryOcv.validationError(outOfRangeTop))
        assertTrue(BatteryOcvGrid.fieldHasError(0, liIon.toMutableList().also { it[0] = 50 }))
        liIon.indices.forEach { index ->
            assertFalse(BatteryOcvGrid.fieldHasError(index, liIon), "index $index should be valid")
        }

        assertEquals(100, BatteryOcvGrid.percentAtIndex(0))
        assertEquals(50, BatteryOcvGrid.percentAtIndex(5))
        assertEquals(0, BatteryOcvGrid.percentAtIndex(10))
    }
}

package one.meshcore.layout

import one.meshcore.navigation.ToolSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SidebarLayoutTest {
    private companion object {
        const val EXPANDED_TABLET_WIDTH = 840f

        const val MEDIUM_TABLET_WIDTH = 834f

        const val ICON_SIDEBAR_UPPER_BOUND = 115
    }

    @Test
    fun expandedWidthTilesAllThreeColumns() {
        assertTrue(SidebarLayout.SIDEBAR_TILEABLE_MIN_WIDTH_DP <= EXPANDED_TABLET_WIDTH)
    }

    @Test
    fun mediumTabletWidthCollapsesRatherThanTiling() {
        assertTrue(SidebarLayout.SIDEBAR_TILEABLE_MIN_WIDTH_DP > MEDIUM_TABLET_WIDTH)
    }

    @Test
    fun sidebarWidthIsInIconOnlyRangeNotAFullSidebar() {
        assertTrue(SidebarLayout.SIDEBAR_COLUMN_WIDTH_DP <= ICON_SIDEBAR_UPPER_BOUND)
    }

    @Test
    fun theTileableMinWidthMatchesMaterialExpandedBreakpoint() {
        assertEquals(840, SidebarLayout.SIDEBAR_TILEABLE_MIN_WIDTH_DP)
    }

    @Test
    fun isSidebarWideBranchesAtTheBreakpoint() {
        assertTrue(SidebarLayout.isSidebarWide(EXPANDED_TABLET_WIDTH))
        assertFalse(SidebarLayout.isSidebarWide(MEDIUM_TABLET_WIDTH))
        assertTrue(SidebarLayout.isSidebarWide(840f))
        assertFalse(SidebarLayout.isSidebarWide(839f))
    }

    @Test
    fun navigationRailStartsAtMaterialMedium() {
        assertFalse(SidebarLayout.isMaterialMedium(599f))
        assertTrue(SidebarLayout.isMaterialMedium(600f))
        assertTrue(SidebarLayout.isMaterialMedium(MEDIUM_TABLET_WIDTH))
        assertFalse(SidebarLayout.isSidebarWide(600f))
    }

    @Test
    fun aSidebarCollapsingToolCollapsesTheSidebarEvenWhenTheContainerIsWide() {
        assertFalse(SidebarLayout.isSidebarTiled(isWide = true, toolCollapsesSidebar = true))
    }

    @Test
    fun aWideContainerTilesTheSidebarWhenNoSidebarCollapsingToolIsOpen() {
        assertTrue(SidebarLayout.isSidebarTiled(isWide = true, toolCollapsesSidebar = false))
    }

    @Test
    fun aNarrowContainerDoesNotTileTheSidebar() {
        assertFalse(SidebarLayout.isSidebarTiled(isWide = false, toolCollapsesSidebar = false))
    }

    @Test
    fun lineOfSightTracePathAndLiveMapCollapseTheSidebarOtherToolsKeepIt() {
        assertTrue(ToolSelection.LINE_OF_SIGHT.prefersCollapsedSidebar)
        assertTrue(ToolSelection.TRACE_PATH.prefersCollapsedSidebar)
        assertTrue(ToolSelection.LIVE_MAP.prefersCollapsedSidebar)
        val otherTools = ToolSelection.entries.filter {
            it != ToolSelection.LINE_OF_SIGHT &&
                it != ToolSelection.TRACE_PATH &&
                it != ToolSelection.LIVE_MAP
        }
        for (tool in otherTools) {
            assertFalse(tool.prefersCollapsedSidebar)
        }
    }
}

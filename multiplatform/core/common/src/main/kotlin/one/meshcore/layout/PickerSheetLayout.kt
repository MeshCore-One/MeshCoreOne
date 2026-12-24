package one.meshcore.layout

object PickerSheetLayout {
    const val MEDIUM_HEIGHT_FRACTION = 0.55f

    fun heightFraction(containerWidthDp: Float, compactFraction: Float): Float =
        if (SidebarLayout.isMaterialMedium(containerWidthDp)) {
            MEDIUM_HEIGHT_FRACTION
        } else {
            compactFraction
        }
}

object SidebarLayout {
    const val SIDEBAR_COLUMN_WIDTH_DP: Int = 80

    const val DETAIL_COLUMN_APPROX_MIN_WIDTH_DP: Int = 320

    const val CONTENT_COLUMN_TILEABLE_MIN_WIDTH_DP: Int = 380

    const val SIDEBAR_TILEABLE_MIN_WIDTH_DP: Int = 840

    const val MATERIAL_MEDIUM_MIN_WIDTH_DP: Int = 600

    const val LINE_OF_SIGHT_PANEL_WIDTH_MIN_DP: Int = 380
    const val LINE_OF_SIGHT_PANEL_WIDTH_IDEAL_DP: Int = 440
    const val LINE_OF_SIGHT_PANEL_WIDTH_MAX_DP: Int = 560

    fun isSidebarWide(containerWidthDp: Float): Boolean = containerWidthDp >= SIDEBAR_TILEABLE_MIN_WIDTH_DP

    fun isMaterialMedium(containerWidthDp: Float): Boolean = containerWidthDp >= MATERIAL_MEDIUM_MIN_WIDTH_DP

    fun isSidebarTiled(isWide: Boolean, toolCollapsesSidebar: Boolean): Boolean = isWide && !toolCollapsesSidebar
}

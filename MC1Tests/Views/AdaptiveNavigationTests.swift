@testable import MC1
@testable import MC1Services
import SwiftUI
import Testing

@Suite("Adaptive navigation", .serialized)
@MainActor
struct AdaptiveNavigationTests {
  private enum OverlayWidth {
    static let portraitSplit: CGFloat = 669
    static let portraitDetail: CGFloat = 669
    static let withinToleranceDetail: CGFloat = 661
    static let beyondToleranceDetail: CGFloat = 660
    static let landscapeSplit: CGFloat = 951
    static let landscapeDetail: CGFloat = 631
    static let padSplit: CGFloat = 1024
    static let padDetail: CGFloat = 704
    static let unmeasured: CGFloat = 0
  }

  // MARK: - Presentation recipe

  @Test(arguments: [true, false])
  func `collapsed compact detail hides tabs only for the selected section`(
    sectionIsSelected: Bool
  ) {
    let visibility = SectionSplitPresentation.tabBarVisibility(
      sizeClass: .compact,
      settledColumnVisibility: .all,
      tabBarPlacement: .bottomBar,
      hasVerticalTabBar: false,
      preferredColumn: .detail,
      hasSelection: true,
      sectionIsSelected: sectionIsSelected
    )
    #expect(visibility == (sectionIsSelected ? .hidden : .automatic))
  }

  @Test
  func `compact sidebar leaves the tab bar automatic`() {
    let visibility = SectionSplitPresentation.tabBarVisibility(
      sizeClass: .compact,
      settledColumnVisibility: .all,
      tabBarPlacement: .bottomBar,
      hasVerticalTabBar: false,
      preferredColumn: .sidebar,
      hasSelection: false,
      sectionIsSelected: true
    )
    #expect(visibility == .automatic)
  }

  @Test(arguments: [NavigationSplitViewVisibility.all, .detailOnly], [false, true])
  func `horizontal bottom bar hides only for a settled alone detail`(
    settledColumnVisibility: NavigationSplitViewVisibility,
    hasSelection: Bool
  ) {
    let visibility = SectionSplitPresentation.tabBarVisibility(
      sizeClass: .regular,
      settledColumnVisibility: settledColumnVisibility,
      tabBarPlacement: .bottomBar,
      hasVerticalTabBar: false,
      preferredColumn: .sidebar,
      hasSelection: hasSelection,
      sectionIsSelected: true
    )
    let hidesBottomTabs = settledColumnVisibility == .detailOnly && hasSelection
    #expect(visibility == (hidesBottomTabs ? .hidden : .automatic))
  }

  @Test
  func `vertical tab bar never hides for a settled alone detail`() {
    let visibility = SectionSplitPresentation.tabBarVisibility(
      sizeClass: .regular,
      settledColumnVisibility: .detailOnly,
      tabBarPlacement: .bottomBar,
      hasVerticalTabBar: true,
      preferredColumn: .sidebar,
      hasSelection: true,
      sectionIsSelected: true
    )
    #expect(visibility == .automatic)
  }

  @Test
  func `non-bottom placements and an unselected section leave the tab bar automatic`() {
    for placement: TabBarPlacement? in [.topBar, .sidebar, nil] {
      let visibility = SectionSplitPresentation.tabBarVisibility(
        sizeClass: .regular,
        settledColumnVisibility: .detailOnly,
        tabBarPlacement: placement,
        hasVerticalTabBar: false,
        preferredColumn: .sidebar,
        hasSelection: true,
        sectionIsSelected: true
      )
      #expect(visibility == .automatic, "placement=\(String(describing: placement))")
    }
    let unselected = SectionSplitPresentation.tabBarVisibility(
      sizeClass: .regular,
      settledColumnVisibility: .detailOnly,
      tabBarPlacement: .bottomBar,
      hasVerticalTabBar: false,
      preferredColumn: .detail,
      hasSelection: true,
      sectionIsSelected: false
    )
    #expect(unselected == .automatic)
  }

  @Test
  func `compact sidebar preferred column clears the root`() {
    let action = SectionSplitPresentation.preferredColumnAction(
      preferredColumn: .sidebar,
      sizeClass: .compact,
      nestedPathIsEmpty: true
    )
    #expect(action == .clearRootSelection)
  }

  @Test
  func `nested path keeps the root when compact preferred column is sidebar`() {
    let action = SectionSplitPresentation.preferredColumnAction(
      preferredColumn: .sidebar,
      sizeClass: .compact,
      nestedPathIsEmpty: false
    )
    #expect(action == .none)
  }

  @Test
  func `regular preferred sidebar does not overlay the selected detail`() {
    let action = SectionSplitPresentation.preferredColumnAction(
      preferredColumn: .sidebar,
      sizeClass: .regular,
      nestedPathIsEmpty: true
    )
    #expect(action == .none)
  }

  @Test
  func `expanding compact to regular tiles list and detail`() {
    let presentation = SectionSplitPresentation.presentationForSizeClassChange(
      from: .compact,
      to: .regular,
      hasSelection: true
    )
    #expect(presentation.columnVisibility == .all)
    #expect(presentation.preferredColumn == .sidebar)
  }

  @Test
  func `collapsing regular to compact with a selection shows the detail`() {
    let presentation = SectionSplitPresentation.presentationForSizeClassChange(
      from: .regular,
      to: .compact,
      hasSelection: true
    )
    #expect(presentation.columnVisibility == nil)
    #expect(presentation.preferredColumn == .detail)
  }

  @Test
  func `collapsing regular to compact without a selection leaves the columns alone`() {
    let presentation = SectionSplitPresentation.presentationForSizeClassChange(
      from: .regular,
      to: .compact,
      hasSelection: false
    )
    #expect(presentation.columnVisibility == nil)
    #expect(presentation.preferredColumn == nil)
  }

  @Test
  func `compact selection prefers detail and a regular width leaves the column alone`() {
    #expect(SectionSplitPresentation.preferredColumn(sizeClass: .compact, hasSelection: true) == .detail)
    #expect(SectionSplitPresentation.preferredColumn(sizeClass: .compact, hasSelection: false) == .sidebar)
    #expect(SectionSplitPresentation.preferredColumn(sizeClass: .regular, hasSelection: true) == nil)
    #expect(SectionSplitPresentation.preferredColumn(sizeClass: .regular, hasSelection: false) == nil)
  }

  @Test
  func `overlay portrait widths report an overlaying sidebar`() {
    #expect(SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .regular,
      columnVisibility: .all,
      splitWidth: OverlayWidth.portraitSplit,
      detailWidth: OverlayWidth.portraitDetail
    ))
    #expect(SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .regular,
      columnVisibility: .all,
      splitWidth: OverlayWidth.portraitSplit,
      detailWidth: OverlayWidth.withinToleranceDetail
    ))
  }

  @Test
  func `tiled widths report no overlay`() {
    #expect(!SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .regular,
      columnVisibility: .all,
      splitWidth: OverlayWidth.portraitSplit,
      detailWidth: OverlayWidth.beyondToleranceDetail
    ))
    #expect(!SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .regular,
      columnVisibility: .all,
      splitWidth: OverlayWidth.landscapeSplit,
      detailWidth: OverlayWidth.landscapeDetail
    ))
    #expect(!SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .regular,
      columnVisibility: .all,
      splitWidth: OverlayWidth.padSplit,
      detailWidth: OverlayWidth.padDetail
    ))
  }

  @Test
  func `detail only compact and unmeasured widths never overlay`() {
    #expect(!SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .regular,
      columnVisibility: .detailOnly,
      splitWidth: OverlayWidth.portraitSplit,
      detailWidth: OverlayWidth.portraitDetail
    ))
    #expect(!SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .compact,
      columnVisibility: .all,
      splitWidth: OverlayWidth.portraitSplit,
      detailWidth: OverlayWidth.portraitDetail
    ))
    #expect(!SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .regular,
      columnVisibility: .all,
      splitWidth: OverlayWidth.unmeasured,
      detailWidth: OverlayWidth.portraitDetail
    ))
    #expect(!SectionSplitPresentation.isSidebarOverlaying(
      sizeClass: .regular,
      columnVisibility: .all,
      splitWidth: OverlayWidth.portraitSplit,
      detailWidth: OverlayWidth.unmeasured
    ))
  }
}

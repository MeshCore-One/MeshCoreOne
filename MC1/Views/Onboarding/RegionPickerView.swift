import MC1Services
import SwiftUI

/// Country and state picker; hides the state row when no subdivision catalog exists.
struct RegionPickerView: View {
  @Binding var selection: PresetLocation?
  @State private var activeSheet: RegionPickerRows.Sheet?

  var body: some View {
    Form {
      Section {
        RegionPickerRows(selection: $selection, activeSheet: $activeSheet)
      }
    }
    .regionPickerSheet($activeSheet, selection: $selection)
  }
}

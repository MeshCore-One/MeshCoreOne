import MC1Services
import SwiftUI

struct PathHashModeSection: View {
  @Environment(\.appState) private var appState
  @Environment(\.appTheme) private var theme
  @Environment(\.dismiss) private var dismiss
  @State private var selectedWidth: RoutingHashWidth?
  @State private var isApplying = false
  @State private var errorMessage: String?
  @State private var retryAlert = RetryAlertState()

  private var deviceWidth: RoutingHashWidth {
    appState.connectedDevice.flatMap { RoutingHashWidth(pathHashMode: $0.pathHashMode) } ?? .oneByte
  }

  var body: some View {
    Section {
      Picker(L10n.Settings.PathHashMode.label, selection: Binding(
        get: { selectedWidth ?? deviceWidth },
        set: { newWidth in
          guard newWidth != (selectedWidth ?? deviceWidth) else { return }
          selectedWidth = newWidth
          applyWidth(newWidth)
        }
      )) {
        ForEach(RoutingHashWidth.allCases, id: \.self) { width in
          Text(label(for: width)).tag(width)
        }
      }
      .pickerStyle(.menu)
      .tint(.primary)
      .radioDisabled(for: appState.connectionState, or: isApplying)
    } header: {
      Text(L10n.Settings.PathHashMode.header)
    } footer: {
      Text(L10n.Settings.PathHashMode.footer)
    }
    .themedRowBackground(theme)
    .onAppear {
      selectedWidth = deviceWidth
    }
    .onChange(of: appState.connectedDevice?.pathHashMode) { _, newValue in
      if let newValue, let width = RoutingHashWidth(pathHashMode: newValue) {
        selectedWidth = width
      }
    }
    .errorAlert($errorMessage)
    .retryAlert(retryAlert)
  }

  private func label(for width: RoutingHashWidth) -> String {
    switch width {
    case .oneByte: L10n.Settings.PathHashMode.oneByte
    case .twoByte: L10n.Settings.PathHashMode.twoBytes
    case .threeByte: L10n.Settings.PathHashMode.threeBytes
    }
  }

  private func applyWidth(_ width: RoutingHashWidth) {
    isApplying = true
    Task {
      do {
        guard let settingsService = appState.services?.settingsService else {
          throw ConnectionError.notConnected
        }
        _ = try await settingsService.setPathHashModeVerified(width)
        retryAlert.reset()
      } catch let error as SettingsServiceError where error.isRetryable {
        selectedWidth = deviceWidth
        retryAlert.show(
          message: error.userFacingMessage,
          onRetry: { applyWidth(width) },
          onMaxRetriesExceeded: { dismiss() }
        )
      } catch {
        errorMessage = error.userFacingMessage
        selectedWidth = deviceWidth
      }
      isApplying = false
    }
  }
}

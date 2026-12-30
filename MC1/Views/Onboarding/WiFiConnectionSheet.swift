import MC1Services
import SwiftUI

/// Sheet for entering WiFi connection details (hostname or IP address and port).
struct WiFiConnectionSheet: View {
  @Environment(\.dismiss) private var dismiss
  @Environment(\.appState) private var appState
  @Environment(\.horizontalSizeClass) private var horizontalSizeClass

  @State private var ipAddress = ""
  @State private var port = String(ConnectionMethod.defaultWiFiPort)
  @State private var isConnecting = false
  @State private var errorMessage: String?

  @FocusState private var focusedField: WiFiField?

  private var isValidInput: Bool {
    WiFiAddressFields.isValidHost(ipAddress) && WiFiAddressFields.isValidPort(port)
  }

  private var usesFullKeyboardInput: Bool {
    horizontalSizeClass == .regular
  }

  var body: some View {
    NavigationStack {
      Form {
        WiFiAddressFields(
          ipAddress: $ipAddress,
          port: $port,
          focusedField: $focusedField,
          sectionHeader: L10n.Onboarding.WifiConnection.ConnectionDetails.header,
          sectionFooter: L10n.Onboarding.WifiConnection.ConnectionDetails.footer,
          onPortSubmit: { connect() }
        )

        if let errorMessage {
          Section {
            Label(errorMessage, systemImage: "exclamationmark.triangle")
              .foregroundStyle(.red)
          }
        }

        Section {
          Button {
            connect()
          } label: {
            HStack {
              Spacer()
              if isConnecting {
                ProgressView()
                  .controlSize(.small)
                Text(L10n.Onboarding.WifiConnection.connecting)
              } else {
                Text(L10n.Onboarding.WifiConnection.connect)
              }
              Spacer()
            }
          }
          .disabled(!isValidInput || isConnecting)
        }
      }
      .navigationTitle(L10n.Onboarding.WifiConnection.title)
      .navigationBarTitleDisplayMode(.inline)
      .wifiSheetToolbar(focusedField: $focusedField, isProcessing: isConnecting)
      .interactiveDismissDisabled(isConnecting)
      .onAppear {
        if !usesFullKeyboardInput {
          focusedField = .ipAddress
        }
        Task { await LocalNetworkProbe.triggerPrivacyPrompt() }
      }
    }
    .presentationSizing(.page)
  }

  private func connect() {
    focusedField = nil

    guard let portNumber = UInt16(port) else {
      errorMessage = L10n.Onboarding.WifiConnection.Error.invalidPort
      return
    }

    isConnecting = true
    errorMessage = nil

    Task {
      do {
        let result = try await appState.connectViaWiFi(
          host: WiFiAddressFields.normalizedHost(ipAddress),
          port: portNumber
        )
        guard case let .operational(snapshot) = result, appState.connectionManager.isCurrent(snapshot) else {
          isConnecting = false
          return
        }
        dismiss()
        // Navigate directly to radio settings
        appState.onboarding.onboardingPath.append(.region)
      } catch {
        isConnecting = false
        guard let failure = appState.currentConnectionFailure(error) else { return }
        errorMessage = failure.userFacingMessage
      }
    }
  }
}

#Preview {
  WiFiConnectionSheet()
    .environment(\.appState, AppState())
}

import Foundation
import MC1Services
import Observation

@Observable
@MainActor
final class RadioWiFiViewModel {
  enum RecoverySurface: Equatable { case connection, wifiPage, editor }
  enum AlertAction: Sendable { case wifiWarning, clear, reboot }

  private enum Confirmation { case save, disable, clear, reboot }

  private static let minSSIDBytes = 1
  private static let maxSSIDBytes = 32
  private static let maxPasswordBytes = 63
  private static let nullByte: UInt8 = 0

  private var settingsServiceProvider: @MainActor () -> SettingsService? = { nil }
  private var connectionStateProvider: @MainActor () -> DeviceConnectionState = { .disconnected }
  private var connectedDeviceProvider: @MainActor () -> DeviceDTO? = { nil }
  private var currentTransportTypeProvider: @MainActor () -> TransportType? = { nil }

  private var activeRadioID: UUID?
  private var rebootPendingByRadio: [UUID: Bool] = [:]
  private var hasLoadedStatus = false
  private var editorLoaded = false
  private var baselineSSID = ""
  private var baselinePassword = ""
  private var confirmation: Confirmation?

  private(set) var wifiSettingsSupport: ConnectionLinkRows.WiFiSettingsSupport = .unknown
  private(set) var wifiEnabled = false
  private(set) var networkName: String?
  private(set) var statusConnected = false
  private(set) var ipAddress: String?
  private(set) var editorOpen = false
  private(set) var isLoading = false
  private(set) var isWriting = false

  var ssidField = ""
  var passwordField = ""
  var errorMessage: String?

  var settingsService: SettingsService? { settingsServiceProvider() }
  var connectionState: DeviceConnectionState { connectionStateProvider() }
  var connectedDevice: DeviceDTO? { connectedDeviceProvider() }
  var currentTransportType: TransportType? { currentTransportTypeProvider() }

  var showsSection: Bool { wifiSettingsSupport == .supported }
  var isBusy: Bool { isLoading || isWriting }

  var canRunCommands: Bool {
    !isBusy && showsSection && connectionState == .ready && settingsService != nil
  }

  var canEditNetwork: Bool { canRunCommands }
  var canClear: Bool { canRunCommands && networkName != nil }
  var needsEditorRead: Bool { editorOpen && !editorLoaded }

  var rebootPending: Bool {
    guard showsSection, let radioID = connectedDevice?.radioID else { return false }
    return rebootPendingByRadio[radioID] == true
  }

  var networkValue: String {
    networkName ?? (hasLoadedStatus
      ? L10n.Settings.RadioWiFi.Network.notSet
      : L10n.Settings.DeviceInfo.unknown)
  }

  var statusValue: String {
    guard hasLoadedStatus else { return L10n.Settings.DeviceInfo.unknown }
    return statusConnected
      ? L10n.Settings.RadioWiFi.Status.connected
      : L10n.Settings.RadioWiFi.Status.notConnected
  }

  var canSave: Bool {
    guard canEditNetwork, editorLoaded else { return false }
    let changed = !ssidField.utf8.elementsEqual(baselineSSID.utf8)
      || !passwordField.utf8.elementsEqual(baselinePassword.utf8)
    return changed && Self.validCredentials(ssid: ssidField, password: passwordField)
  }

  var editorFooter: String {
    let bytes = ssidField.utf8.count
    if bytes < Self.minSSIDBytes { return L10n.Settings.RadioWiFi.Editor.emptyName }
    if bytes > Self.maxSSIDBytes { return L10n.Settings.RadioWiFi.Editor.nameLength }
    if passwordField.utf8.count > Self.maxPasswordBytes {
      return L10n.Settings.RadioWiFi.Editor.passwordLength
    }
    if !Self.isRepresentable(ssidField) || !Self.isRepresentable(passwordField) {
      return L10n.Settings.RadioWiFi.Editor.unsupportedCharacter
    }
    return L10n.Settings.RadioWiFi.Editor.footer
  }

  var clearMessage: String {
    currentTransportType == .wifi
      ? L10n.Settings.RadioWiFi.Alert.Clear.wifiMessage
      : L10n.Settings.RadioWiFi.Alert.Clear.message
  }

  var rebootMessage: String {
    guard showsSection else { return L10n.Settings.RadioWiFi.Alert.Reboot.restart }
    guard wifiEnabled else { return L10n.Settings.RadioWiFi.Alert.Reboot.disabled }
    return networkName.map(L10n.Settings.RadioWiFi.Alert.Reboot.join)
      ?? L10n.Settings.RadioWiFi.Alert.Reboot.restart
  }

  var showingWiFiWarning: Bool {
    get {
      switch confirmation {
      case .save, .disable: true
      default: false
      }
    }
    set { if !newValue { cancelWiFiWarning() } }
  }

  var showingClearConfirm: Bool {
    get { if case .clear = confirmation { true } else { false } }
    set { if !newValue, case .clear = confirmation { confirmation = nil } }
  }

  var showingRebootConfirm: Bool {
    get { if case .reboot = confirmation { true } else { false } }
    set { if !newValue { cancelReboot() } }
  }

  var linkWarningTitle: String {
    if case .save = confirmation {
      L10n.Settings.RadioWiFi.Alert.Save.title
    } else {
      L10n.Settings.RadioWiFi.Alert.TurnOff.title
    }
  }

  var linkWarningConfirmTitle: String {
    if case .save = confirmation {
      L10n.Localizable.Common.save
    } else {
      L10n.Settings.RadioWiFi.Alert.TurnOff.confirm
    }
  }

  func configure(
    settingsService: @escaping @MainActor () -> SettingsService?,
    connectionState: @escaping @MainActor () -> DeviceConnectionState,
    connectedDevice: @escaping @MainActor () -> DeviceDTO?,
    currentTransportType: @escaping @MainActor () -> TransportType?
  ) {
    settingsServiceProvider = settingsService
    connectionStateProvider = connectionState
    connectedDeviceProvider = connectedDevice
    currentTransportTypeProvider = currentTransportType
  }

  func recoverySurface(wifiPageVisible: Bool) -> RecoverySurface? {
    guard errorMessage != nil else { return nil }
    return editorOpen ? .editor : (wifiPageVisible ? .wifiPage : .connection)
  }

  func load() async {
    let currentRadioID = connectedDevice?.radioID
    if currentRadioID != activeRadioID {
      activeRadioID = currentRadioID
      resetTransientState()
    }
    guard connectionState == .ready, let settings = settingsService, let device = connectedDevice else {
      statusConnected = false
      ipAddress = nil
      if settingsService == nil { closeEditor() }
      return
    }
    guard !isBusy else { return }
    guard device.supportsRadioCLI else {
      wifiSettingsSupport = .unknown
      return
    }
    await fetchStatus(using: settings, radioID: device.radioID)
  }

  func refresh() async {
    await load()
  }

  func openEditor() {
    guard canEditNetwork else { return }
    ssidField = networkName ?? ""
    passwordField = ""
    baselineSSID = ""
    baselinePassword = ""
    editorLoaded = false
    editorOpen = true
  }

  func closeEditor() {
    editorOpen = false
    editorLoaded = false
    confirmation = nil
    ssidField = ""
    passwordField = ""
    baselineSSID = ""
    baselinePassword = ""
  }

  func loadEditor() async {
    guard !isBusy, connectionState == .ready, let settings = settingsService,
          let radioID = connectedDevice?.radioID else { return }
    isLoading = true
    defer { isLoading = false }
    do {
      let credentials = try await settings.readRadioWiFiCredentials()
      guard editorOpen, connectedDevice?.radioID == radioID else { return }
      baselineSSID = credentials.ssid
      baselinePassword = credentials.password
      ssidField = credentials.ssid
      passwordField = credentials.password
      editorLoaded = true
      networkName = credentials.ssid.isEmpty ? nil : credentials.ssid
      errorMessage = nil
    } catch is CancellationError {
      return
    } catch {
      if editorOpen, connectedDevice?.radioID == radioID {
        errorMessage = error.userFacingMessage
      }
    }
  }

  func setWiFiEnabled(_ enabled: Bool) async {
    guard canRunCommands else { return }
    if !enabled, currentTransportType == .wifi {
      confirmation = .disable
    } else {
      await performSetEnabled(enabled)
    }
  }

  func requestSave() async {
    guard canSave else { return }
    if currentTransportType == .wifi {
      confirmation = .save
    } else {
      await performSave()
    }
  }

  func requestClear() {
    guard canClear else { return }
    confirmation = .clear
  }

  func requestReboot() {
    guard canRunCommands, rebootPending else { return }
    confirmation = .reboot
  }

  func cancelWiFiWarning() {
    switch confirmation {
    case .save, .disable: confirmation = nil
    default: break
    }
  }

  func cancelReboot() {
    if case .reboot = confirmation { confirmation = nil }
  }

  @discardableResult
  func confirmFromAlert(_ action: AlertAction) -> Task<Void, Never> {
    let captured: Confirmation?
    switch (action, confirmation) {
    case (.wifiWarning, .save), (.wifiWarning, .disable), (.clear, .clear), (.reboot, .reboot):
      captured = confirmation
      confirmation = nil
    default:
      captured = nil
    }
    return Task {
      switch captured {
      case .save: await performSave()
      case .disable: await performSetEnabled(false)
      case .clear: await performClear()
      case .reboot: await performReboot()
      case nil: break
      }
    }
  }

  private func fetchStatus(using settings: SettingsService, radioID: UUID) async {
    isLoading = true
    defer { isLoading = false }
    do {
      let status = try await settings.readRadioWiFiStatus()
      guard connectedDevice?.radioID == radioID, connectionState == .ready else { return }
      apply(status)
      errorMessage = nil
    } catch is CancellationError {
      return
    } catch {
      guard connectedDevice?.radioID == radioID else { return }
      statusConnected = false
      ipAddress = nil
      errorMessage = error.userFacingMessage
    }
  }

  private func apply(_ status: SettingsService.RadioWiFiStatus) {
    switch status {
    case .unavailable:
      wifiSettingsSupport = .unavailable
      hasLoadedStatus = false
      wifiEnabled = false
      networkName = nil
      statusConnected = false
      ipAddress = nil
    case let .supported(enabled, networkName, associated, ipAddress):
      wifiSettingsSupport = .supported
      hasLoadedStatus = true
      wifiEnabled = enabled
      self.networkName = networkName
      statusConnected = associated
      self.ipAddress = ipAddress
    }
  }

  private func performSetEnabled(_ enabled: Bool) async {
    guard canRunCommands, let settings = settingsService,
          let radioID = connectedDevice?.radioID else { return }
    isWriting = true
    defer { isWriting = false }
    do {
      try await settings.setRadioWiFiEnabled(enabled)
      guard connectedDevice?.radioID == radioID else { return }
      wifiEnabled = enabled
      rebootPendingByRadio[radioID] = true
      errorMessage = nil
    } catch is CancellationError {
      return
    } catch {
      if connectedDevice?.radioID == radioID { errorMessage = error.userFacingMessage }
    }
  }

  private func performSave() async {
    guard canSave, let settings = settingsService,
          let radioID = connectedDevice?.radioID else { return }
    let ssid = ssidField
    let password = passwordField
    let ssidChanged = !ssid.utf8.elementsEqual(baselineSSID.utf8)
    let passwordChanged = !password.utf8.elementsEqual(baselinePassword.utf8)
    isWriting = true
    defer { isWriting = false }
    do {
      try await settings.saveRadioWiFiCredentials(
        ssid: (ssidChanged || passwordChanged) ? ssid : nil,
        password: passwordChanged ? password : nil
      )
      guard connectedDevice?.radioID == radioID else { return }
      networkName = ssid
      rebootPendingByRadio[radioID] = true
      errorMessage = nil
      closeEditor()
    } catch is CancellationError {
      return
    } catch {
      if connectedDevice?.radioID == radioID { errorMessage = error.userFacingMessage }
    }
  }

  private func performClear() async {
    guard canClear, let settings = settingsService,
          let radioID = connectedDevice?.radioID else { return }
    isWriting = true
    defer { isWriting = false }
    do {
      try await settings.clearRadioWiFi()
      guard connectedDevice?.radioID == radioID else { return }
      rebootPendingByRadio[radioID] = true
      networkName = nil
      statusConnected = false
      ipAddress = nil
      errorMessage = nil
      closeEditor()
      if let status = try? await settings.readRadioWiFiStatus(),
         connectedDevice?.radioID == radioID {
        apply(status)
      }
    } catch is CancellationError {
      return
    } catch {
      if connectedDevice?.radioID == radioID { errorMessage = error.userFacingMessage }
    }
  }

  private func performReboot() async {
    guard canRunCommands, let settings = settingsService,
          let radioID = connectedDevice?.radioID else { return }
    isWriting = true
    defer { isWriting = false }
    do {
      try await settings.reboot()
      rebootPendingByRadio[radioID] = false
      errorMessage = nil
    } catch is CancellationError {
      return
    } catch {
      if connectedDevice?.radioID == radioID { errorMessage = error.userFacingMessage }
    }
  }

  private func resetTransientState() {
    wifiSettingsSupport = .unknown
    hasLoadedStatus = false
    wifiEnabled = false
    networkName = nil
    statusConnected = false
    ipAddress = nil
    errorMessage = nil
    closeEditor()
  }

  private static func isRepresentable(_ text: String) -> Bool {
    !text.utf8.contains(nullByte)
  }

  private static func validCredentials(ssid: String, password: String) -> Bool {
    (minSSIDBytes...maxSSIDBytes).contains(ssid.utf8.count)
      && password.utf8.count <= maxPasswordBytes
      && isRepresentable(ssid)
      && isRepresentable(password)
  }
}

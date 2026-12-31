import MC1Services
import OSLog
import SwiftUI

private let logger = Logger(subsystem: "com.mc1", category: "NodeSettingsViewModel")

/// Shared logic for repeater and room settings view models.
/// Owns CLI transport, device info, radio, identity, contact info,
/// security, and device action methods.
@Observable
@MainActor
final class NodeSettingsViewModel {
  // MARK: - Session

  var session: AuthenticatedRemoteNode?

  // MARK: - Device Info

  var firmwareVersion: String?
  private var deviceTimeReading: RemoteClockReading?
  /// Positive means the node's clock is ahead of `now`.
  var clockDrift: TimeInterval?
  /// Reference clock used when measuring `clockDrift`.
  var now: () -> Date = Date.init
  var isLoadingDeviceInfo = false
  var deviceInfoError = false
  var deviceInfoLoaded: Bool {
    deviceTimeReading != nil
  }

  var deviceTime: String? {
    guard let reading = deviceTimeReading else { return nil }
    let date = reading.utcDate
    let timeString = date.formatted(date: .omitted, time: .shortened)
    let dateString = date.formatted(.dateTime.year(.twoDigits).month(.twoDigits).day(.twoDigits))
    return "\(timeString) - \(dateString)"
  }

  func applyDeviceTime(_ reading: RemoteClockReading) {
    deviceTimeReading = reading
    clockDrift = reading.drift(relativeTo: now())
  }

  // MARK: - Identity

  var name: String?
  var latitude: Double?
  var longitude: Double?
  private(set) var originalName: String?
  private(set) var originalLatitude: Double?
  private(set) var originalLongitude: Double?
  var isLoadingIdentity = false
  var identityError = false
  var identityLoaded: Bool {
    originalLatitude != nil || originalLongitude != nil
  }

  var identitySettingsModified: Bool {
    (name != nil && name != originalName) ||
      (latitude != nil && latitude != originalLatitude) ||
      (longitude != nil && longitude != originalLongitude)
  }

  var nameError: String?
  var latitudeError: String?
  var longitudeError: String?

  // MARK: - Radio

  var frequency: Double?
  var bandwidth: Double?
  var spreadingFactor: Int?
  var codingRate: Int?
  var isLoadingRadio = false
  var radioError = false
  var radioLoaded: Bool {
    frequency != nil
  }

  var radioSettingsModified = false

  // MARK: - Contact Info

  static let ownerInfoMaxLength = RemoteNodeService.settingsLimits.ownerInfoMaxLength

  var ownerInfo: String?
  private(set) var originalOwnerInfo: String?
  var isLoadingContactInfo = false
  var contactInfoError = false
  var contactInfoLoaded: Bool {
    originalOwnerInfo != nil
  }

  /// Gated on `contactInfoLoaded` so the text field's empty pre-fetch value can't
  /// enable Apply and wipe the node's owner info before the current value arrives.
  var contactInfoSettingsModified: Bool {
    contactInfoLoaded && ownerInfo != originalOwnerInfo
  }

  var ownerInfoCharCount: Int {
    (ownerInfo ?? "").count
  }

  var isOwnerInfoTooLong: Bool {
    ownerInfoCharCount > Self.ownerInfoMaxLength
  }

  // MARK: - Security

  var newPassword: String = ""
  var confirmPassword: String = ""

  // MARK: - Expansion State

  var isDeviceInfoExpanded = false
  var isRadioExpanded = false
  var isIdentityExpanded = false
  var isContactInfoExpanded = false
  var isSecurityExpanded = false

  // MARK: - Global State

  var isApplying = false
  var isRebooting = false
  var errorMessage: String?
  var successMessage: String?
  var showSuccessAlert = false
  var identityApplySuccess = false
  var contactInfoApplySuccess = false
  var changePasswordSuccess = false
  var isSendingAdvert = false

  // MARK: - Service Closures

  struct TypedOperations {
    let fetchClock: (UUID) async throws -> RemoteClockReading
    let syncClock: (UUID) async throws -> RemoteClockSyncOutcome
    let changeAdminPassword: (UUID, String) async throws -> Void
    let forceAdvert: (UUID) async throws -> RemoteAdvertOutcome
    let reboot: (UUID) async throws -> Void

    init(
      fetchClock: @escaping (UUID) async throws -> RemoteClockReading,
      syncClock: @escaping (UUID) async throws -> RemoteClockSyncOutcome,
      changeAdminPassword: @escaping (UUID, String) async throws -> Void,
      forceAdvert: @escaping (UUID) async throws -> RemoteAdvertOutcome,
      reboot: @escaping (UUID) async throws -> Void
    ) {
      self.fetchClock = fetchClock
      self.syncClock = syncClock
      self.changeAdminPassword = changeAdminPassword
      self.forceAdvert = forceAdvert
      self.reboot = reboot
    }

    init(service: RemoteNodeService) {
      fetchClock = { try await service.fetchRemoteClock(sessionID: $0) }
      syncClock = { try await service.syncRemoteClock(sessionID: $0) }
      changeAdminPassword = { try await service.changeRemoteAdminPassword(sessionID: $0, newPassword: $1) }
      forceAdvert = { try await service.forceRemoteAdvert(sessionID: $0) }
      reboot = { try await service.rebootRemoteNode(sessionID: $0) }
    }
  }

  private var sendCommandClosure: ((UUID, String, Duration) async throws -> String)?
  private var sendRawCommandClosure: ((UUID, String, Duration) async throws -> String)?
  private var typedOperations: TypedOperations?

  /// Called when firmware version or node info needs pre-fetching.
  /// Repeater sets this to binary requestOwnerInfo; Room sets this to CLI `ver`.
  var onPreFetchNodeInfo: (() async -> Void)?

  // MARK: - Configuration

  func configure(
    session: AuthenticatedRemoteNode,
    sendCommand: @escaping (UUID, String, Duration) async throws -> String,
    sendRawCommand: @escaping (UUID, String, Duration) async throws -> String,
    typedOperations: TypedOperations?
  ) {
    self.session = session
    sendCommandClosure = sendCommand
    sendRawCommandClosure = sendRawCommand
    self.typedOperations = typedOperations
  }

  /// Set name and owner info from an external source (e.g., binary protocol pre-fetch)
  private var nodeInfoEpoch = Epoch()
  var applyEpoch = Epoch()

  func setNodeInfo(firmwareVersion: String?, name: String?, ownerInfo: String?) {
    applyNodeInfo(
      firmwareVersion: firmwareVersion,
      name: name,
      ownerInfo: ownerInfo,
      ticket: nodeInfoEpoch.ticket()
    )
  }

  func applyNodeInfo(
    firmwareVersion: String?,
    name: String?,
    ownerInfo: String?,
    ticket: Epoch.Ticket
  ) {
    guard ticket.isCurrent(in: nodeInfoEpoch) else { return }
    if let firmwareVersion { self.firmwareVersion = firmwareVersion }
    if let name {
      _ = ticket.publish(name, current: &self.name, baseline: &originalName, in: nodeInfoEpoch)
    }
    if let ownerInfo {
      _ = ticket.publish(ownerInfo, current: &self.ownerInfo, baseline: &originalOwnerInfo, in: nodeInfoEpoch)
    }
  }

  func reset() {
    nodeInfoEpoch.bump()
    applyEpoch.bump()
    errorMessage = nil
    showSuccessAlert = false
    name = nil
    originalName = nil
    ownerInfo = nil
    originalOwnerInfo = nil
    firmwareVersion = nil
  }

  func cleanup() {
    sendCommandClosure = nil
    sendRawCommandClosure = nil
    typedOperations = nil
    onPreFetchNodeInfo = nil
  }

  // MARK: - CLI Transport

  func sendAndWait(
    _ command: String,
    timeout: Duration = RemoteOperationTimeoutPolicy.defaultCLITimeout,
    rawMatching: Bool = false
  ) async throws -> String {
    guard let session, let sendCmd = rawMatching ? sendRawCommandClosure : sendCommandClosure else {
      throw NodeSettingsError.noService
    }

    let response = try await sendCmd(session.id, command, timeout)
    logger.debug("Command '\(LogRedaction.cliCommand(command))' response length: \(response.count)")
    return response
  }

  // MARK: - Shared Behavior Helpers

  func fetchBehaviorFieldTimedOut<T>(
    _ command: String,
    parse: (CLIResponse) -> T?,
    isCurrent: () -> Bool,
    apply: (T) -> Void
  ) async -> Bool {
    do {
      let response = try await sendAndWait(command)
      guard isCurrent() else { return false }
      if let value = parse(CLIResponse.parse(response, forQuery: command)) {
        apply(value)
      }
      return false
    } catch is CancellationError {
      return false
    } catch {
      guard isCurrent() else { return false }
      logger.warning("Failed to run '\(LogRedaction.cliCommand(command))': \(error)")
      if case RemoteNodeError.timeout = error { return true }
      return false
    }
  }

  func applyBehaviorField<T: Equatable>(
    command: String,
    value: T?,
    original: T?,
    format: (T) -> String,
    isCurrent: () -> Bool,
    onApplied: (T) -> Void
  ) async throws -> Bool {
    guard let value, value != original else { return true }
    let response = try await sendAndWait("\(command) \(format(value))")
    guard isCurrent() else { throw CancellationError() }
    if case .ok = CLIResponse.parse(response) {
      onApplied(value)
      return true
    }
    return false
  }

  // MARK: - Fetch Methods

  func fetchDeviceInfo() async {
    isLoadingDeviceInfo = true
    deviceInfoError = false

    if firmwareVersion == nil {
      await onPreFetchNodeInfo?()
    }

    if firmwareVersion == nil {
      do {
        let response = try await sendAndWait("ver")
        if case let .version(version) = CLIResponse.parse(response, forQuery: "ver") {
          firmwareVersion = version
        }
      } catch {
        if case RemoteNodeError.timeout = error {
          deviceInfoError = true
        }
        logger.warning("Failed to get firmware version: \(error)")
      }
    }

    guard let session, let typedOperations else {
      deviceInfoError = true
      isLoadingDeviceInfo = false
      return
    }

    do {
      let reading = try await typedOperations.fetchClock(session.id)
      applyDeviceTime(reading)
    } catch {
      if case RemoteNodeError.timeout = error {
        deviceInfoError = true
      }
      logger.warning("Failed to get device time: \(error)")
    }

    isLoadingDeviceInfo = false
  }

  func fetchIdentity() async {
    isLoadingIdentity = true
    identityError = false
    var hadTimeout = false

    if originalName == nil {
      await onPreFetchNodeInfo?()
    }

    if originalName == nil {
      do {
        let response = try await sendAndWait("get name")
        if case let .name(n) = CLIResponse.parse(response, forQuery: "get name") {
          name = n
          originalName = n
        }
      } catch {
        if case RemoteNodeError.timeout = error { hadTimeout = true }
        logger.warning("Failed to get name: \(error)")
      }
    }

    do {
      let response = try await sendAndWait("get lat")
      if case let .latitude(lat) = CLIResponse.parse(response, forQuery: "get lat") {
        latitude = lat
        originalLatitude = lat
      }
    } catch {
      if case RemoteNodeError.timeout = error { hadTimeout = true }
      logger.warning("Failed to get latitude: \(error)")
    }

    do {
      let response = try await sendAndWait("get lon")
      if case let .longitude(lon) = CLIResponse.parse(response, forQuery: "get lon") {
        longitude = lon
        originalLongitude = lon
      }
    } catch {
      if case RemoteNodeError.timeout = error { hadTimeout = true }
      logger.warning("Failed to get longitude: \(error)")
    }

    if hadTimeout {
      identityError = true
    }

    isLoadingIdentity = false
  }

  func fetchRadioSettings() async {
    isLoadingRadio = true
    radioError = false
    var hadTimeout = false

    do {
      let response = try await sendAndWait("get radio")
      if case let .radio(freq, bw, sf, cr) = CLIResponse.parse(response, forQuery: "get radio") {
        frequency = freq
        bandwidth = bw
        spreadingFactor = sf
        codingRate = cr
      }
    } catch {
      if case RemoteNodeError.timeout = error { hadTimeout = true }
      logger.warning("Failed to get radio settings: \(error)")
    }

    if hadTimeout {
      radioError = true
    }

    isLoadingRadio = false
  }

  func fetchContactInfo() async {
    if originalOwnerInfo == nil {
      await onPreFetchNodeInfo?()
    }
    if originalOwnerInfo != nil { return }

    isLoadingContactInfo = true
    contactInfoError = false

    do {
      let response = try await sendAndWait("get owner.info")
      if case let .ownerInfo(info) = CLIResponse.parse(response, forQuery: "get owner.info") {
        let displayText = RemoteNodeService.displayOwnerInfo(fromWire: info)
        ownerInfo = displayText
        originalOwnerInfo = displayText
      }
    } catch {
      if case RemoteNodeError.timeout = error {
        contactInfoError = true
      }
      logger.warning("Failed to get owner info: \(error)")
    }

    isLoadingContactInfo = false
  }

  // MARK: - Success Flash

  /// How long an Apply button shows its success state before returning to idle.
  static let successFlashDuration: Duration = .seconds(1.5)

  /// Drop the section's applying flag and flash its success indicator for
  /// `successFlashDuration`. The closures target the section's own state, which
  /// may live on this shared view model or on the owning view model.
  func flashSuccess(setApplying: (Bool) -> Void, setSuccess: (Bool) -> Void) async {
    withAnimation {
      setApplying(false)
      setSuccess(true)
    }
    try? await Task.sleep(for: Self.successFlashDuration)
    withAnimation { setSuccess(false) }
  }

  // MARK: - Apply Methods

  func applyRadioSettings() async {
    guard let frequency, let bandwidth, let spreadingFactor, let codingRate else {
      errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.radioNotLoaded
      return
    }

    applyEpoch.bump()
    let ticket = applyEpoch.ticket()
    let sentFrequency = frequency
    isApplying = true
    errorMessage = nil

    do {
      let radioCommand = "set radio \(frequency),\(bandwidth),\(spreadingFactor),\(codingRate)"
      let radioResponse = try await sendAndWait(radioCommand)
      guard ticket.isCurrent(in: applyEpoch) else { return }
      if case .ok = CLIResponse.parse(radioResponse) {
        if self.frequency == sentFrequency {
          radioSettingsModified = false
        }
        successMessage = L10n.RemoteNodes.RemoteNodes.Settings.radioAppliedSuccess
        showSuccessAlert = true
      } else {
        errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.radioApplyFailed
      }
    } catch is CancellationError {
      guard ticket.isCurrent(in: applyEpoch) else { return }
    } catch {
      guard ticket.isCurrent(in: applyEpoch) else { return }
      errorMessage = error.userFacingMessage
    }

    guard ticket.isCurrent(in: applyEpoch) else { return }
    isApplying = false
  }

  func applyIdentitySettings() async {
    let validation = Self.validateIdentityFields(name: name, latitude: latitude, longitude: longitude)
    nameError = validation.name
    latitudeError = validation.latitude
    longitudeError = validation.longitude
    if validation.hasErrors { return }

    isApplying = true
    errorMessage = nil

    do {
      var allSucceeded = true

      if let name, name != originalName {
        let response = try await sendAndWait("set name \(name)")
        if case .ok = CLIResponse.parse(response) {
          originalName = name
        } else {
          allSucceeded = false
        }
      }

      if let latitude, latitude != originalLatitude {
        let response = try await sendAndWait("set lat \(latitude)")
        if case .ok = CLIResponse.parse(response) {
          originalLatitude = latitude
        } else {
          allSucceeded = false
        }
      }

      if let longitude, longitude != originalLongitude {
        let response = try await sendAndWait("set lon \(longitude)")
        if case .ok = CLIResponse.parse(response) {
          originalLongitude = longitude
        } else {
          allSucceeded = false
        }
      }

      if allSucceeded {
        await flashSuccess(
          setApplying: { isApplying = $0 },
          setSuccess: { identityApplySuccess = $0 }
        )
        return
      } else {
        errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.someSettingsFailedToApply
      }
    } catch {
      errorMessage = error.userFacingMessage
    }

    isApplying = false
  }

  func applyContactInfoSettings() async {
    isApplying = true
    errorMessage = nil

    do {
      let pipeText = RemoteNodeService.wireOwnerInfo(fromDisplay: ownerInfo ?? "")
      let response = try await sendAndWait("set owner.info \(pipeText)")
      if case .ok = CLIResponse.parse(response) {
        originalOwnerInfo = ownerInfo
        await flashSuccess(
          setApplying: { isApplying = $0 },
          setSuccess: { contactInfoApplySuccess = $0 }
        )
        return
      } else {
        errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.someSettingsFailedToApply
      }
    } catch {
      errorMessage = error.userFacingMessage
    }

    isApplying = false
  }

  // MARK: - Location Picker

  func setLocationFromPicker(latitude: Double, longitude: Double) {
    self.latitude = latitude
    self.longitude = longitude
  }

  // MARK: - Security

  func changePassword() async {
    guard !newPassword.isEmpty else {
      errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.passwordEmpty
      return
    }
    guard newPassword == confirmPassword else {
      errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.passwordMismatch
      return
    }

    guard let session, let typedOperations else {
      errorMessage = NodeSettingsError.noService.userFacingMessage
      return
    }

    isApplying = true
    errorMessage = nil

    do {
      try await typedOperations.changeAdminPassword(session.id, newPassword)
      newPassword = ""
      confirmPassword = ""
      await flashSuccess(
        setApplying: { isApplying = $0 },
        setSuccess: { changePasswordSuccess = $0 }
      )
      return
    } catch RemoteNodeError.invalidResponse {
      errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.passwordChangeFailed
    } catch {
      errorMessage = error.userFacingMessage
    }

    isApplying = false
  }

  // MARK: - Device Actions

  func reboot() async {
    guard let session, let typedOperations else { return }

    isRebooting = true
    errorMessage = nil

    do {
      try await typedOperations.reboot(session.id)
      successMessage = L10n.RemoteNodes.RemoteNodes.Settings.rebootSent
      showSuccessAlert = true
    } catch {
      errorMessage = error.userFacingMessage
    }

    isRebooting = false
  }

  func forceAdvert() async {
    guard let session, let typedOperations else { return }
    isSendingAdvert = true
    defer { isSendingAdvert = false }
    do {
      switch try await typedOperations.forceAdvert(session.id) {
      case .sent:
        successMessage = L10n.RemoteNodes.RemoteNodes.Settings.advertSent
        showSuccessAlert = true
      case let .failed(message):
        errorMessage = message.isEmpty ? L10n.RemoteNodes.RemoteNodes.Settings.someSettingsFailedToApply : message
      case let .unexpected(response):
        errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.unexpectedResponse(response)
      }
    } catch {
      errorMessage = error.userFacingMessage
    }
  }

  func syncTime() async {
    guard let session, let typedOperations else {
      errorMessage = NodeSettingsError.noService.userFacingMessage
      return
    }
    isApplying = true
    errorMessage = nil

    do {
      switch try await typedOperations.syncClock(session.id) {
      case let .synced(reading):
        if let reading {
          applyDeviceTime(reading)
        } else {
          clockDrift = nil
        }
        successMessage = L10n.RemoteNodes.RemoteNodes.Settings.timeSynced
        showSuccessAlert = true
      case .clockAhead:
        errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.clockAheadError
      case let .failed(message):
        errorMessage = message.isEmpty ? L10n.RemoteNodes.RemoteNodes.Settings.syncTimeFailed : message
      case let .unexpected(response):
        errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.unexpectedResponse(response)
      }
    } catch {
      errorMessage = error.userFacingMessage
    }

    isApplying = false
  }

  // MARK: - Shared Validation

  static let advertIntervalMinutesRange = RemoteNodeService.settingsLimits.advertIntervalMinutesRange
  static let floodIntervalHoursRange = RemoteNodeService.settingsLimits.floodIntervalHoursRange
  static let floodMaxHopsRange = RemoteNodeService.settingsLimits.floodMaxHopsRange

  struct BehaviorValidationErrors {
    var advertInterval: String?
    var floodInterval: String?
    var floodMaxHops: String?
    var hasErrors: Bool {
      advertInterval != nil || floodInterval != nil || floodMaxHops != nil
    }
  }

  static func validateBehaviorFields(
    advertInterval: Int?,
    floodInterval: Int?,
    floodMaxHops: Int?
  ) -> BehaviorValidationErrors {
    let validation = RemoteNodeService.validateBehaviorFields(
      advertIntervalMinutes: advertInterval,
      floodIntervalHours: floodInterval,
      floodMaxHops: floodMaxHops
    )
    var errors = BehaviorValidationErrors()
    if validation.advertIntervalInvalid {
      errors.advertInterval = L10n.RemoteNodes.RemoteNodes.Settings.advertIntervalValidation
    }
    if validation.floodIntervalInvalid {
      errors.floodInterval = L10n.RemoteNodes.RemoteNodes.Settings.floodIntervalValidation
    }
    if validation.floodMaxHopsInvalid {
      errors.floodMaxHops = L10n.RemoteNodes.RemoteNodes.Settings.floodMaxValidation
    }
    return errors
  }

  struct IdentityValidationErrors {
    var name: String?
    var latitude: String?
    var longitude: String?
    var hasErrors: Bool {
      name != nil || latitude != nil || longitude != nil
    }
  }

  static func validateIdentityFields(
    name: String?,
    latitude: Double?,
    longitude: Double?
  ) -> IdentityValidationErrors {
    let validation = RemoteNodeService.validateIdentityFields(
      name: name,
      latitude: latitude,
      longitude: longitude
    )
    var errors = IdentityValidationErrors()
    if validation.nameTooLong {
      errors.name = L10n.RemoteNodes.RemoteNodes.Settings.nameValidation(
        RemoteNodeService.settingsLimits.maxNodeNameBytes
      )
    }
    if validation.latitudeOutOfRange {
      errors.latitude = L10n.RemoteNodes.RemoteNodes.Settings.latitudeValidation
    }
    if validation.longitudeOutOfRange {
      errors.longitude = L10n.RemoteNodes.RemoteNodes.Settings.longitudeValidation
    }
    return errors
  }
}

import MC1Services
import OSLog
import SwiftUI

@Observable
@MainActor
final class RoomSettingsViewModel {
  // MARK: - Shared Helper

  var helper = NodeSettingsViewModel()

  // MARK: - Room Access (guest password + read-only)

  var guestPassword: String?
  var allowReadOnly: Bool?
  private var originalGuestPassword: String?
  private var originalAllowReadOnly: Bool?
  var isLoadingRoomAccess = false
  var roomAccessError = false
  var isApplyingRoomAccess = false
  var roomAccessApplySuccess = false
  var isRoomAccessExpanded = false

  var roomAccessLoaded: Bool {
    guestPassword != nil || allowReadOnly != nil
  }

  var roomAccessModified: Bool {
    (guestPassword != nil && guestPassword != originalGuestPassword) ||
      (allowReadOnly != nil && allowReadOnly != originalAllowReadOnly)
  }

  // MARK: - Behavior (advert intervals + flood)

  var advertIntervalMinutes: Int?
  var floodAdvertIntervalHours: Int?
  var floodMaxHops: Int?
  private var originalAdvertIntervalMinutes: Int?
  private var originalFloodAdvertIntervalHours: Int?
  private var originalFloodMaxHops: Int?
  var isLoadingBehavior = false
  var behaviorError = false
  private var didScheduleDeviceInfo = false
  var isApplyingBehavior = false
  var behaviorApplySuccess = false
  var isBehaviorExpanded = false

  var advertIntervalError: String?
  var floodAdvertIntervalError: String?
  var floodMaxHopsError: String?

  var behaviorLoaded: Bool {
    advertIntervalMinutes != nil || floodAdvertIntervalHours != nil || floodMaxHops != nil
  }

  var behaviorModified: Bool {
    (advertIntervalMinutes != nil && advertIntervalMinutes != originalAdvertIntervalMinutes) ||
      (floodAdvertIntervalHours != nil && floodAdvertIntervalHours != originalFloodAdvertIntervalHours) ||
      (floodMaxHops != nil && floodMaxHops != originalFloodMaxHops)
  }

  // MARK: - Dependencies

  private var roomAdminServiceProvider: @MainActor () -> RoomAdminService? = { nil }
  var roomAdminService: RoomAdminService? {
    roomAdminServiceProvider()
  }

  private let logger = Logger(subsystem: "com.mc1", category: "RoomSettings")

  // MARK: - Cleanup

  func cleanup() async {
    helper.cleanup()
  }

  // MARK: - Configuration

  /// Nil service mirrors a disconnected state; commands then no-op.
  func configure(roomAdminService: @escaping @MainActor () -> RoomAdminService?, session: RoomMembershipDTO) async {
    roomAdminServiceProvider = roomAdminService

    guard let roomAdminService = roomAdminService() else { return }

    helper.configure(
      session: .room(session),
      sendCommand: { [roomAdminService] id, cmd, timeout in
        try await roomAdminService.sendCommand(sessionID: id, command: cmd, timeout: timeout)
      },
      sendRawCommand: { [roomAdminService] id, cmd, timeout in
        try await roomAdminService.sendRawCommand(sessionID: id, command: cmd, timeout: timeout)
      }
    )

    // Room doesn't have binary protocol for node info — firmware fetched via CLI
    helper.onPreFetchNodeInfo = nil

    guard !Task.isCancelled else { return }

    if !didScheduleDeviceInfo, !helper.deviceInfoLoaded, !helper.isLoadingDeviceInfo {
      didScheduleDeviceInfo = true
      Task { await helper.fetchDeviceInfo() }
    }
  }

  func reset() {
    didScheduleDeviceInfo = false
    helper.reset()
  }

  /// Builds the node-CLI send closure, pre-binding this session's id and
  /// capturing the private admin service (a thin pass-through to
  /// `RemoteNodeService.sendRawCLICommand`). Returns nil if not configured.
  func makeNodeCLISendClosure(
    session: RoomMembershipDTO
  ) -> (@MainActor (_ command: String, _ timeout: Duration) async throws -> String)? {
    guard let roomAdminService else { return nil }
    return { [roomAdminService, sessionID = session.id] command, timeout in
      try await roomAdminService.sendRawCommand(
        sessionID: sessionID, command: command, timeout: timeout
      )
    }
  }

  // MARK: - Room Access Fetch/Apply

  func fetchRoomAccess() async {
    isLoadingRoomAccess = true
    roomAccessError = false

    do {
      let response = try await helper.sendAndWait("get guest.password", rawMatching: true)
      let parsed = CLIResponse.parse(response, forQuery: "get guest.password")
      switch parsed {
      case .ok, .error, .unknownCommand:
        guestPassword = ""
        originalGuestPassword = ""
      default:
        let trimmed = response.trimmingCharacters(in: .whitespacesAndNewlines)
        let value = trimmed.hasPrefix("> ") ? String(trimmed.dropFirst(2)) : trimmed
        guestPassword = value
        originalGuestPassword = value
      }
    } catch {
      if case RemoteNodeError.timeout = error { roomAccessError = true }
      logger.warning("Failed to get guest password: \(error)")
    }

    do {
      let response = try await helper.sendAndWait("get allow.read.only", rawMatching: true)
      let parsed = CLIResponse.parse(response, forQuery: "get allow.read.only")
      switch parsed {
      case let .raw(value):
        let isOn = value.lowercased() == "on"
        allowReadOnly = isOn
        originalAllowReadOnly = isOn
      default:
        break
      }
    } catch {
      if case RemoteNodeError.timeout = error { roomAccessError = true }
      logger.warning("Failed to get allow read only: \(error)")
    }

    isLoadingRoomAccess = false
  }

  func applyRoomAccess() async {
    isApplyingRoomAccess = true
    helper.errorMessage = nil

    do {
      var allSucceeded = true

      if let guestPassword, guestPassword != originalGuestPassword {
        let response = try await helper.sendAndWait("set guest.password \(guestPassword)")
        if case .ok = CLIResponse.parse(response) {
          originalGuestPassword = guestPassword
        } else {
          allSucceeded = false
        }
      }

      if let allowReadOnly, allowReadOnly != originalAllowReadOnly {
        let response = try await helper.sendAndWait("set allow.read.only \(allowReadOnly ? "on" : "off")")
        if case .ok = CLIResponse.parse(response) {
          originalAllowReadOnly = allowReadOnly
        } else {
          allSucceeded = false
        }
      }

      if allSucceeded {
        await helper.flashSuccess(
          setApplying: { isApplyingRoomAccess = $0 },
          setSuccess: { roomAccessApplySuccess = $0 }
        )
        return
      } else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.someSettingsFailedToApply
      }
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    isApplyingRoomAccess = false
  }

  // MARK: - Behavior Fetch/Apply

  func fetchBehaviorSettings() async {
    isLoadingBehavior = true
    behaviorError = false
    var hadTimeout = false

    hadTimeout = await helper.fetchBehaviorFieldTimedOut(
      "get advert.interval",
      parse: { if case let .advertInterval(v) = $0 { v } else { nil } },
      isCurrent: { true },
      apply: {
        advertIntervalMinutes = $0
        originalAdvertIntervalMinutes = $0
      }
    ) || hadTimeout
    hadTimeout = await helper.fetchBehaviorFieldTimedOut(
      "get flood.advert.interval",
      parse: { if case let .floodAdvertInterval(v) = $0 { v } else { nil } },
      isCurrent: { true },
      apply: {
        floodAdvertIntervalHours = $0
        originalFloodAdvertIntervalHours = $0
      }
    ) || hadTimeout
    hadTimeout = await helper.fetchBehaviorFieldTimedOut(
      "get flood.max",
      parse: { if case let .floodMax(v) = $0 { v } else { nil } },
      isCurrent: { true },
      apply: {
        floodMaxHops = $0
        originalFloodMaxHops = $0
      }
    ) || hadTimeout

    if hadTimeout {
      behaviorError = true
    }

    isLoadingBehavior = false
  }

  func applyBehaviorSettings() async {
    let validation = NodeSettingsViewModel.validateBehaviorFields(
      advertInterval: advertIntervalMinutes,
      floodInterval: floodAdvertIntervalHours,
      floodMaxHops: floodMaxHops
    )
    advertIntervalError = validation.advertInterval
    floodAdvertIntervalError = validation.floodInterval
    floodMaxHopsError = validation.floodMaxHops

    if validation.hasErrors { return }

    isApplyingBehavior = true
    helper.errorMessage = nil

    do {
      var allSucceeded = true
      allSucceeded = try await helper.applyBehaviorField(
        command: "set advert.interval",
        value: advertIntervalMinutes,
        original: originalAdvertIntervalMinutes,
        format: String.init,
        isCurrent: { true },
        onApplied: { originalAdvertIntervalMinutes = $0 }
      ) && allSucceeded
      allSucceeded = try await helper.applyBehaviorField(
        command: "set flood.advert.interval",
        value: floodAdvertIntervalHours,
        original: originalFloodAdvertIntervalHours,
        format: String.init,
        isCurrent: { true },
        onApplied: { originalFloodAdvertIntervalHours = $0 }
      ) && allSucceeded
      allSucceeded = try await helper.applyBehaviorField(
        command: "set flood.max",
        value: floodMaxHops,
        original: originalFloodMaxHops,
        format: String.init,
        isCurrent: { true },
        onApplied: { originalFloodMaxHops = $0 }
      ) && allSucceeded

      if allSucceeded {
        await helper.flashSuccess(
          setApplying: { isApplyingBehavior = $0 },
          setSuccess: { behaviorApplySuccess = $0 }
        )
        return
      } else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.someSettingsFailedToApply
      }
    } catch is CancellationError {
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    isApplyingBehavior = false
  }
}

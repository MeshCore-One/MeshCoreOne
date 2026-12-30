import MC1Services
import OSLog
import SwiftUI

@Observable
@MainActor
final class RepeaterSettingsViewModel {
  // MARK: - Shared Helper

  var helper = NodeSettingsViewModel()

  // MARK: - Repeater-Only: Behavior Settings

  var advertIntervalMinutes: Int?
  var floodAdvertIntervalHours: Int?

  /// Both form fields at 0 means this repeater does not answer Discover. Nil is not 0.
  var isHiddenFromDiscover: Bool {
    advertIntervalMinutes == 0 && floodAdvertIntervalHours == 0
  }

  var floodMaxHops: Int?
  var repeaterEnabled: Bool?
  private var originalAdvertIntervalMinutes: Int?
  private var originalFloodAdvertIntervalHours: Int?
  private var originalFloodMaxHops: Int?
  private var originalRepeaterEnabled: Bool?
  var isLoadingBehavior = false
  var behaviorError = false
  var behaviorLoaded: Bool {
    repeaterEnabled != nil || advertIntervalMinutes != nil
  }

  var advertIntervalError: String?
  var floodAdvertIntervalError: String?
  var floodMaxHopsError: String?

  var behaviorApplySuccess = false

  var behaviorSettingsModified: Bool {
    (repeaterEnabled != nil && repeaterEnabled != originalRepeaterEnabled) ||
      (advertIntervalMinutes != nil && advertIntervalMinutes != originalAdvertIntervalMinutes) ||
      (floodAdvertIntervalHours != nil && floodAdvertIntervalHours != originalFloodAdvertIntervalHours) ||
      (floodMaxHops != nil && floodMaxHops != originalFloodMaxHops)
  }

  // MARK: - Repeater-Only: Region Settings

  var regions: [RepeaterRegionEntry] = []
  var originalRegions: [RepeaterRegionEntry]?
  var isLoadingRegions = false
  var regionsError = false
  var regionsLoaded: Bool {
    originalRegions != nil
  }

  var hasUnsavedRegionChanges = false
  var regionsSaveSuccess = false
  /// Unset when nil. Scopes flood traffic this node originates, not which regions it repeats.
  var defaultScopeName: String?
  /// False until a `region default` reply parses. Distinct from `defaultScopeName == nil`.
  var defaultScopeLoaded = false
  var isLoadingDefaultScope = false
  /// `region default` exists on MeshCore repeater v1.15.0+. Unknown version is unsupported.
  var supportsRegionDefaultScope: Bool {
    helper.firmwareVersion?.isAtLeast(
      major: Firmware.regionDefaultScopeMinMajor,
      minor: Firmware.regionDefaultScopeMinMinor
    ) == true
  }

  private enum Firmware {
    static let regionDefaultScopeMinMajor = 1
    static let regionDefaultScopeMinMinor = 15
  }

  // MARK: - Expansion State (repeater-only sections)

  var isBehaviorExpanded = false
  var isRegionsExpanded = false

  // MARK: - Dependencies

  private var repeaterAdminServiceProvider: @MainActor () -> RepeaterAdminService? = { nil }
  var repeaterAdminService: RepeaterAdminService? {
    repeaterAdminServiceProvider()
  }

  var regionOperations: RegionOperations?

  let logger = Logger(subsystem: "com.mc1", category: "RepeaterSettings")

  // MARK: - Cleanup

  func cleanup() async {
    regionOperations = nil
    helper.cleanup()
  }

  // MARK: - Configuration

  /// Nil service mirrors a disconnected state; commands then no-op.
  func configure(repeaterAdminService: @escaping @MainActor () -> RepeaterAdminService?, session: RemoteAdminTargetDTO) async {
    repeaterAdminServiceProvider = repeaterAdminService

    guard let repeaterAdminService = repeaterAdminService() else { return }

    regionOperations = RegionOperations(service: repeaterAdminService)
    helper.configure(
      session: .adminTarget(session),
      sendCommand: { [repeaterAdminService] id, cmd, timeout in
        try await repeaterAdminService.sendCommand(sessionID: id, command: cmd, timeout: timeout)
      },
      sendRawCommand: { [repeaterAdminService] id, cmd, timeout in
        try await repeaterAdminService.sendRawCommand(sessionID: id, command: cmd, timeout: timeout)
      },
      typedOperations: .init(service: repeaterAdminService)
    )

    helper.onPreFetchNodeInfo = { [weak self] in
      await self?.fetchNodeInfo()
    }

    guard !Task.isCancelled else { return }

    // Detached so configure returns immediately and the node CLI send
    // closure wires without waiting on the owner-info round-trip (matches
    // RoomSettingsViewModel's detached device-info fetch).
    if !didScheduleNodeInfo, helper.firmwareVersion == nil, helper.ownerInfo == nil {
      didScheduleNodeInfo = true
      Task { await fetchNodeInfo() }
    }
  }

  func reset() {
    behaviorEpoch.bump()
    helper.reset()
    repeaterEnabled = nil
    originalRepeaterEnabled = nil
    advertIntervalMinutes = nil
    originalAdvertIntervalMinutes = nil
    floodAdvertIntervalHours = nil
    originalFloodAdvertIntervalHours = nil
    floodMaxHops = nil
    originalFloodMaxHops = nil
    behaviorError = false
    isLoadingBehavior = false
    isLoadingNodeInfo = false
    didScheduleNodeInfo = false
  }

  /// Builds the node-CLI send closure, pre-binding this session's id and
  /// capturing the private admin service (a thin pass-through to
  /// `RemoteNodeService.sendRawCLICommand`). Returns nil if not configured.
  func makeNodeCLISendClosure(
    session: RemoteAdminTargetDTO
  ) -> (@MainActor (_ command: String, _ timeout: Duration) async throws -> String)? {
    guard let repeaterAdminService else { return nil }
    return { [repeaterAdminService, sessionID = session.id] command, timeout in
      try await repeaterAdminService.sendRawCommand(
        sessionID: sessionID, command: command, timeout: timeout
      )
    }
  }

  private var isLoadingNodeInfo = false
  private var didScheduleNodeInfo = false
  private var behaviorEpoch = Epoch()

  private func fetchNodeInfo() async {
    guard !isLoadingNodeInfo, let session = helper.session, let repeaterAdminService else { return }
    isLoadingNodeInfo = true
    defer { isLoadingNodeInfo = false }
    do {
      let response = try await repeaterAdminService.requestOwnerInfo(sessionID: session.id, priority: .interactive)
      helper.setNodeInfo(
        firmwareVersion: response.firmwareVersion,
        name: response.nodeName,
        ownerInfo: response.ownerInfo
      )
    } catch {
      logger.warning("Failed to fetch node info via binary: \(error)")
    }
  }

  // MARK: - Behavior Fetch/Apply

  func fetchBehaviorSettings() async {
    behaviorEpoch.bump()
    let ticket = behaviorEpoch.ticket()
    isLoadingBehavior = true
    behaviorError = false
    defer {
      if ticket.isCurrent(in: behaviorEpoch) {
        isLoadingBehavior = false
      }
    }
    let isCurrent = { ticket.isCurrent(in: self.behaviorEpoch) }
    var hadTimeout = false

    hadTimeout = await helper.fetchBehaviorFieldTimedOut(
      "get repeat",
      parse: { if case let .repeatMode(v) = $0 { v } else { nil } },
      isCurrent: isCurrent,
      apply: { _ = ticket.publish($0, current: &repeaterEnabled, baseline: &originalRepeaterEnabled, in: behaviorEpoch) }
    ) || hadTimeout
    guard isCurrent() else { return }

    hadTimeout = await helper.fetchBehaviorFieldTimedOut(
      "get advert.interval",
      parse: { if case let .advertInterval(v) = $0 { v } else { nil } },
      isCurrent: isCurrent,
      apply: {
        _ = ticket.publish(
          $0, current: &advertIntervalMinutes, baseline: &originalAdvertIntervalMinutes, in: behaviorEpoch
        )
      }
    ) || hadTimeout
    guard isCurrent() else { return }

    hadTimeout = await helper.fetchBehaviorFieldTimedOut(
      "get flood.advert.interval",
      parse: { if case let .floodAdvertInterval(v) = $0 { v } else { nil } },
      isCurrent: isCurrent,
      apply: {
        _ = ticket.publish(
          $0, current: &floodAdvertIntervalHours, baseline: &originalFloodAdvertIntervalHours, in: behaviorEpoch
        )
      }
    ) || hadTimeout
    guard isCurrent() else { return }

    hadTimeout = await helper.fetchBehaviorFieldTimedOut(
      "get flood.max",
      parse: { if case let .floodMax(v) = $0 { v } else { nil } },
      isCurrent: isCurrent,
      apply: { _ = ticket.publish($0, current: &floodMaxHops, baseline: &originalFloodMaxHops, in: behaviorEpoch) }
    ) || hadTimeout
    guard isCurrent() else { return }

    if hadTimeout {
      behaviorError = true
    }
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

    helper.applyEpoch.bump()
    let ticket = helper.applyEpoch.ticket()
    let isCurrent = { ticket.isCurrent(in: self.helper.applyEpoch) }
    helper.isApplying = true
    helper.errorMessage = nil

    do {
      var allSucceeded = true
      allSucceeded = try await helper.applyBehaviorField(
        command: "set repeat",
        value: repeaterEnabled,
        original: originalRepeaterEnabled,
        format: { $0 ? "on" : "off" },
        isCurrent: isCurrent,
        onApplied: { applied in
          _ = ticket.adoptApplied(
            applied, current: repeaterEnabled, baseline: &originalRepeaterEnabled, in: helper.applyEpoch
          )
        }
      ) && allSucceeded
      allSucceeded = try await helper.applyBehaviorField(
        command: "set advert.interval",
        value: advertIntervalMinutes,
        original: originalAdvertIntervalMinutes,
        format: String.init,
        isCurrent: isCurrent,
        onApplied: { applied in
          _ = ticket.adoptApplied(
            applied, current: advertIntervalMinutes, baseline: &originalAdvertIntervalMinutes, in: helper.applyEpoch
          )
        }
      ) && allSucceeded
      allSucceeded = try await helper.applyBehaviorField(
        command: "set flood.advert.interval",
        value: floodAdvertIntervalHours,
        original: originalFloodAdvertIntervalHours,
        format: String.init,
        isCurrent: isCurrent,
        onApplied: { applied in
          _ = ticket.adoptApplied(
            applied,
            current: floodAdvertIntervalHours,
            baseline: &originalFloodAdvertIntervalHours,
            in: helper.applyEpoch
          )
        }
      ) && allSucceeded
      allSucceeded = try await helper.applyBehaviorField(
        command: "set flood.max",
        value: floodMaxHops,
        original: originalFloodMaxHops,
        format: String.init,
        isCurrent: isCurrent,
        onApplied: { applied in
          _ = ticket.adoptApplied(
            applied, current: floodMaxHops, baseline: &originalFloodMaxHops, in: helper.applyEpoch
          )
        }
      ) && allSucceeded

      guard isCurrent() else { return }
      if allSucceeded {
        await helper.flashSuccess(
          setApplying: { helper.isApplying = $0 },
          setSuccess: { behaviorApplySuccess = $0 }
        )
        return
      } else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.someSettingsFailedToApply
      }
    } catch is CancellationError {
      guard isCurrent() else { return }
    } catch {
      guard isCurrent() else { return }
      helper.errorMessage = error.userFacingMessage
    }

    guard isCurrent() else { return }
    helper.isApplying = false
  }
}

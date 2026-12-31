import Foundation
import MC1Services

extension RepeaterSettingsViewModel {
  struct RegionOperations {
    let fetchRegions: (UUID) async throws -> [RemoteRegionEntry]
    let fetchDefaultScope: (UUID) async throws -> RemoteDefaultScope
    let setRegionFlood: (UUID, String, Bool) async throws -> RemoteRegionMutationOutcome
    let setRegionDefaultScope: (UUID, String?) async throws -> RemoteDefaultScope
    let putRegion: (UUID, String, String?) async throws -> RemoteRegionMutationOutcome
    let removeRegion: (UUID, String, Bool) async throws -> RemoteRegionRemoveOutcome
    let saveRegions: (UUID) async throws -> RemoteRegionMutationOutcome

    init(
      fetchRegions: @escaping (UUID) async throws -> [RemoteRegionEntry],
      fetchDefaultScope: @escaping (UUID) async throws -> RemoteDefaultScope,
      setRegionFlood: @escaping (UUID, String, Bool) async throws -> RemoteRegionMutationOutcome,
      setRegionDefaultScope: @escaping (UUID, String?) async throws -> RemoteDefaultScope,
      putRegion: @escaping (UUID, String, String?) async throws -> RemoteRegionMutationOutcome,
      removeRegion: @escaping (UUID, String, Bool) async throws -> RemoteRegionRemoveOutcome,
      saveRegions: @escaping (UUID) async throws -> RemoteRegionMutationOutcome
    ) {
      self.fetchRegions = fetchRegions
      self.fetchDefaultScope = fetchDefaultScope
      self.setRegionFlood = setRegionFlood
      self.setRegionDefaultScope = setRegionDefaultScope
      self.putRegion = putRegion
      self.removeRegion = removeRegion
      self.saveRegions = saveRegions
    }

    init(service: RemoteNodeService) {
      fetchRegions = { try await service.fetchRemoteRegions(sessionID: $0) }
      fetchDefaultScope = { try await service.fetchRemoteRegionDefaultScope(sessionID: $0) }
      setRegionFlood = { try await service.setRemoteRegionFlood(sessionID: $0, name: $1, allowFlood: $2) }
      setRegionDefaultScope = { try await service.setRemoteRegionDefaultScope(sessionID: $0, name: $1) }
      putRegion = { try await service.putRemoteRegion(sessionID: $0, name: $1, parentName: $2) }
      removeRegion = { try await service.removeRemoteRegion(sessionID: $0, name: $1, clearDefaultScope: $2) }
      saveRegions = { try await service.saveRemoteRegions(sessionID: $0) }
    }
  }

  static var firmwareRegionDumpMaxPayloadBytes: Int {
    RemoteNodeService.settingsLimits.firmwareRegionDumpMaxPayloadBytes
  }

  func fetchRegions() async {
    guard let session = helper.session, let regionOperations else { return }
    isLoadingRegions = true
    regionsError = false
    defer { isLoadingRegions = false }

    do {
      let entries = try await regionOperations.fetchRegions(session.id)
      let mapped = entries.map { entry in
        RepeaterRegionEntry(
          name: entry.name,
          parentName: entry.parentName,
          depth: entry.depth,
          floodAllowed: entry.floodAllowed,
          isHome: entry.isHome
        )
      }
      guard !mapped.isEmpty else {
        originalRegions = nil
        regionsError = true
        return
      }
      regions = mapped
      originalRegions = mapped
    } catch RemoteNodeError.invalidResponse {
      originalRegions = nil
      regionsError = true
    } catch {
      if case RemoteNodeError.timeout = error {
        regionsError = true
      }
      logger.warning("Failed to fetch regions: \(error)")
    }
  }

  func fetchDefaultScope() async {
    guard supportsRegionDefaultScope, !isLoadingDefaultScope,
          let session = helper.session, let regionOperations else { return }
    isLoadingDefaultScope = true
    defer { isLoadingDefaultScope = false }

    do {
      let scope = try await regionOperations.fetchDefaultScope(session.id)
      applyRemoteDefaultScope(scope)
    } catch {
      logger.warning("Failed to fetch default scope: \(error)")
    }
  }

  private func applyRemoteDefaultScope(_ scope: RemoteDefaultScope) {
    switch scope {
    case .cleared:
      defaultScopeName = nil
    case let .named(name):
      defaultScopeName = name
    }
    defaultScopeLoaded = true
  }

  func toggleRegionFlood(name: String) async {
    guard regionsLoaded, !helper.isApplying,
          let session = helper.session, let regionOperations else { return }
    guard let index = regions.firstIndex(where: { $0.name == name }) else { return }
    let currentlyAllowed = regions[index].floodAllowed

    helper.isApplying = true
    helper.errorMessage = nil

    do {
      _ = try await regionOperations.setRegionFlood(session.id, name, !currentlyAllowed)
      if let liveIndex = regions.firstIndex(where: { $0.name == name }) {
        regions[liveIndex].floodAllowed = !currentlyAllowed
        hasUnsavedRegionChanges = true
      }
    } catch RemoteNodeError.invalidResponse {
      helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    helper.isApplying = false
  }

  func setDefaultScope(name: String?) async {
    guard supportsRegionDefaultScope, regionsLoaded, !helper.isApplying,
          let session = helper.session, let regionOperations else { return }
    if name == RepeaterRegionEntry.unscopedName { return }
    if name == defaultScopeName { return }

    helper.isApplying = true
    helper.errorMessage = nil

    do {
      _ = try await regionOperations.setRegionDefaultScope(session.id, name)
      defaultScopeName = name
      defaultScopeLoaded = true
      if let name, let index = regions.firstIndex(where: { $0.name == name }) {
        regions[index].floodAllowed = true
      }
    } catch RemoteNodeError.invalidResponse {
      helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    helper.isApplying = false
  }

  enum AddRegionError: Error, Equatable {
    case rejected
  }

  func addRegion(name: String, parent: RepeaterRegionEntry.Parent) async throws {
    guard regionsLoaded, !helper.isApplying,
          let session = helper.session, let regionOperations else { throw AddRegionError.rejected }

    let trimmed = name.trimmingCharacters(in: .whitespaces)
    if let validationError = RegionNameValidator.validate(trimmed, existingRegions: regions.map(\.name)) {
      switch validationError {
      case .empty:
        throw AddRegionError.rejected
      case .invalidCharacters, .tooLong, .duplicate:
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.addFailed
        throw AddRegionError.rejected
      }
    }

    let parentArg: String?
    let parentName: String

    switch parent {
    case .unscoped:
      parentArg = nil
      parentName = RepeaterRegionEntry.unscopedName
    case let .named(namedParent):
      guard regions.contains(where: { $0.name == namedParent }) else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.addFailed
        throw AddRegionError.rejected
      }
      parentArg = namedParent
      parentName = namedParent
    }

    helper.isApplying = true
    helper.errorMessage = nil

    do {
      _ = try await regionOperations.putRegion(session.id, trimmed, parentArg)
      let liveParentIndex = regions.firstIndex(where: { $0.name == parentName })
      let depth = liveParentIndex.map { regions[$0].depth + 1 } ?? 1
      let newEntry = RepeaterRegionEntry(
        name: trimmed,
        parentName: parentName,
        depth: depth,
        floodAllowed: true,
        isHome: false
      )
      if let liveParentIndex {
        let parentDepth = regions[liveParentIndex].depth
        var insertIndex = liveParentIndex + 1
        while insertIndex < regions.count, regions[insertIndex].depth > parentDepth {
          insertIndex += 1
        }
        regions.insert(newEntry, at: insertIndex)
      } else {
        regions.append(newEntry)
      }
      hasUnsavedRegionChanges = true
      helper.isApplying = false
      return
    } catch RemoteNodeError.invalidResponse {
      helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.addFailed
    } catch {
      helper.errorMessage = error.userFacingMessage
      helper.isApplying = false
      throw error
    }

    helper.isApplying = false
    throw AddRegionError.rejected
  }

  func removeRegion(name: String) async {
    guard regionsLoaded, !helper.isApplying,
          let session = helper.session, let regionOperations else { return }
    helper.isApplying = true
    helper.errorMessage = nil
    let wasDefault = defaultScopeName == name

    do {
      switch try await regionOperations.removeRegion(session.id, name, false) {
      case .removed:
        regions.removeAll { $0.name == name }
        hasUnsavedRegionChanges = true
        if wasDefault, supportsRegionDefaultScope {
          do {
            _ = try await regionOperations.setRegionDefaultScope(session.id, nil)
            defaultScopeName = nil
          } catch RemoteNodeError.invalidResponse {
            helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion
          }
        }
      case .notEmpty:
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.notEmpty
      case .unknownRegion:
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion
      case .failed:
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.removeFailed
      }
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    helper.isApplying = false
  }

  func saveRegions() async {
    guard !helper.isApplying,
          let session = helper.session, let regionOperations else { return }
    helper.isApplying = true
    helper.errorMessage = nil

    do {
      _ = try await regionOperations.saveRegions(session.id)
      hasUnsavedRegionChanges = false
      await helper.flashSuccess(
        setApplying: { helper.isApplying = $0 },
        setSuccess: { regionsSaveSuccess = $0 }
      )
      return
    } catch RemoteNodeError.invalidResponse {
      helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.saveFailed
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    helper.isApplying = false
  }
}

import MC1Services

extension RepeaterSettingsViewModel {
  private static let firmwareNullToken = "<null>"
  static var firmwareRegionDumpMaxPayloadBytes: Int {
    NodeSettingsResponseParser.settingsLimits.firmwareRegionDumpMaxPayloadBytes
  }

  private static let defaultScopeSetReplyMarker = "default scope is now"

  func fetchRegions() async {
    isLoadingRegions = true
    regionsError = false
    defer { isLoadingRegions = false }

    do {
      let treeResponse = try await helper.sendAndWait("region", timeout: .seconds(10), rawMatching: true)
      let parsed = Self.parseRegionTree(treeResponse)
      guard !parsed.isEmpty else {
        originalRegions = nil
        regionsError = true
        return
      }
      regions = parsed
      originalRegions = parsed
    } catch {
      if case RemoteNodeError.timeout = error {
        regionsError = true
      }
      logger.warning("Failed to fetch regions: \(error)")
    }
  }

  func fetchDefaultScope() async {
    guard supportsRegionDefaultScope, !isLoadingDefaultScope else { return }
    isLoadingDefaultScope = true
    defer { isLoadingDefaultScope = false }

    do {
      let defaultReply = try await helper.sendAndWait(
        "region default",
        timeout: .seconds(10),
        rawMatching: true
      )
      if let parsed = Self.parseDefaultScopeReply(defaultReply) {
        applyParsedDefaultScope(parsed)
      } else {
        logger.warning("Unparsed region default reply: \(defaultReply)")
      }
    } catch {
      logger.warning("Failed to fetch default scope: \(error)")
    }
  }

  static func parseRegionTree(_ response: String) -> [RepeaterRegionEntry] {
    NodeSettingsResponseParser.parseRegionTree(response).map { entry in
      RepeaterRegionEntry(
        name: entry.name,
        parentName: entry.parentName,
        depth: entry.depth,
        floodAllowed: entry.floodAllowed,
        isHome: entry.isHome
      )
    }
  }

  typealias ParsedDefaultScope = NodeSettingsResponseParser.ParsedDefaultScope

  static func parseDefaultScopeReply(_ response: String) -> ParsedDefaultScope? {
    NodeSettingsResponseParser.parseDefaultScopeReply(response)
  }

  private func applyParsedDefaultScope(_ parsed: ParsedDefaultScope) {
    switch parsed {
    case .cleared:
      defaultScopeName = nil
    case let .named(name):
      defaultScopeName = name
    }
    defaultScopeLoaded = true
  }

  func toggleRegionFlood(name: String) async {
    guard regionsLoaded, !helper.isApplying else { return }
    guard let index = regions.firstIndex(where: { $0.name == name }) else { return }
    let currentlyAllowed = regions[index].floodAllowed
    let command = currentlyAllowed ? "region denyf \(name)" : "region allowf \(name)"

    helper.isApplying = true
    helper.errorMessage = nil

    do {
      let response = try await helper.sendAndWait(command)
      if case .ok = CLIResponse.parse(response) {
        if let liveIndex = regions.firstIndex(where: { $0.name == name }) {
          regions[liveIndex].floodAllowed = !currentlyAllowed
          hasUnsavedRegionChanges = true
        }
      } else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion
      }
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    helper.isApplying = false
  }

  func setDefaultScope(name: String?) async {
    guard supportsRegionDefaultScope, regionsLoaded, !helper.isApplying else { return }
    if name == RepeaterRegionEntry.unscopedName { return }
    if name == defaultScopeName { return }

    let argument = name ?? Self.firmwareNullToken
    let command = "region default \(argument)"

    helper.isApplying = true
    helper.errorMessage = nil

    do {
      let response = try await helper.sendAndWait(command, rawMatching: true)
      if response.contains(Self.defaultScopeSetReplyMarker) {
        defaultScopeName = name
        defaultScopeLoaded = true
        if let name, let index = regions.firstIndex(where: { $0.name == name }) {
          regions[index].floodAllowed = true
        }
      } else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion
      }
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    helper.isApplying = false
  }

  enum AddRegionError: Error, Equatable {
    case rejected
  }

  func addRegion(name: String, parent: RepeaterRegionEntry.Parent) async throws {
    guard regionsLoaded, !helper.isApplying else { throw AddRegionError.rejected }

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

    let command: String
    let parentName: String

    switch parent {
    case .unscoped:
      command = "region put \(trimmed)"
      parentName = RepeaterRegionEntry.unscopedName
    case let .named(namedParent):
      guard regions.contains(where: { $0.name == namedParent }) else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.addFailed
        throw AddRegionError.rejected
      }
      command = "region put \(trimmed) \(namedParent)"
      parentName = namedParent
    }

    helper.isApplying = true
    helper.errorMessage = nil

    do {
      let response = try await helper.sendAndWait(command)
      if case .ok = CLIResponse.parse(response) {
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
      } else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.addFailed
      }
    } catch {
      helper.errorMessage = error.userFacingMessage
      helper.isApplying = false
      throw error
    }

    helper.isApplying = false
    throw AddRegionError.rejected
  }

  func removeRegion(name: String) async {
    guard regionsLoaded, !helper.isApplying else { return }
    helper.isApplying = true
    helper.errorMessage = nil
    let wasDefault = defaultScopeName == name

    do {
      let response = try await helper.sendAndWait("region remove \(name)")
      if case .ok = CLIResponse.parse(response) {
        regions.removeAll { $0.name == name }
        hasUnsavedRegionChanges = true
        if wasDefault, supportsRegionDefaultScope {
          let clearReply = try await helper.sendAndWait(
            "region default \(Self.firmwareNullToken)",
            rawMatching: true
          )
          if clearReply.contains(Self.defaultScopeSetReplyMarker) {
            defaultScopeName = nil
          } else {
            helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.unknownRegion
          }
        }
      } else if response.contains("not empty") {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.notEmpty
      } else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.removeFailed
      }
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    helper.isApplying = false
  }

  func saveRegions() async {
    guard !helper.isApplying else { return }
    helper.isApplying = true
    helper.errorMessage = nil

    do {
      let response = try await helper.sendAndWait("region save")
      if case .ok = CLIResponse.parse(response) {
        hasUnsavedRegionChanges = false
        await helper.flashSuccess(
          setApplying: { helper.isApplying = $0 },
          setSuccess: { regionsSaveSuccess = $0 }
        )
        return
      } else {
        helper.errorMessage = L10n.RemoteNodes.RemoteNodes.Settings.Regions.saveFailed
      }
    } catch {
      helper.errorMessage = error.userFacingMessage
    }

    helper.isApplying = false
  }
}

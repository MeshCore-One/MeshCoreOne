import Foundation

public enum BackupModelKind: String, CaseIterable, Sendable {
  case messages
  case contacts
  case channels
  case devices
  case roomMessages
  case reactions
  case messageRepeats
  case savedTracePaths
  case roomMemberships
  case remoteAdminTargets
  case blockedChannelSenders
  case nodeStatusSnapshots
  case discoveredNodes
}

public struct PerTypeCounts: Sendable, Equatable {
  public var inserted: Int
  public var merged: Int
  public var skipped: Int
  public var dropped: Int

  public static let zero = PerTypeCounts(inserted: 0, merged: 0, skipped: 0, dropped: 0)

  public init(inserted: Int = 0, merged: Int = 0, skipped: Int = 0, dropped: Int = 0) {
    self.inserted = inserted
    self.merged = merged
    self.skipped = skipped
    self.dropped = dropped
  }
}

public struct BackupManifest: Sendable, Equatable {
  public var deviceCount: Int
  public var contactCount: Int
  public var channelCount: Int
  public var messageCount: Int
  public var messageRepeatCount: Int
  public var reactionCount: Int
  public var roomMessageCount: Int
  public var roomMembershipCount: Int
  public var remoteAdminTargetCount: Int
  public var savedTracePathCount: Int
  public var blockedChannelSenderCount: Int
  public var nodeStatusSnapshotCount: Int
  public var discoveredNodeCount: Int

  public init(
    deviceCount: Int = 0,
    contactCount: Int = 0,
    channelCount: Int = 0,
    messageCount: Int = 0,
    messageRepeatCount: Int = 0,
    reactionCount: Int = 0,
    roomMessageCount: Int = 0,
    roomMembershipCount: Int = 0,
    remoteAdminTargetCount: Int = 0,
    savedTracePathCount: Int = 0,
    blockedChannelSenderCount: Int = 0,
    nodeStatusSnapshotCount: Int = 0,
    discoveredNodeCount: Int = 0
  ) {
    self.deviceCount = deviceCount
    self.contactCount = contactCount
    self.channelCount = channelCount
    self.messageCount = messageCount
    self.messageRepeatCount = messageRepeatCount
    self.reactionCount = reactionCount
    self.roomMessageCount = roomMessageCount
    self.roomMembershipCount = roomMembershipCount
    self.remoteAdminTargetCount = remoteAdminTargetCount
    self.savedTracePathCount = savedTracePathCount
    self.blockedChannelSenderCount = blockedChannelSenderCount
    self.nodeStatusSnapshotCount = nodeStatusSnapshotCount
    self.discoveredNodeCount = discoveredNodeCount
  }

  public func count(for kind: BackupModelKind) -> Int {
    switch kind {
    case .messages: messageCount
    case .contacts: contactCount
    case .channels: channelCount
    case .devices: deviceCount
    case .roomMessages: roomMessageCount
    case .reactions: reactionCount
    case .messageRepeats: messageRepeatCount
    case .savedTracePaths: savedTracePathCount
    case .roomMemberships: roomMembershipCount
    case .remoteAdminTargets: remoteAdminTargetCount
    case .blockedChannelSenders: blockedChannelSenderCount
    case .nodeStatusSnapshots: nodeStatusSnapshotCount
    case .discoveredNodes: discoveredNodeCount
    }
  }
}

public struct ImportResult: Sendable, Equatable {
  public var counts: [BackupModelKind: PerTypeCounts]
  public var userDefaultsRestored = false

  public init() {
    counts = Dictionary(
      uniqueKeysWithValues: BackupModelKind.allCases.map { ($0, .zero) }
    )
  }

  public mutating func record(
    _ kind: BackupModelKind,
    inserted: Int = 0,
    merged: Int = 0,
    skipped: Int = 0,
    dropped: Int = 0
  ) {
    var current = counts[kind, default: .zero]
    current.inserted += inserted
    current.merged += merged
    current.skipped += skipped
    current.dropped += dropped
    counts[kind] = current
  }

  public var totalInserted: Int {
    counts.values.reduce(0) { $0 + $1.inserted }
  }

  public var totalMerged: Int {
    counts.values.reduce(0) { $0 + $1.merged }
  }

  public var totalSkipped: Int {
    counts.values.reduce(0) { $0 + $1.skipped }
  }

  public var totalDropped: Int {
    counts.values.reduce(0) { $0 + $1.dropped }
  }

  public var totalRestoredRecordCount: Int {
    totalInserted + totalMerged
  }

  public var hasRestoredChanges: Bool {
    totalRestoredRecordCount > 0 || userDefaultsRestored
  }
}

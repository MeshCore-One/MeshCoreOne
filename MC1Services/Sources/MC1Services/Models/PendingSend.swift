import Foundation

/// Raw values persist in `kindRawValue` and must survive case renames.
enum PendingSendKind: Int {
  case dm = 0
  case channel = 1
}

/// Excluded from `AppBackupEnvelope` because restoring pending work could replay a delivered send.
public struct PendingSendDTO: Sendable, Hashable, Identifiable {
  public let id: UUID
  public let radioID: UUID
  public let messageID: UUID
  let kind: PendingSendKind
  public let contactID: UUID?
  public let channelIndex: UInt8?
  public let isResend: Bool
  public let isSingleAttempt: Bool
  public let messageText: String
  public let messageTimestamp: UInt32
  public let localNodeName: String?
  public let sequence: Int
  public let enqueuedAt: Date
  /// Zero distinguishes new sends from legacy rows migrated to nil.
  public let attemptCount: Int?
  /// Bytes below this value were already handed to the radio for this timestamp.
  public let nextWireAttempt: UInt8
  public let ackCodes: [Data]?
  public let ackSentAt: Date?
  public let ackDeadline: Date?

  init(
    id: UUID,
    radioID: UUID,
    messageID: UUID,
    kind: PendingSendKind,
    contactID: UUID?,
    channelIndex: UInt8?,
    isResend: Bool,
    messageText: String,
    messageTimestamp: UInt32,
    localNodeName: String?,
    sequence: Int,
    enqueuedAt: Date,
    attemptCount: Int? = 0,
    nextWireAttempt: UInt8 = 0,
    ackCodes: [Data]? = nil,
    ackSentAt: Date? = nil,
    ackDeadline: Date? = nil,
    isSingleAttempt: Bool = false
  ) {
    self.id = id
    self.radioID = radioID
    self.messageID = messageID
    self.kind = kind
    self.contactID = contactID
    self.channelIndex = channelIndex
    self.isResend = isResend
    self.isSingleAttempt = isSingleAttempt
    self.messageText = messageText
    self.messageTimestamp = messageTimestamp
    self.localNodeName = localNodeName
    self.sequence = sequence
    self.enqueuedAt = enqueuedAt
    self.attemptCount = attemptCount
    self.nextWireAttempt = nextWireAttempt
    self.ackCodes = ackCodes
    self.ackSentAt = ackSentAt
    self.ackDeadline = ackDeadline
  }
}

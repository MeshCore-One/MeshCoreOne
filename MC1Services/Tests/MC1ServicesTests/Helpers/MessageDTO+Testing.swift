import Foundation
@testable import MC1Services

extension MessageDTO {
  /// Creates a MessageDTO with sensible test defaults for a direct message.
  ///
  /// Usage:
  /// ```
  /// let message = MessageDTO.testDirectMessage(radioID: myRadioID, contactID: contactID)
  /// let failed = MessageDTO.testDirectMessage(radioID: id, contactID: cID, status: .dmOutgoing(.failed))
  /// ```
  static func testDirectMessage(
    id: UUID = UUID(),
    admittedSeq: Int64 = 0,
    radioID: UUID = UUID(),
    contactID: UUID = UUID(),
    text: String = "Test message",
    timestamp: UInt32 = UInt32(Date().timeIntervalSince1970),
    createdAt: Date = Date(),
    direction: MessageDirection = .outgoing,
    status: MessageStatus? = nil,
    textType: TextType = .plain,
    ackCode: UInt32? = nil,
    pathLength: UInt8 = 0,
    snr: Double? = nil,
    pathNodes: Data? = nil,
    senderKeyPrefix: Data? = nil,
    replyToID: UUID? = nil,
    roundTripTime: UInt32? = nil,
    heardRepeats: Int = 0,
    sendCount: Int = 1,
    retryAttempt: Int = 0,
    maxRetryAttempts: Int = 0,
    containsSelfMention: Bool = false
  ) -> MessageDTO {
    let resolvedStatus: MessageStatus = status ?? (direction == .incoming ? .received : .dmOutgoing(.pending))
    return MessageDTO(
      id: id,
      admittedSeq: admittedSeq,
      radioID: radioID,
      contactID: contactID,
      channelID: nil,
      text: text,
      timestamp: timestamp,
      createdAt: createdAt,
      direction: direction,
      status: resolvedStatus,
      textType: textType,
      ackCode: ackCode,
      pathLength: pathLength,
      snr: snr,
      pathNodes: pathNodes,
      senderKeyPrefix: senderKeyPrefix,
      senderNodeName: nil,
      replyToID: replyToID,
      roundTripTime: roundTripTime,
      heardRepeats: heardRepeats,
      sendCount: sendCount,
      retryAttempt: retryAttempt,
      maxRetryAttempts: maxRetryAttempts,
      containsSelfMention: containsSelfMention
    )
  }

  /// Creates a MessageDTO with sensible test defaults for a channel message.
  ///
  /// Usage:
  /// ```
  /// let message = MessageDTO.testChannelMessage(radioID: myRadioID, channelIndex: 0)
  /// ```
  static func testChannelMessage(
    id: UUID = UUID(),
    admittedSeq: Int64 = 0,
    radioID: UUID = UUID(),
    channelID: UUID = UUID(),
    text: String = "Test channel message",
    timestamp: UInt32 = UInt32(Date().timeIntervalSince1970),
    createdAt: Date = Date(),
    direction: MessageDirection = .outgoing,
    status: MessageStatus? = nil,
    textType: TextType = .plain,
    pathLength: UInt8 = 0,
    snr: Double? = nil,
    senderNodeName: String? = nil,
    heardRepeats: Int = 0,
    sendCount: Int = 1,
    containsSelfMention: Bool = false
  ) -> MessageDTO {
    let resolvedStatus: MessageStatus = status ?? (direction == .incoming ? .received : .channelOutgoing(.sent))
    return MessageDTO(
      id: id,
      admittedSeq: admittedSeq,
      radioID: radioID,
      contactID: nil,
      channelID: channelID,
      text: text,
      timestamp: timestamp,
      createdAt: createdAt,
      direction: direction,
      status: resolvedStatus,
      textType: textType,
      ackCode: nil,
      pathLength: pathLength,
      snr: snr,
      senderKeyPrefix: nil,
      senderNodeName: senderNodeName,
      replyToID: nil,
      roundTripTime: nil,
      heardRepeats: heardRepeats,
      sendCount: sendCount,
      retryAttempt: 0,
      maxRetryAttempts: 0,
      containsSelfMention: containsSelfMention
    )
  }
}

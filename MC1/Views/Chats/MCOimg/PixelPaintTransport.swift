import MC1Services

/// How a Pixel Paint drawing leaves the radio. It picks the text version and the byte budget.
nonisolated enum PixelPaintTransport: Sendable {
  /// `im3:` in a direct message.
  case direct
  /// `im3:` as group text, for a radio without `CMD_SEND_CHANNEL_DATA`.
  case channelText
  /// `im4:` as group data.
  case channelData

  init(isChannel: Bool, supportsChannelData: Bool) {
    if !isChannel {
      self = .direct
    } else {
      self = supportsChannelData ? .channelData : .channelText
    }
  }

  var isChannel: Bool {
    self != .direct
  }

  var rasterTransport: MCOImageRasterTransport {
    switch self {
    case .direct: .direct
    case .channelText: .channelText
    case .channelData: .channelData
    }
  }

  var byteLimit: Int {
    switch self {
    case .direct: ProtocolLimits.maxDirectMessageLength
    case .channelText: ProtocolLimits.maxChannelMessageTotalLength
    case .channelData: ProtocolLimits.channelDataMaxPayloadBytes
    }
  }
}

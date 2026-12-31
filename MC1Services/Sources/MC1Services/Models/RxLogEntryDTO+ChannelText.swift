import Foundation
internal import MC1FFIBindings

public extension RxLogEntryDTO {
  var channelSenderName: String? {
    guard payloadType == .groupText, let decodedText else { return nil }
    guard let name = MC1FFIBindings.parseChannelMessage(text: decodedText)?.senderName,
          !name.isEmpty else { return nil }
    return name
  }

  var messageBody: String? {
    guard payloadType == .groupText, let decodedText else { return decodedText }
    return MC1FFIBindings.parseChannelMessage(text: decodedText)?.messageText ?? decodedText
  }

  var channelOriginalFields: (sender: String?, body: String)? {
    guard payloadType == .groupText, let decodedText else { return nil }
    let fields = MC1FFIBindings.extractChannelMessageOriginalFields(text: decodedText)
    return (fields.sender, fields.body)
  }
}

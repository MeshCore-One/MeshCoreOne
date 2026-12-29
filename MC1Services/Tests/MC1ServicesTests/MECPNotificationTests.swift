import Foundation
import MC1FFIBindings
@testable import MC1Services
import Testing

@Suite("MECP notifications")
struct MECPNotificationTests {
  private let canonical = "MECP/0/M01 M02 T04 3pax 48.8566,2.3522 @1430 @en"

  @Test
  func `channel arrival body prefixes the sender after the space-joined reading`() {
    let reading = MECPCatalog.displayText(canonical, bundle: .module, preferredLocalizations: ["en"])
    let body = NotificationService.arrivalBody(
      messageText: canonical,
      senderName: "Ada",
      bundle: .module
    )
    #expect(body == "Ada: \(reading)")
    #expect(body.hasPrefix("Ada: MAYDAY"))
    #expect(body != "Ada: \(canonical)")
    #expect(!body.contains("Ada: MECP"))
  }

  @Test
  func `MCOimg arrival body names the drawing instead of showing Base91`() throws {
    let text = try "im3:" + encodeBase91(data: #require(Data(base64Encoded: "E3oBjQBCvgE=")))
    let body = NotificationService.arrivalBody(messageText: text, senderName: "Ada", bundle: .module)
    #expect(body == "Ada: Pixel drawing")
  }

  @Test
  func `binary MCOimg and MeshSeq bytes content project notification previews without text round-trip`() throws {
    let mcoBytesBody = NotificationService.arrivalBody(
      content: .mcoImageBytes(Data([0x14, 0x01, 0x02])),
      senderName: "Ada",
      bundle: .module
    )
    #expect(mcoBytesBody == "Ada: Pixel drawing")

    let ringtonePayload = try MeshSeqCodec.rawPayload(fromText: "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"")
    let seqBytesBody = NotificationService.arrivalBody(
      content: .meshSeqBytes(ringtonePayload),
      senderName: "Ada",
      bundle: .module
    )
    #expect(seqBytesBody == "Ada: Music sequence")
  }

  @Test
  func `reaction quote truncates the space-joined reading`() {
    let reading = MECPCatalog.displayText(canonical, bundle: .module, preferredLocalizations: ["en"])
    let quote = NotificationActionHandler.reactionPreview(for: reading)
    #expect(reading.count > NotificationActionHandler.reactionPreviewMaxLength)
    #expect(quote.hasPrefix("MAYDAY"))
    #expect(quote != NotificationActionHandler.reactionPreview(for: canonical))
  }
}

import Foundation
import MC1FFIBindings
@testable import MC1Services
import Testing

@Suite("ContactDTO Path Hops")
struct ContactDTOPathTests {
  @Test
  func `Single-byte hops chunk into one (data, hex) pair each`() {
    let contact = ContactDTO.testContact(
      outPathLength: encodePathLen(hashSize: 1, hopCount: 3),
      outPath: Data([0x1A, 0x2B, 0x3C])
    )

    let hops = contact.pathHops
    #expect(hops.map(\.data) == [Data([0x1A]), Data([0x2B]), Data([0x3C])])
    #expect(hops.map(\.hex) == ["1A", "2B", "3C"])
    #expect(contact.pathNodesHex == ["1A", "2B", "3C"])
  }

  @Test
  func `Multi-byte hops chunk by the encoded hash size`() {
    let contact = ContactDTO.testContact(
      outPathLength: encodePathLen(hashSize: 2, hopCount: 2),
      outPath: Data([0x1A, 0x2B, 0x3C, 0x4D])
    )

    let hops = contact.pathHops
    #expect(hops.map(\.data) == [Data([0x1A, 0x2B]), Data([0x3C, 0x4D])])
    #expect(hops.map(\.hex) == ["1A2B", "3C4D"])
  }

  @Test
  func `Hops ignore bytes beyond the encoded path length`() {
    let contact = ContactDTO.testContact(
      outPathLength: encodePathLen(hashSize: 1, hopCount: 2),
      outPath: Data([0x1A, 0x2B, 0xFF, 0xFF])
    )

    #expect(contact.pathHops.map(\.hex) == ["1A", "2B"])
  }

  @Test
  func `A flood-routed contact has no hops`() {
    let contact = ContactDTO.testContact(
      outPathLength: ProtocolLimits.floodPathSentinel,
      outPath: Data([0x1A, 0x2B])
    )

    #expect(contact.pathHops.isEmpty)
    #expect(contact.pathNodesHex.isEmpty)
  }

  @Test
  func `Displayed hops use the out-path count when a route is set, ignoring inbound`() {
    let contact = ContactDTO.testContact(
      outPathLength: encodePathLen(hashSize: 1, hopCount: 3),
      outPath: Data([0x1A, 0x2B, 0x3C])
    )

    #expect(contact.displayedHopCount(inboundHopCount: 5) == 3)
  }

  @Test
  func `A set out-path of zero hops displays zero, not the inbound fallback`() {
    let contact = ContactDTO.testContact(
      outPathLength: encodePathLen(hashSize: 1, hopCount: 0)
    )

    #expect(!contact.isFloodRouted)
    #expect(contact.displayedHopCount(inboundHopCount: 5) == 0)
  }

  @Test
  func `A flood-routed contact falls back to the inbound advert hops`() {
    let contact = ContactDTO.testContact(outPathLength: ProtocolLimits.floodPathSentinel)

    #expect(contact.displayedHopCount(inboundHopCount: 2) == 2)
  }

  @Test
  func `An inbound zero is a real value, not nil`() {
    let contact = ContactDTO.testContact(outPathLength: ProtocolLimits.floodPathSentinel)

    #expect(contact.displayedHopCount(inboundHopCount: 0) == 0)
  }

  @Test
  func `Flood-routed with no inbound reception has no displayed hops`() {
    let contact = ContactDTO.testContact(outPathLength: ProtocolLimits.floodPathSentinel)

    #expect(contact.outboundRoute == .flood)
    #expect(contact.packetPath == .outboundRoute(route: .flood))
    #expect(contact.displayedHopCount(inboundHopCount: nil) == nil)
  }

  @Test
  func `RoutingHashWidth and TraceHashWidth model distinct 1-2-3 vs 1-2-4-8 byte sets and FFI round-trip`() {
    #expect(RoutingHashWidth.allCases.map(\.byteCount) == [1, 2, 3])
    #expect(MC1Services.TraceHashWidth.allCases.map(\.byteCount) == [1, 2, 4, 8])
    #expect(RoutingHashWidth(pathHashMode: 0) == .oneByte)
    #expect(RoutingHashWidth(pathHashMode: 2) == .threeByte)
    #expect(RoutingHashWidth(pathHashMode: 3) == nil)
    #expect(MC1Services.TraceHashWidth(flags: 0) == .oneByte)
    #expect(MC1Services.TraceHashWidth(flags: 1) == .twoByte)
    #expect(MC1Services.TraceHashWidth(flags: 2) == .fourByte)
    #expect(MC1Services.TraceHashWidth(flags: 3) == .eightByte)
    #expect(MC1Services.TraceHashWidth.eightByte.flagsBits == 3)
    for width in MC1Services.TraceHashWidth.allCases {
      #expect(MC1Services.TraceHashWidth(ffi: width.ffiValue) == width)
      #expect(MC1Services.TraceHashWidth(flags: width.flagsBits) == width)
    }
    #expect(MC1Services.TraceHashWidth(ffi: MC1FFIBindings.TraceHashWidth.eightByte) == .eightByte)
    #expect(MC1Services.TraceHashWidth.eightByte.ffiValue == MC1FFIBindings.TraceHashWidth.eightByte)
  }

  @Test
  func `RxLogEntryDTO.traceTargetHashes decodes 8-byte trace target hashes from wire flags and explicit width`() {
    let header = Data(repeating: 0x00, count: 8)
    let firstHash = Data([0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17])
    let secondHash = Data([0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27])
    let payloadWithEightByteFlag = header + Data([0x03]) + firstHash + secondHash

    let inferredEntry = RxLogEntryDTO(
      radioID: UUID(),
      routeType: .direct,
      payloadType: .trace,
      packetPayload: payloadWithEightByteFlag
    )
    #expect(inferredEntry.traceTargetHashes == [firstHash, secondHash])

    let explicitEntry = RxLogEntryDTO(
      radioID: UUID(),
      routeType: .direct,
      payloadType: .trace,
      packetPayload: header + Data([0x00]) + firstHash + secondHash,
      traceHashWidth: .eightByte
    )
    #expect(explicitEntry.traceTargetHashes == [firstHash, secondHash])

    let misalignedEntry = RxLogEntryDTO(
      radioID: UUID(),
      routeType: .direct,
      payloadType: .trace,
      packetPayload: header + Data([0x03]) + firstHash + Data([0xAA, 0xBB])
    )
    #expect(misalignedEntry.traceTargetHashes == nil)
  }
}

import Foundation
@testable import MC1
@testable import MC1Services
import Synchronization
import Testing

struct MessageFragmentBuilderOffMainTests {
  private final class MediaDecoderSpy: Sendable {
    struct Stats: Sendable {
      var mcoTextCalls = 0
      var mcoBytesCalls = 0
      var meshSeqTextCalls = 0
      var meshSeqBytesCalls = 0
      var anyCalledOnMainThread = false

      var totalCalls: Int {
        mcoTextCalls + mcoBytesCalls + meshSeqTextCalls + meshSeqBytesCalls
      }
    }

    private let state = Mutex(Stats())

    var stats: Stats {
      state.withLock { $0 }
    }

    var decoders: MessageMediaDecoders {
      MessageMediaDecoders(
        decodeMCOImageText: { [self] text in
          let onMain = !isOffMainThread()
          state.withLock {
            $0.mcoTextCalls += 1
            $0.anyCalledOnMainThread = $0.anyCalledOnMainThread || onMain
          }
          return MCOImageCodec.content(from: text)
        },
        decodeMCOImageBytes: { [self] bytes in
          let onMain = !isOffMainThread()
          state.withLock {
            $0.mcoBytesCalls += 1
            $0.anyCalledOnMainThread = $0.anyCalledOnMainThread || onMain
          }
          return MCOImageCodec.decode(bytes: bytes)
        },
        parseMeshSeqText: { [self] text in
          let onMain = !isOffMainThread()
          state.withLock {
            $0.meshSeqTextCalls += 1
            $0.anyCalledOnMainThread = $0.anyCalledOnMainThread || onMain
          }
          return MeshSeqCodec.parsedSequenceMessage(from: text)
        },
        parseMeshSeqBytes: { [self] bytes in
          let onMain = !isOffMainThread()
          state.withLock {
            $0.meshSeqBytesCalls += 1
            $0.anyCalledOnMainThread = $0.anyCalledOnMainThread || onMain
          }
          return MeshSeqCodec.parsedSequenceMessage(fromBytes: bytes)
        }
      )
    }
  }

  /// Proves the builder runs off the main actor when invoked from a detached task.
  /// The `wasOffMain` capture inside the closure asserts thread context at the
  /// call site, which would fail if `@MainActor` were re-added — the closure
  /// would then implicitly hop back to main and the assertion would catch it.
  @Test
  func `Builder is callable from a detached task off the main actor`() async {
    let message = MessageFragmentBuilderFixtures.makePlainTextMessage(index: 0)
    let inputs = MessageFragmentBuilderFixtures.makeMinimalInputs(messageID: message.id)
    let envInputs = EnvInputs.default

    let outcome = await Task.detached { () -> (MessageItem, Bool) in
      let item = MessageFragmentBuilder.makeItem(
        for: message,
        inputs: inputs,
        envInputs: envInputs
      )
      return (item, isOffMainThread())
    }.value

    #expect(outcome.1, "Builder must execute off the main thread")
    #expect(outcome.0.id == message.id)
  }

  @Test
  @MainActor
  func `Chat Bake makes zero media-decoder calls when hasInlineMedia is false`() async throws {
    let spy = MediaDecoderSpy()
    let bake = ChatMessageBakeState()
    bake.mediaDecoders = spy.decoders

    let plain = MessageDTO.testFixture(
      text: "Hello mesh",
      hasInlineMedia: false,
      content: .text("Hello mesh", hasInlineMedia: false)
    )
    let flaggedFalseWithPrefixes = MessageDTO.testFixture(
      text: "im4:fake sq1:fake",
      hasInlineMedia: false,
      content: .text("im4:fake sq1:fake", hasInlineMedia: false)
    )

    let snapshot = bake.makeBakeSnapshot(
      messages: [plain, flaggedFalseWithPrefixes],
      envInputs: .default,
      senderTables: .empty
    )
    let output = try #require(await ChatMessageBakeState.performBakeOffMain(snapshot))

    #expect(output.items.count == 2)
    #expect(spy.stats.totalCalls == 0)
    #expect(output.newMCOImages.isEmpty)
    #expect(output.newMeshSeqParses.isEmpty)
  }

  @Test
  @MainActor
  func `Chat Bake decodes inline media and binary datagrams off MainActor and caches across rebakes`() async throws {
    let spy = MediaDecoderSpy()
    let bake = ChatMessageBakeState()
    bake.mediaDecoders = spy.decoders

    let raster = MCOImageRaster(width: 2, height: 2, profile: 0, pixels: [0, 1, 1, 0])
    let im4Text = try MCOImageCodec.encodeRaster(raster, transport: .direct, senderNameByteCount: 0, nonce: 7).text
    let im4Blob = try Data(MCOImageCodec.dataField(text: im4Text, senderName: "").dropFirst())
    let sq1Text = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    let sq1Blob = try MeshSeqCodec.rawPayload(fromText: sq1Text)

    let inlineImageMessage = MessageDTO.testFixture(
      text: im4Text,
      hasInlineMedia: true,
      content: .text(im4Text, hasInlineMedia: true)
    )
    let inlineSeqMessage = MessageDTO.testFixture(
      text: sq1Text,
      hasInlineMedia: true,
      content: .text(sq1Text, hasInlineMedia: true)
    )
    let binaryImageMessage = MessageDTO.testFixture(
      channelID: UUID(),
      text: "",
      payloadKind: .mcoImage,
      mediaBlob: im4Blob,
      hasInlineMedia: false,
      content: .mcoImageBytes(im4Blob)
    )
    let binarySeqMessage = MessageDTO.testFixture(
      channelID: UUID(),
      text: "",
      payloadKind: .meshSeq,
      mediaBlob: sq1Blob,
      hasInlineMedia: false,
      content: .meshSeqBytes(sq1Blob)
    )
    let messages = [inlineImageMessage, inlineSeqMessage, binaryImageMessage, binarySeqMessage]

    let firstSnapshot = bake.makeBakeSnapshot(
      messages: messages,
      envInputs: .default,
      senderTables: .empty
    )
    let firstOutput = try #require(await ChatMessageBakeState.performBakeOffMain(firstSnapshot))
    bake.applyBakeOutput(firstOutput, liveMessages: messages)

    let statsAfterFirst = spy.stats
    #expect(!statsAfterFirst.anyCalledOnMainThread)
    #expect(statsAfterFirst.mcoTextCalls == 2)
    #expect(statsAfterFirst.meshSeqTextCalls == 1)
    #expect(statsAfterFirst.mcoBytesCalls == 1)
    #expect(statsAfterFirst.meshSeqBytesCalls == 1)

    #expect(FragmentLayout(content: firstOutput.items[0].content).mcoImage == .raster(raster))
    #expect(FragmentLayout(content: firstOutput.items[1].content).meshSeqs.count == 1)
    #expect(FragmentLayout(content: firstOutput.items[2].content).mcoImage == .raster(raster))
    let binarySeqs = FragmentLayout(content: firstOutput.items[3].content).meshSeqs
    #expect(binarySeqs.count == 1)
    if case let .sequence(summary) = binarySeqs[0].content {
      #expect(summary.payloadBytes == sq1Blob)
    } else {
      Issue.record("Expected binary MeshSeq summary")
    }

    let secondSnapshot = bake.makeBakeSnapshot(
      messages: messages,
      envInputs: .default,
      senderTables: .empty
    )
    _ = try #require(await ChatMessageBakeState.performBakeOffMain(secondSnapshot))
    #expect(spy.stats.totalCalls == statsAfterFirst.totalCalls)
  }
}

/// Synchronous wrapper around `Thread.isMainThread` so tests can read it from
/// inside `Task.detached` closures. Swift 6 marks the underlying class property
/// as unavailable from async contexts; routing through a non-async function
/// preserves the runtime check without tripping the diagnostic.
private func isOffMainThread() -> Bool {
  !Thread.isMainThread
}

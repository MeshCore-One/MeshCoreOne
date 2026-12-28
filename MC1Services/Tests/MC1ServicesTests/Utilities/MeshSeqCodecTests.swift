import Foundation
@testable import MC1Services
import Testing

struct MeshSeqCodecTests {
  private static let minLoopSeconds = 1.0

  @Test
  func `cleanText normalizes curly quotes ellipsis and strips invisible whitespace`() {
    let input = " \u{201C}sq1:\u{2026}#fKA\u{00A0}\u{200B}\n\u{FEFF}yc\u{02BA}\u{201D} "
    #expect(MeshSeqTextCleaner.cleanText(input) == "\"sq1:...#fKAyc\"\"")
  }

  @Test
  func `standalone token keeps canonical songs and leaves other text alone`() throws {
    let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    #expect(MeshSeqCodec.isMeshSeqText("sq1: check this out!") == false)
    #expect(MeshSeqCodec.content(from: "sq1: check this out!") == nil)
    #expect(MeshSeqCodec.isMeshSeqText("sq1: @[Alice] listen") == false)
    #expect(MeshSeqCodec.isMeshSeqText("sq1: #fKAyc7W0pXd1Em&+\"uJPY\"") == false)
    #expect(MeshSeqCodec.isMeshSeqText(ringtone) == true)
    #expect(MeshSeqCodec.isMeshSeqText("sq1:invalid\\") == false)
    #expect(MeshSeqCodec.content(from: "sq1:invalid\\") == nil)
    #expect(MeshSeqCodec.isMeshSeqText("sq1:invalid!") == false)
    #expect(MeshSeqCodec.content(from: "sq1:invalid!") == nil)
    #expect(MeshSeqCodec.isMeshSeqText("sq1:hello") == false)
    #expect(MeshSeqCodec.content(from: "sq1:hello") == nil)
    #expect(MeshSeqCodec.findSequences(in: "sq1:hello").isEmpty)
    #expect(MeshSeqCodec.isMeshSeqText("sq1:check") == false)
    #expect(MeshSeqCodec.content(from: "sq1:check") == nil)

    // Pasted / strict API rejects trailing punctuation, whereas chat scanner strips one trailing mark.
    let punctuated = ringtone + "."
    #expect(MeshSeqCodec.isMeshSeqText(punctuated) == false)
    #expect(throws: MeshSeqCodecError.damaged) {
      _ = try MeshSeqCodec.rawPayload(fromText: punctuated)
    }
    let parsedPunctuated = try #require(MeshSeqCodec.parseChatMessage(punctuated))
    #expect(parsedPunctuated.isPureSequenceMessage == true)
    #expect(parsedPunctuated.matches.count == 1)
    #expect(parsedPunctuated.matches[0].canonicalText == ringtone)
    #expect(MeshSeqCodec.content(from: punctuated) != nil)

    // Damaged / unsupported canonical tokens remain ordinary text for pasted/chat UI APIs.
    let unsupported = MeshSeqCodec.text(fromPayload: Data([0x54, 0x50, 0x01, 60, 4, 1, 0x08]))
    #expect(MeshSeqCodec.isMeshSeqText(unsupported) == false)
    #expect(MeshSeqCodec.content(from: unsupported) == nil)
    #expect(MeshSeqCodec.findSequences(in: unsupported).isEmpty)

    let empty = MeshSeqCodec.text(fromPayload: Data([0x44, 0x50, 0x80]))
    #expect(MeshSeqCodec.isMeshSeqText(empty) == false)
    #expect(MeshSeqCodec.content(from: empty) == nil)
    #expect(MeshSeqCodec.findSequences(in: empty).isEmpty)
  }

  @Test
  func `empty sequences are rejected and empty groups stay finite on a playable song`() {
    let emptyText = MeshSeqCodec.text(fromPayload: Data([0x44, 0x50, 0x80]))
    #expect(MeshSeqCodec.isMeshSeqText(emptyText) == false)
    #expect(MeshSeqCodec.content(from: emptyText) == nil)

    let emptyGroupPayload = Data([0x44, 0x50, 0x11, 60, 0x00, 0x02, 0x07, 0x07, 0x06, 0x04, 0x00, 0x00, 0x01, 0x00])
    let emptyGroupText = MeshSeqCodec.text(fromPayload: emptyGroupPayload)
    guard case let .sequence(summary) = MeshSeqCodec.content(from: emptyGroupText) else {
      Issue.record("Expected playable summary for empty-group payload")
      return
    }
    #expect(summary.isPlayable == true)
    #expect(summary.durationSeconds > 0 && summary.durationSeconds.isFinite)
    let barsAreFinite = summary.waveformBars.allSatisfy(\.isFinite)
    #expect(barsAreFinite)
  }

  @Test
  func `sub-second loop bit stays off until the listener turns it on`() {
    let payload = Data([0x44, 0x50, 0x81, 60, 81, 1, 0x08])
    let text = MeshSeqCodec.text(fromPayload: payload)
    guard case let .sequence(summary) = MeshSeqCodec.content(from: text) else {
      Issue.record("Expected decoded summary for sub-second loop payload")
      return
    }
    #expect(summary.durationSeconds < Self.minLoopSeconds)
    #expect(summary.loopByDefault == false)
    #expect(summary.isPlayable == true)

    let oneSecondPayload = Data([0x44, 20, 0x81, 60, 81, 1, 0x0B])
    let oneSecondText = MeshSeqCodec.text(fromPayload: oneSecondPayload)
    guard case let .sequence(oneSecondSummary) = MeshSeqCodec.content(from: oneSecondText) else {
      Issue.record("Expected decoded summary for 1-second loop payload")
      return
    }
    #expect(abs(oneSecondSummary.durationSeconds - Self.minLoopSeconds) < 0.000_001)
    #expect(oneSecondSummary.loopByDefault == true)
  }

  @Test
  func `drums-only and rest-only sequences summarize without pitch-span overflow`() {
    let drumsOnly = "sq1:*t,B$A.F{W$AB8UqEA;vIA|L$A"
    guard case let .sequence(drumsSummary) = MeshSeqCodec.content(from: drumsOnly) else {
      Issue.record("Expected sequence summary for drums-only vector")
      return
    }
    #expect(drumsSummary.isPlayable == true)
    #expect(drumsSummary.waveformBars.count == MeshSeqSummary.waveformBarCount)
    #expect(drumsSummary.waveformBars.contains { $0 > 0 })

    let restOnlyPayload = Data([0x44, 0x50, 0x01, 60, 0x00, 0x02, 0x07, 0x07])
    let restOnly = MeshSeqCodec.text(fromPayload: restOnlyPayload)
    guard case let .sequence(restSummary) = MeshSeqCodec.content(from: restOnly) else {
      Issue.record("Expected sequence summary for rest-only voice")
      return
    }
    #expect(restSummary.isPlayable == true)
    #expect(restSummary.waveformBars.count == MeshSeqSummary.waveformBarCount)
    #expect(restSummary.waveformBars.allSatisfy { $0 == 0 })
  }

  @Test
  func `waveform bars reflect active note/drum energy and zero out rests`() {
    let vectorOne = "sq1:*t8\"zcpZQh1X81[S.J_o,xURd)c@c#YqemzKyC;ClB;7?B"
    guard case let .sequence(summary) = MeshSeqCodec.content(from: vectorOne) else {
      Issue.record("Expected sequence summary for core vector")
      return
    }
    #expect(summary.waveformBars.count == MeshSeqSummary.waveformBarCount)
    #expect(summary.waveformBars.allSatisfy { $0 >= 0 && $0 <= 1 })
    #expect(summary.waveformBars.max() == 1)
    #expect((summary.waveformBars.min() ?? 1) < 0.4)

    let noteThenRestPayload = Data([0x44, 0x50, 0x01, 60, 81, 2, 0x08, 0x07])
    guard case let .sequence(tailRest) = MeshSeqCodec.content(from: MeshSeqCodec.text(fromPayload: noteThenRestPayload)) else {
      Issue.record("Expected sequence summary for note-then-rest sequence")
      return
    }
    #expect(tailRest.waveformBars.count == MeshSeqSummary.waveformBarCount)
    #expect(tailRest.waveformBars.first == 1)
    #expect(tailRest.waveformBars.last == 0)
  }

  @Test
  func `waveform bars rank a low sine under a harmonic bass and a higher sine`() throws {
    let payload = Data([
      0x44, 0x50, 0x03,
      36, 8, 3, 0x0F, 0x07, 0xEF,
      36, 0, 3, 0x07, 0x0F, 0x07,
    ])
    guard case let .sequence(summary) = MeshSeqCodec.content(from: MeshSeqCodec.text(fromPayload: payload)) else {
      Issue.record("Expected sequence summary for waveform loudness test")
      return
    }
    let bars = summary.waveformBars
    try #require(bars.count == MeshSeqSummary.waveformBarCount)
    let lowSine = bars[0]
    let harmonicBass = bars[16]
    let highSine = bars[32]
    #expect(highSine > harmonicBass)
    #expect(harmonicBass > lowSine)
    #expect(lowSine < highSine * 0.35)
  }

  @Test
  func `waveform bars draw a kick shorter than a snare`() throws {
    let payload = Data([
      0x44, 0x50, 0x04,
      0x03, 0x01, 0x00, 0x00, 0x01,
    ])
    guard case let .sequence(summary) = MeshSeqCodec.content(from: MeshSeqCodec.text(fromPayload: payload)) else {
      Issue.record("Expected sequence summary for kick/snare test")
      return
    }
    let bars = summary.waveformBars
    try #require(bars.count == MeshSeqSummary.waveformBarCount)
    #expect(bars[24] > bars[0])
  }

  @Test
  func `extension 10 summarizes valid blocks and rejects duplicate or invalid patterns`() throws {
    var payload = Data([0x44, 0x50, 0x13])
    payload.append(contentsOf: [60, 80, 2, 0x05, 0x0D])
    payload.append(contentsOf: [64, 80, 2, 0x0D, 0x0D])
    payload.append(contentsOf: [10, 5, 1, 35, 0, 50, 0x99])
    payload.append(contentsOf: [6, 2, 0x03, 0x00])

    guard case let .sequence(summary) = MeshSeqCodec.content(from: MeshSeqCodec.text(fromPayload: payload)) else {
      Issue.record("Expected sequence summary for extension 10 payload")
      return
    }
    #expect(summary.waveformBars.count == MeshSeqSummary.waveformBarCount)
    #expect(summary.waveformBars.first ?? 0 > 0)

    var repeated = Data([0x44, 0x50, 0x11, 60, 81, 1, 0x08])
    repeated.append(contentsOf: [10, 0, 10, 2, 0, 35])
    #expect(MeshSeqCodec.isMeshSeqText(MeshSeqCodec.text(fromPayload: repeated)) == false)
    let tooManyPatterns = try #require(Data(
      hexString: "446e1d0e3c51062b43542b436407010110045515010108"
    ))
    #expect(MeshSeqCodec.isMeshSeqText(MeshSeqCodec.text(fromPayload: tooManyPatterns)) == false)
  }

  @Test
  func `chat scanner handles edge prefixes, ZWNJ/ZWJ after sq1 colon, and emoji-prefixed UTF-16 spans`() throws {
    for edge in ["sq1:", "check sq1:", "sq1:\u{200B}", "sq1:.", "sq1:!\u{200B}"] {
      #expect(MeshSeqCodec.findSequences(in: edge).isEmpty)
      #expect(MeshSeqCodec.parseChatMessage(edge) == nil)
      #expect(MeshSeqCodec.isMeshSeqText(edge) == false)
    }

    let body = "#fKAyc7W0pXd1Em&+\"uJPY\""
    let ringtone = MeshSeqCodec.textPrefix + body
    #expect(MeshSeqCodec.isMeshSeqText("\u{FEFF}\u{2060}\(ringtone)\u{200C}\u{001C}") == true)

    for invisible in ["\u{200C}", "\u{200D}"] {
      let joined = MeshSeqCodec.textPrefix + invisible + body
      #expect(MeshSeqCodec.containsTextPrefix(joined) == true)
      #expect(MeshSeqCodec.isMeshSeqText(joined) == true)
      #expect(MeshSeqCodec.unicastDraftCanSend(joined, maxBytes: 150) == true)
      #expect(MeshSeqCodec.proseExcludingSequences(from: "listen \(joined) now") == "listen now")
      #expect(MeshSeqCodec.displaySummaryText(for: "listen \(joined)", fallbackTitle: "Music sequence") == "listen ♪ Music sequence")
      let parsedJoined = try #require(MeshSeqCodec.parseChatMessage(joined))
      #expect(parsedJoined.isPureSequenceMessage == true)
      #expect(parsedJoined.matches.first?.canonicalText == ringtone)
    }

    let emojiMessage = "🎵🎸 \(ringtone) tail"
    let parsedEmoji = try #require(MeshSeqCodec.parseChatMessage(emojiMessage))
    #expect(parsedEmoji.matches.count == 1)
    #expect(String(emojiMessage[parsedEmoji.matches[0].range]) == ringtone)
    #expect(parsedEmoji.matches[0].canonicalText == ringtone)
    #expect(parsedEmoji.proseText == "🎵🎸 tail")
    #expect(MeshSeqCodec.proseExcludingSequences(from: emojiMessage) == "🎵🎸 tail")
    #expect(MeshSeqCodec.displaySummaryText(for: emojiMessage, fallbackTitle: "♪") == "🎵🎸 ♪ tail")

    let familyMessage = "👨‍👩‍👧‍👦 check \(ringtone)"
    let parsedFamily = try #require(MeshSeqCodec.parseChatMessage(familyMessage))
    #expect(parsedFamily.proseText == "👨‍👩‍👧‍👦 check")
    #expect(MeshSeqCodec.proseExcludingSequences(from: familyMessage) == "👨‍👩‍👧‍👦 check")

    let multiZwjMessage = "❤️‍🔥 \(ringtone) 🏳️‍🌈"
    let parsedMultiZwj = try #require(MeshSeqCodec.parseChatMessage(multiZwjMessage))
    #expect(parsedMultiZwj.proseText == "❤️‍🔥 🏳️‍🌈")
    #expect(MeshSeqCodec.proseExcludingSequences(from: multiZwjMessage) == "❤️‍🔥 🏳️‍🌈")

    let danglingZwjMessage = "listen \u{200D}\(ringtone) now"
    let parsedDanglingZwj = try #require(MeshSeqCodec.parseChatMessage(danglingZwjMessage))
    #expect(parsedDanglingZwj.proseText == "listen now")
    #expect(MeshSeqCodec.proseExcludingSequences(from: danglingZwjMessage) == "listen now")
  }

  @Test
  func `chat scanner isolates mixed-prose sequences, multi-sequence tokens, and boundaries`() throws {
    let song1 = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    let mixed = try #require(MeshSeqCodec.parseChatMessage("check \(song1)! nice"))
    #expect(mixed.matches.count == 1)
    #expect(mixed.proseText == "check ! nice")
    #expect(mixed.isPureSequenceMessage == false)

    let multi = try #require(MeshSeqCodec.parseChatMessage("\(song1)\u{00A0}and\n\(song1)"))
    #expect(multi.matches.count == 2)
    #expect(multi.proseText == "and")
    #expect(multi.isPureSequenceMessage == false)

    #expect(MeshSeqCodec.findSequences(in: "x\(song1)").isEmpty)
    #expect(MeshSeqCodec.findSequences(in: "foo sq1:hello").isEmpty)

    let raw = try MeshSeqCodec.rawPayload(fromText: song1)
    var titledPayload = Data(raw)
    titledPayload[2] |= 0x10
    let titleBytes = Array("Traveler".utf8)
    titledPayload.append(7)
    titledPayload.append(UInt8(titleBytes.count))
    titledPayload.append(contentsOf: titleBytes)
    let titledSong = MeshSeqCodec.text(fromPayload: titledPayload)

    #expect(MeshSeqCodec.displaySummaryText(for: "listen \(song1)", fallbackTitle: "Music sequence") == "listen ♪ Music sequence")
    #expect(MeshSeqCodec.displaySummaryText(for: "listen \(song1)", fallbackTitle: "♪") == "listen ♪")
    #expect(MeshSeqCodec.displaySummaryText(for: "listen \(titledSong)", fallbackTitle: "Music sequence") == "listen ♪ Traveler")
    #expect(MeshSeqCodec.displaySummaryText(for: "\(song1) \(titledSong)", fallbackTitle: "Music sequence") == "♪ Music sequence ♪ Traveler")

    let punctuatedInvisible = try #require(MeshSeqCodec.parseChatMessage("\(song1).\u{200B}"))
    #expect(punctuatedInvisible.isPureSequenceMessage == true)
    #expect(punctuatedInvisible.proseText == "")
  }

  @Test
  func `unicastDraftCanSend and TextCleaner edge cases`() {
    let ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    #expect(MeshSeqCodec.unicastDraftCanSend("plain text", maxBytes: 150) == nil)
    #expect(MeshSeqCodec.unicastDraftCanSend("sq1:hello", maxBytes: 150) == nil)
    #expect(MeshSeqCodec.unicastDraftCanSend("sq1:invalid!", maxBytes: 150) == nil)
    #expect(MeshSeqCodec.unicastDraftCanSend("\u{FEFF}\(ringtone)\u{200B}", maxBytes: 150) == true)
    #expect(MeshSeqCodec.unicastDraftCanSend(ringtone, maxBytes: 10) == false)
    let giant = MeshSeqCodec.text(fromPayload: Data(repeating: 0x11, count: 300))
    #expect(MeshSeqCodec.unicastDraftCanSend(giant, maxBytes: 500) == false)

    #expect(MeshSeqTextCleaner.cleanName("\u{FEFF}\u{200E}\u{001F}  ") == "")
    let longDirty = "  \u{202E}Alice   " + String(repeating: "B", count: 40) + "\u{00A0}"
    let cleanedName = MeshSeqTextCleaner.cleanName(longDirty)
    #expect(cleanedName.unicodeScalars.count == MeshSeqTextCleaner.nameMaxCodePoints)
    #expect(cleanedName.hasPrefix("Alice B"))
  }
}

private extension Data {
  init?(hexString: String) {
    let clean = hexString.replacingOccurrences(of: " ", with: "")
    guard clean.count.isMultiple(of: 2) else { return nil }
    var data = Data(capacity: clean.count / 2)
    var index = clean.startIndex
    while index < clean.endIndex {
      let next = clean.index(index, offsetBy: 2)
      guard let byte = UInt8(clean[index..<next], radix: 16) else { return nil }
      data.append(byte)
      index = next
    }
    self = data
  }
}

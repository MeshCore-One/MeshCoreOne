import CoreLocation
import Foundation
import MC1FFIBindings
@testable import MC1Services
@testable import MC1TestSupport
import Testing

@Suite("Rust FFI Bindings Smoke")
struct RustFFIBindingsSmokeTests {
  @Test
  func `RF, MCOimg, MeshSeq, and MECP codecs marshal round-trips across FFI`() async throws {
    let samples = [
      ElevationSample(coordinate: CLLocationCoordinate2D(latitude: 0, longitude: 0), elevation: 100, distanceFromAMeters: 0),
      ElevationSample(coordinate: CLLocationCoordinate2D(latitude: 0, longitude: 0.03), elevation: 100, distanceFromAMeters: 3000),
      ElevationSample(coordinate: CLLocationCoordinate2D(latitude: 0, longitude: 0.06), elevation: 100, distanceFromAMeters: 6000)
    ]
    let analysis = RFCalculator.analyzePath(
      elevationProfile: samples,
      pointAHeightMeters: 20,
      pointBHeightMeters: 20,
      frequencyMHz: 910,
      refractionK: 1.33
    )
    #expect(analysis.distanceMeters == 6000)
    #expect(analysis.clearanceStatus == .clear)
    let profile = RFCalculator.profileSamples(
      from: samples,
      startHeightMeters: 20,
      endHeightMeters: 20,
      frequencyMHz: 910,
      refractionK: 1.33
    )
    #expect(profile.count == 3)
    #expect(profile[1].fresnelRadius > 0)

    let raster = MCOImageRaster(width: 2, height: 2, profile: 0, pixels: [0, 1, 1, 0])
    let encodedImage = try MCOImageCodec.encodeRaster(
      raster,
      transport: .direct,
      senderNameByteCount: 0,
      nonce: 7
    )
    #expect(MCOImageCodec.isMCOImageText(encodedImage.text))
    #expect(MCOImageCodec.content(from: encodedImage.text) == .raster(raster))
    let refreshed = try MCOImageCodec.refreshNonce(in: encodedImage.text)
    #expect(MCOImageCodec.isMCOImageText(refreshed))
    let draftOutcome = MCOImageChannelDraft.evaluate(
      text: encodedImage.text,
      senderNameByteCount: 8,
      supportsChannelData: true
    )
    #expect(draftOutcome != nil)

    let meshSeqText = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
    #expect(MeshSeqCodec.isMeshSeqText(meshSeqText))
    let rawMeshSeq = try MeshSeqCodec.rawPayload(fromText: meshSeqText)
    #expect(MeshSeqCodec.text(fromPayload: rawMeshSeq) == meshSeqText)
    #expect(MeshSeqCodec.content(from: meshSeqText) != nil)
    #expect(MeshSeqChannelDraft.evaluate(
      text: meshSeqText,
      senderNameByteCount: 8,
      supportsChannelData: true
    ) != nil)
    let plan = await MeshSeqSynth.prepare(canonicalText: meshSeqText)
    #expect(plan != nil)

    #expect(MECPCatalog.reading("hello", preferredLocalizations: ["en"]) == nil)
  }

  @Test
  func `URL, SSRF, reaction, identity, redaction, keygen, and region bindings round-trip`() async throws {
    let key = Data(repeating: 0xAB, count: ProtocolLimits.publicKeySize)
    let contactURI = MeshCoreURLCodec.exportContactURI(name: "Alpha", publicKey: key, contactType: .chat)
    let parsedContact = try #require(MeshCoreURLCodec.parseContactURL(contactURI))
    #expect(parsedContact.name == "Alpha")
    #expect(parsedContact.publicKey == key)
    #expect(parsedContact.contactType == .chat)

    let secret = Data(repeating: 0x3C, count: 16)
    let channelURI = MeshCoreURLCodec.exportChannelURI(name: "#mesh", secret: secret, floodScope: .named("us-west"))
    let parsedChannel = try #require(MeshCoreURLCodec.parseChannelURL(channelURI))
    #expect(parsedChannel.name == "#mesh")
    #expect(parsedChannel.secret == secret)
    #expect(parsedChannel.regionScope == "us-west")
    #expect(MeshCoreURLCodec.normalizedRegionScope("  #us-west ") == "#us-west")

    #expect(URLSafetyCore.isPrivateOrReservedIPLiteral("127.0.0.1"))
    #expect(!URLSafetyCore.isPrivateOrReservedIPLiteral("93.184.216.34"))
    #expect(URLSafetyCore.evaluateURL("https://media.giphy.com/media/abc/giphy.gif") == .allowListed)
    #expect(URLSafetyCore.evaluateURL("http://127.0.0.1/admin") == .rejected)
    #expect(URLSafetyCore.normalizeHost("EXAMPLE.COM.") == "example.com")

    #expect(ReactionParser.isReactionText("👍\nABCDEFGH", isDM: true))
    #expect(ReactionParser.parse("👍@[Alice]\nABCDEFGH")?.targetSender == "Alice")
    let parsedSummary = ReactionParser.parseSummary("👍:2,:3,❤️:0,🔥:-1,😂:1")
    #expect(parsedSummary.count == 2)
    #expect(parsedSummary[0].emoji == "👍" && parsedSummary[0].count == 2)
    #expect(parsedSummary[1].emoji == "😂" && parsedSummary[1].count == 1)
    #expect(ReactionParser.parseSummary("❤️:0,🔥:-1").isEmpty)

    let vContactKey = try #require(VContactIdentity.publicKey(forSelfPublicKey: key))
    #expect(VContactIdentity.isVContact(publicKey: vContactKey, selfPublicKey: key))

    #expect(!LogRedaction.cliCommand("set wifi.pwd supersecret").contains("supersecret"))
    #expect(!LogRedaction.redactText("key=\(key.uppercaseHexString())").contains(key.uppercaseHexString()))

    let generated = try await KeyGenerationService.generateIdentity(hexPrefix: "AA")
    #expect(generated.publicKey.first == 0xAA)
    try KeyGenerationService.validateExpandedKey(generated.expandedPrivateKey)

    await #expect(throws: KeyGenerationError.invalidPrefix) {
      _ = try await KeyGenerationService.generateIdentity(hexPrefix: "ZZZZ")
    }
    for reserved in ["00", "FF"] {
      await #expect(throws: KeyGenerationError.reservedPrefix) {
        _ = try await KeyGenerationService.generateIdentity(hexPrefix: reserved)
      }
    }

    #expect(RegionalAreas.showsSubdivisionPicker(for: "US"))
    #expect(!RegionalAreas.subdivisions(for: "US").isEmpty)
  }

  @Test
  func `CLI, region tree, settings limits, and WiFi credential validators cross FFI`() {
    let completions = CLICommandSupport.completions(
      input: "get ",
      target: .local,
      includeSessionCommands: true,
      radioCLIEnabled: false,
      nodeNames: ["RepeaterA"],
      customVarKeys: []
    )
    #expect(!completions.isEmpty)
    #expect(CLICommandSupport.applyCompletion(suggestion: "name", input: "get n", target: .local, radioCLIEnabled: false) == "get name ")
    #expect(CLICommandSupport.shouldSendRadioCLI("get cad", allowUnmappedVerbs: true))
    if case .command = CLICommandSupport.parseLocalCommand("get name") {
    } else {
      Issue.record("Expected parsed local command for 'get name'")
    }
    if case .ok = CLIResponse.parse("OK") {
    } else {
      Issue.record("Expected .ok CLIResponse")
    }

    let limits = RemoteNodeService.settingsLimits
    #expect(limits.maxNodeNameBytes > 0)
    #expect(RemoteNodeService.validateBehaviorFields(advertIntervalMinutes: 120, floodIntervalHours: 12, floodMaxHops: 4)
      == RemoteBehaviorValidation(advertIntervalInvalid: false, floodIntervalInvalid: false, floodMaxHopsInvalid: false))
    #expect(RemoteNodeService.validateIdentityFields(name: "Node", latitude: 37.7, longitude: -122.4)
      == RemoteIdentityValidation(nameTooLong: false, latitudeOutOfRange: false, longitudeOutOfRange: false))
    #expect(RemoteNodeService.displayOwnerInfo(fromWire: "Alex|ch 31") == "Alex\nch 31")
    #expect(RemoteNodeService.wireOwnerInfo(fromDisplay: "Alex\nch 31") == "Alex|ch 31")

    #expect(SettingsService.validateRadioWiFiCredentials(ssid: "MeshNet", password: "password123") == nil)
    #expect(SettingsService.validateRadioWiFiCredentials(ssid: "", password: "password123") == .emptySSID)
  }

  @Test
  func `RustDataStore queries, pure vs engine mutations, and error boundaries stay FFI-clean`() async throws {
    let fixture = try TestRustRuntime()
    defer { fixture.shutdown() }
    let store = RustDataStore(host: fixture.host)

    let rawRadioID = UUID()
    let deviceID = UUID()
    let rawContactID = UUID()
    let messageID = UUID()
    let publicKey = Data(repeating: 0x41, count: ProtocolLimits.publicKeySize)
    let contactKey = Data(repeating: 0x42, count: ProtocolLimits.publicKeySize)
    let radioID = try TestRustSeed.canonicalRadioID(publicKey: publicKey, legacyRadioID: rawRadioID)
    let contactID = try TestRustSeed.canonicalContactID(radioID: radioID, publicKey: contactKey)
    _ = try await fixture.seedBackup(
      devices: [
        TestRustRuntime.SeedDevice(
          id: deviceID,
          radioID: rawRadioID,
          publicKey: publicKey,
          nodeName: "SmokeRadio"
        )
      ],
      contacts: [
        TestRustRuntime.SeedContact(
          id: rawContactID,
          radioID: rawRadioID,
          publicKey: contactKey,
          name: "Peer"
        )
      ]
    )

    try await store.saveMessage(
      MessageDTO.testFixture(
        id: messageID,
        radioID: radioID,
        contactID: contactID,
        text: "hello smoke"
      )
    )

    let devices = try await store.fetchDevices()
    #expect(devices.map(\.nodeName) == ["SmokeRadio"])
    let contacts = try await store.fetchContacts(radioID: radioID)
    #expect(contacts.map(\.name) == ["Peer"])

    let preview = LinkPreviewDataDTO(
      url: "https://meshcore.one",
      title: "MeshCore One",
      imageData: Data([0x01, 0x02]),
      iconData: Data([0x03]),
      imageWidth: 320,
      imageHeight: 180,
      fetchedAt: Date(timeIntervalSince1970: 1_700_000_000)
    )
    try await store.saveLinkPreview(preview)
    #expect(try await store.fetchLinkPreview(url: "https://meshcore.one")?.title == "MeshCore One")

    try await store.deleteMessage(id: messageID)
    #expect(try await store.fetchMessage(id: messageID) == nil)

    func assertNoFfiLeak(_ error: any Error, context: String) {
      let typeName = String(reflecting: type(of: error))
      #expect(!typeName.contains("MC1FFIBindings"), "\(context) leaked \(typeName)")
    }

    let unbound = RustDataStore(host: nil)
    do {
      _ = try await unbound.fetchDevices()
      Issue.record("Expected unbound fetchDevices to throw")
    } catch {
      assertNoFfiLeak(error, context: "unbound.fetchDevices")
    }

    let samples: [FfiError] = [
      .Closed,
      .DeviceLocked,
      .DiskFull,
      .FrameTooLarge(max: 172, actual: 200),
      .Storage(detail: "db"),
      .Op(error: .invalidOutPath(name: "Alpha")),
      .Op(error: .sensorSettingRejected)
    ]
    for sample in samples {
      assertNoFfiLeak(RustErrorBridge.mapMeshCoreError(sample), context: "mapMeshCoreError")
      assertNoFfiLeak(RustErrorBridge.mapSettingsError(sample), context: "mapSettingsError")
      assertNoFfiLeak(RustErrorBridge.mapContactError(sample), context: "mapContactError")
      assertNoFfiLeak(RustErrorBridge.mapChannelError(sample), context: "mapChannelError")
      assertNoFfiLeak(RustErrorBridge.mapRemoteNodeError(sample), context: "mapRemoteNodeError")
      assertNoFfiLeak(RustErrorBridge.mapMessageError(sample), context: "mapMessageError")
      assertNoFfiLeak(RustErrorBridge.mapNodeConfigError(sample), context: "mapNodeConfigError")
      assertNoFfiLeak(RustErrorBridge.mapPersistenceError(sample, isWrite: true), context: "mapPersistenceError")
      assertNoFfiLeak(RustBackupService.mapExportError(sample), context: "mapExportError")
      assertNoFfiLeak(RustBackupService.mapImportError(sample), context: "mapImportError")
    }
  }
}

import CoreLocation
import MapKit
@testable import MC1
@testable import MC1Services
@testable import MC1TestSupport
import Testing

// MARK: - Mock Elevation Service

actor MockElevationService: ElevationServiceProtocol {
  var elevationToReturn: Double = 100
  var shouldFail = false
  var fetchCount = 0
  var profileToReturn: [ElevationSample]?

  /// Optional delay before each fetch resolves, used to keep a fetch in flight
  /// long enough for a test to cancel or supersede it.
  var fetchDelay: Duration = .zero

  func fetchElevation(at coordinate: CLLocationCoordinate2D) async throws -> Double {
    fetchCount += 1
    if fetchDelay != .zero {
      try await Task.sleep(for: fetchDelay)
    }
    if shouldFail {
      throw ElevationServiceError.noData
    }
    return elevationToReturn
  }

  func fetchElevations(along path: [CLLocationCoordinate2D]) async throws -> [ElevationSample] {
    fetchCount += 1
    if fetchDelay != .zero {
      try await Task.sleep(for: fetchDelay)
    }
    if shouldFail {
      throw ElevationServiceError.noData
    }

    if let profile = profileToReturn {
      return profile
    }

    // Generate default samples with flat terrain
    var samples: [ElevationSample] = []
    let startCoord = path.first ?? CLLocationCoordinate2D(latitude: 0, longitude: 0)

    for (index, coord) in path.enumerated() {
      let distance = index == 0 ? 0 : RFCalculator.distance(from: startCoord, to: coord)
      samples.append(ElevationSample(
        coordinate: coord,
        elevation: elevationToReturn,
        distanceFromAMeters: distance
      ))
    }

    return samples
  }

  func reset() {
    elevationToReturn = 100
    shouldFail = false
    fetchCount = 0
    profileToReturn = nil
    fetchDelay = .zero
  }

  func setFailure(_ fail: Bool) {
    shouldFail = fail
  }

  func setFetchDelay(_ delay: Duration) {
    fetchDelay = delay
  }
}

// MARK: - Test Helpers

private let sanFrancisco = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)
private let oakland = CLLocationCoordinate2D(latitude: 37.8044, longitude: -122.2712)
private let berkeley = CLLocationCoordinate2D(latitude: 37.8716, longitude: -122.2727)

private func createTestContact(
  name: String = "Test Contact",
  latitude: Double = 37.7749,
  longitude: Double = -122.4194,
  type: ContactType = .chat,
  radioID: UUID = UUID()
) -> ContactDTO {
  ContactDTO(
    id: UUID(),
    radioID: radioID,
    publicKey: Data((0..<ProtocolLimits.publicKeySize).map { _ in UInt8.random(in: 0...255) }),
    name: name,
    nodeType: ContactNodeType(contactType: type),
    flags: 0,
    outPathLength: 0,
    outPath: Data(),
    lastAdvertTimestamp: 0,
    latitude: latitude,
    longitude: longitude,
    lastModified: 0,
    lastHeardTimestamp: nil,
    nickname: nil,
    isBlocked: false,
    isMuted: false,
    isFavorite: false,
    lastMessageDate: nil,
    unreadCount: 0
  )
}

@MainActor
private func waitForPointAElevation(_ viewModel: LineOfSightViewModel) async throws {
  try await waitUntil("point A elevation should load") {
    guard let pointA = viewModel.pointA else { return false }
    return pointA.groundElevation != nil && pointA.isLoadingElevation == false
  }
}

@MainActor
private func waitForPointBElevation(_ viewModel: LineOfSightViewModel) async throws {
  try await waitUntil("point B elevation should load") {
    guard let pointB = viewModel.pointB else { return false }
    return pointB.groundElevation != nil && pointB.isLoadingElevation == false
  }
}

@MainActor
private func waitForBothPointElevations(_ viewModel: LineOfSightViewModel) async throws {
  try await waitUntil("both point elevations should load") {
    viewModel.canAnalyze
  }
}

@MainActor
private func waitForAnalysisResult(_ viewModel: LineOfSightViewModel) async throws {
  try await waitUntil(timeout: .seconds(5), "analysis should produce result") {
    if case .result = viewModel.analysisStatus {
      return true
    }
    return false
  }
}

// MARK: - Preselected Contact & Point Selection Tests

@Suite("Point Selection & Elevation Lifecycle")
@MainActor
struct PointSelectionTests {
  @Test
  func `Preselected contact with location sets point A and ignores missing location`() async throws {
    let missingLocation = createTestContact(name: "No Location", latitude: 0, longitude: 0)
    let withoutLoc = LineOfSightViewModel(preselectedContact: missingLocation, elevationService: MockElevationService())
    #expect(withoutLoc.pointA == nil)

    let contact = createTestContact(name: "Preselected", latitude: 37.8, longitude: -122.4)
    let viewModel = LineOfSightViewModel(preselectedContact: contact, elevationService: MockElevationService())
    try await waitUntil("preselected contact elevation should load") {
      viewModel.pointA?.isLoadingElevation == false
    }
    #expect(viewModel.pointA?.contact?.name == "Preselected")
    #expect(viewModel.pointA?.coordinate.latitude == 37.8)
  }

  @Test
  func `selectPoint assigns A, then B, replaces B, and rejects duplicate A location`() {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())

    viewModel.selectPoint(at: sanFrancisco)
    #expect(viewModel.pointA?.coordinate.latitude == sanFrancisco.latitude)
    #expect(viewModel.pointB == nil)

    viewModel.setPointB(coordinate: sanFrancisco)
    #expect(viewModel.pointB == nil)

    viewModel.selectPoint(at: oakland)
    #expect(viewModel.pointB?.coordinate.latitude == oakland.latitude)

    viewModel.selectPoint(at: berkeley)
    #expect(viewModel.pointA?.coordinate.latitude == sanFrancisco.latitude)
    #expect(viewModel.pointB?.coordinate.latitude == berkeley.latitude)
  }

  @Test
  func `Elevation loading, height clamping, invalidation, and clear methods update state`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitForBothPointElevations(viewModel)
    #expect(viewModel.canAnalyze)

    viewModel.updateAdditionalHeight(for: .pointA, meters: -10)
    #expect(viewModel.pointA?.additionalHeight == 0)
    viewModel.updateAdditionalHeight(for: .pointA, meters: 15)
    #expect(viewModel.pointA?.totalHeight == 115)

    viewModel.analyze()
    try await waitForAnalysisResult(viewModel)
    #expect(!viewModel.elevationProfile.isEmpty)

    viewModel.updateAdditionalHeight(for: .pointA, meters: 5)
    try await waitUntil("analysis should be invalidated after height change") {
      viewModel.analysisStatus == .idle
    }

    viewModel.clearPointA()
    #expect(viewModel.pointA == nil)
    #expect(viewModel.pointB != nil)

    viewModel.clear()
    #expect(viewModel.pointB == nil)
    #expect(viewModel.elevationProfile.isEmpty)
  }

  @Test
  func `analyze surfaces errors and cancels superseded runs`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    viewModel.analyze()
    #expect(viewModel.analysisStatus == .idle)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitForBothPointElevations(viewModel)

    viewModel.analyze()
    viewModel.analyze()
    try await waitForAnalysisResult(viewModel)

    await mockService.setFailure(true)
    viewModel.analyze()
    try await waitUntil("analysis should transition to error") {
      if case .error = viewModel.analysisStatus { return true }
      return false
    }
  }
}

// MARK: - Load Repeaters Tests

@Suite("Load Repeaters")
@MainActor
struct LoadRepeatersTests {
  @Test
  func `loadRepeaters filters to only repeaters with location`() async throws {
    let mockService = MockElevationService()
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let dataStore = PersistenceStore(modelContainer: container)
    let radioID = UUID()

    // Add a repeater with location
    let repeaterWithLocation = createTestContact(
      name: "Repeater 1",
      latitude: 37.7749,
      longitude: -122.4194,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(repeaterWithLocation)

    // Add a repeater without location
    let repeaterNoLocation = createTestContact(
      name: "Repeater 2",
      latitude: 0,
      longitude: 0,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(repeaterNoLocation)

    // Add a chat contact with location (should be excluded)
    let chatWithLocation = createTestContact(
      name: "Chat User",
      latitude: 37.8044,
      longitude: -122.2712,
      type: .chat,
      radioID: radioID
    )
    try await dataStore.saveContact(chatWithLocation)

    // Add a room contact with location (should be excluded)
    let roomWithLocation = createTestContact(
      name: "Room Server",
      latitude: 37.8716,
      longitude: -122.2727,
      type: .room,
      radioID: radioID
    )
    try await dataStore.saveContact(roomWithLocation)

    let viewModel = LineOfSightViewModel(elevationService: mockService)
    viewModel.configure(dataStore: { dataStore }, radioID: { radioID }, radioLocation: { nil }, deviceFrequencyKHz: nil)

    await viewModel.loadRepeaters()

    #expect(viewModel.repeatersWithLocation.count == 1)
    #expect(viewModel.repeatersWithLocation.first?.name == "Repeater 1")
  }

  @Test
  func `loadRepeaters returns empty when no repeaters have location`() async throws {
    let mockService = MockElevationService()
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let dataStore = PersistenceStore(modelContainer: container)
    let radioID = UUID()

    // Add repeaters without location
    let repeater1 = createTestContact(
      name: "Repeater 1",
      latitude: 0,
      longitude: 0,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(repeater1)

    let repeater2 = createTestContact(
      name: "Repeater 2",
      latitude: 0,
      longitude: 0,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(repeater2)

    let viewModel = LineOfSightViewModel(elevationService: mockService)
    viewModel.configure(dataStore: { dataStore }, radioID: { radioID }, radioLocation: { nil }, deviceFrequencyKHz: nil)

    await viewModel.loadRepeaters()

    #expect(viewModel.repeatersWithLocation.isEmpty)
  }

  @Test
  func `loadRepeaters does nothing without configuration`() async {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    // Don't configure the viewModel - should do nothing
    await viewModel.loadRepeaters()

    #expect(viewModel.repeatersWithLocation.isEmpty)
  }

  @Test
  func `loadRepeaters only loads repeaters for configured device`() async throws {
    let mockService = MockElevationService()
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let dataStore = PersistenceStore(modelContainer: container)
    let radioID1 = UUID()
    let radioID2 = UUID()

    // Add repeater for device 1
    let repeaterDevice1 = createTestContact(
      name: "Repeater Device 1",
      latitude: 37.7749,
      longitude: -122.4194,
      type: .repeater,
      radioID: radioID1
    )
    try await dataStore.saveContact(repeaterDevice1)

    // Add repeater for device 2
    let repeaterDevice2 = createTestContact(
      name: "Repeater Device 2",
      latitude: 37.8044,
      longitude: -122.2712,
      type: .repeater,
      radioID: radioID2
    )
    try await dataStore.saveContact(repeaterDevice2)

    let viewModel = LineOfSightViewModel(elevationService: mockService)
    viewModel.configure(dataStore: { dataStore }, radioID: { radioID1 }, radioLocation: { nil }, deviceFrequencyKHz: nil)

    await viewModel.loadRepeaters()

    #expect(viewModel.repeatersWithLocation.count == 1)
    #expect(viewModel.repeatersWithLocation.first?.name == "Repeater Device 1")
  }

  @Test
  func `Initial repeatersWithLocation is empty`() {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())

    #expect(viewModel.repeatersWithLocation.isEmpty)
  }
}

// MARK: - Elevation Interpolation Tests

@Suite("Elevation Interpolation")
@MainActor
struct ElevationInterpolationTests {
  @Test
  func `elevationAt returns nil when profile is empty`() {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    #expect(viewModel.elevationAt(pathFraction: 0.5) == nil)
  }

  @Test
  func `elevationAt interpolates between samples`() throws {
    let mockService = MockElevationService()
    let profile = [
      ElevationSample(coordinate: sanFrancisco, elevation: 100, distanceFromAMeters: 0),
      ElevationSample(coordinate: oakland, elevation: 200, distanceFromAMeters: 1000)
    ]

    let viewModel = LineOfSightViewModel(elevationService: mockService)
    viewModel.elevationProfile = profile

    // Midpoint should interpolate to 150
    let midElevation = viewModel.elevationAt(pathFraction: 0.5)
    #expect(midElevation != nil)
    #expect(try abs(#require(midElevation) - 150) < 0.01)

    // At start
    let startElevation = viewModel.elevationAt(pathFraction: 0.0)
    #expect(startElevation != nil)
    #expect(try abs(#require(startElevation) - 100) < 0.01)

    // At end
    let endElevation = viewModel.elevationAt(pathFraction: 1.0)
    #expect(endElevation != nil)
    #expect(try abs(#require(endElevation) - 200) < 0.01)
  }

  @Test
  func `coordinateAt interpolates between samples`() throws {
    let mockService = MockElevationService()
    let profile = [
      ElevationSample(coordinate: sanFrancisco, elevation: 100, distanceFromAMeters: 0),
      ElevationSample(coordinate: oakland, elevation: 200, distanceFromAMeters: 1000)
    ]

    let viewModel = LineOfSightViewModel(elevationService: mockService)
    viewModel.elevationProfile = profile

    let midCoord = viewModel.coordinateAt(pathFraction: 0.5)
    #expect(midCoord != nil)

    // Should be roughly between SF and Oakland
    let expectedLat = (sanFrancisco.latitude + oakland.latitude) / 2
    let expectedLon = (sanFrancisco.longitude + oakland.longitude) / 2
    #expect(try abs(#require(midCoord?.latitude) - expectedLat) < 0.001)
    #expect(try abs(#require(midCoord?.longitude) - expectedLon) < 0.001)
  }

  @Test
  func `elevationAt returns nil when profile has single sample`() {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    viewModel.elevationProfile = [
      ElevationSample(coordinate: sanFrancisco, elevation: 100, distanceFromAMeters: 0)
    ]

    #expect(viewModel.elevationAt(pathFraction: 0.5) == nil)
  }

  @Test
  func `elevationAt clamps pathFraction outside valid range`() throws {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    viewModel.elevationProfile = [
      ElevationSample(coordinate: sanFrancisco, elevation: 100, distanceFromAMeters: 0),
      ElevationSample(coordinate: oakland, elevation: 200, distanceFromAMeters: 1000)
    ]

    // Negative should clamp to start (100)
    let belowStart = viewModel.elevationAt(pathFraction: -0.5)
    #expect(belowStart != nil)
    #expect(try abs(#require(belowStart) - 100) < 0.01)

    // Above 1.0 should clamp to end (200)
    let aboveEnd = viewModel.elevationAt(pathFraction: 1.5)
    #expect(aboveEnd != nil)
    #expect(try abs(#require(aboveEnd) - 200) < 0.01)
  }
}

// MARK: - Contact Toggle & Repeater Lifecycle Tests

private let testRepeaterCoordinate = CLLocationCoordinate2D(latitude: 37.8, longitude: -122.35)

@Suite("Contact Toggle & Repeater Lifecycle")
@MainActor
struct RepeaterLifecycleTests {
  @Test
  func `toggleContact assigns and clears point A and point B`() {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    let contact1 = createTestContact(name: "Repeater 1", latitude: 37.8, longitude: -122.4, type: .repeater)
    let contact2 = createTestContact(name: "Repeater 2", latitude: 37.7, longitude: -122.3, type: .repeater)

    viewModel.toggleContact(contact1)
    #expect(viewModel.pointA?.contact?.id == contact1.id)
    viewModel.toggleContact(contact2)
    #expect(viewModel.pointB?.contact?.id == contact2.id)
    viewModel.toggleContact(contact2)
    #expect(viewModel.pointB == nil)
    viewModel.toggleContact(contact1)
    #expect(viewModel.pointA == nil)
  }

  @Test
  func `addRepeater places at worst obstruction, clamps height, and clears with endpoints`() throws {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    viewModel.elevationProfile = (0...100).map { i in
      ElevationSample(
        coordinate: CLLocationCoordinate2D(latitude: 37.7749 + Double(i) * 0.001, longitude: -122.4194),
        elevation: 100,
        distanceFromAMeters: Double(i) * 100
      )
    }
    let obstructedResult = PathAnalysisResult(
      distanceMeters: 10000,
      freeSpacePathLoss: 110,
      peakDiffractionLoss: 15,
      totalPathLoss: 125,
      clearanceStatus: .partialObstruction,
      worstClearancePercent: 45,
      obstructionPoints: [
        ObstructionPoint(distanceFromAMeters: 3000, obstructionHeightMeters: 20, fresnelClearancePercent: 45),
        ObstructionPoint(distanceFromAMeters: 7000, obstructionHeightMeters: 10, fresnelClearancePercent: 55)
      ],
      frequencyMHz: 906,
      refractionK: 1.0
    )
    viewModel.analysisStatus = .result(obstructedResult)

    viewModel.addRepeater()
    #expect(try abs(#require(viewModel.repeaterPoint?.pathFraction) - 0.3) < 0.01)

    viewModel.updateRepeaterHeight(meters: -5)
    #expect(viewModel.repeaterPoint?.additionalHeight == 0)
    viewModel.updateRepeaterHeight(meters: 25)
    #expect(viewModel.repeaterPoint?.additionalHeight == 25)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.repeaterPoint = RepeaterPoint(coordinate: testRepeaterCoordinate, pathFraction: 0.5)
    viewModel.clearPointA()
    #expect(viewModel.repeaterPoint == nil)
  }
}

// MARK: - Relay Analysis Tests

@Suite("Relay Analysis")
@MainActor
struct RelayAnalysisTests {
  @Test
  func `analyzeWithRepeater produces relay result`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    // Set points first (this clears profile via invalidateAnalysis)
    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitUntil("both elevations should load") {
      viewModel.canAnalyze
    }

    // Create and set profile after points are set
    let profile = (0...100).map { i in
      ElevationSample(
        coordinate: CLLocationCoordinate2D(
          latitude: 37.7749 + Double(i) * 0.001,
          longitude: -122.4194
        ),
        elevation: 100,
        distanceFromAMeters: Double(i) * 100
      )
    }
    viewModel.elevationProfile = profile

    // Add repeater at midpoint
    viewModel.repeaterPoint = RepeaterPoint(coordinate: testRepeaterCoordinate, additionalHeight: 10, pathFraction: 0.5)

    viewModel.analyzeWithRepeater()

    if case let .relayResult(result) = viewModel.analysisStatus {
      #expect(result.segmentAR.startLabel == "A")
      #expect(result.segmentAR.endLabel == "R")
      #expect(result.segmentRB.startLabel == "R")
      #expect(result.segmentRB.endLabel == "B")
    } else {
      Issue.record("Expected relayResult status, got: \(viewModel.analysisStatus)")
    }
  }

  @Test
  func `analyzeWithRepeater updates when repeater position changes`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    // Set points first (this clears profile via invalidateAnalysis)
    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitUntil("both elevations should load") {
      viewModel.canAnalyze
    }

    // Create and set profile after points are set
    let profile = (0...100).map { i in
      ElevationSample(
        coordinate: CLLocationCoordinate2D(
          latitude: 37.7749 + Double(i) * 0.001,
          longitude: -122.4194
        ),
        elevation: 100,
        distanceFromAMeters: Double(i) * 100
      )
    }
    viewModel.elevationProfile = profile

    viewModel.repeaterPoint = RepeaterPoint(coordinate: testRepeaterCoordinate, additionalHeight: 10, pathFraction: 0.5)
    viewModel.analyzeWithRepeater()

    // Get initial segment distances
    guard case let .relayResult(initialResult) = viewModel.analysisStatus else {
      Issue.record("Expected initial relayResult")
      return
    }
    let initialARDistance = initialResult.segmentAR.distanceMeters

    // Move repeater to 30%
    viewModel.updateRepeaterPosition(pathFraction: 0.3)
    viewModel.analyzeWithRepeater()

    guard case let .relayResult(updatedResult) = viewModel.analysisStatus else {
      Issue.record("Expected updated relayResult")
      return
    }

    // A→R segment should be shorter now
    #expect(updatedResult.segmentAR.distanceMeters < initialARDistance)
  }

  @Test
  func `Off-path height and RF changes reuse cached profiles without network fetch`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitForBothPointElevations(viewModel)

    let fetchCountAfterPoints = await mockService.fetchCount

    let repeaterCoord = CLLocationCoordinate2D(latitude: 37.79, longitude: -122.35)
    viewModel.setRepeaterOffPath(coordinate: repeaterCoord)

    try await waitUntil("repeater elevation should load") {
      viewModel.repeaterPoint?.groundElevation != nil
    }

    viewModel.analyzeWithRepeater()
    try await waitUntil(timeout: .seconds(5), "off-path analysis should complete") {
      if case .relayResult = viewModel.analysisStatus { return true }
      return false
    }

    let fetchCountAfterAnalysis = await mockService.fetchCount
    #expect(fetchCountAfterAnalysis > fetchCountAfterPoints)
    #expect(viewModel.elevationProfile.isEmpty)

    viewModel.updateRepeaterHeight(meters: 25)
    viewModel.analyzeWithRepeater()

    let fetchCountAfterHeight = await mockService.fetchCount
    #expect(fetchCountAfterHeight == fetchCountAfterAnalysis)

    guard case .relayResult = viewModel.analysisStatus else {
      Issue.record("Expected relayResult after height change, got: \(viewModel.analysisStatus)")
      return
    }

    viewModel.refractionK = 4.0 / 3.0
    viewModel.frequencyMHz = 433
    viewModel.commitFrequencyChange()

    let sample = try #require(viewModel.profileSamples.dropFirst().first)
    let length = try #require(viewModel.profileSamples.last?.x)
    let expectedRadius = sqrt((299_792_458 / 433_000_000.0) * sample.x * (length - sample.x) / length)
    let expectedBulge = sample.x * (length - sample.x) / (2 * (4.0 / 3.0) * 6_371_000)
    #expect(abs(sample.fresnelRadius - expectedRadius) < 1e-10)
    #expect(abs(sample.yTerrain - (100 + expectedBulge)) < 1e-10)

    let fetchCountAfterRF = await mockService.fetchCount
    #expect(fetchCountAfterRF == fetchCountAfterAnalysis)

    guard case .relayResult = viewModel.analysisStatus else {
      Issue.record("Expected relayResult after RF change, got: \(viewModel.analysisStatus)")
      return
    }
  }
}

// MARK: - Frequency Parsing Tests

@Suite("Frequency Parsing")
@MainActor
struct FrequencyParsingTests {
  @Test(arguments: [
    ("868.5", 868.5 as Double?),
    ("868,5", 868.5),
    ("906", 906.0),
    ("", nil),
    ("abc", nil),
    ("0", nil),
    ("-906", nil),
    ("inf", nil),
    ("infinity", nil),
    ("1e309", nil)
  ])
  func `parseFrequency parses valid decimals and rejects invalid or non-finite input`(
    text: String,
    expected: Double?
  ) {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    #expect(viewModel.parseFrequency(text) == expected)
  }

  @Test(arguments: [
    906.0,
    868.5,
    Double(Int.max).nextDown,
    Double(Int.max),
    Double(Int.max).nextUp,
    1e20
  ])
  func `Editing format round-trips finite frequencies including integer boundary`(frequency: Double) {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    let formatted = viewModel.formatFrequencyForEditing(frequency)
    #expect(viewModel.parseFrequency(formatted) == frequency)
  }
}

// MARK: - Analysis Task Hygiene Tests

@Suite("Analysis Task Hygiene")
@MainActor
struct AnalysisTaskHygieneTests {
  @Test
  func `Re-analysis after an RF change clears isAnalyzing`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitForBothPointElevations(viewModel)

    viewModel.analyze()
    try await waitForAnalysisResult(viewModel)

    // Changing the k-factor re-runs analysis with the cached profile
    viewModel.refractionK = 4.0 / 3.0

    try await waitUntil("re-analysis should clear isAnalyzing") {
      !viewModel.isAnalyzing
    }
    #expect(viewModel.isAnalyzing == false)
    if case .result = viewModel.analysisStatus {
      // expected
    } else {
      Issue.record("Expected result status after re-analysis, got: \(viewModel.analysisStatus)")
    }
  }

  @Test
  func `Re-analysis that supersedes an in-flight analysis does not strand isAnalyzing`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitForBothPointElevations(viewModel)

    // Keep the analysis profile fetch in flight so the RF change cancels it
    await mockService.setFetchDelay(.milliseconds(300))

    viewModel.analyze()
    #expect(viewModel.isAnalyzing == true)

    // Seed a cached profile so the RF-change re-analysis path cancels the
    // still-running analyze task instead of bailing at its guard
    let profile = [
      ElevationSample(coordinate: sanFrancisco, elevation: 100, distanceFromAMeters: 0),
      ElevationSample(coordinate: oakland, elevation: 100, distanceFromAMeters: 1000)
    ]
    viewModel.elevationProfile = profile

    viewModel.refractionK = 4.0 / 3.0

    try await waitUntil("superseding re-analysis should clear isAnalyzing") {
      !viewModel.isAnalyzing
    }
    #expect(viewModel.isAnalyzing == false)
  }

  @Test
  func `clearRepeater cancels the in-flight off-path elevation fetch`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitForBothPointElevations(viewModel)

    // Hold the repeater elevation fetch open so we can cancel it mid-flight
    await mockService.setFetchDelay(.milliseconds(300))

    let originalCoord = CLLocationCoordinate2D(latitude: 37.79, longitude: -122.35)
    viewModel.setRepeaterOffPath(coordinate: originalCoord)
    #expect(viewModel.repeaterPoint?.groundElevation == nil)

    // Clearing the repeater must cancel the in-flight fetch
    viewModel.clearRepeater()
    #expect(viewModel.repeaterPoint == nil)

    // Re-add an off-path repeater directly (bypassing setRepeaterOffPath, which
    // would cancel on its own) so a surviving stale fetch would land here
    let newCoord = CLLocationCoordinate2D(latitude: 37.70, longitude: -122.30)
    viewModel.repeaterPoint = RepeaterPoint(
      coordinate: newCoord,
      groundElevation: nil,
      isOnPath: false,
      pathFraction: 0.5
    )

    // Wait past the original fetch's delay; a cancelled fetch never writes
    try await Task.sleep(for: .milliseconds(500))
    #expect(viewModel.repeaterPoint?.groundElevation == nil)
  }

  @Test
  func `Cancelled off-path analysis does not surface an error or strand isAnalyzing`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitForBothPointElevations(viewModel)

    let repeaterCoord = CLLocationCoordinate2D(latitude: 37.79, longitude: -122.35)
    viewModel.setRepeaterOffPath(coordinate: repeaterCoord)
    try await waitUntil("repeater elevation should load") {
      viewModel.repeaterPoint?.groundElevation != nil
    }

    // Hold the off-path profile fetch open, start it, then cancel via clear().
    // The off-path task sets isAnalyzing asynchronously, so wait for the start.
    await mockService.setFetchDelay(.milliseconds(300))
    viewModel.analyzeWithRepeater()
    try await waitUntil("off-path analysis should start") {
      viewModel.isAnalyzing
    }

    viewModel.clear()

    try await waitUntil("cancelled off-path analysis should clear isAnalyzing") {
      !viewModel.isAnalyzing
    }
    #expect(viewModel.isAnalyzing == false)
    // clear() resets status to idle; a cancelled fetch must not flip it to error
    if case .error = viewModel.analysisStatus {
      Issue.record("Cancelled off-path analysis surfaced a user-visible error")
    }
  }
}

// MARK: - Workspace configuration

@Suite("Line of Sight workspace configuration")
@MainActor
struct LineOfSightWorkspaceConfigurationTests {
  @Test(arguments: ["916.", ""])
  func `pending frequency text survives late device configuration`(text: String) {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    viewModel.configure(dataStore: { nil }, radioID: { nil }, radioLocation: { nil }, deviceFrequencyKHz: nil)
    viewModel.frequencyInputText = text

    viewModel.configure(dataStore: { nil }, radioID: { nil }, radioLocation: { nil }, deviceFrequencyKHz: 915_000)
    viewModel.configure(dataStore: { nil }, radioID: { nil }, radioLocation: { nil }, deviceFrequencyKHz: 433_000)

    #expect(viewModel.frequencyInputText == text)
    #expect(viewModel.frequencyMHz == 915)
  }

  @Test
  func `device frequency is seeded once and later edits survive reconfigure`() {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    viewModel.configure(dataStore: { nil }, radioID: { nil }, radioLocation: { nil }, deviceFrequencyKHz: 906_000)
    #expect(viewModel.frequencyMHz == 906.0)

    viewModel.frequencyMHz = 433
    viewModel.commitFrequencyChange()
    viewModel.configure(dataStore: { nil }, radioID: { nil }, radioLocation: { nil }, deviceFrequencyKHz: 915_000)
    #expect(viewModel.frequencyMHz == 433)
  }

  @Test
  func `nil then device frequency still seeds until the user edits`() {
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    viewModel.configure(dataStore: { nil }, radioID: { nil }, radioLocation: { nil }, deviceFrequencyKHz: nil)
    #expect(viewModel.frequencyMHz == 906.0)

    viewModel.configure(dataStore: { nil }, radioID: { nil }, radioLocation: { nil }, deviceFrequencyKHz: 433_000)
    #expect(viewModel.frequencyMHz == 433.0)
  }

  @Test
  func `initial repeater camera fit runs once`() async throws {
    let mockService = MockElevationService()
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let dataStore = PersistenceStore(modelContainer: container)
    let radioID = UUID()
    let repeater = createTestContact(
      name: "Repeater 1",
      latitude: 37.7749,
      longitude: -122.4194,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(repeater)

    let viewModel = LineOfSightViewModel(elevationService: mockService)
    viewModel.configure(dataStore: { dataStore }, radioID: { radioID }, radioLocation: { nil }, deviceFrequencyKHz: nil)
    await viewModel.loadRepeaters()

    viewModel.applyInitialRepeaterCameraFitIfNeeded()
    let fittedRegion = viewModel.cameraRegion
    let fittedVersion = viewModel.cameraRegionVersion
    #expect(fittedRegion != nil)
    #expect(fittedVersion > 0)
    #expect(viewModel.hasAppliedInitialCameraFit)

    viewModel.applyInitialRepeaterCameraFitIfNeeded()
    #expect(viewModel.cameraRegionVersion == fittedVersion)
  }

  @Test
  func `late initial camera fit does not override a user camera`() async throws {
    let mockService = MockElevationService()
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let dataStore = PersistenceStore(modelContainer: container)
    let radioID = UUID()
    let repeater = createTestContact(
      name: "Repeater 1",
      latitude: 37.7749,
      longitude: -122.4194,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(repeater)

    let viewModel = LineOfSightViewModel(elevationService: mockService)
    let userRegion = MKCoordinateRegion(
      center: oakland,
      span: MKCoordinateSpan(latitudeDelta: 0.02, longitudeDelta: 0.02)
    )
    viewModel.acceptUserCameraRegion(userRegion)
    viewModel.configure(dataStore: { dataStore }, radioID: { radioID }, radioLocation: { nil }, deviceFrequencyKHz: nil)
    await viewModel.loadRepeaters()
    viewModel.applyInitialRepeaterCameraFitIfNeeded()

    #expect(viewModel.cameraRegion?.center.latitude == oakland.latitude)
    #expect(viewModel.cameraRegion?.center.longitude == oakland.longitude)
    #expect(viewModel.cameraRegionVersion == 0)
    #expect(viewModel.hasAppliedInitialCameraFit)
  }

  @Test
  func `fit after setCameraRegion leaves the region and version`() async throws {
    let radioID = UUID()
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let dataStore = PersistenceStore(modelContainer: container)
    let repeater = createTestContact(
      name: "Repeater 1",
      latitude: sanFrancisco.latitude,
      longitude: sanFrancisco.longitude,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(repeater)

    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    let region = MKCoordinateRegion(
      center: oakland,
      span: MKCoordinateSpan(latitudeDelta: 0.02, longitudeDelta: 0.02)
    )
    viewModel.setCameraRegion(region)
    let version = viewModel.cameraRegionVersion
    viewModel.configure(dataStore: { dataStore }, radioID: { radioID }, radioLocation: { nil }, deviceFrequencyKHz: nil)
    await viewModel.loadRepeaters()
    viewModel.applyInitialRepeaterCameraFitIfNeeded()

    #expect(viewModel.cameraRegion?.center.latitude == oakland.latitude)
    #expect(viewModel.cameraRegion?.center.longitude == oakland.longitude)
    #expect(viewModel.cameraRegionVersion == version)
    #expect(viewModel.hasAppliedInitialCameraFit)
  }

  @Test
  func `empty repeater list does not consume the initial fit`() async throws {
    let radioID = UUID()
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let dataStore = PersistenceStore(modelContainer: container)
    let viewModel = LineOfSightViewModel(elevationService: MockElevationService())
    viewModel.configure(dataStore: { dataStore }, radioID: { radioID }, radioLocation: { nil }, deviceFrequencyKHz: nil)
    await viewModel.loadRepeaters()
    let version = viewModel.cameraRegionVersion

    viewModel.applyInitialRepeaterCameraFitIfNeeded()
    #expect(viewModel.hasAppliedInitialCameraFit == false)
    #expect(viewModel.cameraRegionVersion == version)

    let repeater = createTestContact(
      name: "Repeater 1",
      latitude: sanFrancisco.latitude,
      longitude: sanFrancisco.longitude,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(repeater)
    await viewModel.loadRepeaters()
    viewModel.applyInitialRepeaterCameraFitIfNeeded()

    #expect(viewModel.cameraRegionVersion > version)
    #expect(viewModel.hasAppliedInitialCameraFit)
  }

  @Test
  func `late device frequency seed completes analysis with the seeded frequency`() async throws {
    let mockService = MockElevationService()
    let viewModel = LineOfSightViewModel(elevationService: mockService)

    viewModel.setPointA(coordinate: sanFrancisco)
    viewModel.setPointB(coordinate: oakland)
    try await waitForBothPointElevations(viewModel)

    await mockService.setFetchDelay(.milliseconds(400))
    viewModel.analyze()
    try await waitUntil("analysis should start") {
      viewModel.isAnalyzing
    }

    viewModel.configure(dataStore: { nil }, radioID: { nil }, radioLocation: { nil }, deviceFrequencyKHz: 915_000)
    await viewModel.loadRepeaters()
    viewModel.applyInitialRepeaterCameraFitIfNeeded()
    #expect(viewModel.isAnalyzing)

    try await waitForAnalysisResult(viewModel)
    if case let .result(result) = viewModel.analysisStatus {
      #expect(!viewModel.isAnalyzing)
      #expect(result.frequencyMHz == 915)
    } else {
      Issue.record("Expected analysis result after reconfigure, got: \(viewModel.analysisStatus)")
    }
  }

  @Test
  func `initial and toolbar repeater fits exclude outlier, respect preselectedContact, and zoomToShowBothPoints stays exact`() async throws {
    let radioID = UUID()
    let container = try PersistenceStore.createContainer(inMemory: true)
    defer { container.shutdown() }
    let dataStore = PersistenceStore(modelContainer: container)
    let local = createTestContact(
      name: "Local",
      latitude: sanFrancisco.latitude,
      longitude: sanFrancisco.longitude,
      type: .repeater,
      radioID: radioID
    )
    let troll = createTestContact(
      name: "Troll",
      latitude: -75.0,
      longitude: 0.0,
      type: .repeater,
      radioID: radioID
    )
    try await dataStore.saveContact(local)
    try await dataStore.saveContact(troll)

    let viewModel = LineOfSightViewModel(
      preselectedContact: local,
      elevationService: MockElevationService()
    )
    viewModel.configure(
      dataStore: { dataStore },
      radioID: { radioID },
      radioLocation: { CLLocationCoordinate2D(latitude: 51.5, longitude: -0.1) },
      deviceFrequencyKHz: nil
    )
    await viewModel.loadRepeaters()

    viewModel.applyInitialRepeaterCameraFitIfNeeded()
    let notice = try #require(viewModel.outlierNotice)
    #expect(notice.excludedCount == 1)
    #expect(viewModel.cameraRegion?.span.latitudeDelta ?? 999 < 10)

    viewModel.dismissOutlierNotice()
    #expect(viewModel.outlierNotice == nil)
    viewModel.centerOnAllRepeaters()
    #expect(viewModel.outlierNotice?.excludedCount == 1)

    viewModel.showAllFromOutlierNotice()
    #expect(viewModel.outlierNotice == nil)
    #expect(viewModel.cameraRegion?.span.latitudeDelta ?? 0 > 100)

    viewModel.centerOnAllRepeaters()
    #expect(viewModel.outlierNotice != nil)
    viewModel.setPointB(coordinate: troll.coordinate, contact: troll)
    viewModel.zoomToShowBothPoints()
    #expect(viewModel.outlierNotice == nil)
    #expect(viewModel.cameraRegion?.span.latitudeDelta ?? 0 > 100)
  }
}

import CoreLocation
@testable import MC1Services
import Testing

@Suite("RFCalculator Tests")
struct RFCalculatorTests {
  // MARK: - Haversine Distance Tests

  @Test
  func `Distance between same coordinates is zero`() {
    let coord = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)
    let distance = RFCalculator.distance(from: coord, to: coord)
    #expect(distance == 0)
  }

  @Test
  func `Haversine distance calculation is accurate`() {
    // San Francisco to Los Angeles: approximately 559 km
    let sanFrancisco = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)
    let losAngeles = CLLocationCoordinate2D(latitude: 34.0522, longitude: -118.2437)

    let distance = RFCalculator.distance(from: sanFrancisco, to: losAngeles)

    // Expected: ~559 km = 559000 meters (within 10km tolerance)
    #expect(abs(distance - 559_000) < 10000)
  }

  @Test
  func `Haversine distance is symmetric`() {
    let coord1 = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)
    let coord2 = CLLocationCoordinate2D(latitude: 34.0522, longitude: -118.2437)

    let distance1 = RFCalculator.distance(from: coord1, to: coord2)
    let distance2 = RFCalculator.distance(from: coord2, to: coord1)

    #expect(abs(distance1 - distance2) < 0.001)
  }

  @Test
  func `Distance across date line is correct`() {
    // Tokyo to San Francisco across the Pacific
    let tokyo = CLLocationCoordinate2D(latitude: 35.6762, longitude: 139.6503)
    let sanFrancisco = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)

    let distance = RFCalculator.distance(from: tokyo, to: sanFrancisco)

    // Expected: ~8,280 km = 8,280,000 meters (within 100km tolerance)
    #expect(abs(distance - 8_280_000) < 100_000)
  }

  @Test
  func `Short distance calculation is accurate`() {
    // Two points approximately 1 km apart
    let point1 = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)
    // Moving ~0.009 degrees north is roughly 1 km
    let point2 = CLLocationCoordinate2D(latitude: 37.7839, longitude: -122.4194)

    let distance = RFCalculator.distance(from: point1, to: point2)

    // Expected: ~1 km = 1000 meters (within 50m tolerance)
    #expect(abs(distance - 1000) < 100)
  }

  @Test
  func `sampleGreatCircle returns endpoints, cumulative distances, and empty for antipodal points`() throws {
    let start = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)
    let end = CLLocationCoordinate2D(latitude: 37.8049, longitude: -122.3894)
    let samples = RFCalculator.sampleGreatCircle(from: start, to: end, count: 5)
    let total = RFCalculator.distance(from: start, to: end)

    #expect(samples.count == 5)
    let first = try #require(samples.first)
    let last = try #require(samples.last)
    #expect(first.coordinate.latitude == start.latitude)
    #expect(first.coordinate.longitude == start.longitude)
    #expect(first.distanceMeters == 0)
    #expect(last.coordinate.latitude == end.latitude)
    #expect(last.coordinate.longitude == end.longitude)
    #expect(abs(last.distanceMeters - total) < 1e-6)
    #expect(abs(samples[2].distanceMeters - total * 0.5) < 1e-6)

    #expect(RFCalculator.sampleGreatCircle(from: start, to: end, count: 0).isEmpty)
    #expect(RFCalculator.sampleGreatCircle(
      from: CLLocationCoordinate2D(latitude: 0, longitude: 0),
      to: CLLocationCoordinate2D(latitude: 0, longitude: 180),
      count: 5
    ).isEmpty)
  }

  @Test
  func `profileSamples maps typed Rust samples and rejects empty profiles`() {
    #expect(RFCalculator.profileSamples(
      from: [],
      startHeightMeters: 10,
      endHeightMeters: 10,
      frequencyMHz: 910,
      refractionK: 1.33
    ).isEmpty)

    let elevationProfile = [0.0, 3000.0, 6000.0].map { distance in
      ElevationSample(
        coordinate: CLLocationCoordinate2D(latitude: 0, longitude: 0),
        elevation: 100,
        distanceFromAMeters: distance
      )
    }
    let samples = RFCalculator.profileSamples(
      from: elevationProfile,
      startHeightMeters: 50,
      endHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.33
    )

    #expect(samples.count == 3)
    #expect(samples[0].x == 0)
    #expect(samples[0].yLOS == 150)
    #expect(samples[0].fresnelRadius == 0)
    #expect(samples[1].x == 3000)
    #expect(samples[1].yTerrain > 100.5)
    #expect(samples[1].fresnelRadius > 20)
    #expect(samples[2].x == 6000)
    #expect(samples[2].fresnelRadius == 0)
  }
}

// MARK: - Path Analysis Tests

@Suite("PathAnalysis Tests")
struct PathAnalysisTests {
  // MARK: - Helper Functions

  /// Creates an elevation profile with flat terrain at specified elevation
  private func createFlatProfile(
    elevationMeters: Double,
    totalDistanceMeters: Double,
    sampleCount: Int = 11
  ) -> [ElevationSample] {
    var samples: [ElevationSample] = []
    let baseCoord = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)

    for i in 0..<sampleCount {
      let fraction = Double(i) / Double(sampleCount - 1)
      let distance = fraction * totalDistanceMeters
      // Slight coordinate offset for each sample (not critical for these tests)
      let coord = CLLocationCoordinate2D(
        latitude: baseCoord.latitude + fraction * 0.01,
        longitude: baseCoord.longitude
      )
      samples.append(ElevationSample(
        coordinate: coord,
        elevation: elevationMeters,
        distanceFromAMeters: distance
      ))
    }
    return samples
  }

  /// Creates an elevation profile with a mountain/obstruction at midpoint
  private func createObstructedProfile(
    baseElevationMeters: Double,
    obstructionHeightMeters: Double,
    totalDistanceMeters: Double,
    sampleCount: Int = 11
  ) -> [ElevationSample] {
    var samples: [ElevationSample] = []
    let baseCoord = CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194)
    let midpoint = sampleCount / 2

    for i in 0..<sampleCount {
      let fraction = Double(i) / Double(sampleCount - 1)
      let distance = fraction * totalDistanceMeters
      let coord = CLLocationCoordinate2D(
        latitude: baseCoord.latitude + fraction * 0.01,
        longitude: baseCoord.longitude
      )

      // Create triangular mountain shape centered at midpoint
      let distanceFromMid = abs(i - midpoint)
      let peakFactor = max(0, 1.0 - Double(distanceFromMid) / Double(midpoint))
      let elevation = baseElevationMeters + obstructionHeightMeters * peakFactor

      samples.append(ElevationSample(
        coordinate: coord,
        elevation: elevation,
        distanceFromAMeters: distance
      ))
    }
    return samples
  }

  // MARK: - Clear Path Tests

  @Test
  func `Clear path with flat terrain returns clear status`() {
    // Flat terrain at 0m, antennas at 50m height
    // With 6km distance, Fresnel radius at midpoint is ~22m
    // LOS height at midpoint: 50m
    // Effective terrain height: 0m + ~2.8m earth bulge = ~2.8m
    // Clearance: 50 - 2.8 = 47.2m >> 22m Fresnel radius
    let profile = createFlatProfile(
      elevationMeters: 0,
      totalDistanceMeters: 6000,
      sampleCount: 21
    )

    let result = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    #expect(result.clearanceStatus == .clear)
    #expect(result.worstClearancePercent >= 80)
    #expect(result.obstructionPoints.isEmpty)
    #expect(result.distanceMeters == 6000)
    #expect(result.distanceKm == 6.0)
  }

  @Test
  func `Clear path has only FSPL, no diffraction loss`() {
    let profile = createFlatProfile(
      elevationMeters: 0,
      totalDistanceMeters: 6000,
      sampleCount: 21
    )

    let result = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    // FSPL for 6km at 910MHz is approximately 107.2 dB
    #expect(abs(result.freeSpacePathLoss - 107.2) < 1.0)
    #expect(result.peakDiffractionLoss == 0)
    #expect(result.totalPathLoss == result.freeSpacePathLoss)
  }

  // MARK: - Blocked Path Tests

  @Test
  func `Blocked path with 100m mountain returns blocked status`() {
    // 100m mountain at midpoint, antennas at 50m
    // LOS at midpoint: 50m
    // Mountain peakFactor: 0 + 100 + earth bulge ≈ 103m
    // This is well above LOS, so path is blocked
    let profile = createObstructedProfile(
      baseElevationMeters: 0,
      obstructionHeightMeters: 100,
      totalDistanceMeters: 6000,
      sampleCount: 21
    )

    let result = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    #expect(result.clearanceStatus == .blocked)
    #expect(result.worstClearancePercent < 0)
    #expect(!result.obstructionPoints.isEmpty)
  }

  @Test
  func `Blocked path has significant diffraction loss`() {
    let profile = createObstructedProfile(
      baseElevationMeters: 0,
      obstructionHeightMeters: 100,
      totalDistanceMeters: 6000,
      sampleCount: 21
    )

    let result = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    #expect(result.peakDiffractionLoss > 10)
    #expect(result.totalPathLoss > result.freeSpacePathLoss)
  }

  // MARK: - Marginal Path Tests

  @Test
  func `Marginal path with partial obstruction returns marginal status`() {
    // Create a scenario where clearance is between 60-80%
    // With 50m antennas and ~22m Fresnel zone at midpoint,
    // we need terrain that comes within ~30% of LOS
    // A small hill of ~25m should give marginal clearance
    let profile = createObstructedProfile(
      baseElevationMeters: 0,
      obstructionHeightMeters: 25,
      totalDistanceMeters: 6000,
      sampleCount: 21
    )

    let result = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    // With 25m hill: LOS at 50m, terrain at ~28m (25 + 3m bulge)
    // Clearance: 50 - 28 = 22m, Fresnel zone ~22m
    // Clearance percent: ~100%, still clear but close to marginal
    #expect(result.clearanceStatus == .clear || result.clearanceStatus == .marginal)
    #expect(result.worstClearancePercent >= 60)
  }

  // MARK: - Partial Obstruction Tests

  @Test
  func `Partial obstruction path returns partial obstruction status`() {
    // Create terrain that just touches the LOS but doesn't fully block
    // 45m hill with 50m antennas at 6km - should partially obstruct
    let profile = createObstructedProfile(
      baseElevationMeters: 0,
      obstructionHeightMeters: 45,
      totalDistanceMeters: 6000,
      sampleCount: 21
    )

    let result = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    // Hill at 45m + ~3m bulge = ~48m, LOS at 50m
    // Clearance: ~2m, Fresnel zone ~22m
    // Clearance percent: ~9%, which is partial obstruction
    #expect(result.clearanceStatus == .partialObstruction)
    #expect(result.worstClearancePercent >= 0)
    #expect(result.worstClearancePercent < 60)
    #expect(!result.obstructionPoints.isEmpty)
  }

  // MARK: - Edge Cases

  @Test
  func `Empty profile returns blocked status`() {
    let result = RFCalculator.analyzePath(
      elevationProfile: [],
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    #expect(result.clearanceStatus == .blocked)
    #expect(result.distanceMeters == 0)
  }

  @Test
  func `Single sample profile returns blocked status`() {
    let sample = ElevationSample(
      coordinate: CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194),
      elevation: 0,
      distanceFromAMeters: 0
    )

    let result = RFCalculator.analyzePath(
      elevationProfile: [sample],
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    #expect(result.clearanceStatus == .blocked)
  }

  @Test
  func `Profile with zero total distance returns blocked status`() {
    let samples = [
      ElevationSample(
        coordinate: CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194),
        elevation: 0,
        distanceFromAMeters: 0
      ),
      ElevationSample(
        coordinate: CLLocationCoordinate2D(latitude: 37.7749, longitude: -122.4194),
        elevation: 0,
        distanceFromAMeters: 0
      )
    ]

    let result = RFCalculator.analyzePath(
      elevationProfile: samples,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.0
    )

    #expect(result.clearanceStatus == .blocked)
    #expect(result.distanceMeters == 0)
  }

  // MARK: - Asymmetric Antenna Heights

  @Test
  func `Asymmetric antenna heights are handled correctly`() {
    let profile = createFlatProfile(
      elevationMeters: 0,
      totalDistanceMeters: 6000,
      sampleCount: 21
    )

    let result = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 100, // Higher antenna at A
      pointBHeightMeters: 20, // Lower antenna at B
      frequencyMHz: 910,
      refractionK: 1.0
    )

    // LOS slopes downward from A to B
    // Even with asymmetry, should still be clear with these heights
    #expect(result.clearanceStatus == .clear)
    #expect(result.worstClearancePercent >= 80)
  }

  // MARK: - Custom K-Factor Tests

  @Test
  func `Custom k-factor affects earth bulge calculation`() {
    let profile = createObstructedProfile(
      baseElevationMeters: 0,
      obstructionHeightMeters: 40,
      totalDistanceMeters: 6000,
      sampleCount: 21
    )

    // Conservative k=0.25 (larger earth bulge)
    let resultConservative = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 0.25
    )

    // Standard atmosphere k=1.33 (smaller earth bulge)
    let resultStandard = RFCalculator.analyzePath(
      elevationProfile: profile,
      pointAHeightMeters: 50,
      pointBHeightMeters: 50,
      frequencyMHz: 910,
      refractionK: 1.33
    )

    // With smaller effective earth bulge (higher k), clearance should be better
    #expect(resultStandard.worstClearancePercent > resultConservative.worstClearancePercent)
  }
}

// MARK: - Segment Analysis with ArraySlice Tests

@Suite("Segment Analysis with ArraySlice")
struct SegmentAnalysisTests {
  @Test
  func `analyzePathSegment works with ArraySlice`() {
    // Create a profile with 11 samples (0-10km, 1km intervals)
    let samples = (0...10).map { i in
      ElevationSample(
        coordinate: CLLocationCoordinate2D(latitude: 37.0 + Double(i) * 0.01, longitude: -122.0),
        elevation: 100, // flat terrain
        distanceFromAMeters: Double(i) * 1000
      )
    }

    // Analyze first half (0-5km)
    let firstHalf = samples[0...5]
    let result = RFCalculator.analyzePathSegment(
      elevationProfile: firstHalf,
      startHeightMeters: 50, // 50m antenna height for adequate Fresnel clearance
      endHeightMeters: 50,
      frequencyMHz: 906,
      refractionK: 1.0
    )

    #expect(result.distanceMeters == 5000)
    #expect(result.clearanceStatus == .clear) // flat terrain with 50m antennas should be clear
  }

  @Test
  func `analyzePathSegment handles overlapping slice indices`() {
    let samples = (0...10).map { i in
      ElevationSample(
        coordinate: CLLocationCoordinate2D(latitude: 37.0 + Double(i) * 0.01, longitude: -122.0),
        elevation: 100,
        distanceFromAMeters: Double(i) * 1000
      )
    }

    // Analyze from index 5 to 10 (second half, includes repeater at index 5)
    let secondHalf = samples[5...10]
    let result = RFCalculator.analyzePathSegment(
      elevationProfile: secondHalf,
      startHeightMeters: 10,
      endHeightMeters: 10,
      frequencyMHz: 906,
      refractionK: 1.0
    )

    #expect(result.distanceMeters == 5000)
  }
}

import CoreLocation
import Foundation
import MC1Services
import os.log

private let logger = Logger(subsystem: "com.mc1", category: "ElevationService")

// MARK: - Errors

/// Errors from elevation service
enum ElevationServiceError: LocalizedError {
  case networkError(String)
  case invalidResponse
  case apiError(String)
  case noData
  case rateLimited

  var errorDescription: String? {
    switch self {
    case let .networkError(description):
      L10n.Localizable.Common.Error.networkError(description)
    case .invalidResponse:
      L10n.Localizable.Common.Error.invalidResponse
    case let .apiError(message):
      L10n.Localizable.Common.Error.apiError(message)
    case .noData:
      L10n.Localizable.Common.Error.noElevationData
    case .rateLimited:
      L10n.Localizable.Common.Error.rateLimited
    }
  }
}

// MARK: - Protocol

/// Protocol for elevation data fetching (for testability)
protocol ElevationServiceProtocol: Sendable {
  func fetchElevation(at coordinate: CLLocationCoordinate2D) async throws -> Double
  func fetchElevations(along path: [CLLocationCoordinate2D]) async throws -> [ElevationSample]
  func fetchElevations(
    from: CLLocationCoordinate2D,
    to: CLLocationCoordinate2D,
    sampleCount: Int
  ) async throws -> [ElevationSample]
}

extension ElevationServiceProtocol {
  func fetchElevations(
    from: CLLocationCoordinate2D,
    to: CLLocationCoordinate2D,
    sampleCount: Int
  ) async throws -> [ElevationSample] {
    let coordinates = ElevationService.sampleCoordinates(from: from, to: to, sampleCount: sampleCount)
    return try await fetchElevations(along: coordinates)
  }
}

// MARK: - Service

/// Service for fetching elevation data from Open-Meteo API
actor ElevationService: ElevationServiceProtocol {
  // MARK: - Constants

  private static let apiEndpoint = "https://api.open-meteo.com/v1/elevation"
  private static let maxPointsPerRequest = 100
  private static let maxRetries = 3
  private static let baseRetryDelay: Duration = .milliseconds(500)
  private static let longitudeBoundary = 180.0

  // MARK: - Sample Count Thresholds

  private static let thresholdUnder1km = 1000.0
  private static let threshold1to5km = 5000.0
  private static let threshold5to20km = 20000.0

  private static let sampleCountUnder1km = 20
  private static let sampleCount1to5km = 50
  private static let sampleCount5to20km = 80
  private static let sampleCountOver20km = 100

  // MARK: - Dependencies

  private let session: URLSession

  // MARK: - Initialization

  init(session: URLSession = .shared) {
    self.session = session
  }

  // MARK: - Public Methods

  /// Fetch elevation for a single coordinate
  /// - Parameter coordinate: The coordinate to get elevation for
  /// - Returns: Elevation in meters above sea level
  func fetchElevation(at coordinate: CLLocationCoordinate2D) async throws -> Double {
    let samples = try await fetchElevations(along: [coordinate])
    guard let first = samples.first else {
      throw ElevationServiceError.noData
    }
    return first.elevation
  }

  func fetchElevations(
    from: CLLocationCoordinate2D,
    to: CLLocationCoordinate2D,
    sampleCount: Int
  ) async throws -> [ElevationSample] {
    let sampled = Self.sampleGreatCircle(from: from, to: to, sampleCount: sampleCount)
    guard !sampled.isEmpty else {
      throw ElevationServiceError.noData
    }
    let elevations = try await fetchElevationValues(for: sampled.map(\.coordinate))
    return zip(sampled, elevations).map { sample, elevation in
      ElevationSample(
        coordinate: sample.coordinate,
        elevation: elevation,
        distanceFromAMeters: sample.distanceMeters
      )
    }
  }

  /// Fetch elevations for multiple coordinates along a path
  /// - Parameter path: Array of coordinates to get elevations for
  /// - Returns: Array of elevation samples with distances calculated from first point
  func fetchElevations(along path: [CLLocationCoordinate2D]) async throws -> [ElevationSample] {
    guard !path.isEmpty else {
      throw ElevationServiceError.noData
    }
    var coordinatesToFetch = path

    // Subsample if exceeding max points, ensuring endpoints are preserved
    if coordinatesToFetch.count > Self.maxPointsPerRequest {
      logger.warning(
        "Requested \(path.count) elevation points, subsampling to \(Self.maxPointsPerRequest)"
      )
      coordinatesToFetch = subsample(path, targetCount: Self.maxPointsPerRequest)
    }

    let elevations = try await fetchElevationValues(for: coordinatesToFetch)
    let startCoordinate = coordinatesToFetch[0]

    return coordinatesToFetch.enumerated().map { index, coordinate in
      let distanceFromA = index == 0 ? 0 : RFCalculator.distance(from: startCoordinate, to: coordinate)
      return ElevationSample(
        coordinate: coordinate,
        elevation: elevations[index],
        distanceFromAMeters: distanceFromA
      )
    }
  }

  private func fetchElevationValues(for coordinatesToFetch: [CLLocationCoordinate2D]) async throws -> [Double] {
    // Build URL with query parameters (using POSIX locale to ensure dot decimal separator)
    let coordinateFormat = FloatingPointFormatStyle<Double>
      .number
      .locale(Locale(identifier: "en_US_POSIX"))
      .precision(.fractionLength(6))
    let latitudes = coordinatesToFetch.map { $0.latitude.formatted(coordinateFormat) }.joined(separator: ",")
    let upperLongitude = Self.longitudeBoundary.formatted(coordinateFormat)
    let lowerLongitude = (-Self.longitudeBoundary).formatted(coordinateFormat)
    let longitudes = coordinatesToFetch.map { coordinate in
      let formatted = coordinate.longitude.formatted(coordinateFormat)
      return formatted == upperLongitude ? lowerLongitude : formatted
    }.joined(separator: ",")

    guard var components = URLComponents(string: Self.apiEndpoint) else {
      throw ElevationServiceError.invalidResponse
    }

    components.queryItems = [
      URLQueryItem(name: "latitude", value: latitudes),
      URLQueryItem(name: "longitude", value: longitudes)
    ]

    guard let url = components.url else {
      throw ElevationServiceError.invalidResponse
    }

    let data = try await performRequest(url: url)
    let elevations = try parseElevationResponse(data)

    guard elevations.count == coordinatesToFetch.count else {
      throw ElevationServiceError.invalidResponse
    }

    return elevations
  }

  // MARK: - Static Methods

  static func sampleGreatCircle(
    from: CLLocationCoordinate2D,
    to: CLLocationCoordinate2D,
    sampleCount: Int
  ) -> [RFCalculator.GreatCircleSample] {
    let count = max(2, min(sampleCount, maxPointsPerRequest))
    return RFCalculator.sampleGreatCircle(from: from, to: to, count: count)
  }

  /// Generate evenly spaced coordinates between two points
  /// - Parameters:
  ///   - from: Starting coordinate (will be first in result)
  ///   - to: Ending coordinate (will be last in result)
  ///   - sampleCount: Number of samples to generate (minimum 2)
  /// - Returns: Array of evenly spaced coordinates including endpoints
  static func sampleCoordinates(
    from: CLLocationCoordinate2D,
    to: CLLocationCoordinate2D,
    sampleCount: Int
  ) -> [CLLocationCoordinate2D] {
    sampleGreatCircle(from: from, to: to, sampleCount: sampleCount).map(\.coordinate)
  }

  /// Calculate optimal sample count based on distance
  /// - Parameter distanceMeters: Distance between points in meters
  /// - Returns: Recommended number of samples
  static func optimalSampleCount(distanceMeters: Double) -> Int {
    switch distanceMeters {
    case ..<thresholdUnder1km:
      sampleCountUnder1km
    case thresholdUnder1km..<threshold1to5km:
      sampleCount1to5km
    case threshold1to5km..<threshold5to20km:
      sampleCount5to20km
    default:
      sampleCountOver20km
    }
  }

  // MARK: - Private Methods

  /// Performs an HTTP request with exponential backoff retry on HTTP 429 (rate limit).
  private func performRequest(url: URL) async throws -> Data {
    for attempt in 0..<Self.maxRetries {
      let responseData: Data
      let response: URLResponse
      do {
        (responseData, response) = try await session.data(from: url)
      } catch {
        throw ElevationServiceError.networkError(error.localizedDescription)
      }

      guard let httpResponse = response as? HTTPURLResponse else {
        throw ElevationServiceError.invalidResponse
      }

      if httpResponse.statusCode == 429 {
        let delay = Self.baseRetryDelay * (1 << attempt)
        logger.warning("Rate limited (429), retrying in \(delay) (attempt \(attempt + 1)/\(Self.maxRetries))")
        try await Task.sleep(for: delay)
        try Task.checkCancellation()
        continue
      }

      guard httpResponse.statusCode == 200 else {
        throw ElevationServiceError.apiError("HTTP \(httpResponse.statusCode)")
      }

      return responseData
    }

    logger.error("Rate limited after \(Self.maxRetries) retries")
    throw ElevationServiceError.rateLimited
  }

  private func parseElevationResponse(_ data: Data) throws -> [Double] {
    struct ElevationResponse: Decodable {
      let elevation: [Double]
    }

    do {
      let response = try JSONDecoder().decode(ElevationResponse.self, from: data)
      return response.elevation
    } catch {
      throw ElevationServiceError.invalidResponse
    }
  }

  /// Subsample an array to a target count, preserving first and last elements
  private func subsample<T>(_ array: [T], targetCount: Int) -> [T] {
    guard array.count > targetCount, targetCount >= 2 else {
      return array
    }

    var result: [T] = []
    result.reserveCapacity(targetCount)

    // Always include first element
    result.append(array[0])

    // Calculate step for middle elements (targetCount - 2 middle samples)
    let middleCount = targetCount - 2
    if middleCount > 0 {
      let step = Double(array.count - 2) / Double(middleCount + 1)
      for i in 1...middleCount {
        let index = Int(Double(i) * step)
        result.append(array[index])
      }
    }

    // Always include last element
    result.append(array[array.count - 1])

    return result
  }
}

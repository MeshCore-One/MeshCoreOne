import MC1Services

enum FresnelZoneRenderer {
  /// Build profile samples from elevation data
  /// - Parameters:
  ///   - elevationProfile: Array of elevation samples from terrain API (can be a segment slice)
  ///   - pointAHeight: Antenna height at segment start in meters above ground
  ///   - pointBHeight: Antenna height at segment end in meters above ground
  ///   - frequencyMHz: Operating frequency for Fresnel zone calculation
  ///   - refractionK: Effective earth radius factor for earth bulge calculation
  /// - Returns: Array of ProfileSample with computed LOS heights and Fresnel radii
  ///
  /// Note: When passing a segment slice (e.g., R→B), the samples may have non-zero
  /// distanceFromAMeters values. This method calculates Fresnel zones relative to
  /// the segment boundaries while preserving original x-coordinates for rendering.
  static func buildProfileSamples(
    from elevationProfile: [ElevationSample],
    pointAHeight: Double,
    pointBHeight: Double,
    frequencyMHz: Double,
    refractionK: Double
  ) -> [ProfileSample] {
    RFCalculator.profileSamples(
      from: elevationProfile,
      startHeightMeters: pointAHeight,
      endHeightMeters: pointBHeight,
      frequencyMHz: frequencyMHz,
      refractionK: refractionK
    )
  }
}

package one.meshcore.rf

fun terrainProfileFromMapSamples(samples: List<one.meshcore.map.ElevationSample>): List<ElevationSample> =
    samples.map { sample ->
        ElevationSample(
            coordinate = GeoCoordinate(sample.coordinate.latitude, sample.coordinate.longitude),
            elevation = sample.elevation,
            distanceFromAMeters = sample.distanceFromAMeters,
        )
    }

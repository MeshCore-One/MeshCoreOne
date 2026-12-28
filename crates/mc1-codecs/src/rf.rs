use std::f64::consts::PI;

pub const SPEED_OF_LIGHT: f64 = 299_792_458.0;
pub const EARTH_RADIUS_KM: f64 = 6371.0;
pub const DEFAULT_REFRACTION_K: f64 = 4.0 / 3.0;
pub const CLEAR_CLEARANCE_THRESHOLD: f64 = 80.0;
pub const MARGINAL_CLEARANCE_THRESHOLD: f64 = 60.0;

const DIFFRACTION_CLEAR_THRESHOLD_V: f64 = -0.78;
const MINIMUM_PROFILE_SAMPLE_COUNT: usize = 3;
const LATITUDE_LIMIT: f64 = 90.0;
const LONGITUDE_LIMIT: f64 = 180.0;
const HZ_PER_MHZ: f64 = 1_000_000.0;
const METERS_PER_KM: f64 = 1000.0;
const DEGREES_PER_HALF_TURN: f64 = 180.0;
const DECIBEL_FACTOR: f64 = 20.0;
const FSPL_DISTANCE_FREQUENCY_CONSTANT: f64 = -27.55;
const PERCENT_SCALE: f64 = 100.0;
const KNIFE_EDGE_LOSS_OFFSET: f64 = 6.9;
const KNIFE_EDGE_V_SHIFT: f64 = 0.1;
const ANGULAR_DEGENERACY_TOLERANCE: f64 = 64.0 * f64::EPSILON;
const REGION_GAP_MULTIPLIER: f64 = 2.5;

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RfGeoCoordinate {
    pub latitude: f64,
    pub longitude: f64,
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RfGreatCircleSample {
    pub latitude: f64,
    pub longitude: f64,
    pub distance_meters: f64,
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RfElevationPoint {
    pub distance_from_a_meters: f64,
    pub elevation_meters: f64,
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RfObstructionPoint {
    pub distance_from_a_meters: f64,
    pub obstruction_height_meters: f64,
    pub fresnel_clearance_percent: f64,
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RfProfileSample {
    pub x: f64,
    pub y_terrain: f64,
    pub y_los: f64,
    pub fresnel_radius: f64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum RfClearanceStatus {
    Clear,
    Marginal,
    PartialObstruction,
    Blocked,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct RfPathAnalysis {
    pub distance_meters: f64,
    pub free_space_path_loss: f64,
    pub peak_diffraction_loss: f64,
    pub total_path_loss: f64,
    pub clearance_status: RfClearanceStatus,
    pub worst_clearance_percent: f64,
    pub obstruction_points: Vec<RfObstructionPoint>,
    pub peak_obstruction_per_region: Vec<RfObstructionPoint>,
    pub frequency_mhz: f64,
    pub refraction_k: f64,
}

struct UnitVector {
    x: f64,
    y: f64,
    z: f64,
}

impl UnitVector {
    fn from_degrees(latitude: f64, longitude: f64) -> Self {
        let lat_rad = latitude * PI / DEGREES_PER_HALF_TURN;
        let lon_rad = longitude * PI / DEGREES_PER_HALF_TURN;
        Self {
            x: lat_rad.cos() * lon_rad.cos(),
            y: lat_rad.cos() * lon_rad.sin(),
            z: lat_rad.sin(),
        }
    }
}

pub fn wavelength(frequency_mhz: f64) -> f64 {
    if !frequency_mhz.is_finite() || frequency_mhz <= 0.0 {
        return 0.0;
    }
    let frequency_hz = frequency_mhz * HZ_PER_MHZ;
    if !frequency_hz.is_finite() || frequency_hz <= 0.0 {
        return 0.0;
    }
    let result = SPEED_OF_LIGHT / frequency_hz;
    if result.is_finite() && result > 0.0 {
        result
    } else {
        0.0
    }
}

pub fn fresnel_radius(frequency_mhz: f64, d1_meters: f64, d2_meters: f64) -> f64 {
    let lambda = wavelength(frequency_mhz);
    if !(lambda > 0.0 && d1_meters > 0.0 && d2_meters > 0.0) {
        return 0.0;
    }
    let total_distance = d1_meters + d2_meters;
    ((lambda * d1_meters * d2_meters) / total_distance).sqrt()
}

pub fn earth_bulge(d1_meters: f64, d2_meters: f64, refraction_k: f64) -> f64 {
    if !(d1_meters > 0.0 && d2_meters > 0.0 && refraction_k > 0.0) {
        return 0.0;
    }
    let earth_radius_meters = EARTH_RADIUS_KM * METERS_PER_KM;
    let effective_earth_radius = refraction_k * earth_radius_meters;
    (d1_meters * d2_meters) / (2.0 * effective_earth_radius)
}

pub fn path_loss(distance_meters: f64, frequency_mhz: f64) -> f64 {
    if !(distance_meters > 0.0 && wavelength(frequency_mhz) > 0.0) {
        return 0.0;
    }
    let distance_component = DECIBEL_FACTOR * distance_meters.log10();
    let frequency_component = DECIBEL_FACTOR * frequency_mhz.log10();
    distance_component + frequency_component + FSPL_DISTANCE_FREQUENCY_CONSTANT
}

pub fn diffraction_loss(
    obstruction_height_meters: f64,
    d1_meters: f64,
    d2_meters: f64,
    frequency_mhz: f64,
) -> f64 {
    let lambda = wavelength(frequency_mhz);
    if !(lambda > 0.0 && d1_meters > 0.0 && d2_meters > 0.0) {
        return 0.0;
    }
    let total_distance = d1_meters + d2_meters;
    let v_param = obstruction_height_meters
        * (2.0 * total_distance / (lambda * d1_meters * d2_meters)).sqrt();
    diffraction_loss_from_v(v_param)
}

fn diffraction_loss_from_v(v_param: f64) -> f64 {
    if v_param > DIFFRACTION_CLEAR_THRESHOLD_V {
        let shifted = v_param - KNIFE_EDGE_V_SHIFT;
        KNIFE_EDGE_LOSS_OFFSET
            + DECIBEL_FACTOR * ((shifted * shifted + 1.0).sqrt() + shifted).log10()
    } else {
        0.0
    }
}

fn is_usable_coordinate(latitude: f64, longitude: f64) -> bool {
    latitude.is_finite()
        && longitude.is_finite()
        && (-LATITUDE_LIMIT..=LATITUDE_LIMIT).contains(&latitude)
        && (-LONGITUDE_LIMIT..=LONGITUDE_LIMIT).contains(&longitude)
}

pub fn distance_meters(lat1: f64, lon1: f64, lat2: f64, lon2: f64) -> f64 {
    if !is_usable_coordinate(lat1, lon1) || !is_usable_coordinate(lat2, lon2) {
        return f64::NAN;
    }
    let earth_radius_meters = EARTH_RADIUS_KM * METERS_PER_KM;
    let lat1_rad = lat1 * PI / DEGREES_PER_HALF_TURN;
    let lat2_rad = lat2 * PI / DEGREES_PER_HALF_TURN;
    let delta_lat = (lat2 - lat1) * PI / DEGREES_PER_HALF_TURN;
    let delta_lon = (lon2 - lon1) * PI / DEGREES_PER_HALF_TURN;

    let sin_half_dlat = (delta_lat / 2.0).sin();
    let sin_half_dlon = (delta_lon / 2.0).sin();
    // Explicit a * b + c order avoids hardware FMA divergence between targets.
    let haversine_a = (sin_half_dlat * sin_half_dlat)
        + ((lat1_rad.cos() * lat2_rad.cos()) * sin_half_dlon) * sin_half_dlon;
    let bounded_haversine = haversine_a.clamp(0.0, 1.0);
    let angular_distance = 2.0
        * bounded_haversine
            .sqrt()
            .atan2((1.0 - bounded_haversine).sqrt());
    earth_radius_meters * angular_distance
}

pub fn interpolate_coordinate(
    lat1: f64,
    lon1: f64,
    lat2: f64,
    lon2: f64,
    fraction: f64,
) -> Option<RfGeoCoordinate> {
    if !is_usable_coordinate(lat1, lon1)
        || !is_usable_coordinate(lat2, lon2)
        || !fraction.is_finite()
        || !(0.0..=1.0).contains(&fraction)
    {
        return None;
    }
    let start = UnitVector::from_degrees(lat1, lon1);
    let end = UnitVector::from_degrees(lat2, lon2);
    let dot = (start.x * end.x + start.y * end.y + start.z * end.z).clamp(-1.0, 1.0);
    let cross_x = start.y * end.z - start.z * end.y;
    let cross_y = start.z * end.x - start.x * end.z;
    let cross_z = start.x * end.y - start.y * end.x;
    let cross_length = cross_x.hypot(cross_y).hypot(cross_z);

    if cross_length <= ANGULAR_DEGENERACY_TOLERANCE && dot < 0.0 {
        return None;
    }
    if fraction == 0.0 {
        return Some(RfGeoCoordinate {
            latitude: lat1,
            longitude: lon1,
        });
    }
    if fraction == 1.0 {
        return Some(RfGeoCoordinate {
            latitude: lat2,
            longitude: lon2,
        });
    }
    if cross_length <= ANGULAR_DEGENERACY_TOLERANCE {
        return Some(RfGeoCoordinate {
            latitude: lat1,
            longitude: lon1,
        });
    }

    let angle = cross_length.atan2(dot);
    let start_weight = ((1.0 - fraction) * angle).sin() / cross_length;
    let end_weight = (fraction * angle).sin() / cross_length;
    let x = start_weight * start.x + end_weight * end.x;
    let y = start_weight * start.y + end_weight * end.y;
    let z = start_weight * start.z + end_weight * end.z;
    Some(RfGeoCoordinate {
        latitude: z.atan2(x.hypot(y)) * DEGREES_PER_HALF_TURN / PI,
        longitude: y.atan2(x) * DEGREES_PER_HALF_TURN / PI,
    })
}

pub fn sample_great_circle(
    lat1: f64,
    lon1: f64,
    lat2: f64,
    lon2: f64,
    count: u32,
) -> Vec<RfGreatCircleSample> {
    if count == 0 || !is_usable_coordinate(lat1, lon1) || !is_usable_coordinate(lat2, lon2) {
        return Vec::new();
    }

    let start = UnitVector::from_degrees(lat1, lon1);
    let end = UnitVector::from_degrees(lat2, lon2);
    let dot = (start.x * end.x + start.y * end.y + start.z * end.z).clamp(-1.0, 1.0);
    let cross_x = start.y * end.z - start.z * end.y;
    let cross_y = start.z * end.x - start.x * end.z;
    let cross_z = start.x * end.y - start.y * end.x;
    let cross_length = cross_x.hypot(cross_y).hypot(cross_z);

    if cross_length <= ANGULAR_DEGENERACY_TOLERANCE && dot < 0.0 {
        return Vec::new();
    }

    if count == 1 {
        return vec![RfGreatCircleSample {
            latitude: lat1,
            longitude: lon1,
            distance_meters: 0.0,
        }];
    }

    let total_distance = distance_meters(lat1, lon1, lat2, lon2);
    let angle = cross_length.atan2(dot);
    let degenerate = cross_length <= ANGULAR_DEGENERACY_TOLERANCE;
    let count_usize = count as usize;
    let last_index = count_usize - 1;
    let denom = last_index as f64;

    let mut samples = Vec::with_capacity(count_usize);
    for i in 0..count_usize {
        if i == 0 {
            samples.push(RfGreatCircleSample {
                latitude: lat1,
                longitude: lon1,
                distance_meters: 0.0,
            });
        } else if i == last_index {
            samples.push(RfGreatCircleSample {
                latitude: lat2,
                longitude: lon2,
                distance_meters: total_distance,
            });
        } else if degenerate {
            let fraction = (i as f64) / denom;
            samples.push(RfGreatCircleSample {
                latitude: lat1,
                longitude: lon1,
                distance_meters: fraction * total_distance,
            });
        } else {
            let fraction = (i as f64) / denom;
            let start_weight = ((1.0 - fraction) * angle).sin() / cross_length;
            let end_weight = (fraction * angle).sin() / cross_length;
            let x = start_weight * start.x + end_weight * end.x;
            let y = start_weight * start.y + end_weight * end.y;
            let z = start_weight * start.z + end_weight * end.z;
            samples.push(RfGreatCircleSample {
                latitude: z.atan2(x.hypot(y)) * DEGREES_PER_HALF_TURN / PI,
                longitude: y.atan2(x) * DEGREES_PER_HALF_TURN / PI,
                distance_meters: fraction * total_distance,
            });
        }
    }
    samples
}

fn empty_result(frequency_mhz: f64, refraction_k: f64) -> RfPathAnalysis {
    RfPathAnalysis {
        distance_meters: 0.0,
        free_space_path_loss: 0.0,
        peak_diffraction_loss: 0.0,
        total_path_loss: 0.0,
        clearance_status: RfClearanceStatus::Blocked,
        worst_clearance_percent: 0.0,
        obstruction_points: Vec::new(),
        peak_obstruction_per_region: Vec::new(),
        frequency_mhz,
        refraction_k,
    }
}

pub fn peak_obstruction_per_region(points: &[RfObstructionPoint]) -> Vec<RfObstructionPoint> {
    if points.len() < 2 {
        return points.to_vec();
    }
    let mut min_gap = f64::INFINITY;
    for pair in points.windows(2) {
        let gap = pair[1].distance_from_a_meters - pair[0].distance_from_a_meters;
        if gap > 0.0 && gap < min_gap {
            min_gap = gap;
        }
    }
    if !min_gap.is_finite() {
        return vec![points[0]];
    }
    let gap_threshold = min_gap * REGION_GAP_MULTIPLIER;
    let mut regions = Vec::new();
    let mut region_worst = points[0];
    for pair in points.windows(2) {
        let point = pair[1];
        let gap = point.distance_from_a_meters - pair[0].distance_from_a_meters;
        if gap > gap_threshold {
            regions.push(region_worst);
            region_worst = point;
        } else if point.fresnel_clearance_percent < region_worst.fresnel_clearance_percent {
            region_worst = point;
        }
    }
    regions.push(region_worst);
    regions
}

fn clearance_status(worst_clearance_percent: f64) -> RfClearanceStatus {
    if worst_clearance_percent >= CLEAR_CLEARANCE_THRESHOLD {
        RfClearanceStatus::Clear
    } else if worst_clearance_percent >= MARGINAL_CLEARANCE_THRESHOLD {
        RfClearanceStatus::Marginal
    } else if worst_clearance_percent >= 0.0 {
        RfClearanceStatus::PartialObstruction
    } else {
        RfClearanceStatus::Blocked
    }
}

fn los_height(at_distance: f64, total_distance: f64, height_a: f64, height_b: f64) -> f64 {
    if total_distance > 0.0 {
        let fraction = at_distance / total_distance;
        height_a + fraction * (height_b - height_a)
    } else {
        height_a
    }
}

pub fn analyze_profile(
    samples: &[RfElevationPoint],
    start_height_m: f64,
    end_height_m: f64,
    frequency_mhz: f64,
    refraction_k: f64,
    use_first_sample_as_origin: bool,
) -> RfPathAnalysis {
    if samples.len() < MINIMUM_PROFILE_SAMPLE_COUNT || wavelength(frequency_mhz) <= 0.0 {
        return empty_result(frequency_mhz, refraction_k);
    }

    let first = samples[0];
    let last = samples[samples.len() - 1];

    let distance_origin_m = if use_first_sample_as_origin {
        first.distance_from_a_meters
    } else {
        0.0
    };
    let length_meters = last.distance_from_a_meters - distance_origin_m;
    if length_meters <= 0.0 || length_meters.is_nan() {
        return empty_result(frequency_mhz, refraction_k);
    }

    let antenna_start_height = first.elevation_meters + start_height_m;
    let antenna_end_height = last.elevation_meters + end_height_m;
    let fspl = path_loss(length_meters, frequency_mhz);

    let mut worst_clearance_percent = f64::INFINITY;
    let mut peak_diffraction_loss = 0.0;
    let mut obstruction_points = Vec::new();

    for &sample in &samples[1..samples.len() - 1] {
        let distance_from_start = sample.distance_from_a_meters - distance_origin_m;
        let distance_to_end = length_meters - distance_from_start;

        let fraction = distance_from_start / length_meters;
        let los = antenna_start_height + fraction * (antenna_end_height - antenna_start_height);

        let bulge = earth_bulge(distance_from_start, distance_to_end, refraction_k);
        let effective_terrain_height = sample.elevation_meters + bulge;

        let fresnel_zone_radius =
            fresnel_radius(frequency_mhz, distance_from_start, distance_to_end);
        if !(fresnel_zone_radius.is_finite() && fresnel_zone_radius > 0.0) {
            return empty_result(frequency_mhz, refraction_k);
        }

        let clearance = los - effective_terrain_height;
        let clearance_percent = (clearance / fresnel_zone_radius) * PERCENT_SCALE;
        if !clearance_percent.is_finite() {
            return empty_result(frequency_mhz, refraction_k);
        }

        if clearance_percent < worst_clearance_percent {
            worst_clearance_percent = clearance_percent;
        }

        let obstruction_height = effective_terrain_height - los;
        if obstruction_height > -fresnel_zone_radius {
            let diff_loss = diffraction_loss(
                obstruction_height,
                distance_from_start,
                distance_to_end,
                frequency_mhz,
            );
            if diff_loss > peak_diffraction_loss {
                peak_diffraction_loss = diff_loss;
            }
        }

        if clearance_percent < MARGINAL_CLEARANCE_THRESHOLD {
            obstruction_points.push(RfObstructionPoint {
                distance_from_a_meters: sample.distance_from_a_meters,
                obstruction_height_meters: obstruction_height,
                fresnel_clearance_percent: clearance_percent,
            });
        }
    }

    if !worst_clearance_percent.is_finite() {
        return empty_result(frequency_mhz, refraction_k);
    }

    let peak_obstructions = peak_obstruction_per_region(&obstruction_points);
    RfPathAnalysis {
        distance_meters: length_meters,
        free_space_path_loss: fspl,
        peak_diffraction_loss,
        total_path_loss: fspl + peak_diffraction_loss,
        clearance_status: clearance_status(worst_clearance_percent),
        worst_clearance_percent,
        obstruction_points,
        peak_obstruction_per_region: peak_obstructions,
        frequency_mhz,
        refraction_k,
    }
}

pub fn build_profile_samples(
    samples: &[RfElevationPoint],
    start_height_m: f64,
    end_height_m: f64,
    frequency_mhz: f64,
    refraction_k: f64,
) -> Vec<RfProfileSample> {
    let (Some(first), Some(last)) = (samples.first(), samples.last()) else {
        return Vec::new();
    };

    let segment_offset = first.distance_from_a_meters;
    let segment_length = last.distance_from_a_meters - segment_offset;
    let height_a = first.elevation_meters + start_height_m;
    let height_b = last.elevation_meters + end_height_m;

    let mut out = Vec::with_capacity(samples.len());
    for &sample in samples {
        let distance_from_segment_start = sample.distance_from_a_meters - segment_offset;
        let distance_to_segment_end = segment_length - distance_from_segment_start;

        let y_los = los_height(
            distance_from_segment_start,
            segment_length,
            height_a,
            height_b,
        );
        let radius = fresnel_radius(
            frequency_mhz,
            distance_from_segment_start,
            distance_to_segment_end,
        );
        let bulge = earth_bulge(
            distance_from_segment_start,
            distance_to_segment_end,
            refraction_k,
        );

        out.push(RfProfileSample {
            x: sample.distance_from_a_meters,
            y_terrain: sample.elevation_meters + bulge,
            y_los,
            fresnel_radius: radius,
        });
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn to_elevation_points(samples: &[(f64, f64)]) -> Vec<RfElevationPoint> {
        samples
            .iter()
            .map(
                |&(distance_from_a_meters, elevation_meters)| RfElevationPoint {
                    distance_from_a_meters,
                    elevation_meters,
                },
            )
            .collect()
    }

    fn worst_obstruction_point(points: &[RfObstructionPoint]) -> Option<RfObstructionPoint> {
        points.iter().copied().min_by(|a, b| {
            a.fresnel_clearance_percent
                .total_cmp(&b.fresnel_clearance_percent)
        })
    }

    fn flat_profile(elevation: f64, total_distance: f64, count: usize) -> Vec<(f64, f64)> {
        (0..count)
            .map(|i| {
                let fraction = (i as f64) / ((count - 1) as f64);
                (fraction * total_distance, elevation)
            })
            .collect()
    }

    fn mountain_profile(
        base: f64,
        peak: f64,
        total_distance: f64,
        count: usize,
    ) -> Vec<(f64, f64)> {
        let midpoint = count / 2;
        (0..count)
            .map(|i| {
                let fraction = (i as f64) / ((count - 1) as f64);
                let distance_from_mid = i.abs_diff(midpoint);
                let peak_factor = (1.0 - (distance_from_mid as f64) / (midpoint as f64)).max(0.0);
                (fraction * total_distance, base + peak * peak_factor)
            })
            .collect()
    }

    fn rolling_profile(total_distance: f64, count: usize) -> Vec<(f64, f64)> {
        (0..count)
            .map(|i| {
                let fraction = (i as f64) / ((count - 1) as f64);
                let elevation =
                    120.0 + 35.0 * (fraction * 9.0).sin() + 18.0 * (fraction * 23.0).cos();
                (fraction * total_distance, elevation)
            })
            .collect()
    }

    fn ridge_profile(
        distance: f64,
        ridge_index: Option<usize>,
        ridge_height: f64,
    ) -> Vec<(f64, f64)> {
        (0..=10)
            .map(|index| {
                let d = (index as f64) * distance / 10.0;
                let elev = if Some(index) == ridge_index {
                    ridge_height
                } else {
                    0.0
                };
                (d, elev)
            })
            .collect()
    }

    fn analyze_path(
        samples: &[(f64, f64)],
        start_height: f64,
        end_height: f64,
        frequency_mhz: f64,
        refraction_k: f64,
    ) -> RfPathAnalysis {
        analyze_profile(
            &to_elevation_points(samples),
            start_height,
            end_height,
            frequency_mhz,
            refraction_k,
            false,
        )
    }

    fn analyze_segment(
        samples: &[(f64, f64)],
        start_height: f64,
        end_height: f64,
        frequency_mhz: f64,
        refraction_k: f64,
    ) -> RfPathAnalysis {
        analyze_profile(
            &to_elevation_points(samples),
            start_height,
            end_height,
            frequency_mhz,
            refraction_k,
            true,
        )
    }

    #[test]
    fn constants_match_swift_and_kotlin() {
        assert_eq!(SPEED_OF_LIGHT, 299_792_458.0);
        assert_eq!(EARTH_RADIUS_KM, 6371.0);
        assert_eq!(DEFAULT_REFRACTION_K, 4.0 / 3.0);
        assert_eq!(CLEAR_CLEARANCE_THRESHOLD, 80.0);
        assert_eq!(MARGINAL_CLEARANCE_THRESHOLD, 60.0);
    }

    #[test]
    fn wavelength_reference_and_invalid_inputs() {
        assert!((wavelength(910.0) - 0.3294).abs() < 0.001);
        assert!((wavelength(2400.0) - 0.125).abs() < 0.001);
        assert_eq!(wavelength(0.0), 0.0);
        assert_eq!(wavelength(-100.0), 0.0);
        assert_eq!(wavelength(f64::NAN), 0.0);
        assert_eq!(wavelength(f64::INFINITY), 0.0);
    }

    #[test]
    fn fresnel_radius_reference_symmetry_and_invalid_inputs() {
        let mid = fresnel_radius(910.0, 3000.0, 3000.0);
        assert!((mid - 22.23).abs() < 0.5);

        let quarter = fresnel_radius(910.0, 1500.0, 4500.0);
        assert!(quarter < mid);
        assert!((quarter - 19.27).abs() < 0.5);

        assert!(
            (fresnel_radius(910.0, 2000.0, 4000.0) - fresnel_radius(910.0, 4000.0, 2000.0)).abs()
                < 0.001
        );

        assert_eq!(fresnel_radius(0.0, 100.0, 100.0), 0.0);
        assert_eq!(fresnel_radius(910.0, 0.0, 100.0), 0.0);
        assert_eq!(fresnel_radius(910.0, 100.0, 0.0), 0.0);
        assert_eq!(fresnel_radius(-100.0, 100.0, 100.0), 0.0);
        assert_eq!(fresnel_radius(910.0, f64::NAN, 100.0), 0.0);
    }

    #[test]
    fn earth_bulge_reference_symmetry_and_invalid_inputs() {
        let conservative = earth_bulge(3000.0, 3000.0, 0.25);
        assert!((conservative - 2.82).abs() < 0.05);

        let standard = earth_bulge(3000.0, 3000.0, 1.33);
        assert!(standard < conservative);
        assert!((standard - 0.53).abs() < 0.05);

        assert!(
            (earth_bulge(2000.0, 4000.0, 1.0) - earth_bulge(4000.0, 2000.0, 1.0)).abs() < 0.001
        );

        assert_eq!(earth_bulge(0.0, 100.0, 1.0), 0.0);
        assert_eq!(earth_bulge(100.0, 0.0, 1.0), 0.0);
        assert_eq!(earth_bulge(100.0, 100.0, 0.0), 0.0);
        assert_eq!(earth_bulge(100.0, 100.0, -1.0), 0.0);
        assert_eq!(earth_bulge(100.0, 100.0, f64::NAN), 0.0);
    }

    #[test]
    fn path_loss_reference_scaling_and_invalid_inputs() {
        assert!((path_loss(6000.0, 910.0) - 107.2).abs() < 0.5);

        let loss_1km = path_loss(1000.0, 910.0);
        let loss_2km = path_loss(2000.0, 910.0);
        let loss_4km = path_loss(4000.0, 910.0);
        assert!(loss_2km > loss_1km);
        assert!(loss_4km > loss_2km);
        assert!(((loss_2km - loss_1km) - 6.02).abs() < 0.1);
        assert!(((loss_4km - loss_2km) - 6.02).abs() < 0.1);

        let loss_400 = path_loss(1000.0, 400.0);
        let loss_900 = path_loss(1000.0, 900.0);
        let loss_2400 = path_loss(1000.0, 2400.0);
        assert!(loss_900 > loss_400);
        assert!(loss_2400 > loss_900);

        assert_eq!(path_loss(0.0, 910.0), 0.0);
        assert_eq!(path_loss(1000.0, 0.0), 0.0);
        assert_eq!(path_loss(-100.0, 910.0), 0.0);
        assert_eq!(path_loss(1000.0, -910.0), 0.0);
    }

    #[test]
    fn diffraction_loss_reference_monotonicity_and_invalid_inputs() {
        assert_eq!(diffraction_loss(-50.0, 3000.0, 3000.0, 910.0), 0.0);
        assert!((diffraction_loss(0.0, 3000.0, 3000.0, 910.0) - 6.0).abs() < 1.0);
        assert!((diffraction_loss(15.7, 3000.0, 3000.0, 910.0) - 13.9).abs() < 0.5);

        let small = diffraction_loss(5.0, 3000.0, 3000.0, 910.0);
        let medium = diffraction_loss(15.0, 3000.0, 3000.0, 910.0);
        let large = diffraction_loss(30.0, 3000.0, 3000.0, 910.0);
        assert!(medium > small);
        assert!(large > medium);

        let strong = diffraction_loss(37.7, 3000.0, 3000.0, 910.0);
        assert!((strong - 20.5).abs() < 0.7);
        assert!(strong < 25.0);

        assert_eq!(diffraction_loss(10.0, 0.0, 100.0, 910.0), 0.0);
        assert_eq!(diffraction_loss(10.0, 100.0, 0.0, 910.0), 0.0);
        assert_eq!(diffraction_loss(10.0, 100.0, 100.0, 0.0), 0.0);
    }

    #[test]
    fn geometry_distance_and_interpolation() {
        assert_eq!(distance_meters(37.7749, -122.4194, 37.7749, -122.4194), 0.0);

        let sf_la = distance_meters(37.7749, -122.4194, 34.0522, -118.2437);
        let la_sf = distance_meters(34.0522, -118.2437, 37.7749, -122.4194);
        assert!((sf_la - 559_000.0).abs() < 10_000.0);
        assert!((sf_la - la_sf).abs() < 0.001);

        let tokyo_sf = distance_meters(35.6762, 139.6503, 37.7749, -122.4194);
        assert!((tokyo_sf - 8_280_000.0).abs() < 100_000.0);

        let short = distance_meters(37.7749, -122.4194, 37.7839, -122.4194);
        assert!((short - 1000.0).abs() < 100.0);

        assert!(distance_meters(91.0, 0.0, 0.0, 0.0).is_nan());
        assert!(distance_meters(0.0, 181.0, 0.0, 0.0).is_nan());
        assert!(distance_meters(f64::NAN, 0.0, 0.0, 0.0).is_nan());

        let dateline_mid =
            interpolate_coordinate(0.0, -170.0, 0.0, 170.0, 0.5).expect("dateline midpoint");
        assert!((dateline_mid.longitude.abs() - 180.0).abs() < 0.001);
        assert!(dateline_mid.latitude.abs() < 0.001);

        assert_eq!(interpolate_coordinate(0.0, 0.0, 0.0, 180.0, 0.5), None);
        assert_eq!(interpolate_coordinate(91.0, 0.0, 0.0, 0.0, 0.5), None);
        assert_eq!(interpolate_coordinate(0.0, 0.0, 10.0, 10.0, -0.1), None);
        assert_eq!(interpolate_coordinate(0.0, 0.0, 10.0, 10.0, 1.1), None);
        assert_eq!(interpolate_coordinate(0.0, 0.0, 10.0, 10.0, f64::NAN), None);

        assert_eq!(
            interpolate_coordinate(12.0, 34.0, 56.0, 78.0, 0.0),
            Some(RfGeoCoordinate {
                latitude: 12.0,
                longitude: 34.0,
            })
        );
        assert_eq!(
            interpolate_coordinate(12.0, 34.0, 56.0, 78.0, 1.0),
            Some(RfGeoCoordinate {
                latitude: 56.0,
                longitude: 78.0,
            })
        );
    }

    #[test]
    fn path_analysis_status_and_edge_cases() {
        let flat = flat_profile(0.0, 6000.0, 21);
        let clear = analyze_path(&flat, 50.0, 50.0, 910.0, 1.0);
        assert_eq!(clear.clearance_status, RfClearanceStatus::Clear);
        assert!(clear.worst_clearance_percent >= 80.0);
        assert!(clear.obstruction_points.is_empty());
        assert!(clear.peak_obstruction_per_region.is_empty());
        assert_eq!(clear.distance_meters, 6000.0);
        assert!((clear.free_space_path_loss - 107.2).abs() < 1.0);
        assert_eq!(clear.peak_diffraction_loss, 0.0);
        assert_eq!(clear.total_path_loss, clear.free_space_path_loss);

        let mountain = mountain_profile(0.0, 100.0, 6000.0, 21);
        let blocked = analyze_path(&mountain, 50.0, 50.0, 910.0, 1.0);
        assert_eq!(blocked.clearance_status, RfClearanceStatus::Blocked);
        assert!(blocked.worst_clearance_percent < 0.0);
        assert!(!blocked.obstruction_points.is_empty());
        assert_eq!(blocked.peak_obstruction_per_region.len(), 1);
        assert!(blocked.peak_diffraction_loss > 10.0);
        assert!(blocked.total_path_loss > blocked.free_space_path_loss);

        let hill25 = mountain_profile(0.0, 25.0, 6000.0, 21);
        let marginal_or_clear = analyze_path(&hill25, 50.0, 50.0, 910.0, 1.0);
        assert!(
            marginal_or_clear.clearance_status == RfClearanceStatus::Clear
                || marginal_or_clear.clearance_status == RfClearanceStatus::Marginal
        );
        assert!(marginal_or_clear.worst_clearance_percent >= 60.0);

        let hill45 = mountain_profile(0.0, 45.0, 6000.0, 21);
        let partial = analyze_path(&hill45, 50.0, 50.0, 910.0, 1.0);
        assert_eq!(
            partial.clearance_status,
            RfClearanceStatus::PartialObstruction
        );
        assert!(partial.worst_clearance_percent >= 0.0);
        assert!(partial.worst_clearance_percent < 60.0);
        assert!(!partial.obstruction_points.is_empty());

        let asym = analyze_path(&flat, 100.0, 20.0, 910.0, 1.0);
        assert_eq!(asym.clearance_status, RfClearanceStatus::Clear);
        assert!(asym.worst_clearance_percent >= 80.0);

        let hill40 = mountain_profile(0.0, 40.0, 6000.0, 21);
        let k_low = analyze_path(&hill40, 50.0, 50.0, 910.0, 0.25);
        let k_std = analyze_path(&hill40, 50.0, 50.0, 910.0, 1.33);
        assert!(k_std.worst_clearance_percent > k_low.worst_clearance_percent);

        let single = analyze_path(&[(0.0, 0.0)], 50.0, 50.0, 915.0, 1.33);
        assert_eq!(single.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(single.distance_meters, 0.0);
        assert_eq!(single.frequency_mhz, 915.0);
        assert_eq!(single.refraction_k, 1.33);

        let two = analyze_path(&[(0.0, 0.0), (1000.0, 0.0)], 50.0, 50.0, 906.0, 1.33);
        assert_eq!(two.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(two.distance_meters, 0.0);
        assert_eq!(two.frequency_mhz, 906.0);
        assert_eq!(two.refraction_k, 1.33);

        let nan_freq = analyze_path(&flat, 50.0, 50.0, f64::NAN, 1.0);
        assert_eq!(nan_freq.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(nan_freq.distance_meters, 0.0);

        let zero_dist = analyze_path(&[(0.0, 0.0), (0.0, 0.0)], 50.0, 50.0, 910.0, 1.0);
        assert_eq!(zero_dist.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(zero_dist.distance_meters, 0.0);
    }

    #[test]
    fn segment_analysis_handles_offset_slices() {
        let samples: Vec<(f64, f64)> = (0..=10).map(|i| ((i as f64) * 1000.0, 100.0)).collect();
        let first_half = analyze_segment(&samples[0..=5], 50.0, 50.0, 906.0, 1.0);
        assert_eq!(first_half.distance_meters, 5000.0);
        assert_eq!(first_half.clearance_status, RfClearanceStatus::Clear);

        let second_half = analyze_segment(&samples[5..=10], 10.0, 10.0, 906.0, 1.0);
        assert_eq!(second_half.distance_meters, 5000.0);
    }

    #[test]
    fn characterization_flat_6km_path_at_910mhz() {
        let result = analyze_path(&flat_profile(0.0, 6000.0, 21), 50.0, 50.0, 910.0, 1.0);

        assert_eq!(result.distance_meters, 6000.0);
        assert_eq!(result.free_space_path_loss, 107.19385285409474);
        assert_eq!(result.peak_diffraction_loss, 0.0);
        assert_eq!(result.total_path_loss, 107.19385285409474);
        assert_eq!(result.clearance_status, RfClearanceStatus::Clear);
        assert_eq!(result.worst_clearance_percent, 221.7460578709339);
        assert!(result.obstruction_points.is_empty());
        assert!(result.peak_obstruction_per_region.is_empty());
    }

    #[test]
    fn characterization_100m_mountain_at_6km() {
        let result = analyze_path(
            &mountain_profile(0.0, 100.0, 6000.0, 21),
            50.0,
            50.0,
            910.0,
            1.0,
        );
        let obstructions = &result.obstruction_points;

        assert_eq!(result.distance_meters, 6000.0);
        assert_eq!(result.free_space_path_loss, 107.19385285409474);
        assert_eq!(result.peak_diffraction_loss, 23.034080243532884);
        assert_eq!(result.total_path_loss, 130.2279330976276);
        assert_eq!(result.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(result.worst_clearance_percent, -228.10082469417358);
        assert_eq!(obstructions.len(), 13);
        assert_eq!(result.peak_obstruction_per_region.len(), 1);

        let worst = worst_obstruction_point(obstructions).expect("worst obstruction");
        assert_eq!(worst.distance_from_a_meters, 3000.0);
        assert_eq!(worst.obstruction_height_meters, 50.70632553759222);
        assert_eq!(worst.fresnel_clearance_percent, -228.10082469417358);
        assert_eq!(result.peak_obstruction_per_region[0], worst);

        let first = obstructions[0];
        assert_eq!(first.distance_from_a_meters, 1200.0);
        assert_eq!(first.obstruction_height_meters, -9.547951655940984);
        assert_eq!(first.fresnel_clearance_percent, 53.68895359134259);
    }

    #[test]
    fn characterization_45m_hill_asymmetric_at_868mhz_k1_33() {
        let result = analyze_path(
            &mountain_profile(0.0, 45.0, 6000.0, 21),
            30.0,
            10.0,
            868.0,
            1.33,
        );
        let obstructions = &result.obstruction_points;

        assert_eq!(result.distance_meters, 6000.0);
        assert_eq!(result.free_space_path_loss, 106.7834195112027);
        assert_eq!(result.peak_diffraction_loss, 17.211410686784944);
        assert_eq!(result.total_path_loss, 123.99483019798764);
        assert_eq!(result.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(result.worst_clearance_percent, -112.16902092433065);
        assert_eq!(obstructions.len(), 15);
        assert_eq!(result.peak_obstruction_per_region.len(), 1);

        let first = obstructions[0];
        assert_eq!(first.distance_from_a_meters, 1200.0);
        assert_eq!(first.obstruction_height_meters, -7.660114027023294);
        assert_eq!(first.fresnel_clearance_percent, 42.067734964659884);
    }

    #[test]
    fn characterization_rolling_10km_terrain_multi_region() {
        let result = analyze_path(&rolling_profile(10000.0, 41), 12.0, 7.0, 906.0, 1.33);
        let obstructions = &result.obstruction_points;

        assert_eq!(result.distance_meters, 10000.0);
        assert_eq!(result.free_space_path_loss, 111.59256395353627);
        assert_eq!(result.peak_diffraction_loss, 20.388551277139328);
        assert_eq!(result.total_path_loss, 131.98111523067558);
        assert_eq!(result.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(result.worst_clearance_percent, -166.65278266083646);
        assert_eq!(obstructions.len(), 18);
        assert_eq!(result.peak_obstruction_per_region.len(), 3);

        let worst = worst_obstruction_point(obstructions).expect("worst obstruction");
        assert_eq!(worst.distance_from_a_meters, 8500.0);
        assert_eq!(worst.obstruction_height_meters, 34.23055294849772);
        assert_eq!(worst.fresnel_clearance_percent, -166.65278266083646);
        assert_eq!(result.peak_obstruction_per_region.last(), Some(&worst));
    }

    #[test]
    fn characterization_a_to_r_segment_rolling_terrain() {
        let rolling = rolling_profile(10000.0, 41);
        let result = analyze_segment(&rolling[0..=20], 12.0, 25.0, 906.0, 1.33);
        let obstructions = &result.obstruction_points;

        assert_eq!(result.distance_meters, 5000.0);
        assert_eq!(result.free_space_path_loss, 105.57196404025665);
        assert_eq!(result.peak_diffraction_loss, 18.929132368423446);
        assert_eq!(result.total_path_loss, 124.5010964086801);
        assert_eq!(result.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(result.worst_clearance_percent, -139.44495806579053);
        assert_eq!(obstructions.len(), 12);
        assert_eq!(result.peak_obstruction_per_region.len(), 1);

        let first = obstructions[0];
        assert_eq!(first.distance_from_a_meters, 500.0);
        assert_eq!(first.obstruction_height_meters, -4.239257565925641);
        assert_eq!(first.fresnel_clearance_percent, 34.7405983689846);
    }

    #[test]
    fn characterization_r_to_b_segment_keeps_absolute_obstruction_distances() {
        let rolling = rolling_profile(10000.0, 41);
        let result = analyze_segment(&rolling[20..=40], 25.0, 7.0, 906.0, 1.33);
        let obstructions = &result.obstruction_points;

        assert_eq!(result.distance_meters, 5000.0);
        assert_eq!(result.free_space_path_loss, 105.57196404025665);
        assert_eq!(result.peak_diffraction_loss, 22.69158176325522);
        assert_eq!(result.total_path_loss, 128.26354580351187);
        assert_eq!(result.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(result.worst_clearance_percent, -219.11961746223767);
        assert_eq!(obstructions.len(), 10);
        assert_eq!(result.peak_obstruction_per_region.len(), 1);

        let worst = worst_obstruction_point(obstructions).expect("worst obstruction");
        assert_eq!(worst.distance_from_a_meters, 8250.0);
        assert_eq!(worst.obstruction_height_meters, 42.51118551351081);
        assert_eq!(worst.fresnel_clearance_percent, -219.11961746223767);

        let first = obstructions[0];
        assert_eq!(first.distance_from_a_meters, 7250.0);
        assert_eq!(first.obstruction_height_meters, -6.515142400094021);
        assert_eq!(first.fresnel_clearance_percent, 32.19623258059396);
    }

    #[test]
    fn characterization_full_profile_slice_matches_analyze_path() {
        let rolling = rolling_profile(10000.0, 41);
        let via_segment = analyze_segment(&rolling, 12.0, 7.0, 906.0, 1.33);
        let via_path = analyze_path(&rolling, 12.0, 7.0, 906.0, 1.33);
        assert_eq!(via_segment, via_path);
    }

    #[test]
    fn characterization_degenerate_inputs_return_zeroed_blocked_result() {
        let empty = analyze_path(&[], 50.0, 50.0, 910.0, 1.0);
        assert_eq!(empty.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(empty.distance_meters, 0.0);
        assert_eq!(empty.frequency_mhz, 910.0);
        assert_eq!(empty.refraction_k, 1.0);

        let zero_length = analyze_segment(&flat_profile(0.0, 0.0, 3), 50.0, 50.0, 910.0, 1.0);
        assert_eq!(zero_length.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(zero_length.distance_meters, 0.0);
    }

    #[test]
    fn scientific_flat_ten_kilometer_reference() {
        let result = analyze_path(&ridge_profile(10_000.0, None, 0.0), 50.0, 50.0, 906.0, 1.0);
        assert!(result.distance_meters > 0.0);
        assert_eq!(result.clearance_status, RfClearanceStatus::Clear);
        assert!((result.worst_clearance_percent - 167.02001632263816).abs() < 1e-9);
        assert!((result.free_space_path_loss - 111.59034717541964).abs() < 0.0023);
        assert_eq!(result.peak_diffraction_loss, 0.0);
    }

    #[test]
    fn scientific_single_ridge_reference() {
        let result = analyze_path(
            &ridge_profile(10_000.0, Some(5), 100.0),
            7.0,
            7.0,
            906.0,
            1.0,
        );
        assert!(result.distance_meters > 0.0);
        assert_eq!(result.clearance_status, RfClearanceStatus::Blocked);
        assert!((result.worst_clearance_percent + 330.16700191225306).abs() < 1e-9);
        assert!((result.peak_diffraction_loss - 26.219716530826638).abs() < 1e-10);
    }

    #[test]
    fn scientific_unequal_endpoint_heights_reference() {
        let result = analyze_path(&ridge_profile(10_000.0, None, 0.0), 5.0, 50.0, 906.0, 1.0);
        assert!((result.worst_clearance_percent - 50.95688560947363).abs() < 1e-9);
        assert!((result.peak_diffraction_loss - 0.3968418683880186).abs() < 1e-10);
    }

    #[test]
    fn scientific_short_and_long_flat_path_references() {
        let short = analyze_path(&ridge_profile(1000.0, None, 0.0), 7.0, 7.0, 906.0, 1.0);
        assert_eq!(short.clearance_status, RfClearanceStatus::Marginal);
        assert!((short.worst_clearance_percent - 76.74724578644971).abs() < 1e-9);

        let long = analyze_path(&ridge_profile(100_000.0, None, 0.0), 10.0, 10.0, 906.0, 1.0);
        assert_eq!(long.clearance_status, RfClearanceStatus::Blocked);
        assert!((long.worst_clearance_percent + 204.72317459077038).abs() < 1e-9);
    }

    #[test]
    fn scientific_threshold_sides() {
        let samples = ridge_profile(10_000.0, None, 0.0);
        let cases = [
            (
                19.219103128499036,
                RfClearanceStatus::PartialObstruction,
                RfClearanceStatus::Marginal,
            ),
            (
                24.971465710598515,
                RfClearanceStatus::Marginal,
                RfClearanceStatus::Clear,
            ),
        ];
        for (height, below, above) in cases {
            assert_eq!(
                analyze_path(&samples, height - 1e-6, height - 1e-6, 906.0, 1.0).clearance_status,
                below
            );
            assert_eq!(
                analyze_path(&samples, height + 1e-6, height + 1e-6, 906.0, 1.0).clearance_status,
                above
            );
        }
    }

    #[test]
    fn scientific_reversal_height_and_datum_invariants() {
        for distance in [10.0, 1000.0, 10_000.0, 100_000.0] {
            let samples = ridge_profile(distance, Some(3), 100.0);
            let result = analyze_path(&samples, 5.0, 50.0, 906.0, 1.0);
            let reversed: Vec<(f64, f64)> = samples
                .iter()
                .rev()
                .map(|&(d, e)| (distance - d, e))
                .collect();
            let reverse_result = analyze_path(&reversed, 50.0, 5.0, 906.0, 1.0);
            assert!(
                (result.worst_clearance_percent - reverse_result.worst_clearance_percent).abs()
                    < 1e-7
            );
            assert!((result.total_path_loss - reverse_result.total_path_loss).abs() < 1e-9);

            let raised = analyze_path(&samples, 15.0, 60.0, 906.0, 1.0);
            assert!(raised.worst_clearance_percent >= result.worst_clearance_percent);
            assert!(raised.peak_diffraction_loss <= result.peak_diffraction_loss);

            let shifted: Vec<(f64, f64)> = samples.iter().map(|&(d, e)| (d, e - 430.0)).collect();
            let shifted_result = analyze_path(&shifted, 5.0, 50.0, 906.0, 1.0);
            assert!(
                (shifted_result.worst_clearance_percent - result.worst_clearance_percent).abs()
                    < 1e-7
            );
        }
    }

    #[test]
    fn scientific_interior_ridge_within_one_meter_is_evaluated() {
        let result = analyze_path(
            &[(0.0, 0.0), (0.5, 100.0), (5.0, 0.0), (10.0, 0.0)],
            7.0,
            7.0,
            906.0,
            1.0,
        );
        assert!(result.distance_meters > 0.0);
        assert_eq!(result.clearance_status, RfClearanceStatus::Blocked);
        assert_eq!(
            worst_obstruction_point(&result.obstruction_points).map(|p| p.distance_from_a_meters),
            Some(0.5)
        );
    }

    #[test]
    fn scientific_endpoints_alone_do_not_assert_clearance() {
        let result = analyze_path(&[(0.0, 0.0), (100_000.0, 0.0)], 10.0, 10.0, 906.0, 1.0);
        assert_eq!(result.distance_meters, 0.0);
        assert_ne!(result.clearance_status, RfClearanceStatus::Clear);
    }

    #[test]
    fn scientific_invalid_frequencies_are_rejected() {
        let profile = ridge_profile(1000.0, None, 0.0);
        for frequency in [f64::INFINITY, f64::MAX, f64::from_bits(1)] {
            assert_eq!(wavelength(frequency), 0.0);
            assert_eq!(fresnel_radius(frequency, 500.0, 500.0), 0.0);
            assert_eq!(path_loss(1000.0, frequency), 0.0);
            assert_eq!(
                analyze_path(&profile, 7.0, 7.0, frequency, 1.0).distance_meters,
                0.0
            );
        }
    }

    #[test]
    fn scientific_antipodal_distance_remains_finite() {
        let dist = distance_meters(
            -13.89791609602186,
            -174.63650050114734,
            13.89791609602186,
            5.363499498852661,
        );
        assert!((dist - 20_015_086.79602057).abs() < 0.2);
        assert_eq!(
            interpolate_coordinate(
                -13.89791609602186,
                -174.63650050114734,
                13.89791609602186,
                5.363499498852661,
                0.5,
            ),
            None
        );
    }

    #[test]
    fn scientific_spherical_interpolation_is_reversible_and_equidistant() {
        let total = distance_meters(70.0, 179.9, 71.0, -170.0);
        for fraction in [0.1, 0.5, 0.9] {
            let forward =
                interpolate_coordinate(70.0, 179.9, 71.0, -170.0, fraction).expect("forward");
            let reverse =
                interpolate_coordinate(71.0, -170.0, 70.0, 179.9, 1.0 - fraction).expect("reverse");
            assert!(
                distance_meters(
                    forward.latitude,
                    forward.longitude,
                    reverse.latitude,
                    reverse.longitude
                ) < 1e-6
            );
            assert!(
                (distance_meters(70.0, 179.9, forward.latitude, forward.longitude)
                    - fraction * total)
                    .abs()
                    < 1e-6
            );
        }
    }

    #[test]
    fn scientific_near_antipodal_interpolation_remains_defined() {
        let midpoint = interpolate_coordinate(0.0, 0.0, 0.0, 179.999999, 0.5).expect("midpoint");
        assert!(midpoint.latitude.abs() < 1e-9);
        assert!((midpoint.longitude - 89.9999995).abs() < 1e-6);
    }

    #[test]
    fn build_profile_samples_handles_empty_and_segment_offset() {
        assert_eq!(build_profile_samples(&[], 10.0, 10.0, 906.0, 1.33), vec![]);

        let segment = to_elevation_points(&[(5000.0, 100.0), (7500.0, 120.0), (10_000.0, 140.0)]);
        let parsed = build_profile_samples(&segment, 10.0, 20.0, 906.0, 1.33);
        assert_eq!(parsed.len(), 3);

        assert_eq!(parsed[0].x, 5000.0);
        assert_eq!(parsed[0].y_terrain, 100.0);
        assert_eq!(parsed[0].y_los, 110.0);
        assert_eq!(parsed[0].fresnel_radius, 0.0);

        assert_eq!(parsed[1].x, 7500.0);
        assert_eq!(
            parsed[1].y_terrain,
            120.0 + earth_bulge(2500.0, 2500.0, 1.33)
        );
        assert_eq!(parsed[1].y_los, 135.0);
        assert_eq!(
            parsed[1].fresnel_radius,
            fresnel_radius(906.0, 2500.0, 2500.0)
        );

        assert_eq!(parsed[2].x, 10_000.0);
        assert_eq!(parsed[2].y_terrain, 140.0);
        assert_eq!(parsed[2].y_los, 160.0);
        assert_eq!(parsed[2].fresnel_radius, 0.0);
    }

    #[test]
    fn sample_great_circle_edge_counts_endpoints_and_cumulative_distances() {
        let (lat1, lon1) = (37.7749, -122.4194);
        let (lat2, lon2) = (37.8049, -122.3894);
        let total = distance_meters(lat1, lon1, lat2, lon2);

        assert!(sample_great_circle(lat1, lon1, lat2, lon2, 0).is_empty());

        let one = sample_great_circle(lat1, lon1, lat2, lon2, 1);
        assert_eq!(
            one,
            vec![RfGreatCircleSample {
                latitude: lat1,
                longitude: lon1,
                distance_meters: 0.0,
            }]
        );

        let two = sample_great_circle(lat1, lon1, lat2, lon2, 2);
        assert_eq!(two.len(), 2);
        assert_eq!(two[0].latitude, lat1);
        assert_eq!(two[0].longitude, lon1);
        assert_eq!(two[0].distance_meters, 0.0);
        assert_eq!(two[1].latitude, lat2);
        assert_eq!(two[1].longitude, lon2);
        assert_eq!(two[1].distance_meters, total);

        let hundred = sample_great_circle(lat1, lon1, lat2, lon2, 100);
        assert_eq!(hundred.len(), 100);
        assert_eq!(hundred[0], two[0]);
        assert_eq!(hundred[99], two[1]);
        let step = total / 99.0;
        for (i, sample) in hundred.iter().enumerate() {
            let fraction = (i as f64) / 99.0;
            let expected =
                interpolate_coordinate(lat1, lon1, lat2, lon2, fraction).expect("interpolated");
            assert_eq!(sample.latitude, expected.latitude);
            assert_eq!(sample.longitude, expected.longitude);
            assert!((sample.distance_meters - (i as f64) * step).abs() < 1e-9);
            let measured = distance_meters(lat1, lon1, sample.latitude, sample.longitude);
            assert!((measured - sample.distance_meters).abs() < 1e-6);
            if i > 0 {
                assert!(sample.distance_meters > hundred[i - 1].distance_meters);
            }
        }

        let dateline = sample_great_circle(0.0, 179.9, 0.0, -179.9, 100);
        assert_eq!(dateline.len(), 100);
        assert!((dateline[99].distance_meters - 22_238.985328912).abs() < 1e-6);
        assert!(dateline[50].longitude.abs() > 179.9);

        let polar = sample_great_circle(89.9, -90.0, 89.9, 90.0, 3);
        assert_eq!(polar.len(), 3);
        assert!((polar[1].latitude - 90.0).abs() < 1e-9);

        let identical = sample_great_circle(lat1, lon1, lat1, lon1, 5);
        assert_eq!(identical.len(), 5);
        for sample in &identical {
            assert_eq!(sample.latitude, lat1);
            assert_eq!(sample.longitude, lon1);
            assert_eq!(sample.distance_meters, 0.0);
        }

        for count in [1, 2, 100] {
            assert!(sample_great_circle(0.0, 0.0, 0.0, 180.0, count).is_empty());
        }
        assert!(sample_great_circle(91.0, 0.0, 0.0, 0.0, 10).is_empty());
        assert!(sample_great_circle(0.0, 181.0, 0.0, 0.0, 10).is_empty());
        assert!(sample_great_circle(f64::NAN, 0.0, 0.0, 0.0, 10).is_empty());
    }

    #[test]
    fn peak_obstruction_per_region_multi_obstruction_profiles() {
        assert!(peak_obstruction_per_region(&[]).is_empty());

        let single = RfObstructionPoint {
            distance_from_a_meters: 500.0,
            obstruction_height_meters: 10.0,
            fresnel_clearance_percent: -50.0,
        };
        assert_eq!(peak_obstruction_per_region(&[single]), vec![single]);

        let duplicate_distance = [
            single,
            RfObstructionPoint {
                distance_from_a_meters: 500.0,
                obstruction_height_meters: 20.0,
                fresnel_clearance_percent: -100.0,
            },
        ];
        assert_eq!(
            peak_obstruction_per_region(&duplicate_distance),
            vec![single]
        );

        let synthetic = [
            RfObstructionPoint {
                distance_from_a_meters: 1000.0,
                obstruction_height_meters: 2.0,
                fresnel_clearance_percent: 20.0,
            },
            RfObstructionPoint {
                distance_from_a_meters: 1100.0,
                obstruction_height_meters: 12.0,
                fresnel_clearance_percent: -60.0,
            },
            RfObstructionPoint {
                distance_from_a_meters: 1200.0,
                obstruction_height_meters: 4.0,
                fresnel_clearance_percent: 10.0,
            },
            RfObstructionPoint {
                distance_from_a_meters: 3000.0,
                obstruction_height_meters: 18.0,
                fresnel_clearance_percent: -90.0,
            },
            RfObstructionPoint {
                distance_from_a_meters: 3100.0,
                obstruction_height_meters: 8.0,
                fresnel_clearance_percent: -30.0,
            },
            RfObstructionPoint {
                distance_from_a_meters: 5000.0,
                obstruction_height_meters: 5.0,
                fresnel_clearance_percent: 5.0,
            },
            RfObstructionPoint {
                distance_from_a_meters: 5100.0,
                obstruction_height_meters: 15.0,
                fresnel_clearance_percent: -75.0,
            },
        ];
        let peaks = peak_obstruction_per_region(&synthetic);
        assert_eq!(peaks, vec![synthetic[1], synthetic[3], synthetic[6]]);

        let multi_ridge: Vec<(f64, f64)> = (0..=40)
            .map(|i| {
                let d = (i as f64) * 250.0;
                let elev = match i {
                    7 => 60.0,
                    8 => 95.0,
                    9 => 65.0,
                    20 => 70.0,
                    21 => 120.0,
                    22 => 65.0,
                    32 => 60.0,
                    33 => 85.0,
                    _ => 0.0,
                };
                (d, elev)
            })
            .collect();
        let analysis = analyze_path(&multi_ridge, 40.0, 40.0, 906.0, 1.33);
        let peak_distances: Vec<f64> = analysis
            .peak_obstruction_per_region
            .iter()
            .map(|p| p.distance_from_a_meters)
            .collect();
        assert_eq!(peak_distances, vec![2000.0, 5250.0, 8250.0]);
        for peak in &analysis.peak_obstruction_per_region {
            assert!(peak.fresnel_clearance_percent < 0.0);
        }
    }
}

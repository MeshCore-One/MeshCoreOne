//! Maidenhead grid square locator encoding, decoding, and map grid generation.

const MIN_LATITUDE: f64 = -90.0;
const MAX_LATITUDE: f64 = 90.0;
const MIN_LONGITUDE: f64 = -180.0;
const MAX_LONGITUDE: f64 = 180.0;
const FULL_LONGITUDE_SPAN: f64 = 360.0;

const FIELD_LONGITUDE_SPAN: f64 = 20.0;
const FIELD_LATITUDE_SPAN: f64 = 10.0;
const SQUARE_LONGITUDE_SPAN: f64 = 2.0;
const SQUARE_LATITUDE_SPAN: f64 = 1.0;
const SUBSQUARE_LONGITUDE_SPAN: f64 = 5.0 / 60.0;
const SUBSQUARE_LATITUDE_SPAN: f64 = 2.5 / 60.0;
const EXTENDED_LONGITUDE_SPAN: f64 = 0.5 / 60.0;
const EXTENDED_LATITUDE_SPAN: f64 = 0.25 / 60.0;

const LONGITUDE_TICKS_PER_DEGREE: f64 = 12.0;
const LATITUDE_TICKS_PER_DEGREE: f64 = 24.0;
const EXTENDED_LONGITUDE_TICKS_PER_DEGREE: f64 = 120.0;
const EXTENDED_LATITUDE_TICKS_PER_DEGREE: f64 = 240.0;

const SUBSQUARES_PER_FIELD: u32 = 240;
const SUBSQUARES_PER_SQUARE: u32 = 24;
const EXTENDED_PER_SUBSQUARE: u32 = 10;
const MAX_SUBSQUARE_TICK: u32 = 4_319;
const MAX_EXTENDED_TICK: u32 = 43_199;
const FIELD_COUNT: u32 = 18;
const SQUARE_COUNT: u32 = 10;

/// Absorbs `f64` rounding on exact subsquare edges while staying far below `1e-6` wire steps.
const TICK_EPSILON: f64 = 1e-11;
const EXTENDED_TICK_EPSILON: f64 = 1e-10;

pub const MAIDENHEAD_GRID_MAX_LABEL_COUNT: u32 = 400;
pub const MAIDENHEAD_SUBSQUARE_SLOT_WIDTH: f64 = 48.0;
pub const MAIDENHEAD_SQUARE_SLOT_WIDTH: f64 = 32.0;
pub const MAIDENHEAD_FIELD_SLOT_WIDTH: f64 = 20.0;
pub const MAIDENHEAD_SLOT_HEIGHT: f64 = 18.0;

const INDEX_EPSILON: f64 = 1e-8;
const STRIDE_EPSILON: f64 = 1e-9;
const MERIDIAN_EPSILON: f64 = 1e-9;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Enum))]
pub enum MaidenheadPrecision {
    Field,
    Square,
    Subsquare,
    ExtendedSquare,
}

impl MaidenheadPrecision {
    pub const fn char_len(self) -> u8 {
        match self {
            Self::Field => 2,
            Self::Square => 4,
            Self::Subsquare => 6,
            Self::ExtendedSquare => 8,
        }
    }

    pub const fn longitude_degrees(self) -> f64 {
        match self {
            Self::Field => FIELD_LONGITUDE_SPAN,
            Self::Square => SQUARE_LONGITUDE_SPAN,
            Self::Subsquare => SUBSQUARE_LONGITUDE_SPAN,
            Self::ExtendedSquare => EXTENDED_LONGITUDE_SPAN,
        }
    }

    pub const fn latitude_degrees(self) -> f64 {
        match self {
            Self::Field => FIELD_LATITUDE_SPAN,
            Self::Square => SQUARE_LATITUDE_SPAN,
            Self::Subsquare => SUBSQUARE_LATITUDE_SPAN,
            Self::ExtendedSquare => EXTENDED_LATITUDE_SPAN,
        }
    }

    pub const fn axis_cell_count(self) -> u32 {
        match self {
            Self::Field => FIELD_COUNT,
            Self::Square => FIELD_COUNT * SQUARE_COUNT,
            Self::Subsquare => FIELD_COUNT * SQUARE_COUNT * SUBSQUARES_PER_SQUARE,
            Self::ExtendedSquare => {
                FIELD_COUNT * SQUARE_COUNT * SUBSQUARES_PER_SQUARE * EXTENDED_PER_SUBSQUARE
            }
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MaidenheadBounds {
    pub south: f64,
    pub north: f64,
    pub west: f64,
    pub east: f64,
    pub center_latitude: f64,
    pub center_longitude: f64,
    pub precision: MaidenheadPrecision,
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MaidenheadGridLine {
    pub start_latitude: f64,
    pub start_longitude: f64,
    pub end_latitude: f64,
    pub end_longitude: f64,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MaidenheadGridLabel {
    pub latitude: f64,
    pub longitude: f64,
    pub text: String,
}

#[derive(Debug, Clone, Copy, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MaidenheadLongitudeRange {
    pub west: f64,
    pub east: f64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MaidenheadLabelStride {
    pub column: u32,
    pub row: u32,
}

#[derive(Debug, Clone, PartialEq)]
#[cfg_attr(feature = "uniffi", derive(uniffi::Record))]
pub struct MaidenheadGrid {
    pub precision: MaidenheadPrecision,
    pub lines: Vec<MaidenheadGridLine>,
    pub labels: Vec<MaidenheadGridLabel>,
    pub covered_south: f64,
    pub covered_north: f64,
    pub covered_longitude_ranges: Vec<MaidenheadLongitudeRange>,
    pub label_stride: Option<MaidenheadLabelStride>,
}

impl MaidenheadGrid {
    pub fn covers(
        &self,
        south: f64,
        north: f64,
        longitude_ranges: &[MaidenheadLongitudeRange],
    ) -> bool {
        if south < self.covered_south
            || north > self.covered_north
            || longitude_ranges.len() != self.covered_longitude_ranges.len()
        {
            return false;
        }
        longitude_ranges
            .iter()
            .zip(&self.covered_longitude_ranges)
            .all(|(seen, covered)| seen.west >= covered.west && seen.east <= covered.east)
    }
}

pub fn encode_maidenhead(
    latitude: f64,
    longitude: f64,
    precision: MaidenheadPrecision,
) -> Option<String> {
    if !latitude.is_finite() || !longitude.is_finite() {
        return None;
    }
    if !(MIN_LATITUDE..=MAX_LATITUDE).contains(&latitude)
        || !(MIN_LONGITUDE..=MAX_LONGITUDE).contains(&longitude)
    {
        return None;
    }

    let normalized_lon = if longitude == MAX_LONGITUDE {
        MIN_LONGITUDE
    } else {
        longitude
    };

    let (lon_tick, lat_tick, ext_pair) = if precision == MaidenheadPrecision::ExtendedSquare {
        let lon_ext = clamp_tick(
            ((normalized_lon - MIN_LONGITUDE) * EXTENDED_LONGITUDE_TICKS_PER_DEGREE
                + EXTENDED_TICK_EPSILON)
                .floor(),
            MAX_EXTENDED_TICK,
        );
        let lat_ext = clamp_tick(
            ((latitude - MIN_LATITUDE) * EXTENDED_LATITUDE_TICKS_PER_DEGREE
                + EXTENDED_TICK_EPSILON)
                .floor(),
            MAX_EXTENDED_TICK,
        );
        (
            lon_ext / EXTENDED_PER_SUBSQUARE,
            lat_ext / EXTENDED_PER_SUBSQUARE,
            Some((
                lon_ext % EXTENDED_PER_SUBSQUARE,
                lat_ext % EXTENDED_PER_SUBSQUARE,
            )),
        )
    } else {
        let lon_sub = clamp_tick(
            ((normalized_lon - MIN_LONGITUDE) * LONGITUDE_TICKS_PER_DEGREE + TICK_EPSILON).floor(),
            MAX_SUBSQUARE_TICK,
        );
        let lat_sub = clamp_tick(
            ((latitude - MIN_LATITUDE) * LATITUDE_TICKS_PER_DEGREE + TICK_EPSILON).floor(),
            MAX_SUBSQUARE_TICK,
        );
        (lon_sub, lat_sub, None)
    };

    let field_lon = lon_tick / SUBSQUARES_PER_FIELD;
    let field_lat = lat_tick / SUBSQUARES_PER_FIELD;
    let lon_letter = field_letter(field_lon)?;
    let lat_letter = field_letter(field_lat)?;

    let mut name = String::with_capacity(usize::from(precision.char_len()));
    name.push(lon_letter);
    name.push(lat_letter);
    if precision == MaidenheadPrecision::Field {
        return Some(name);
    }

    let lon_rem = lon_tick % SUBSQUARES_PER_FIELD;
    let lat_rem = lat_tick % SUBSQUARES_PER_FIELD;
    name.push(digit_char(lon_rem / SUBSQUARES_PER_SQUARE)?);
    name.push(digit_char(lat_rem / SUBSQUARES_PER_SQUARE)?);
    if precision == MaidenheadPrecision::Square {
        return Some(name);
    }

    name.push(subsquare_letter(lon_rem % SUBSQUARES_PER_SQUARE)?);
    name.push(subsquare_letter(lat_rem % SUBSQUARES_PER_SQUARE)?);
    if precision == MaidenheadPrecision::Subsquare {
        return Some(name);
    }

    if let Some((ext_lon, ext_lat)) = ext_pair {
        name.push(digit_char(ext_lon)?);
        name.push(digit_char(ext_lat)?);
    }
    Some(name)
}

pub fn decode_maidenhead(locator: &str) -> Option<MaidenheadBounds> {
    let trimmed = locator.trim();
    let bytes = trimmed.as_bytes();
    let precision = match bytes.len() {
        2 => MaidenheadPrecision::Field,
        4 => MaidenheadPrecision::Square,
        6 => MaidenheadPrecision::Subsquare,
        8 => MaidenheadPrecision::ExtendedSquare,
        _ => return None,
    };

    let field_lon = decode_field_letter(bytes[0])?;
    let field_lat = decode_field_letter(bytes[1])?;
    let mut west = MIN_LONGITUDE + f64::from(field_lon) * FIELD_LONGITUDE_SPAN;
    let mut south = MIN_LATITUDE + f64::from(field_lat) * FIELD_LATITUDE_SPAN;

    if bytes.len() >= 4 {
        let sq_lon = decode_digit(bytes[2])?;
        let sq_lat = decode_digit(bytes[3])?;
        west += f64::from(sq_lon) * SQUARE_LONGITUDE_SPAN;
        south += f64::from(sq_lat) * SQUARE_LATITUDE_SPAN;
    }
    if bytes.len() >= 6 {
        let sub_lon = decode_subsquare_letter(bytes[4])?;
        let sub_lat = decode_subsquare_letter(bytes[5])?;
        west += f64::from(sub_lon) * SUBSQUARE_LONGITUDE_SPAN;
        south += f64::from(sub_lat) * SUBSQUARE_LATITUDE_SPAN;
    }
    if bytes.len() == 8 {
        let ext_lon = decode_digit(bytes[6])?;
        let ext_lat = decode_digit(bytes[7])?;
        west += f64::from(ext_lon) * EXTENDED_LONGITUDE_SPAN;
        south += f64::from(ext_lat) * EXTENDED_LATITUDE_SPAN;
    }

    let lon_span = precision.longitude_degrees();
    let lat_span = precision.latitude_degrees();
    let east = (west + lon_span).min(MAX_LONGITUDE);
    let north = (south + lat_span).min(MAX_LATITUDE);
    Some(MaidenheadBounds {
        south,
        north,
        west,
        east,
        center_latitude: south + lat_span * 0.5,
        center_longitude: west + lon_span * 0.5,
        precision,
    })
}

pub fn maidenhead_spelled_out(square: &str) -> String {
    let mut out = String::new();
    for (idx, ch) in square.trim().chars().enumerate() {
        if idx > 0 {
            out.push(' ');
        }
        out.push(ch);
    }
    out
}

pub fn maidenhead_longitude_ranges(west: f64, east: f64) -> Option<Vec<MaidenheadLongitudeRange>> {
    if !west.is_finite() || !east.is_finite() {
        return None;
    }
    let mut adj_east = east;
    let mut span = adj_east - west;
    if span == 0.0 {
        return None;
    }
    if span < 0.0 {
        span += FULL_LONGITUDE_SPAN;
        adj_east += FULL_LONGITUDE_SPAN;
        if span < 0.0 {
            return None;
        }
    }
    if span >= FULL_LONGITUDE_SPAN {
        return Some(vec![MaidenheadLongitudeRange {
            west: MIN_LONGITUDE,
            east: MAX_LONGITUDE,
        }]);
    }

    let shifts = ((west - MIN_LONGITUDE) / FULL_LONGITUDE_SPAN).floor();
    let adj_west = west - shifts * FULL_LONGITUDE_SPAN;
    adj_east -= shifts * FULL_LONGITUDE_SPAN;
    if adj_east <= MAX_LONGITUDE {
        return Some(vec![MaidenheadLongitudeRange {
            west: adj_west,
            east: adj_east,
        }]);
    }
    Some(vec![
        MaidenheadLongitudeRange {
            west: adj_west,
            east: MAX_LONGITUDE,
        },
        MaidenheadLongitudeRange {
            west: MIN_LONGITUDE,
            east: adj_east - FULL_LONGITUDE_SPAN,
        },
    ])
}

pub fn build_maidenhead_grid(
    south: f64,
    north: f64,
    west: f64,
    east: f64,
    points_per_longitude_degree: f64,
    points_per_latitude_degree: f64,
) -> Option<MaidenheadGrid> {
    if !south.is_finite()
        || !north.is_finite()
        || !west.is_finite()
        || !east.is_finite()
        || south >= north
    {
        return None;
    }
    let visible_ranges = maidenhead_longitude_ranges(west, east)?;
    const MAP_PRECISIONS: [MaidenheadPrecision; 3] = [
        MaidenheadPrecision::Subsquare,
        MaidenheadPrecision::Square,
        MaidenheadPrecision::Field,
    ];

    for precision in MAP_PRECISIONS {
        let block = compute_cell_block(precision, south, north, &visible_ranges);
        let cell_count = block.cell_count();
        let fits = cell_count > 0 && cell_count <= MAIDENHEAD_GRID_MAX_LABEL_COUNT;
        let field_always_fits = precision == MaidenheadPrecision::Field && cell_count > 0;
        if fits || field_always_fits {
            let stride = compute_label_stride(
                precision,
                points_per_longitude_degree,
                points_per_latitude_degree,
            );
            return Some(materialize_grid(precision, block, stride));
        }
    }
    None
}

struct CellBlock {
    row_start: u32,
    row_end: u32,
    columns: Vec<(u32, u32)>,
}

impl CellBlock {
    fn cell_count(&self) -> u32 {
        let rows = self.row_end.saturating_sub(self.row_start);
        self.columns.iter().fold(0u32, |acc, &(start, end)| {
            acc.saturating_add(rows.saturating_mul(end.saturating_sub(start)))
        })
    }
}

fn compute_cell_block(
    precision: MaidenheadPrecision,
    south: f64,
    north: f64,
    ranges: &[MaidenheadLongitudeRange],
) -> CellBlock {
    let lat_step = precision.latitude_degrees();
    let lon_step = precision.longitude_degrees();
    let axis_count = precision.axis_cell_count();
    let padded_south = (south - lat_step).max(MIN_LATITUDE);
    let padded_north = (north + lat_step).min(MAX_LATITUDE);
    let (row_start, row_end) = index_range(
        padded_south,
        padded_north,
        MIN_LATITUDE,
        lat_step,
        axis_count,
    );

    let mut columns = Vec::with_capacity(ranges.len());
    for range in ranges {
        let padded_west = (range.west - lon_step).max(MIN_LONGITUDE);
        let padded_east = (range.east + lon_step).min(MAX_LONGITUDE);
        columns.push(index_range(
            padded_west,
            padded_east,
            MIN_LONGITUDE,
            lon_step,
            axis_count,
        ));
    }
    if columns.len() == 2 && columns[0].0 <= columns[1].1 {
        columns = vec![(0, axis_count)];
    }
    CellBlock {
        row_start,
        row_end,
        columns,
    }
}

fn index_range(
    lower_val: f64,
    upper_val: f64,
    origin: f64,
    step: f64,
    axis_count: u32,
) -> (u32, u32) {
    let lower = clamp_tick(
        ((lower_val - origin) / step + INDEX_EPSILON).floor(),
        axis_count,
    );
    let upper = clamp_tick(
        ((upper_val - origin) / step - INDEX_EPSILON).ceil(),
        axis_count,
    );
    (lower, lower.max(upper))
}

fn compute_label_stride(
    precision: MaidenheadPrecision,
    points_per_longitude_degree: f64,
    points_per_latitude_degree: f64,
) -> Option<MaidenheadLabelStride> {
    if !points_per_longitude_degree.is_finite()
        || !points_per_latitude_degree.is_finite()
        || points_per_longitude_degree <= 0.0
        || points_per_latitude_degree <= 0.0
    {
        return None;
    }
    let slot_width = match precision {
        MaidenheadPrecision::Subsquare | MaidenheadPrecision::ExtendedSquare => {
            MAIDENHEAD_SUBSQUARE_SLOT_WIDTH
        }
        MaidenheadPrecision::Square => MAIDENHEAD_SQUARE_SLOT_WIDTH,
        MaidenheadPrecision::Field => MAIDENHEAD_FIELD_SLOT_WIDTH,
    };
    let column = name_stride(
        slot_width,
        points_per_longitude_degree * precision.longitude_degrees(),
    );
    let row = name_stride(
        MAIDENHEAD_SLOT_HEIGHT,
        points_per_latitude_degree * precision.latitude_degrees(),
    );
    if column > 0 && row > 0 {
        Some(MaidenheadLabelStride { column, row })
    } else {
        None
    }
}

fn name_stride(slot: f64, cell_points: f64) -> u32 {
    if !cell_points.is_finite() || cell_points <= 0.0 {
        return 0;
    }
    let raw = (slot / cell_points - STRIDE_EPSILON).ceil();
    if raw <= 1.0 {
        1
    } else if raw >= f64::from(u32::MAX) {
        u32::MAX
    } else {
        raw as u32
    }
}

fn materialize_grid(
    precision: MaidenheadPrecision,
    block: CellBlock,
    label_stride: Option<MaidenheadLabelStride>,
) -> MaidenheadGrid {
    let lat_step = precision.latitude_degrees();
    let lon_step = precision.longitude_degrees();

    let mut lines = Vec::new();
    let mut labels = Vec::new();
    let mut covered_longitude_ranges = Vec::new();
    let mut emitted_meridian = false;
    let south_edge = MIN_LATITUDE + f64::from(block.row_start) * lat_step;
    let north_edge = MIN_LATITUDE + f64::from(block.row_end) * lat_step;

    for (col_start, col_end) in block.columns {
        if col_start >= col_end {
            continue;
        }
        let west_edge = MIN_LONGITUDE + f64::from(col_start) * lon_step;
        let east_edge = MIN_LONGITUDE + f64::from(col_end) * lon_step;
        covered_longitude_ranges.push(MaidenheadLongitudeRange {
            west: west_edge,
            east: east_edge,
        });

        for index in col_start..=col_end {
            let longitude = MIN_LONGITUDE + f64::from(index) * lon_step;
            if is_date_line(longitude) {
                if emitted_meridian {
                    continue;
                }
                emitted_meridian = true;
                lines.push(MaidenheadGridLine {
                    start_latitude: south_edge,
                    start_longitude: MIN_LONGITUDE,
                    end_latitude: north_edge,
                    end_longitude: MIN_LONGITUDE,
                });
            } else {
                lines.push(MaidenheadGridLine {
                    start_latitude: south_edge,
                    start_longitude: longitude,
                    end_latitude: north_edge,
                    end_longitude: longitude,
                });
            }
        }

        for row in block.row_start..=block.row_end {
            let latitude = MIN_LATITUDE + f64::from(row) * lat_step;
            lines.push(MaidenheadGridLine {
                start_latitude: latitude,
                start_longitude: west_edge,
                end_latitude: latitude,
                end_longitude: east_edge,
            });
        }

        if let Some(stride) = label_stride {
            for col in col_start..col_end {
                if !col.is_multiple_of(stride.column) {
                    continue;
                }
                for row in block.row_start..block.row_end {
                    if !row.is_multiple_of(stride.row) {
                        continue;
                    }
                    let latitude = MIN_LATITUDE + (f64::from(row) + 0.5) * lat_step;
                    let longitude = MIN_LONGITUDE + (f64::from(col) + 0.5) * lon_step;
                    if let Some(text) = encode_maidenhead(latitude, longitude, precision) {
                        labels.push(MaidenheadGridLabel {
                            latitude,
                            longitude,
                            text,
                        });
                    }
                }
            }
        }
    }

    MaidenheadGrid {
        precision,
        lines,
        labels,
        covered_south: south_edge,
        covered_north: north_edge,
        covered_longitude_ranges,
        label_stride,
    }
}

fn is_date_line(longitude: f64) -> bool {
    (longitude.abs() - MAX_LONGITUDE).abs() < MERIDIAN_EPSILON
}

fn clamp_tick(value: f64, max: u32) -> u32 {
    if !value.is_finite() || value <= 0.0 {
        0
    } else if value >= f64::from(max) {
        max
    } else {
        value as u32
    }
}

fn field_letter(index: u32) -> Option<char> {
    (index < FIELD_COUNT).then_some((b'A' + index as u8) as char)
}

fn subsquare_letter(index: u32) -> Option<char> {
    (index < SUBSQUARES_PER_SQUARE).then_some((b'a' + index as u8) as char)
}

fn digit_char(index: u32) -> Option<char> {
    (index < SQUARE_COUNT).then_some((b'0' + index as u8) as char)
}

fn decode_field_letter(byte: u8) -> Option<u8> {
    let upper = byte.to_ascii_uppercase();
    (b'A'..=b'R').contains(&upper).then(|| upper - b'A')
}

fn decode_subsquare_letter(byte: u8) -> Option<u8> {
    let lower = byte.to_ascii_lowercase();
    (b'a'..=b'x').contains(&lower).then(|| lower - b'a')
}

fn decode_digit(byte: u8) -> Option<u8> {
    byte.is_ascii_digit().then(|| byte - b'0')
}

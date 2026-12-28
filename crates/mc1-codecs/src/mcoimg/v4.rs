use super::{
    McoDrawOp, McoImageError, McoImageRaster, McoImageV4Document, McoImageV4Point, McoImageV4Style,
    bits::{LsbBitReader, LsbBitWriter, bit_width_v4},
    palette, text, v3_decode,
};

const OPCODE_BITS: u32 = 4;
const MODE_BITS: u32 = 2;
const PROFILE_BITS: u32 = 4;
const BYTE_BITS: u32 = 8;
const SHORT_SELECTOR_BITS: u32 = 2;
const SHORT_WIDTHS: [u32; 4] = [3, 4, 5, 6];
const SMALL_DIMENSION_BITS: u32 = 5;
const MEDIUM_DIMENSION_BITS: u32 = 6;
const SMALL_DIMENSION_MAXIMUM: usize = 32;
const MEDIUM_DIMENSION_MAXIMUM: usize = 64;
const MAXIMUM_OVERSCAN: i32 = 16;
const OVERSCAN_DIVISOR: usize = 8;
const DEFAULT_STROKE_WIDTH: u16 = 1;
const INITIAL_TEXT_ALIGNMENT: u8 = 0;
const TEXT_SIZE_PERCENT: usize = 12;
const PERCENT_DIVISOR: usize = 100;
const TARGET_FLAG: u32 = 1;
const REPLY_FLAG: u32 = 2;
const KNOWN_TAIL_FLAGS: u32 = TARGET_FLAG | REPLY_FLAG;
const MAXIMUM_EXPANDED_FIGURES: usize = 4096;
const MAXIMUM_EXPANDED_TEXT_FIGURES: usize = 64;
const MAXIMUM_EXPANDED_TEXT_UTF16: usize = 1024;
const MAXIMUM_EXPANDED_PATH_POINTS: usize = 32_768;
const MAXIMUM_GROUP_DEPTH: usize = 64;
const HISTORY_CAPACITY: usize = 8;

#[doc(hidden)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct V4AstPoint {
    pub x: i32,
    pub y: i32,
}

impl V4AstPoint {
    fn translated(self, dx: i32, dy: i32) -> Result<Self, McoImageError> {
        Ok(Self {
            x: self.x.checked_add(dx).ok_or(McoImageError::Damaged)?,
            y: self.y.checked_add(dy).ok_or(McoImageError::Damaged)?,
        })
    }

    fn into_ffi(self) -> Result<McoImageV4Point, McoImageError> {
        Ok(McoImageV4Point {
            x: i16::try_from(self.x).map_err(|_| McoImageError::Damaged)?,
            y: i16::try_from(self.y).map_err(|_| McoImageError::Damaged)?,
        })
    }
}

#[doc(hidden)]
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum V4Figure {
    Dot {
        point: V4AstPoint,
        style: McoImageV4Style,
    },
    Line {
        start: V4AstPoint,
        end: V4AstPoint,
        style: McoImageV4Style,
    },
    Rectangle {
        first: V4AstPoint,
        second: V4AstPoint,
        third: V4AstPoint,
        style: McoImageV4Style,
    },
    Ellipse {
        first: V4AstPoint,
        second: V4AstPoint,
        third: V4AstPoint,
        style: McoImageV4Style,
    },
    Path {
        points: Vec<V4AstPoint>,
        closed: bool,
        style: McoImageV4Style,
    },
    Wave {
        start: V4AstPoint,
        end: V4AstPoint,
        depth: i32,
        closed: bool,
        style: McoImageV4Style,
    },
    Text {
        origin: V4AstPoint,
        width: Option<u16>,
        alignment: u8,
        font_size: u16,
        text: String,
        style: McoImageV4Style,
    },
    Group {
        figures: Vec<V4Figure>,
        style: McoImageV4Style,
    },
    Raster {
        origin: V4AstPoint,
        image: McoImageRaster,
    },
}

#[doc(hidden)]
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct V4AstDocument {
    pub width: u16,
    pub height: u16,
    pub profile: u8,
    pub background_color: Option<u16>,
    pub figures: Vec<V4Figure>,
    pub target_name: Option<String>,
    pub reply_timestamp: Option<u32>,
}

#[derive(Clone, Copy)]
struct ExpandedCost {
    figures: usize,
    text_figures: usize,
    text_utf16: usize,
    path_points: usize,
}

#[derive(Default)]
struct FigureHistory {
    entries: [Option<V4Figure>; HISTORY_CAPACITY],
    next: usize,
    len: usize,
}

impl FigureHistory {
    fn push(&mut self, figure: V4Figure) {
        self.entries[self.next] = Some(figure);
        self.next = (self.next + 1) % HISTORY_CAPACITY;
        if self.len < HISTORY_CAPACITY {
            self.len += 1;
        }
    }

    fn last(&self) -> Option<&V4Figure> {
        self.at_distance(1)
    }

    fn at_distance(&self, distance: usize) -> Option<&V4Figure> {
        if distance == 0 || distance > self.len {
            return None;
        }
        let index = (self.next + HISTORY_CAPACITY - distance) % HISTORY_CAPACITY;
        self.entries[index].as_ref()
    }
}

impl V4Figure {
    fn style(&self) -> McoImageV4Style {
        match *self {
            Self::Dot { style, .. }
            | Self::Line { style, .. }
            | Self::Rectangle { style, .. }
            | Self::Ellipse { style, .. }
            | Self::Path { style, .. }
            | Self::Wave { style, .. }
            | Self::Text { style, .. }
            | Self::Group { style, .. } => style,
            Self::Raster { .. } => McoImageV4Style {
                fill_color: None,
                stroke_color: None,
                stroke_width: DEFAULT_STROKE_WIDTH,
            },
        }
    }

    fn translated(
        &self,
        dx: i32,
        dy: i32,
        next_style: McoImageV4Style,
    ) -> Result<Self, McoImageError> {
        match self {
            Self::Dot { point, .. } => Ok(Self::Dot {
                point: point.translated(dx, dy)?,
                style: next_style,
            }),
            Self::Line { start, end, .. } => Ok(Self::Line {
                start: start.translated(dx, dy)?,
                end: end.translated(dx, dy)?,
                style: next_style,
            }),
            Self::Rectangle {
                first,
                second,
                third,
                ..
            } => Ok(Self::Rectangle {
                first: first.translated(dx, dy)?,
                second: second.translated(dx, dy)?,
                third: third.translated(dx, dy)?,
                style: next_style,
            }),
            Self::Ellipse {
                first,
                second,
                third,
                ..
            } => Ok(Self::Ellipse {
                first: first.translated(dx, dy)?,
                second: second.translated(dx, dy)?,
                third: third.translated(dx, dy)?,
                style: next_style,
            }),
            Self::Path { points, closed, .. } => {
                let mut moved = Vec::with_capacity(points.len());
                for &pt in points {
                    moved.push(pt.translated(dx, dy)?);
                }
                Ok(Self::Path {
                    points: moved,
                    closed: *closed,
                    style: next_style,
                })
            }
            Self::Wave {
                start,
                end,
                depth,
                closed,
                ..
            } => Ok(Self::Wave {
                start: start.translated(dx, dy)?,
                end: end.translated(dx, dy)?,
                depth: *depth,
                closed: *closed,
                style: next_style,
            }),
            Self::Text {
                origin,
                width,
                alignment,
                font_size,
                text,
                ..
            } => Ok(Self::Text {
                origin: origin.translated(dx, dy)?,
                width: *width,
                alignment: *alignment,
                font_size: *font_size,
                text: text.clone(),
                style: next_style,
            }),
            Self::Group { figures, style } => {
                let mut moved = Vec::with_capacity(figures.len());
                for child in figures {
                    let child_style = if *style == next_style {
                        child.style()
                    } else {
                        next_style
                    };
                    moved.push(child.translated(dx, dy, child_style)?);
                }
                Ok(Self::Group {
                    figures: moved,
                    style: next_style,
                })
            }
            Self::Raster { origin, image } => Ok(Self::Raster {
                origin: origin.translated(dx, dy)?,
                image: image.clone(),
            }),
        }
    }

    fn expanded_cost(
        &self,
        max_figures: usize,
        max_text_figures: usize,
        max_text_utf16: usize,
        max_path_points: usize,
    ) -> Result<ExpandedCost, McoImageError> {
        if max_figures < 1 {
            return Err(McoImageError::Unsupported);
        }
        match self {
            Self::Path { points, .. } => {
                let point_count = points.len();
                if point_count > max_path_points {
                    return Err(McoImageError::Unsupported);
                }
                Ok(ExpandedCost {
                    figures: 1,
                    text_figures: 0,
                    text_utf16: 0,
                    path_points: point_count,
                })
            }
            Self::Text { text, .. } => {
                let utf16 = text.encode_utf16().count();
                if max_text_figures < 1 || utf16 > max_text_utf16 {
                    return Err(McoImageError::Unsupported);
                }
                Ok(ExpandedCost {
                    figures: 1,
                    text_figures: 1,
                    text_utf16: utf16,
                    path_points: 0,
                })
            }
            Self::Group { figures, .. } => {
                let mut total_figures = 0usize;
                let mut total_text_figures = 0usize;
                let mut total_text_utf16 = 0usize;
                let mut total_path_points = 0usize;
                for figure in figures {
                    let child = figure.expanded_cost(
                        max_figures - total_figures,
                        max_text_figures - total_text_figures,
                        max_text_utf16 - total_text_utf16,
                        max_path_points - total_path_points,
                    )?;
                    total_figures += child.figures;
                    total_text_figures += child.text_figures;
                    total_text_utf16 += child.text_utf16;
                    total_path_points += child.path_points;
                }
                Ok(ExpandedCost {
                    figures: total_figures,
                    text_figures: total_text_figures,
                    text_utf16: total_text_utf16,
                    path_points: total_path_points,
                })
            }
            _ => Ok(ExpandedCost {
                figures: 1,
                text_figures: 0,
                text_utf16: 0,
                path_points: 0,
            }),
        }
    }

    fn flatten_into(self, out: &mut Vec<McoDrawOp>) -> Result<(), McoImageError> {
        match self {
            Self::Dot { point, style } => out.push(McoDrawOp::Dot {
                point: point.into_ffi()?,
                style,
            }),
            Self::Line { start, end, style } => out.push(McoDrawOp::Line {
                start: start.into_ffi()?,
                end: end.into_ffi()?,
                style,
            }),
            Self::Rectangle {
                first,
                second,
                third,
                style,
            } => out.push(McoDrawOp::Rectangle {
                first: first.into_ffi()?,
                second: second.into_ffi()?,
                third: third.into_ffi()?,
                style,
            }),
            Self::Ellipse {
                first,
                second,
                third,
                style,
            } => out.push(McoDrawOp::Ellipse {
                first: first.into_ffi()?,
                second: second.into_ffi()?,
                third: third.into_ffi()?,
                style,
            }),
            Self::Path {
                points,
                closed,
                style,
            } => {
                let mut packed = Vec::with_capacity(points.len() * 4);
                for pt in points {
                    let ffi = pt.into_ffi()?;
                    packed.extend_from_slice(&ffi.x.to_le_bytes());
                    packed.extend_from_slice(&ffi.y.to_le_bytes());
                }
                out.push(McoDrawOp::Path {
                    points_i16_le: packed,
                    closed,
                    style,
                });
            }
            Self::Wave {
                start,
                end,
                depth,
                closed,
                style,
            } => out.push(McoDrawOp::Wave {
                start: start.into_ffi()?,
                end: end.into_ffi()?,
                depth: i16::try_from(depth).map_err(|_| McoImageError::Damaged)?,
                closed,
                style,
            }),
            Self::Text {
                origin,
                width,
                alignment,
                font_size,
                text,
                style,
            } => out.push(McoDrawOp::Text {
                origin: origin.into_ffi()?,
                width,
                alignment,
                font_size,
                text,
                style,
            }),
            Self::Group { figures, .. } => {
                for child in figures {
                    child.flatten_into(out)?;
                }
            }
            Self::Raster { origin, image } => out.push(McoDrawOp::Raster {
                origin: origin.into_ffi()?,
                image,
            }),
        }
        Ok(())
    }
}

pub fn decode_body(body: &[u8]) -> Result<McoImageV4Document, McoImageError> {
    let ast = decode_body_ast(body)?;
    let mut ops = Vec::with_capacity(ast.figures.len());
    for figure in ast.figures {
        figure.flatten_into(&mut ops)?;
    }
    Ok(McoImageV4Document {
        width: ast.width,
        height: ast.height,
        profile: ast.profile,
        background_color: ast.background_color,
        ops,
    })
}

#[doc(hidden)]
pub fn decode_body_ast(body: &[u8]) -> Result<V4AstDocument, McoImageError> {
    if body.is_empty() {
        return Err(McoImageError::Damaged);
    }
    let mut parser = Parser {
        reader: LsbBitReader::new(&body[1..], 0)?,
        width: 0,
        height: 0,
        profile: 0,
        mode: 0,
        x_bits: 0,
        y_bits: 0,
        scalar_bits: 0,
        color_bits: 0,
        remaining_figures: MAXIMUM_EXPANDED_FIGURES,
        remaining_text_figures: MAXIMUM_EXPANDED_TEXT_FIGURES,
        remaining_text_utf16: MAXIMUM_EXPANDED_TEXT_UTF16,
        remaining_path_points: MAXIMUM_EXPANDED_PATH_POINTS,
        group_depth: 0,
    };
    parser.decode()
}

pub fn wrap_v3_body(body: &[u8]) -> Result<Vec<u8>, McoImageError> {
    let image = v3_decode::decode_body(body)?;
    Ok(wrap_v3_body_decoded(body, &image))
}

pub(crate) fn wrap_v3_body_decoded(body: &[u8], image: &McoImageRaster) -> Vec<u8> {
    const MIXED_MODE: u32 = 1;
    const EXTENDED_OPCODE: u32 = 15;
    const RASTER_EXTENSION: u32 = 14;
    const END_OPCODE: u32 = 0;
    const HEADER_BITS: u32 = 4;

    let width = usize::from(image.width);
    let height = usize::from(image.height);
    let mut writer = LsbBitWriter::default();
    writer.write(MIXED_MODE, MODE_BITS);
    writer.write(u32::from(image.profile), PROFILE_BITS);
    write_raster_dimensions(width, height, &mut writer);
    writer.write(u32::from(image.transparent_color.is_some()), 1);
    if image.transparent_color.is_some() {
        writer.write(0, 1);
    }
    writer.write(EXTENDED_OPCODE, OPCODE_BITS);
    writer.write(RASTER_EXTENSION, OPCODE_BITS);
    for size in [width, height] {
        let overscan = margin(size) as usize;
        writer.write(overscan as u32, bit_width_v4(size + 2 * overscan - 1));
    }
    writer.write(u32::from(body[1] >> HEADER_BITS), HEADER_BITS);
    writer.compact(body.len() - 2);
    for &byte in &body[2..] {
        writer.write(u32::from(byte), BYTE_BITS);
    }
    writer.write(END_OPCODE, OPCODE_BITS);
    let payload = writer.into_bytes();
    let mut out = Vec::with_capacity(1 + payload.len());
    out.push(body[0]);
    out.extend_from_slice(&payload);
    out
}

fn write_raster_dimensions(width: usize, height: usize, writer: &mut LsbBitWriter) {
    if width == height && width <= MEDIUM_DIMENSION_MAXIMUM {
        writer.write(0, MODE_BITS);
        writer.write((width - 1) as u32, MEDIUM_DIMENSION_BITS);
    } else if width.max(height) <= SMALL_DIMENSION_MAXIMUM {
        writer.write(1, MODE_BITS);
        writer.write((width - 1) as u32, SMALL_DIMENSION_BITS);
        writer.write((height - 1) as u32, SMALL_DIMENSION_BITS);
    } else if width.max(height) <= MEDIUM_DIMENSION_MAXIMUM {
        writer.write(2, MODE_BITS);
        writer.write((width - 1) as u32, MEDIUM_DIMENSION_BITS);
        writer.write((height - 1) as u32, MEDIUM_DIMENSION_BITS);
    } else {
        writer.write(3, MODE_BITS);
        writer.write(u32::from(width != height), 1);
        writer.write((width - 1) as u32, BYTE_BITS);
        if width != height {
            writer.write((height - 1) as u32, BYTE_BITS);
        }
    }
}

fn margin(size: usize) -> i32 {
    size.div_ceil(OVERSCAN_DIVISOR)
        .clamp(1, MAXIMUM_OVERSCAN as usize) as i32
}

struct Parser<'a> {
    reader: LsbBitReader<'a>,
    width: usize,
    height: usize,
    profile: u8,
    mode: u32,
    x_bits: u32,
    y_bits: u32,
    scalar_bits: u32,
    color_bits: u32,
    remaining_figures: usize,
    remaining_text_figures: usize,
    remaining_text_utf16: usize,
    remaining_path_points: usize,
    group_depth: usize,
}

impl Parser<'_> {
    fn decode(&mut self) -> Result<V4AstDocument, McoImageError> {
        self.mode = self.reader.read(MODE_BITS)?;
        if self.mode > 1 {
            return Err(McoImageError::Unsupported);
        }
        self.profile = self.reader.read(PROFILE_BITS)? as u8;
        let (w, h) = self.dimensions()?;
        self.width = w;
        self.height = h;
        self.x_bits = bit_width_v4(self.width + 2 * (margin(self.width) as usize) - 1);
        self.y_bits = bit_width_v4(self.height + 2 * (margin(self.height) as usize) - 1);
        self.scalar_bits = bit_width_v4(self.width.max(self.height) - 1);
        self.color_bits = bit_width_v4(palette::count(self.profile) - 1);

        let background_color = if self.reader.bit()? {
            self.optional_color()?
        } else {
            Some(palette::white_ref(self.profile))
        };
        let mut style = McoImageV4Style {
            fill_color: None,
            stroke_color: Some(palette::black_ref(self.profile)),
            stroke_width: DEFAULT_STROKE_WIDTH,
        };
        let mut alignment = INITIAL_TEXT_ALIGNMENT;
        let mut font_size = ((self.width * TEXT_SIZE_PERCENT) / PERCENT_DIVISOR).max(1) as u16;
        let figures = self.stream(None, &mut style, &mut alignment, &mut font_size)?;
        if self.mode == 1 && !figures.iter().any(|f| matches!(f, V4Figure::Raster { .. })) {
            return Err(McoImageError::Damaged);
        }
        self.reader.finish_byte_v4()?;

        let mut target_name = None;
        let mut reply_timestamp = None;
        if self.reader.remaining() > 0 {
            let flags = self.reader.read(BYTE_BITS)?;
            if (flags & !KNOWN_TAIL_FLAGS) != 0 {
                return Err(McoImageError::Damaged);
            }
            if (flags & TARGET_FLAG) != 0 {
                let count = usize::try_from(self.reader.var_uint_v4()?)
                    .map_err(|_| McoImageError::Damaged)?;
                if count == 0 {
                    return Err(McoImageError::Damaged);
                }
                let bytes = self.reader.read_bytes(count)?;
                let name = String::from_utf8(bytes).map_err(|_| McoImageError::Damaged)?;
                target_name = Some(name);
            }
            if (flags & REPLY_FLAG) != 0 {
                let b0 = self.reader.read(BYTE_BITS)?;
                let b1 = self.reader.read(BYTE_BITS)?;
                let b2 = self.reader.read(BYTE_BITS)?;
                let b3 = self.reader.read(BYTE_BITS)?;
                reply_timestamp = Some(b0 | (b1 << 8) | (b2 << 16) | (b3 << 24));
            }
            if self.reader.remaining() != 0 {
                return Err(McoImageError::Damaged);
            }
        }

        Ok(V4AstDocument {
            width: self.width as u16,
            height: self.height as u16,
            profile: self.profile,
            background_color,
            figures,
            target_name,
            reply_timestamp,
        })
    }

    fn stream(
        &mut self,
        count: Option<usize>,
        style: &mut McoImageV4Style,
        alignment: &mut u8,
        font_size: &mut u16,
    ) -> Result<Vec<V4Figure>, McoImageError> {
        let mut figures = Vec::new();
        let mut history = FigureHistory::default();
        while count.is_none_or(|target| figures.len() < target) {
            let opcode = self.reader.read(OPCODE_BITS)?;
            let next = match opcode {
                0 => {
                    if count.is_some() {
                        return Err(McoImageError::Damaged);
                    }
                    return Ok(figures);
                }
                1 => {
                    style.fill_color = self.optional_color()?;
                    Vec::new()
                }
                2 => {
                    style.stroke_color = self.optional_color()?;
                    Vec::new()
                }
                3 => {
                    let width = self.reader.read(self.scalar_bits)? + 1;
                    style.stroke_width =
                        u16::try_from(width).map_err(|_| McoImageError::Damaged)?;
                    Vec::new()
                }
                12 | 14 => {
                    let previous = history.last().ok_or(McoImageError::Damaged)?;
                    let delta = self.translation(opcode == 14)?;
                    self.consume_figure(previous, 1)?;
                    vec![previous.translated(delta.x, delta.y, *style)?]
                }
                15 => self.extended(&history, count.is_some(), style, alignment, font_size)?,
                _ => {
                    self.consume_count(1)?;
                    vec![self.figure(opcode, *style)?]
                }
            };
            if let Some(target) = count
                && next.len() > target - figures.len()
            {
                return Err(McoImageError::Damaged);
            }
            for figure in next {
                self.validate_figure(&figure)?;
                let record_history = !matches!(figure, V4Figure::Raster { .. });
                if record_history {
                    history.push(figure.clone());
                }
                figures.push(figure);
            }
        }
        Ok(figures)
    }

    fn figure(&mut self, opcode: u32, style: McoImageV4Style) -> Result<V4Figure, McoImageError> {
        match opcode {
            4 => Ok(V4Figure::Dot {
                point: self.point()?,
                style,
            }),
            5 => Ok(V4Figure::Line {
                start: self.point()?,
                end: self.point()?,
                style,
            }),
            6 | 7 => {
                let first = self.point()?;
                let second = self.point()?;
                let third = self.point()?;
                if opcode == 6 {
                    Ok(V4Figure::Rectangle {
                        first,
                        second,
                        third,
                        style,
                    })
                } else {
                    Ok(V4Figure::Ellipse {
                        first,
                        second,
                        third,
                        style,
                    })
                }
            }
            8 | 13 => {
                let swapped = self.reader.bit()?;
                let first = self.point()?;
                let second = self.point()?;
                let third = if swapped {
                    V4AstPoint {
                        x: second.x,
                        y: first.y,
                    }
                } else {
                    V4AstPoint {
                        x: first.x,
                        y: second.y,
                    }
                };
                if opcode == 8 {
                    Ok(V4Figure::Rectangle {
                        first,
                        second,
                        third,
                        style,
                    })
                } else {
                    Ok(V4Figure::Ellipse {
                        first,
                        second,
                        third,
                        style,
                    })
                }
            }
            9 | 10 => self.path(opcode == 10, style),
            11 => {
                let closed = self.reader.bit()?;
                let start = self.point()?;
                let end = self.point()?;
                let depth = self.depth()?;
                Ok(V4Figure::Wave {
                    start,
                    end,
                    depth,
                    closed,
                    style,
                })
            }
            _ => Err(McoImageError::Damaged),
        }
    }

    fn extended(
        &mut self,
        history: &FigureHistory,
        nested: bool,
        style: &mut McoImageV4Style,
        alignment: &mut u8,
        font_size: &mut u16,
    ) -> Result<Vec<V4Figure>, McoImageError> {
        let opcode = self.reader.read(OPCODE_BITS)?;
        if !matches!(opcode, 9 | 10 | 11 | 12 | 13 | 15) {
            self.consume_count(1)?;
        }
        match opcode {
            0 => {
                let pts = self.point_sequence(2)?;
                Ok(vec![V4Figure::Line {
                    start: pts[0],
                    end: pts[1],
                    style: *style,
                }])
            }
            1 => {
                let vertical = self.reader.bit()?;
                let bits = SHORT_WIDTHS[self.reader.read_usize(SHORT_SELECTOR_BITS)?];
                let start = self.point()?;
                let delta = self.reader.signed_v4(bits)?;
                let end = start.translated(
                    if vertical { 0 } else { delta },
                    if vertical { delta } else { 0 },
                )?;
                Ok(vec![V4Figure::Line {
                    start,
                    end,
                    style: *style,
                }])
            }
            2 => {
                let ellipse = self.reader.bit()?;
                let pts = self.point_sequence(3)?;
                if ellipse {
                    Ok(vec![V4Figure::Ellipse {
                        first: pts[0],
                        second: pts[1],
                        third: pts[2],
                        style: *style,
                    }])
                } else {
                    Ok(vec![V4Figure::Rectangle {
                        first: pts[0],
                        second: pts[1],
                        third: pts[2],
                        style: *style,
                    }])
                }
            }
            3 => {
                let closed = self.reader.bit()?;
                let depth = self.depth()?;
                let pts = self.point_sequence(2)?;
                Ok(vec![V4Figure::Wave {
                    start: pts[0],
                    end: pts[1],
                    depth,
                    closed,
                    style: *style,
                }])
            }
            4 => Ok(vec![self.orthogonal_path(*style)?]),
            5 => Ok(vec![self.bounds_path(false, *style)?]),
            6 => Ok(vec![self.bounds_path(true, *style)?]),
            7 => {
                let vertical = self.reader.bit()?;
                let first = if vertical {
                    self.coordinate(self.width, self.x_bits)?
                } else {
                    self.coordinate(self.height, self.y_bits)?
                };
                let start_coord = if vertical {
                    self.coordinate(self.height, self.y_bits)?
                } else {
                    self.coordinate(self.width, self.x_bits)?
                };
                let end_coord = if vertical {
                    self.coordinate(self.height, self.y_bits)?
                } else {
                    self.coordinate(self.width, self.x_bits)?
                };
                let start = if vertical {
                    V4AstPoint {
                        x: first,
                        y: start_coord,
                    }
                } else {
                    V4AstPoint {
                        x: start_coord,
                        y: first,
                    }
                };
                let end = if vertical {
                    V4AstPoint {
                        x: first,
                        y: end_coord,
                    }
                } else {
                    V4AstPoint {
                        x: end_coord,
                        y: first,
                    }
                };
                Ok(vec![V4Figure::Line {
                    start,
                    end,
                    style: *style,
                }])
            }
            8 => {
                let first = self.point()?;
                let second = self.point()?;
                let depth = self.depth()?;
                let third = ellipse_third(first, second, depth)?;
                Ok(vec![V4Figure::Ellipse {
                    first,
                    second,
                    third,
                    style: *style,
                }])
            }
            9 => {
                let distance = self.reader.read_usize(3)? + 1;
                if distance < 2 {
                    return Err(McoImageError::Damaged);
                }
                let previous = history
                    .at_distance(distance)
                    .ok_or(McoImageError::Damaged)?;
                let short = self.reader.bit()?;
                let delta = self.translation(short)?;
                self.consume_figure(previous, 1)?;
                Ok(vec![previous.translated(delta.x, delta.y, *style)?])
            }
            10 => self.dots(*style),
            11 => {
                let mask = self.reader.read(3)?;
                if mask == 0 {
                    return Err(McoImageError::Damaged);
                }
                if (mask & 1) != 0 {
                    style.fill_color = self.optional_color()?;
                }
                if (mask & 2) != 0 {
                    style.stroke_color = self.optional_color()?;
                }
                if (mask & 4) != 0 {
                    let width = self.reader.read(self.scalar_bits)? + 1;
                    style.stroke_width =
                        u16::try_from(width).map_err(|_| McoImageError::Damaged)?;
                }
                Ok(Vec::new())
            }
            12 => self.repeated_colors(history, style),
            13 => {
                let count = usize::try_from(self.reader.compact_v4()?)
                    .ok()
                    .and_then(|v| v.checked_add(1))
                    .ok_or(McoImageError::Damaged)?;
                if self.group_depth >= MAXIMUM_GROUP_DEPTH {
                    return Err(McoImageError::Unsupported);
                }
                self.group_depth += 1;
                let mut nested_style = *style;
                let mut nested_alignment = *alignment;
                let mut nested_font = *font_size;
                let result = self.stream(
                    Some(count),
                    &mut nested_style,
                    &mut nested_alignment,
                    &mut nested_font,
                );
                self.group_depth -= 1;
                let figures = result?;
                Ok(vec![V4Figure::Group {
                    figures,
                    style: *style,
                }])
            }
            14 => {
                if self.mode != 1 || nested {
                    return Err(McoImageError::Damaged);
                }
                Ok(vec![self.raster()?])
            }
            15 => {
                if self.reader.read(OPCODE_BITS)? != 0 {
                    return Err(McoImageError::Unsupported);
                }
                let text_figure = self.text_figure(*style, alignment, font_size)?;
                self.consume_figure(&text_figure, 1)?;
                Ok(vec![text_figure])
            }
            _ => Err(McoImageError::Damaged),
        }
    }

    fn repeated_colors(
        &mut self,
        history: &FigureHistory,
        style: &mut McoImageV4Style,
    ) -> Result<Vec<V4Figure>, McoImageError> {
        let mut previous = history.last().ok_or(McoImageError::Damaged)?.clone();
        let stroke = self.reader.bit()?;
        let short = self.reader.bit()?;
        let delta = self.translation(short)?;
        let count = usize::try_from(self.reader.compact_v4()?)
            .ok()
            .and_then(|v| v.checked_add(2))
            .ok_or(McoImageError::Damaged)?;
        let has_colors = self.reader.bit()?;
        if has_colors && count - 1 > self.reader.remaining() {
            return Err(McoImageError::Damaged);
        }
        self.consume_figure(&previous, count)?;
        let base_style = *style;
        let mut current_style = *style;
        let mut figures = Vec::with_capacity(count);
        for index in 0..count {
            if index > 0 && has_colors {
                current_style = base_style;
                if stroke {
                    current_style.stroke_color = self.optional_color()?;
                } else {
                    current_style.fill_color = self.optional_color()?;
                }
            }
            let figure = previous.translated(delta.x, delta.y, current_style)?;
            self.validate_figure(&figure)?;
            previous = figure.clone();
            figures.push(figure);
        }
        *style = current_style;
        Ok(figures)
    }

    fn path(&mut self, delta: bool, style: McoImageV4Style) -> Result<V4Figure, McoImageError> {
        let closed = self.reader.bit()?;
        let short_bits = if delta {
            Some(SHORT_WIDTHS[self.reader.read_usize(SHORT_SELECTOR_BITS)?])
        } else {
            None
        };
        let min_points = if closed { 3 } else { 2 };
        let count = usize::try_from(self.reader.compact_v4()?)
            .ok()
            .and_then(|v| v.checked_add(min_points))
            .ok_or(McoImageError::Damaged)?;
        if count - 1 > self.reader.remaining() / 2 {
            return Err(McoImageError::Damaged);
        }
        self.consume_path_points(count)?;
        let mut points = vec![self.point()?];
        while points.len() < count {
            let next = if let Some(bits) = short_bits {
                let prev = points[points.len() - 1];
                let x = if self.reader.bit()? {
                    self.coordinate(self.width, self.x_bits)?
                } else {
                    prev.x
                        .checked_add(self.reader.signed_v4(bits)?)
                        .ok_or(McoImageError::Damaged)?
                };
                let y = if self.reader.bit()? {
                    self.coordinate(self.height, self.y_bits)?
                } else {
                    prev.y
                        .checked_add(self.reader.signed_v4(bits)?)
                        .ok_or(McoImageError::Damaged)?
                };
                let pt = V4AstPoint { x, y };
                self.validate_point(pt)?;
                pt
            } else {
                self.point()?
            };
            points.push(next);
        }
        Ok(V4Figure::Path {
            points,
            closed,
            style,
        })
    }

    fn orthogonal_path(&mut self, style: McoImageV4Style) -> Result<V4Figure, McoImageError> {
        let closed = self.reader.bit()?;
        let bits = SHORT_WIDTHS[self.reader.read_usize(SHORT_SELECTOR_BITS)?];
        let min_points = if closed { 3 } else { 2 };
        let count = usize::try_from(self.reader.compact_v4()?)
            .ok()
            .and_then(|v| v.checked_add(min_points))
            .ok_or(McoImageError::Damaged)?;
        if count - 1 > self.reader.remaining() / 2 {
            return Err(McoImageError::Damaged);
        }
        self.consume_path_points(count)?;
        let mut points = vec![self.point()?];
        while points.len() < count {
            let prev = points[points.len() - 1];
            let vertical = self.reader.bit()?;
            let delta = self.reader.signed_v4(bits)?;
            let next = prev.translated(
                if vertical { 0 } else { delta },
                if vertical { delta } else { 0 },
            )?;
            self.validate_point(next)?;
            points.push(next);
        }
        Ok(V4Figure::Path {
            points,
            closed,
            style,
        })
    }

    fn bounds_path(
        &mut self,
        delta: bool,
        style: McoImageV4Style,
    ) -> Result<V4Figure, McoImageError> {
        let closed = self.reader.bit()?;
        let short_bits = if delta {
            Some(SHORT_WIDTHS[self.reader.read_usize(SHORT_SELECTOR_BITS)?])
        } else {
            None
        };
        let min_points = if closed { 3 } else { 2 };
        let count = usize::try_from(self.reader.compact_v4()?)
            .ok()
            .and_then(|v| v.checked_add(min_points))
            .ok_or(McoImageError::Damaged)?;
        if count - 1 > self.reader.remaining() / 2 {
            return Err(McoImageError::Damaged);
        }
        self.consume_path_points(count)?;
        let origin = self.point()?;
        let bounds_width = self.reader.read_usize(self.x_bits)? + 1;
        let bounds_height = self.reader.read_usize(self.y_bits)? + 1;
        let far_corner =
            origin.translated((bounds_width - 1) as i32, (bounds_height - 1) as i32)?;
        self.validate_point(far_corner)?;
        let local_x_bits = bit_width_v4(bounds_width - 1);
        let local_y_bits = bit_width_v4(bounds_height - 1);
        let mut local_points = Vec::<V4AstPoint>::new();
        while local_points.len() < count {
            let next = match (short_bits, local_points.last().copied()) {
                (Some(bits), Some(prev)) => {
                    let dx = self.reader.signed_v4(bits)?;
                    let dy = self.reader.signed_v4(bits)?;
                    prev.translated(dx, dy)?
                }
                _ => V4AstPoint {
                    x: self.reader.read(local_x_bits)? as i32,
                    y: self.reader.read(local_y_bits)? as i32,
                },
            };
            if next.x < 0
                || next.x >= (bounds_width as i32)
                || next.y < 0
                || next.y >= (bounds_height as i32)
            {
                return Err(McoImageError::Damaged);
            }
            local_points.push(next);
        }
        let mut points = Vec::with_capacity(local_points.len());
        for pt in local_points {
            points.push(origin.translated(pt.x, pt.y)?);
        }
        Ok(V4Figure::Path {
            points,
            closed,
            style,
        })
    }

    fn dots(&mut self, style: McoImageV4Style) -> Result<Vec<V4Figure>, McoImageError> {
        let delta = self.reader.bit()?;
        let short_bits = if delta {
            Some(SHORT_WIDTHS[self.reader.read_usize(SHORT_SELECTOR_BITS)?])
        } else {
            None
        };
        let count = usize::try_from(self.reader.compact_v4()?)
            .ok()
            .and_then(|v| v.checked_add(2))
            .ok_or(McoImageError::Damaged)?;
        let min_step_bits = short_bits
            .map(|b| (2 * b) as usize)
            .unwrap_or((self.x_bits + self.y_bits) as usize);
        if count - 1 > self.reader.remaining() / min_step_bits {
            return Err(McoImageError::Damaged);
        }
        self.consume_count(count)?;
        let mut points = Vec::with_capacity(count);
        points.push(self.point()?);
        while points.len() < count {
            let next = if let Some(bits) = short_bits {
                let prev = points[points.len() - 1];
                let dx = self.reader.signed_v4(bits)?;
                let dy = self.reader.signed_v4(bits)?;
                let pt = prev.translated(dx, dy)?;
                self.validate_point(pt)?;
                pt
            } else {
                self.point()?
            };
            points.push(next);
        }
        Ok(points
            .into_iter()
            .map(|point| V4Figure::Dot { point, style })
            .collect())
    }

    fn point_sequence(&mut self, count: usize) -> Result<Vec<V4AstPoint>, McoImageError> {
        let bits = SHORT_WIDTHS[self.reader.read_usize(SHORT_SELECTOR_BITS)?];
        let mut points = Vec::with_capacity(count);
        points.push(self.point()?);
        for _ in 1..count {
            let prev = points[points.len() - 1];
            let dx = self.reader.signed_v4(bits)?;
            let dy = self.reader.signed_v4(bits)?;
            let next = prev.translated(dx, dy)?;
            self.validate_point(next)?;
            points.push(next);
        }
        Ok(points)
    }

    fn text_figure(
        &mut self,
        style: McoImageV4Style,
        alignment: &mut u8,
        font_size: &mut u16,
    ) -> Result<V4Figure, McoImageError> {
        let origin = self.point()?;
        let mask = self.reader.read(3)?;
        let area_width = if (mask & 1) != 0 {
            let w = self.reader.read(self.x_bits)? + 1;
            Some(u16::try_from(w).map_err(|_| McoImageError::Damaged)?)
        } else {
            None
        };
        if (mask & 2) != 0 {
            *alignment = self.reader.read(2)? as u8;
        }
        if *alignment >= 3 {
            return Err(McoImageError::Damaged);
        }
        if (mask & 4) != 0 {
            let size = self.reader.read(self.scalar_bits)? + 1;
            *font_size = u16::try_from(size).map_err(|_| McoImageError::Damaged)?;
        }
        let bit_length =
            usize::try_from(self.reader.compact_v4()?).map_err(|_| McoImageError::Damaged)?;
        if bit_length > self.reader.remaining() {
            return Err(McoImageError::Damaged);
        }
        let mut bytes = vec![0u8; bit_length.div_ceil(8)];
        for index in 0..bit_length {
            if self.reader.bit()? {
                bytes[index / 8] |= 1u8 << (7 - (index % 8));
            }
        }
        let value = text::decode(&bytes, bit_length)?;
        Ok(V4Figure::Text {
            origin,
            width: area_width,
            alignment: *alignment,
            font_size: *font_size,
            text: value,
            style,
        })
    }

    fn raster(&mut self) -> Result<V4Figure, McoImageError> {
        let origin = self.point()?;
        let header = ((self.reader.read(4)? as u8) << 4) | self.profile;
        let count =
            usize::try_from(self.reader.compact_v4()?).map_err(|_| McoImageError::Damaged)?;
        if count < 2 {
            return Err(McoImageError::Damaged);
        }
        let payload = self.reader.read_bytes(count)?;
        let mut body = Vec::with_capacity(1 + payload.len());
        body.push(header);
        body.extend_from_slice(&payload);
        let image = v3_decode::decode_body_without_nonce(&body)?;
        if image.profile != self.profile {
            return Err(McoImageError::Damaged);
        }
        Ok(V4Figure::Raster { origin, image })
    }

    fn dimensions(&mut self) -> Result<(usize, usize), McoImageError> {
        match self.reader.read(MODE_BITS)? {
            0 => {
                let side = self.reader.read_usize(MEDIUM_DIMENSION_BITS)? + 1;
                Ok((side, side))
            }
            1 => {
                let w = self.reader.read_usize(SMALL_DIMENSION_BITS)? + 1;
                let h = self.reader.read_usize(SMALL_DIMENSION_BITS)? + 1;
                if w == h {
                    return Err(McoImageError::Damaged);
                }
                Ok((w, h))
            }
            2 => {
                let w = self.reader.read_usize(MEDIUM_DIMENSION_BITS)? + 1;
                let h = self.reader.read_usize(MEDIUM_DIMENSION_BITS)? + 1;
                if w == h || (w <= SMALL_DIMENSION_MAXIMUM && h <= SMALL_DIMENSION_MAXIMUM) {
                    return Err(McoImageError::Damaged);
                }
                Ok((w, h))
            }
            _ => {
                let rectangle = self.reader.bit()?;
                let w = self.reader.read_usize(BYTE_BITS)? + 1;
                let h = if rectangle {
                    self.reader.read_usize(BYTE_BITS)? + 1
                } else {
                    w
                };
                if w.max(h) <= MEDIUM_DIMENSION_MAXIMUM || (rectangle && w == h) {
                    return Err(McoImageError::Damaged);
                }
                Ok((w, h))
            }
        }
    }

    fn optional_color(&mut self) -> Result<Option<u16>, McoImageError> {
        if self.reader.bit()? {
            Ok(Some(self.color()?))
        } else {
            Ok(None)
        }
    }

    fn color(&mut self) -> Result<u16, McoImageError> {
        let stored = self.reader.read_usize(self.color_bits)?;
        palette::ref_from_stored(stored, self.profile)
    }

    fn point(&mut self) -> Result<V4AstPoint, McoImageError> {
        Ok(V4AstPoint {
            x: self.coordinate(self.width, self.x_bits)?,
            y: self.coordinate(self.height, self.y_bits)?,
        })
    }

    fn coordinate(&mut self, size: usize, bits: u32) -> Result<i32, McoImageError> {
        let code = self.reader.read_usize(bits)?;
        let overscan = margin(size) as usize;
        if code >= size + 2 * overscan {
            return Err(McoImageError::Damaged);
        }
        Ok((code as i32) - (overscan as i32))
    }

    fn translation(&mut self, short: bool) -> Result<V4AstPoint, McoImageError> {
        let short_bits = if short {
            Some(SHORT_WIDTHS[self.reader.read_usize(SHORT_SELECTOR_BITS)?])
        } else {
            None
        };
        let x = self
            .reader
            .signed_v4(short_bits.unwrap_or(self.x_bits + 1))?;
        let y = self
            .reader
            .signed_v4(short_bits.unwrap_or(self.y_bits + 1))?;
        Ok(V4AstPoint { x, y })
    }

    fn depth(&mut self) -> Result<i32, McoImageError> {
        let negative = self.reader.bit()?;
        let magnitude = (self.reader.read(self.scalar_bits)? + 1) as i32;
        Ok(if negative { -magnitude } else { magnitude })
    }

    fn consume_count(&mut self, count: usize) -> Result<(), McoImageError> {
        if count > self.remaining_figures {
            return Err(McoImageError::Unsupported);
        }
        self.remaining_figures -= count;
        Ok(())
    }

    fn consume_path_points(&mut self, count: usize) -> Result<(), McoImageError> {
        if count > self.remaining_path_points {
            return Err(McoImageError::Unsupported);
        }
        self.remaining_path_points -= count;
        Ok(())
    }

    fn consume_figure(&mut self, figure: &V4Figure, copies: usize) -> Result<(), McoImageError> {
        let cost = figure.expanded_cost(
            self.remaining_figures,
            self.remaining_text_figures,
            self.remaining_text_utf16,
            self.remaining_path_points,
        )?;
        if cost.figures > 0 && copies > self.remaining_figures / cost.figures {
            return Err(McoImageError::Unsupported);
        }
        if cost.text_figures > 0 && copies > self.remaining_text_figures / cost.text_figures {
            return Err(McoImageError::Unsupported);
        }
        if cost.text_utf16 > 0 && copies > self.remaining_text_utf16 / cost.text_utf16 {
            return Err(McoImageError::Unsupported);
        }
        if cost.path_points > 0 && copies > self.remaining_path_points / cost.path_points {
            return Err(McoImageError::Unsupported);
        }
        self.remaining_figures -= copies * cost.figures;
        self.remaining_text_figures -= copies * cost.text_figures;
        self.remaining_text_utf16 -= copies * cost.text_utf16;
        self.remaining_path_points -= copies * cost.path_points;
        Ok(())
    }

    fn validate_point(&self, point: V4AstPoint) -> Result<(), McoImageError> {
        let mx = margin(self.width);
        let my = margin(self.height);
        if point.x < -mx
            || point.x >= (self.width as i32) + mx
            || point.y < -my
            || point.y >= (self.height as i32) + my
        {
            return Err(McoImageError::Damaged);
        }
        Ok(())
    }

    fn validate_figure(&self, figure: &V4Figure) -> Result<(), McoImageError> {
        let max_dim = self.width.max(self.height);
        let style = figure.style();
        if style.stroke_width < DEFAULT_STROKE_WIDTH || usize::from(style.stroke_width) > max_dim {
            return Err(McoImageError::Damaged);
        }
        match figure {
            V4Figure::Dot { point, style } => {
                self.validate_point(*point)?;
                if style.stroke_color.is_none() {
                    return Err(McoImageError::Damaged);
                }
            }
            V4Figure::Line { start, end, .. } => {
                self.validate_point(*start)?;
                self.validate_point(*end)?;
            }
            V4Figure::Rectangle {
                first,
                second,
                third,
                ..
            }
            | V4Figure::Ellipse {
                first,
                second,
                third,
                ..
            } => {
                self.validate_point(*first)?;
                self.validate_point(*second)?;
                self.validate_point(*third)?;
                if first == second || first == third || second == third {
                    return Err(McoImageError::Damaged);
                }
            }
            V4Figure::Path { points, closed, .. } => {
                let min_points = if *closed { 3 } else { 2 };
                if points.len() < min_points {
                    return Err(McoImageError::Damaged);
                }
                for &pt in points {
                    self.validate_point(pt)?;
                }
            }
            V4Figure::Wave {
                start, end, depth, ..
            } => {
                self.validate_point(*start)?;
                self.validate_point(*end)?;
                if *depth == 0 || depth.unsigned_abs() as usize > max_dim {
                    return Err(McoImageError::Damaged);
                }
            }
            V4Figure::Text {
                origin,
                width,
                font_size,
                ..
            } => {
                self.validate_point(*origin)?;
                if let Some(area_w) = *width
                    && (area_w < 1 || usize::from(area_w) > self.width)
                {
                    return Err(McoImageError::Damaged);
                }
                if *font_size < 1 || usize::from(*font_size) > max_dim {
                    return Err(McoImageError::Damaged);
                }
            }
            V4Figure::Group { figures, .. } => {
                for child in figures {
                    self.validate_figure(child)?;
                }
            }
            V4Figure::Raster { origin, .. } => {
                self.validate_point(*origin)?;
            }
        }
        Ok(())
    }
}

fn ellipse_third(
    first: V4AstPoint,
    second: V4AstPoint,
    depth: i32,
) -> Result<V4AstPoint, McoImageError> {
    let dx = i64::from(second.x) - i64::from(first.x);
    let dy = i64::from(second.y) - i64::from(first.y);
    let squared = dx * dx + dy * dy;
    if squared <= 0 {
        return Err(McoImageError::Damaged);
    }
    let length = (squared as u64).isqrt() as i64;
    if length <= 0 || length * length != squared {
        return Err(McoImageError::Damaged);
    }
    let denominator = 2 * length;
    let numerator_x =
        (i64::from(first.x) + i64::from(second.x)) * length - 2 * dy * i64::from(depth);
    let numerator_y =
        (i64::from(first.y) + i64::from(second.y)) * length + 2 * dx * i64::from(depth);
    if numerator_x % denominator != 0 || numerator_y % denominator != 0 {
        return Err(McoImageError::Damaged);
    }
    let x = i32::try_from(numerator_x / denominator).map_err(|_| McoImageError::Damaged)?;
    let y = i32::try_from(numerator_y / denominator).map_err(|_| McoImageError::Damaged)?;
    Ok(V4AstPoint { x, y })
}

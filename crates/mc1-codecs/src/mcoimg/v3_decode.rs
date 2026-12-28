use super::{
    McoImageError, McoImageRaster,
    bits::{LsbBitReader, bit_width_v3},
    palette,
};

pub const MAXIMUM_DIMENSION: usize = 256;
pub const SCAN_COUNT: usize = 4;
pub const SMALL_DIMENSION_LIMIT: usize = 32;
pub const MEDIUM_DIMENSION_LIMIT: usize = 64;
pub const DIMENSION_MODE_BITS: u32 = 2;
pub const SQUARE_DIMENSION_BITS: u32 = 6;
pub const SMALL_DIMENSION_BITS: u32 = 5;
pub const EXTENDED_DIMENSION_BITS: u32 = 8;
pub const BYTE_BITS: u32 = 8;
pub const TRANSPARENT_FLAG: u8 = 0x80;
pub const IMPLICIT_WHITE_FLAG: u8 = 0x40;
pub const PROFILE_MASK: u8 = 0x0F;
pub const SCAN_SHIFT: u8 = 4;
pub const CONTAINER_SHIFT: u32 = 5;
pub const CONTEXT_MASK: u32 = 31;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum Container {
    Block = 0,
    CompactBlock = 1,
    BoundsBlock = 2,
    CompactBoundsBlock = 3,
    Regions = 4,
    CompactRegions = 5,
    Solid = 6,
    SolidRects = 7,
}

impl Container {
    fn from_raw(value: u32) -> Result<Self, McoImageError> {
        match value {
            0 => Ok(Self::Block),
            1 => Ok(Self::CompactBlock),
            2 => Ok(Self::BoundsBlock),
            3 => Ok(Self::CompactBoundsBlock),
            4 => Ok(Self::Regions),
            5 => Ok(Self::CompactRegions),
            6 => Ok(Self::Solid),
            7 => Ok(Self::SolidRects),
            _ => Err(McoImageError::Unsupported),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum Algorithm {
    RawGlobal = 0,
    RawLocal = 1,
    Rle = 2,
    Sparse = 3,
    BiColor = 4,
    RowRepeat = 5,
    Lz = 6,
    Quadtree = 7,
    Bitplanes = 8,
    AdaptiveBitplanes = 9,
    DirectBitplanes = 10,
    CompactRowDelta = 11,
    DirectRowDelta = 12,
    RowDelta = 13,
    VarRle = 14,
    VarSparse = 15,
}

impl Algorithm {
    fn from_raw(value: u32) -> Result<Self, McoImageError> {
        match value {
            0 => Ok(Self::RawGlobal),
            1 => Ok(Self::RawLocal),
            2 => Ok(Self::Rle),
            3 => Ok(Self::Sparse),
            4 => Ok(Self::BiColor),
            5 => Ok(Self::RowRepeat),
            6 => Ok(Self::Lz),
            7 => Ok(Self::Quadtree),
            8 => Ok(Self::Bitplanes),
            9 => Ok(Self::AdaptiveBitplanes),
            10 => Ok(Self::DirectBitplanes),
            11 => Ok(Self::CompactRowDelta),
            12 => Ok(Self::DirectRowDelta),
            13 => Ok(Self::RowDelta),
            14 => Ok(Self::VarRle),
            15 => Ok(Self::VarSparse),
            _ => Err(McoImageError::Unsupported),
        }
    }

    pub const fn is_compact(self) -> bool {
        matches!(self, Self::RawGlobal | Self::RawLocal | Self::BiColor)
    }

    pub const fn uses_background(self) -> bool {
        matches!(self, Self::Sparse | Self::VarSparse | Self::BiColor)
    }
}

#[derive(Clone, Copy)]
pub struct Bounds {
    pub x: usize,
    pub y: usize,
    pub width: usize,
    pub height: usize,
}

pub fn decode_body(body: &[u8]) -> Result<McoImageRaster, McoImageError> {
    decode_internal(body, true)
}

pub fn decode_body_without_nonce(body: &[u8]) -> Result<McoImageRaster, McoImageError> {
    decode_internal(body, false)
}

fn decode_internal(body: &[u8], has_nonce: bool) -> Result<McoImageRaster, McoImageError> {
    let offset = usize::from(has_nonce);
    if body.len() < offset + 3 {
        return Err(McoImageError::Damaged);
    }
    let header = body[offset];
    let profile = header & PROFILE_MASK;
    let scan = usize::from((header >> SCAN_SHIFT) & 3);
    let implicit_white = (header & IMPLICIT_WHITE_FLAG) != 0;
    let has_transparent = (header & TRANSPARENT_FLAG) != 0;

    let mut reader = LsbBitReader::new(body, offset + 1)?;
    let (width, height) = read_dimensions(&mut reader)?;
    let container_byte = reader.read(BYTE_BITS)?;
    let container = Container::from_raw(container_byte >> CONTAINER_SHIFT)?;
    let context = container_byte & CONTEXT_MASK;
    let is_block = (container as u8) <= (Container::CompactBoundsBlock as u8);
    let algorithm = if is_block {
        Algorithm::from_raw(context)?
    } else {
        Algorithm::RawGlobal
    };
    if (container == Container::Block && algorithm.is_compact())
        || (container == Container::CompactBlock && !algorithm.is_compact())
    {
        return Err(McoImageError::Damaged);
    }
    let requires_horizontal = container == Container::CompactBlock
        || (container as u8) >= (Container::Regions as u8)
        || (container == Container::CompactBoundsBlock && algorithm.is_compact())
        || algorithm == Algorithm::Quadtree;
    if requires_horizontal && scan != 0 {
        return Err(McoImageError::Damaged);
    }
    if implicit_white
        && (container as u8) < (Container::BoundsBlock as u8)
        && !algorithm.uses_background()
    {
        return Err(McoImageError::Damaged);
    }

    let mut decoder = Decoder {
        reader,
        width,
        height,
        profile,
        implicit_white,
    };
    let transparent_color = if has_transparent {
        Some(decoder.color()?)
    } else {
        None
    };
    let pixels = decoder.pixels(container, algorithm, scan, context as usize)?;
    decoder.reader.finish_v3()?;
    Ok(McoImageRaster::from_pixels(
        width as u16,
        height as u16,
        profile,
        &pixels,
        transparent_color,
    ))
}

fn read_dimensions(reader: &mut LsbBitReader<'_>) -> Result<(usize, usize), McoImageError> {
    match reader.read(DIMENSION_MODE_BITS)? {
        0 => {
            let side = reader.read_usize(SQUARE_DIMENSION_BITS)? + 1;
            Ok((side, side))
        }
        1 => {
            let w = reader.read_usize(SMALL_DIMENSION_BITS)? + 1;
            let h = reader.read_usize(SMALL_DIMENSION_BITS)? + 1;
            if w == h {
                return Err(McoImageError::Damaged);
            }
            Ok((w, h))
        }
        2 => {
            let w = reader.read_usize(SQUARE_DIMENSION_BITS)? + 1;
            let h = reader.read_usize(SQUARE_DIMENSION_BITS)? + 1;
            if w == h || (w <= SMALL_DIMENSION_LIMIT && h <= SMALL_DIMENSION_LIMIT) {
                return Err(McoImageError::Damaged);
            }
            Ok((w, h))
        }
        _ => {
            let rectangle = reader.bit()?;
            let w = reader.read_usize(EXTENDED_DIMENSION_BITS)? + 1;
            let h = if rectangle {
                reader.read_usize(EXTENDED_DIMENSION_BITS)? + 1
            } else {
                w
            };
            let valid = if rectangle {
                w != h && (w > MEDIUM_DIMENSION_LIMIT || h > MEDIUM_DIMENSION_LIMIT)
            } else {
                w > MEDIUM_DIMENSION_LIMIT
            };
            if !valid {
                return Err(McoImageError::Damaged);
            }
            Ok((w, h))
        }
    }
}

pub fn scan_indexes(width: usize, height: usize, scan: usize) -> Vec<usize> {
    if scan == 0 {
        return (0..(width * height)).collect();
    }
    let mut indexes = Vec::with_capacity(width * height);
    let vertical = scan == 1 || scan == 3;
    let outer = if vertical { width } else { height };
    let inner = if vertical { height } else { width };
    for major in 0..outer {
        for minor in 0..inner {
            let coordinate = if scan >= 2 && (major % 2) != 0 {
                inner - minor - 1
            } else {
                minor
            };
            indexes.push(if vertical {
                coordinate * width + major
            } else {
                major * width + coordinate
            });
        }
    }
    indexes
}

fn from_scan(linear: Vec<u16>, width: usize, height: usize, scan: usize) -> Vec<u16> {
    if scan == 0 {
        return linear;
    }
    let mut result = vec![0u16; linear.len()];
    for (position, index) in scan_indexes(width, height, scan).into_iter().enumerate() {
        result[index] = linear[position];
    }
    result
}

struct Decoder<'a> {
    reader: LsbBitReader<'a>,
    width: usize,
    height: usize,
    profile: u8,
    implicit_white: bool,
}

impl Decoder<'_> {
    fn color(&mut self) -> Result<u16, McoImageError> {
        let stored = self.reader.read_usize(palette::bits(self.profile))?;
        palette::ref_from_stored(stored, self.profile)
    }

    fn background(&mut self) -> Result<u16, McoImageError> {
        if self.implicit_white {
            Ok(palette::white_ref(self.profile))
        } else {
            self.color()
        }
    }

    fn pixels(
        &mut self,
        container: Container,
        algorithm: Algorithm,
        scan: usize,
        context: usize,
    ) -> Result<Vec<u16>, McoImageError> {
        let total = self.width * self.height;
        match container {
            Container::Block | Container::CompactBlock => {
                let linear = self.block(self.width, self.height, algorithm, scan, None, None)?;
                Ok(from_scan(linear, self.width, self.height, scan))
            }
            Container::BoundsBlock | Container::CompactBoundsBlock => {
                let bg = self.background()?;
                let bounds = self.geometry(container == Container::CompactBoundsBlock)?;
                let linear =
                    self.block(bounds.width, bounds.height, algorithm, scan, Some(bg), None)?;
                let mut result = vec![bg; total];
                self.place(linear, bounds, scan, &mut result);
                Ok(result)
            }
            Container::Regions | Container::CompactRegions => {
                self.regions(context + 1, container == Container::CompactRegions)
            }
            Container::Solid => {
                if self.implicit_white {
                    if context != 0 {
                        return Err(McoImageError::Damaged);
                    }
                    return Ok(vec![palette::white_ref(self.profile); total]);
                }
                let bits = palette::bits(self.profile);
                let low_bits = bits.min(CONTAINER_SHIFT);
                if context >= (1usize << low_bits) {
                    return Err(McoImageError::Damaged);
                }
                let high = self.reader.read_usize(bits - low_bits)?;
                let stored = context | (high << low_bits);
                let color = palette::ref_from_stored(stored, self.profile)?;
                Ok(vec![color; total])
            }
            Container::SolidRects => {
                let bg = self.background()?;
                let local = self.local_palette()?;
                let bits = bit_width_v3(local.len() - 1);
                let count = context + (self.reader.read_usize(1)? << CONTAINER_SHIFT) + 1;
                let mut result = vec![bg; total];
                for _ in 0..count {
                    let bounds = self.geometry(true)?;
                    let index = self.reader.read_usize(bits)?;
                    let &color = local.get(index).ok_or(McoImageError::Damaged)?;
                    for row in 0..bounds.height {
                        let start = (bounds.y + row) * self.width + bounds.x;
                        result[start..(start + bounds.width)].fill(color);
                    }
                }
                Ok(result)
            }
        }
    }

    fn regions(&mut self, count: usize, compact: bool) -> Result<Vec<u16>, McoImageError> {
        let bg = self.background()?;
        let common = compact && self.reader.bit()?;
        let delta = compact && self.reader.bit()?;
        let shared = compact && self.reader.bit()?;
        let mut common_algorithm = Algorithm::RawGlobal;
        let mut common_scan = 0usize;
        let mut hybrid = false;
        if common {
            let algorithm_id = self.reader.read(5)?;
            hybrid = algorithm_id == CONTEXT_MASK;
            let resolved_id = if hybrid {
                self.reader.read(5)?
            } else {
                algorithm_id
            };
            common_algorithm = Algorithm::from_raw(resolved_id)?;
            common_scan = if common_algorithm.is_compact() {
                0
            } else {
                self.reader.read_usize(2)?
            };
        }
        let shared_palette = if shared {
            Some(self.local_palette()?)
        } else {
            None
        };
        let mut result = vec![bg; self.width * self.height];
        let mut previous: Option<Bounds> = None;
        for _ in 0..count {
            let bounds = match previous {
                Some(prev) if delta => self.delta_geometry(prev)?,
                _ => self.geometry(compact)?,
            };
            previous = Some(bounds);
            let individual = if hybrid { self.reader.bit()? } else { !common };
            let algorithm = if individual {
                Algorithm::from_raw(self.reader.read(5)?)?
            } else {
                common_algorithm
            };
            let scan = if individual {
                if algorithm.is_compact() {
                    0
                } else {
                    self.reader.read_usize(2)?
                }
            } else {
                common_scan
            };
            let linear = self.block(
                bounds.width,
                bounds.height,
                algorithm,
                scan,
                Some(bg),
                shared_palette.as_deref(),
            )?;
            self.place(linear, bounds, scan, &mut result);
        }
        Ok(result)
    }

    fn geometry(&mut self, compact: bool) -> Result<Bounds, McoImageError> {
        let x = self.reader.read_usize(if compact {
            bit_width_v3(self.width - 1)
        } else {
            8
        })?;
        let y = self.reader.read_usize(if compact {
            bit_width_v3(self.height - 1)
        } else {
            8
        })?;
        if x >= self.width || y >= self.height {
            return Err(McoImageError::Damaged);
        }
        let rect_width = self.reader.read_usize(if compact {
            bit_width_v3(self.width - x - 1)
        } else {
            8
        })? + 1;
        let rect_height = self.reader.read_usize(if compact {
            bit_width_v3(self.height - y - 1)
        } else {
            8
        })? + 1;
        if x + rect_width > self.width || y + rect_height > self.height {
            return Err(McoImageError::Damaged);
        }
        Ok(Bounds {
            x,
            y,
            width: rect_width,
            height: rect_height,
        })
    }

    fn delta_geometry(&mut self, previous: Bounds) -> Result<Bounds, McoImageError> {
        let dx = self.reader.signed_v3()?;
        let dy = self.reader.signed_v3()?;
        let dw = self.reader.signed_v3()?;
        let dh = self.reader.signed_v3()?;

        let x = (previous.x as i64)
            .checked_add(dx)
            .ok_or(McoImageError::Damaged)?;
        let y = (previous.y as i64)
            .checked_add(dy)
            .ok_or(McoImageError::Damaged)?;
        let w = (previous.width as i64)
            .checked_add(dw)
            .ok_or(McoImageError::Damaged)?;
        let h = (previous.height as i64)
            .checked_add(dh)
            .ok_or(McoImageError::Damaged)?;

        if x < 0 || y < 0 || w <= 0 || h <= 0 {
            return Err(McoImageError::Damaged);
        }
        let (x, y, w, h) = (x as usize, y as usize, w as usize, h as usize);
        if x.checked_add(w).is_none_or(|end| end > self.width)
            || y.checked_add(h).is_none_or(|end| end > self.height)
        {
            return Err(McoImageError::Damaged);
        }
        Ok(Bounds {
            x,
            y,
            width: w,
            height: h,
        })
    }

    fn place(&self, linear: Vec<u16>, bounds: Bounds, scan: usize, result: &mut [u16]) {
        let pixels = from_scan(linear, bounds.width, bounds.height, scan);
        for row in 0..bounds.height {
            let dst = (bounds.y + row) * self.width + bounds.x;
            let src = row * bounds.width;
            result[dst..(dst + bounds.width)].copy_from_slice(&pixels[src..(src + bounds.width)]);
        }
    }

    fn local_palette(&mut self) -> Result<Vec<u16>, McoImageError> {
        let size = palette::count(self.profile);
        let (count, descriptor) = if size <= 64 {
            if self.reader.bit()? {
                (0usize, Some(self.reader.read(2)?))
            } else {
                (
                    self.reader.read_usize(palette::bits(self.profile))? + 1,
                    None,
                )
            }
        } else {
            match self.reader.prefix(4)? {
                0 => (self.reader.read_usize(6)? + 1, None),
                1 => (self.reader.read_usize(6)? + 65, None),
                2 => (self.reader.read_usize(8)? + 129, None),
                3 => (self.reader.read_usize(7)? + 385, None),
                _ => (0, Some(self.reader.read(2)?)),
            }
        };

        let stored_refs = if let Some(desc) = descriptor {
            self.palette_descriptor(desc, size)?
        } else {
            if count > size {
                return Err(McoImageError::Damaged);
            }
            let bits = palette::bits(self.profile);
            let mut refs = Vec::with_capacity(count);
            for _ in 0..count {
                refs.push(self.reader.read_usize(bits)?);
            }
            refs
        };

        if stored_refs.is_empty() || stored_refs.len() > size {
            return Err(McoImageError::Damaged);
        }
        let mut seen = [false; 512];
        let mut resolved = Vec::with_capacity(stored_refs.len());
        for stored in stored_refs {
            if stored >= size || seen[stored] {
                return Err(McoImageError::Damaged);
            }
            seen[stored] = true;
            resolved.push(palette::ref_from_stored(stored, self.profile)?);
        }
        Ok(resolved)
    }

    fn palette_length(&mut self) -> Result<usize, McoImageError> {
        let size = palette::count(self.profile);
        if size <= 64 {
            return Ok(self.reader.read_usize(palette::bits(self.profile))? + 1);
        }
        let prefix = self.reader.prefix(2)?;
        if prefix == 0 {
            return Ok(self.reader.read_usize(6)? + 1);
        }
        if prefix == 1 {
            return Ok(self.reader.read_usize(6)? + 65);
        }
        if size <= 128 {
            return Err(McoImageError::Damaged);
        }
        let count = self.reader.read_usize(bit_width_v3(size - 129))? + 129;
        if count > size {
            return Err(McoImageError::Damaged);
        }
        Ok(count)
    }

    fn palette_descriptor(
        &mut self,
        descriptor: u32,
        size: usize,
    ) -> Result<Vec<usize>, McoImageError> {
        let mut refs = Vec::new();
        match descriptor {
            0 => {
                for r in 0..size {
                    if self.reader.bit()? {
                        refs.push(r);
                    }
                }
            }
            1 => {
                let count = self.palette_length()?;
                if count > size {
                    return Err(McoImageError::Damaged);
                }
                let first = self.reader.read_usize(palette::bits(self.profile))?;
                if first >= size {
                    return Err(McoImageError::Damaged);
                }
                refs.push(first);
                while refs.len() < count {
                    let delta = usize::try_from(self.reader.compact_v3()?)
                        .map_err(|_| McoImageError::Damaged)?;
                    let next = refs[refs.len() - 1]
                        .checked_add(delta)
                        .and_then(|v| v.checked_add(1))
                        .ok_or(McoImageError::Damaged)?;
                    if next >= size {
                        return Err(McoImageError::Damaged);
                    }
                    refs.push(next);
                }
            }
            2 => {
                let runs = self.reader.range_v3(size - 1)? + 1;
                let mut previous_end: isize = -1;
                for _ in 0..runs {
                    let start = self.reader.read_usize(palette::bits(self.profile))?;
                    let length = usize::try_from(self.reader.compact_v3()?)
                        .ok()
                        .and_then(|v| v.checked_add(1))
                        .ok_or(McoImageError::Damaged)?;
                    let end = start
                        .checked_add(length)
                        .and_then(|v| v.checked_sub(1))
                        .ok_or(McoImageError::Damaged)?;
                    if (start as isize) <= previous_end
                        || end >= size
                        || refs.len().saturating_add(length) > size
                    {
                        return Err(McoImageError::Damaged);
                    }
                    refs.extend(start..=end);
                    previous_end = end as isize;
                }
            }
            _ => {
                if self.profile != palette::DYNAMIC_512_PROFILE {
                    return Err(McoImageError::Damaged);
                }
                return if !self.reader.bit()? {
                    self.bank_bitmap()
                } else {
                    self.ordered_banks()
                };
            }
        }
        Ok(refs)
    }

    fn bank_bitmap(&mut self) -> Result<Vec<usize>, McoImageError> {
        let bank_mask = self.reader.read(8)?;
        if bank_mask == 0 {
            return Err(McoImageError::Damaged);
        }
        let mut refs = Vec::new();
        for bank in 0..8usize {
            if (bank_mask & (1 << bank)) == 0 {
                continue;
            }
            let before = refs.len();
            for offset in 0..64usize {
                if self.reader.bit()? {
                    refs.push((bank << 6) | offset);
                }
            }
            if refs.len() == before {
                return Err(McoImageError::Damaged);
            }
        }
        Ok(refs)
    }

    fn ordered_banks(&mut self) -> Result<Vec<usize>, McoImageError> {
        let count = self.palette_length()?;
        if !self.reader.bit()? {
            if count > 64 {
                return Err(McoImageError::Damaged);
            }
            let bank = self.reader.read_usize(3)?;
            let mut refs = Vec::with_capacity(count);
            for _ in 0..count {
                refs.push((bank << 6) | self.reader.read_usize(6)?);
            }
            return Ok(refs);
        }
        let mask = self.reader.read(8)?;
        let mut banks = [0usize; 8];
        let mut bank_count = 0usize;
        for b in 0..8usize {
            if (mask & (1 << b)) != 0 {
                banks[bank_count] = b;
                bank_count += 1;
            }
        }
        if bank_count <= 1 || count > bank_count * 64 {
            return Err(McoImageError::Damaged);
        }
        let bank_bits = bit_width_v3(bank_count - 1);
        let mut used_mask = 0u8;
        let mut refs = Vec::with_capacity(count);
        for _ in 0..count {
            let index = self.reader.read_usize(bank_bits)?;
            if index >= bank_count {
                return Err(McoImageError::Damaged);
            }
            used_mask |= 1u8 << index;
            refs.push((banks[index] << 6) | self.reader.read_usize(6)?);
        }
        if used_mask.count_ones() as usize != bank_count {
            return Err(McoImageError::Damaged);
        }
        Ok(refs)
    }

    fn block(
        &mut self,
        width: usize,
        height: usize,
        algorithm: Algorithm,
        scan: usize,
        inherited_bg: Option<u16>,
        shared_palette: Option<&[u16]>,
    ) -> Result<Vec<u16>, McoImageError> {
        let count = width * height;
        let row_length = if scan == 1 || scan == 3 {
            height
        } else {
            width
        };
        if shared_palette.is_some()
            && matches!(
                algorithm,
                Algorithm::RawGlobal | Algorithm::DirectBitplanes | Algorithm::DirectRowDelta
            )
        {
            return Err(McoImageError::Damaged);
        }
        if algorithm == Algorithm::RawGlobal {
            let mut out = Vec::with_capacity(count);
            for _ in 0..count {
                out.push(self.color()?);
            }
            return Ok(out);
        }
        if algorithm == Algorithm::BiColor {
            let bg = match inherited_bg {
                Some(c) => c,
                None => self.background()?,
            };
            let fg = if let Some(pal) = shared_palette {
                let idx = self.reader.read_usize(bit_width_v3(pal.len() - 1))?;
                let &c = pal.get(idx).ok_or(McoImageError::Damaged)?;
                if c == bg {
                    return Err(McoImageError::Damaged);
                }
                c
            } else {
                self.color()?
            };
            let mut out = Vec::with_capacity(count);
            for _ in 0..count {
                out.push(if self.reader.bit()? { fg } else { bg });
            }
            return Ok(out);
        }
        if matches!(
            algorithm,
            Algorithm::DirectBitplanes | Algorithm::DirectRowDelta
        ) {
            let grayscale = matches!(self.profile, 6..=8);
            if !grayscale && self.profile < palette::FIRST_DYNAMIC_PROFILE {
                return Err(McoImageError::Damaged);
            }
            let pal = palette::profile_references(self.profile);
            if algorithm == Algorithm::DirectBitplanes {
                return self.bitplanes(count, pal, true);
            }
            let raw = self.compact_rows(
                count,
                row_length,
                palette::bits(self.profile),
                pal.len() - 1,
                grayscale,
            )?;
            return map_local(&raw, pal);
        }

        let bg = if matches!(algorithm, Algorithm::Sparse | Algorithm::VarSparse) {
            Some(match inherited_bg {
                Some(c) => c,
                None => self.background()?,
            })
        } else {
            None
        };
        let owned_palette;
        let pal = match shared_palette {
            Some(p) => p,
            None => {
                owned_palette = self.local_palette()?;
                &owned_palette
            }
        };
        let bits = bit_width_v3(pal.len() - 1);
        match algorithm {
            Algorithm::RawLocal => {
                let mut raw = Vec::with_capacity(count);
                for _ in 0..count {
                    raw.push(self.reader.read_usize(bits)?);
                }
                map_local(&raw, pal)
            }
            Algorithm::Rle | Algorithm::VarRle => {
                self.rle(count, pal, algorithm == Algorithm::VarRle)
            }
            Algorithm::Sparse | Algorithm::VarSparse => {
                let bg = bg.ok_or(McoImageError::Damaged)?;
                if shared_palette.is_none() && pal.contains(&bg) {
                    return Err(McoImageError::Damaged);
                }
                self.sparse(count, pal, bg, algorithm == Algorithm::VarSparse)
            }
            Algorithm::Lz => self.lz(count, pal),
            Algorithm::Quadtree => {
                if scan != 0 {
                    return Err(McoImageError::Damaged);
                }
                let mut pixels = vec![pal[0]; count];
                self.quadtree(
                    &mut pixels,
                    width,
                    Bounds {
                        x: 0,
                        y: 0,
                        width,
                        height,
                    },
                    pal,
                )?;
                Ok(pixels)
            }
            Algorithm::Bitplanes | Algorithm::AdaptiveBitplanes => {
                self.bitplanes(count, pal, algorithm == Algorithm::AdaptiveBitplanes)
            }
            Algorithm::RowRepeat => {
                let raw = self.repeat_rows(count, row_length, bits)?;
                map_local(&raw, pal)
            }
            Algorithm::RowDelta => {
                let raw = self.legacy_rows(count, row_length, bits, pal.len() - 1)?;
                map_local(&raw, pal)
            }
            Algorithm::CompactRowDelta => {
                let raw = self.compact_rows(count, row_length, bits, pal.len() - 1, false)?;
                map_local(&raw, pal)
            }
            _ => Err(McoImageError::Damaged),
        }
    }

    fn rle(
        &mut self,
        count: usize,
        pal: &[u16],
        variable: bool,
    ) -> Result<Vec<u16>, McoImageError> {
        let bits = bit_width_v3(pal.len() - 1);
        let mut result = Vec::with_capacity(count);
        while result.len() < count {
            let index = self.reader.read_usize(bits)?;
            let remaining = count - result.len();
            let length = if variable {
                usize::try_from(self.reader.var_uint_v3()?).map_err(|_| McoImageError::Damaged)?
            } else {
                self.reader.bounded_v3(remaining - 1)? + 1
            };
            let &color = pal.get(index).ok_or(McoImageError::Damaged)?;
            if length == 0 || length > remaining {
                return Err(McoImageError::Damaged);
            }
            result.extend(std::iter::repeat_n(color, length));
        }
        Ok(result)
    }

    fn sparse(
        &mut self,
        count: usize,
        pal: &[u16],
        bg: u16,
        variable: bool,
    ) -> Result<Vec<u16>, McoImageError> {
        let bits = bit_width_v3(pal.len() - 1);
        let segments = if variable {
            usize::try_from(self.reader.var_uint_v3()?).map_err(|_| McoImageError::Damaged)?
        } else {
            self.reader.bounded_v3(count - 1)? + 1
        };
        if segments == 0 || segments > count {
            return Err(McoImageError::Damaged);
        }
        let mut result = vec![bg; count];
        let mut position = 0usize;
        for _ in 0..segments {
            if position >= count {
                return Err(McoImageError::Damaged);
            }
            let skip = if variable {
                usize::try_from(self.reader.var_uint_v3()?).map_err(|_| McoImageError::Damaged)?
            } else {
                self.reader.bounded_v3(count - position - 1)?
            };
            position = position.checked_add(skip).ok_or(McoImageError::Damaged)?;
            if position >= count {
                return Err(McoImageError::Damaged);
            }
            let index = self.reader.read_usize(bits)?;
            let length = if variable {
                usize::try_from(self.reader.var_uint_v3()?).map_err(|_| McoImageError::Damaged)?
            } else {
                self.reader.bounded_v3(count - position - 1)? + 1
            };
            let &color = pal.get(index).ok_or(McoImageError::Damaged)?;
            if color == bg || length == 0 || length > count - position {
                return Err(McoImageError::Damaged);
            }
            result[position..(position + length)].fill(color);
            position += length;
        }
        Ok(result)
    }

    fn lz(&mut self, count: usize, pal: &[u16]) -> Result<Vec<u16>, McoImageError> {
        const MINIMUM_MATCH: usize = 3;
        let bits = bit_width_v3(pal.len() - 1);
        let mut result = Vec::with_capacity(count);
        while result.len() < count {
            if self.reader.bit()? {
                let remaining = count - result.len();
                if result.is_empty() || remaining < MINIMUM_MATCH {
                    return Err(McoImageError::Damaged);
                }
                let distance = self.reader.range_v3(result.len() - 1)? + 1;
                let length = self.reader.range_v3(remaining - MINIMUM_MATCH)? + MINIMUM_MATCH;
                for _ in 0..length {
                    let value = result[result.len() - distance];
                    result.push(value);
                }
            } else {
                let length = self.reader.range_v3(count - result.len() - 1)? + 1;
                for _ in 0..length {
                    let index = self.reader.read_usize(bits)?;
                    let &color = pal.get(index).ok_or(McoImageError::Damaged)?;
                    result.push(color);
                }
            }
        }
        Ok(result)
    }

    fn quadtree(
        &mut self,
        pixels: &mut [u16],
        stride: usize,
        bounds: Bounds,
        pal: &[u16],
    ) -> Result<(), McoImageError> {
        if self.reader.bit()? {
            let index = self.reader.read_usize(bit_width_v3(pal.len() - 1))?;
            let &color = pal.get(index).ok_or(McoImageError::Damaged)?;
            for row in 0..bounds.height {
                let start = (bounds.y + row) * stride + bounds.x;
                pixels[start..(start + bounds.width)].fill(color);
            }
            return Ok(());
        }
        if bounds.width <= 1 && bounds.height <= 1 {
            return Err(McoImageError::Damaged);
        }
        let widths: &[usize] = if bounds.width == 1 {
            &[1]
        } else {
            &[bounds.width / 2, bounds.width - bounds.width / 2]
        };
        let heights: &[usize] = if bounds.height == 1 {
            &[1]
        } else {
            &[bounds.height / 2, bounds.height - bounds.height / 2]
        };
        let mut y = bounds.y;
        for &h in heights {
            let mut x = bounds.x;
            for &w in widths {
                self.quadtree(
                    pixels,
                    stride,
                    Bounds {
                        x,
                        y,
                        width: w,
                        height: h,
                    },
                    pal,
                )?;
                x += w;
            }
            y += h;
        }
        Ok(())
    }

    fn bitplanes(
        &mut self,
        count: usize,
        pal: &[u16],
        adaptive: bool,
    ) -> Result<Vec<u16>, McoImageError> {
        let mut pixels = vec![0usize; count];
        let planes = bit_width_v3(pal.len() - 1);
        for bit in 0..planes {
            if !self.reader.bit()? {
                for pixel in &mut pixels {
                    *pixel |= self.reader.read_usize(1)? << bit;
                }
            } else if !adaptive {
                self.bitplane_runs(&mut pixels, bit, false)?;
            } else {
                let prefix = self.reader.prefix(2)?;
                if prefix < 2 {
                    self.bitplane_runs(&mut pixels, bit, prefix == 1)?;
                    continue;
                }
                let mode = self.reader.read(2)?;
                if mode == 1 || mode == 3 {
                    for pixel in &mut pixels {
                        *pixel |= 1usize << bit;
                    }
                }
                if mode == 2 || mode == 3 {
                    self.sparse_bitplane(&mut pixels, bit, mode == 2)?;
                }
            }
        }
        map_local(&pixels, pal)
    }

    fn bitplane_runs(
        &mut self,
        pixels: &mut [usize],
        bit: u32,
        short: bool,
    ) -> Result<(), McoImageError> {
        let mut value = self.reader.read(1)?;
        let mut position = 0usize;
        while position < pixels.len() {
            let remaining = pixels.len() - position;
            let length = if short {
                self.short_run(remaining)?
            } else {
                self.reader.range_v3(remaining - 1)? + 1
            };
            if value != 0 {
                for pixel in &mut pixels[position..(position + length)] {
                    *pixel |= 1usize << bit;
                }
            }
            position += length;
            value ^= 1;
        }
        Ok(())
    }

    fn short_run(&mut self, remaining: usize) -> Result<usize, McoImageError> {
        for length in 1..=3usize {
            if remaining < length {
                return Err(McoImageError::Damaged);
            }
            if !self.reader.bit()? {
                return Ok(length);
            }
        }
        let extra = remaining.checked_sub(4).ok_or(McoImageError::Damaged)?;
        Ok(self.reader.range_v3(extra)? + 4)
    }

    fn sparse_bitplane(
        &mut self,
        pixels: &mut [usize],
        bit: u32,
        value: bool,
    ) -> Result<(), McoImageError> {
        let count = self.reader.range_v3(pixels.len() - 1)? + 1;
        let mut previous: isize = -1;
        for index in 0..count {
            let max_gap = (pixels.len() as isize) - previous - ((count - index - 1) as isize) - 2;
            let max_gap = usize::try_from(max_gap).map_err(|_| McoImageError::Damaged)?;
            let position = (previous + 1 + (self.reader.range_v3(max_gap)? as isize)) as usize;
            if value {
                pixels[position] |= 1usize << bit;
            } else {
                pixels[position] &= !(1usize << bit);
            }
            previous = position as isize;
        }
        Ok(())
    }

    fn row_value(&mut self, bits: u32, maximum: usize) -> Result<usize, McoImageError> {
        let value = self.reader.read_usize(bits)?;
        if value > maximum {
            return Err(McoImageError::Damaged);
        }
        Ok(value)
    }

    fn predictor(
        &mut self,
        row: usize,
        virtual_row: bool,
        enabled: bool,
    ) -> Result<usize, McoImageError> {
        let value = if !enabled || !self.reader.bit()? {
            0
        } else {
            self.reader.read_usize(1)? + 1
        };
        if row == 0 && virtual_row && value != 0 {
            return Err(McoImageError::Damaged);
        }
        Ok(value)
    }

    fn repeat_rows(
        &mut self,
        count: usize,
        row_length: usize,
        bits: u32,
    ) -> Result<Vec<usize>, McoImageError> {
        let mut pixels = vec![0usize; count];
        for cell in &mut pixels[..row_length] {
            *cell = self.reader.read_usize(bits)?;
        }
        for row in 1..(count / row_length) {
            if self.reader.bit()? {
                copy_row(&mut pixels, row, row_length, 0, false);
            } else {
                let start = row * row_length;
                for cell in &mut pixels[start..(start + row_length)] {
                    *cell = self.reader.read_usize(bits)?;
                }
            }
        }
        Ok(pixels)
    }

    fn compact_rows(
        &mut self,
        count: usize,
        row_length: usize,
        value_bits: u32,
        maximum: usize,
        residuals: bool,
    ) -> Result<Vec<usize>, McoImageError> {
        let virtual_row = self.reader.bit()?;
        let mut pixels = vec![0usize; count];
        if !virtual_row {
            for cell in &mut pixels[..row_length] {
                *cell = self.row_value(value_bits, maximum)?;
            }
        }
        let rows = count / row_length;
        let mut row = if virtual_row { 0 } else { 1 };
        while row < rows {
            let start = row * row_length;
            let op = self.reader.read(3)?;
            if op == 0 || op == 6 {
                let repeats = if op == 0 {
                    1
                } else {
                    let max_extra = rows
                        .checked_sub(row)
                        .and_then(|v| v.checked_sub(2))
                        .ok_or(McoImageError::Damaged)?;
                    self.reader.range_v3(max_extra)? + 2
                };
                for index in row..(row + repeats) {
                    copy_row(&mut pixels, index, row_length, 0, virtual_row);
                }
                row += repeats;
                continue;
            }
            if op == 1 {
                for x in 0..row_length {
                    pixels[start + x] = self.row_value(value_bits, maximum)?;
                }
                row += 1;
                continue;
            }
            let prediction = self.predictor(row, virtual_row, true)?;
            copy_row(&mut pixels, row, row_length, prediction, virtual_row);
            if op == 7 {
                row += 1;
                continue;
            }
            let residual = residuals && self.reader.bit()?;
            let positions = self.compact_positions(op, row_length)?;
            if op == 3 {
                let &first = positions.first().ok_or(McoImageError::Damaged)?;
                let base = predicted(&pixels, row, first, row_length, prediction, virtual_row);
                let value = self.compact_value(value_bits, maximum, base, residual)?;
                for x in positions {
                    pixels[start + x] = value;
                }
            } else {
                for x in positions {
                    let base = predicted(&pixels, row, x, row_length, prediction, virtual_row);
                    pixels[start + x] = self.compact_value(value_bits, maximum, base, residual)?;
                }
            }
            row += 1;
        }
        Ok(pixels)
    }

    fn compact_positions(
        &mut self,
        op: u32,
        row_length: usize,
    ) -> Result<Vec<usize>, McoImageError> {
        let mut positions = Vec::new();
        if op == 2 || op == 3 {
            let count = self.reader.range_v3(row_length - 1)? + 1;
            let mut previous: isize = -1;
            for index in 0..count {
                let max_gap = (row_length as isize) - previous - ((count - index - 1) as isize) - 2;
                let max_gap = usize::try_from(max_gap).map_err(|_| McoImageError::Damaged)?;
                let x = (previous + 1 + (self.reader.range_v3(max_gap)? as isize)) as usize;
                positions.push(x);
                previous = x as isize;
            }
        } else if op == 4 {
            let count = self.reader.range_v3(row_length - 1)? + 1;
            let mut previous_end = 0usize;
            for index in 0..count {
                let remaining = count - index - 1;
                let max_start_gap = row_length
                    .checked_sub(previous_end)
                    .and_then(|v| v.checked_sub(remaining))
                    .and_then(|v| v.checked_sub(1))
                    .ok_or(McoImageError::Damaged)?;
                let start = previous_end + self.reader.range_v3(max_start_gap)?;
                let max_len_extra = row_length
                    .checked_sub(start)
                    .and_then(|v| v.checked_sub(remaining))
                    .and_then(|v| v.checked_sub(1))
                    .ok_or(McoImageError::Damaged)?;
                let length = self.reader.range_v3(max_len_extra)? + 1;
                positions.extend(start..(start + length));
                previous_end = start + length;
            }
        } else if op == 5 {
            let start = self.reader.range_v3(row_length - 1)?;
            let span = self.reader.range_v3(row_length - start - 1)? + 1;
            for offset in 0..span {
                if self.reader.bit()? {
                    positions.push(start + offset);
                }
            }
            if positions.is_empty() {
                return Err(McoImageError::Damaged);
            }
        } else {
            return Err(McoImageError::Damaged);
        }
        Ok(positions)
    }

    fn compact_value(
        &mut self,
        bits: u32,
        maximum: usize,
        base: usize,
        residual: bool,
    ) -> Result<usize, McoImageError> {
        if !residual {
            return self.row_value(bits, maximum);
        }
        let code = self
            .reader
            .compact_v3()?
            .checked_add(1)
            .ok_or(McoImageError::Damaged)?;
        let delta: i64 = if (code & 1) == 1 {
            i64::try_from((code / 2) + 1).map_err(|_| McoImageError::Damaged)?
        } else {
            -i64::try_from(code / 2).map_err(|_| McoImageError::Damaged)?
        };
        let value = (base as i64)
            .checked_add(delta)
            .ok_or(McoImageError::Damaged)?;
        if value < 0 || value > (maximum as i64) {
            return Err(McoImageError::Damaged);
        }
        Ok(value as usize)
    }

    fn legacy_rows(
        &mut self,
        count: usize,
        row_length: usize,
        value_bits: u32,
        maximum: usize,
    ) -> Result<Vec<usize>, McoImageError> {
        let virtual_row = self.reader.bit()?;
        let shifted = self.reader.bit()?;
        let mut pixels = vec![0usize; count];
        if !virtual_row {
            for cell in &mut pixels[..row_length] {
                *cell = self.row_value(value_bits, maximum)?;
            }
        }
        let row_count = count / row_length;
        let mut row = if virtual_row { 0 } else { 1 };
        while row < row_count {
            let start = row * row_length;
            let op = self.reader.read(2)?;
            if op == 0 {
                for x in 0..row_length {
                    pixels[start + x] = self.row_value(value_bits, maximum)?;
                }
            } else if op == 1 {
                copy_row(&mut pixels, row, row_length, 0, virtual_row);
            } else if op == 2 {
                let prediction = self.predictor(row, virtual_row, shifted)?;
                copy_row(&mut pixels, row, row_length, prediction, virtual_row);
                let changes = self.reader.read_usize(bit_width_v3(row_length))?;
                if changes > row_length {
                    return Err(McoImageError::Damaged);
                }
                let mut previous: isize = -1;
                let pos_bits = bit_width_v3(row_length - 1);
                for _ in 0..changes {
                    let x = self.reader.read_usize(pos_bits)?;
                    if x >= row_length || (x as isize) <= previous {
                        return Err(McoImageError::Damaged);
                    }
                    pixels[start + x] = self.row_value(value_bits, maximum)?;
                    previous = x as isize;
                }
            } else {
                let extended = self.reader.read(2)?;
                if extended == 3 {
                    let max_extra = row_count
                        .checked_sub(row)
                        .and_then(|v| v.checked_sub(2))
                        .ok_or(McoImageError::Damaged)?;
                    let repeats = self.reader.range_v3(max_extra)? + 2;
                    for index in row..(row + repeats) {
                        copy_row(&mut pixels, index, row_length, 0, virtual_row);
                    }
                    row += repeats;
                    continue;
                }
                let prediction = self.predictor(row, virtual_row, shifted)?;
                copy_row(&mut pixels, row, row_length, prediction, virtual_row);
                if extended == 1 {
                    self.legacy_segments(&mut pixels, start, row_length, value_bits, maximum)?;
                    row += 1;
                    continue;
                }
                let positions = self.legacy_positions(row_length)?;
                if extended == 2 {
                    let value = self.row_value(value_bits, maximum)?;
                    for x in positions {
                        pixels[start + x] = value;
                    }
                } else {
                    for x in positions {
                        pixels[start + x] = self.row_value(value_bits, maximum)?;
                    }
                }
            }
            row += 1;
        }
        Ok(pixels)
    }

    fn legacy_positions(&mut self, row_length: usize) -> Result<Vec<usize>, McoImageError> {
        let mut positions = Vec::new();
        for x in 0..row_length {
            if self.reader.bit()? {
                positions.push(x);
            }
        }
        if positions.is_empty() {
            return Err(McoImageError::Damaged);
        }
        Ok(positions)
    }

    fn legacy_segments(
        &mut self,
        pixels: &mut [usize],
        start: usize,
        row_length: usize,
        bits: u32,
        maximum: usize,
    ) -> Result<(), McoImageError> {
        let position_bits = bit_width_v3(row_length - 1);
        let segments = self.reader.read_usize(position_bits)? + 1;
        let mut previous_end: isize = -1;
        for _ in 0..segments {
            let x = self.reader.read_usize(position_bits)?;
            let length = self.reader.read_usize(position_bits)? + 1;
            if (x as isize) <= previous_end || x + length > row_length {
                return Err(McoImageError::Damaged);
            }
            for offset in x..(x + length) {
                pixels[start + offset] = self.row_value(bits, maximum)?;
            }
            previous_end = (x + length - 1) as isize;
        }
        Ok(())
    }
}

fn predicted(
    pixels: &[usize],
    row: usize,
    x: usize,
    row_length: usize,
    predictor: usize,
    virtual_row: bool,
) -> usize {
    if row == 0 && virtual_row {
        return 0;
    }
    let previous_x = match predictor {
        1 => (x + row_length - 1) % row_length,
        2 => (x + 1) % row_length,
        _ => x,
    };
    pixels[(row - 1) * row_length + previous_x]
}

fn copy_row(
    pixels: &mut [usize],
    row: usize,
    row_length: usize,
    predictor: usize,
    virtual_row: bool,
) {
    for x in 0..row_length {
        let value = predicted(pixels, row, x, row_length, predictor, virtual_row);
        pixels[row * row_length + x] = value;
    }
}

fn map_local(indexes: &[usize], pal: &[u16]) -> Result<Vec<u16>, McoImageError> {
    let mut out = Vec::with_capacity(indexes.len());
    for &idx in indexes {
        let &color = pal.get(idx).ok_or(McoImageError::Damaged)?;
        out.push(color);
    }
    Ok(out)
}

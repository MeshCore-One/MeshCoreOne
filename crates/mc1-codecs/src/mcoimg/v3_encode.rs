use std::collections::BTreeMap;

use crate::media::encode_base91;

use super::{
    McoImageError, McoImageRaster,
    bits::{LsbBitWriter, bit_width_v3},
    palette,
    v3_decode::{
        Algorithm, BYTE_BITS, Bounds, CONTAINER_SHIFT, CONTEXT_MASK, Container,
        DIMENSION_MODE_BITS, EXTENDED_DIMENSION_BITS, IMPLICIT_WHITE_FLAG, MAXIMUM_DIMENSION,
        MEDIUM_DIMENSION_LIMIT, SCAN_COUNT, SCAN_SHIFT, SMALL_DIMENSION_BITS,
        SMALL_DIMENSION_LIMIT, SQUARE_DIMENSION_BITS, TRANSPARENT_FLAG, scan_indexes,
    },
};

const MAXIMUM_BACKGROUND_CANDIDATES: usize = 4;

pub fn encode(image: &McoImageRaster, nonce: u8) -> Result<Vec<u8>, McoImageError> {
    let width = usize::from(image.width);
    let height = usize::from(image.height);
    if !(1..=MAXIMUM_DIMENSION).contains(&width)
        || !(1..=MAXIMUM_DIMENSION).contains(&height)
        || image.profile >= palette::PROFILE_COUNT
    {
        return Err(McoImageError::Damaged);
    }
    let pixels = image.unpack_pixels()?;
    if pixels.len() != width * height {
        return Err(McoImageError::Damaged);
    }
    for &pixel in &pixels {
        let _ = palette::stored_from_ref(pixel, image.profile)?;
    }
    if let Some(transparent) = image.transparent_color {
        let _ = palette::stored_from_ref(transparent, image.profile)?;
    }

    let mut counts = BTreeMap::<u16, usize>::new();
    for &pixel in &pixels {
        *counts.entry(pixel).or_insert(0) += 1;
    }
    let palette_colors: Vec<u16> = counts.keys().copied().collect();

    if palette_colors.len() == 1 {
        let color_ref = palette_colors[0];
        let stored = palette::stored_from_ref(color_ref, image.profile)?;
        let implicit = color_ref == palette::white_ref(image.profile);
        let mut writer = preamble(
            image,
            nonce,
            0,
            implicit,
            Container::Solid,
            if implicit {
                0
            } else {
                (stored as u32) & CONTEXT_MASK
            },
        )?;
        if !implicit {
            let remaining_bits = palette::bits(image.profile).saturating_sub(CONTAINER_SHIFT);
            writer.write((stored as u32) >> CONTAINER_SHIFT, remaining_bits);
        }
        return Ok(writer.into_bytes());
    }

    let mut candidates = Vec::<Vec<u8>>::new();
    let full_bounds = Bounds {
        x: 0,
        y: 0,
        width,
        height,
    };
    add_block_candidates(image, nonce, &pixels, full_bounds, None, &mut candidates)?;

    let mut backgrounds = palette_colors;
    backgrounds.sort_by(|a, b| counts[b].cmp(&counts[a]));
    backgrounds.truncate(MAXIMUM_BACKGROUND_CANDIDATES);

    for background in backgrounds {
        for scan in 0..SCAN_COUNT {
            let linear: Vec<u16> = scan_indexes(width, height, scan)
                .into_iter()
                .map(|i| pixels[i])
                .collect();
            let implicit = background == palette::white_ref(image.profile);
            let mut writer = preamble(
                image,
                nonce,
                scan,
                implicit,
                Container::Block,
                Algorithm::Sparse as u32,
            )?;
            if !implicit {
                write_color(background, image.profile, &mut writer)?;
            }
            write_sparse(&linear, background, image.profile, &mut writer)?;
            candidates.push(writer.into_bytes());
        }

        let (mut min_x, mut max_x) = (usize::MAX, 0usize);
        let (mut min_y, mut max_y) = (usize::MAX, 0usize);
        for (index, &pixel) in pixels.iter().enumerate() {
            if pixel != background {
                let x = index % width;
                let y = index / width;
                min_x = min_x.min(x);
                max_x = max_x.max(x);
                min_y = min_y.min(y);
                max_y = max_y.max(y);
            }
        }
        if min_x > max_x {
            continue;
        }
        let bounds = Bounds {
            x: min_x,
            y: min_y,
            width: max_x - min_x + 1,
            height: max_y - min_y + 1,
        };
        if bounds.width * bounds.height == pixels.len() {
            continue;
        }
        let mut cropped = Vec::with_capacity(bounds.width * bounds.height);
        for y in min_y..=max_y {
            let row_start = y * width;
            cropped.extend_from_slice(&pixels[(row_start + min_x)..=(row_start + max_x)]);
        }
        add_block_candidates(
            image,
            nonce,
            &cropped,
            bounds,
            Some(background),
            &mut candidates,
        )?;
    }

    candidates
        .into_iter()
        .min_by(|lhs, rhs| {
            lhs.len()
                .cmp(&rhs.len())
                .then_with(|| encode_base91(lhs).len().cmp(&encode_base91(rhs).len()))
        })
        .ok_or(McoImageError::Damaged)
}

fn add_block_candidates(
    image: &McoImageRaster,
    nonce: u8,
    pixels: &[u16],
    bounds: Bounds,
    background: Option<u16>,
    candidates: &mut Vec<Vec<u8>>,
) -> Result<(), McoImageError> {
    let width = usize::from(image.width);
    let height = usize::from(image.height);
    let algorithms = [
        Algorithm::RawGlobal,
        Algorithm::RawLocal,
        Algorithm::Rle,
        Algorithm::RowRepeat,
    ];
    let implicit = background == Some(palette::white_ref(image.profile));

    for algorithm in algorithms {
        let scan_limit = if algorithm.is_compact() {
            1
        } else {
            SCAN_COUNT
        };
        for scan in 0..scan_limit {
            let linear: Vec<u16> = scan_indexes(bounds.width, bounds.height, scan)
                .into_iter()
                .map(|i| pixels[i])
                .collect();
            let container = if background.is_some() {
                Container::CompactBoundsBlock
            } else if algorithm.is_compact() {
                Container::CompactBlock
            } else {
                Container::Block
            };
            let mut writer = preamble(image, nonce, scan, implicit, container, algorithm as u32)?;
            if let Some(bg) = background {
                if !implicit {
                    write_color(bg, image.profile, &mut writer)?;
                }
                writer.write(bounds.x as u32, bit_width_v3(width - 1));
                writer.write(bounds.y as u32, bit_width_v3(height - 1));
                writer.write(
                    (bounds.width - 1) as u32,
                    bit_width_v3(width - bounds.x - 1),
                );
                writer.write(
                    (bounds.height - 1) as u32,
                    bit_width_v3(height - bounds.y - 1),
                );
            }
            let row_length = if scan == 1 || scan == 3 {
                bounds.height
            } else {
                bounds.width
            };
            write_block(&linear, image.profile, algorithm, row_length, &mut writer)?;
            candidates.push(writer.into_bytes());
        }
    }
    Ok(())
}

fn preamble(
    image: &McoImageRaster,
    nonce: u8,
    scan: usize,
    implicit: bool,
    container: Container,
    context: u32,
) -> Result<LsbBitWriter, McoImageError> {
    let mut writer = LsbBitWriter::default();
    writer.write(u32::from(nonce), BYTE_BITS);
    let header = u32::from(image.profile)
        | ((scan as u32) << SCAN_SHIFT)
        | if implicit {
            u32::from(IMPLICIT_WHITE_FLAG)
        } else {
            0
        }
        | if image.transparent_color.is_some() {
            u32::from(TRANSPARENT_FLAG)
        } else {
            0
        };
    writer.write(header, BYTE_BITS);
    write_dimensions(
        usize::from(image.width),
        usize::from(image.height),
        &mut writer,
    );
    writer.write(((container as u32) << CONTAINER_SHIFT) | context, BYTE_BITS);
    if let Some(transparent) = image.transparent_color {
        write_color(transparent, image.profile, &mut writer)?;
    }
    Ok(writer)
}

fn write_dimensions(width: usize, height: usize, writer: &mut LsbBitWriter) {
    if width == height && width <= MEDIUM_DIMENSION_LIMIT {
        writer.write(0, DIMENSION_MODE_BITS);
        writer.write((width - 1) as u32, SQUARE_DIMENSION_BITS);
    } else if width <= SMALL_DIMENSION_LIMIT && height <= SMALL_DIMENSION_LIMIT {
        writer.write(1, DIMENSION_MODE_BITS);
        writer.write((width - 1) as u32, SMALL_DIMENSION_BITS);
        writer.write((height - 1) as u32, SMALL_DIMENSION_BITS);
    } else if width <= MEDIUM_DIMENSION_LIMIT && height <= MEDIUM_DIMENSION_LIMIT {
        writer.write(2, DIMENSION_MODE_BITS);
        writer.write((width - 1) as u32, SQUARE_DIMENSION_BITS);
        writer.write((height - 1) as u32, SQUARE_DIMENSION_BITS);
    } else {
        writer.write(3, DIMENSION_MODE_BITS);
        writer.write(u32::from(width != height), 1);
        writer.write((width - 1) as u32, EXTENDED_DIMENSION_BITS);
        if width != height {
            writer.write((height - 1) as u32, EXTENDED_DIMENSION_BITS);
        }
    }
}

fn write_color(color: u16, profile: u8, writer: &mut LsbBitWriter) -> Result<(), McoImageError> {
    let stored = palette::stored_from_ref(color, profile)?;
    writer.write(stored as u32, palette::bits(profile));
    Ok(())
}

fn write_palette(pal: &[u16], profile: u8, writer: &mut LsbBitWriter) -> Result<(), McoImageError> {
    let len = pal.len();
    if palette::count(profile) <= 64 {
        writer.write(0, 1);
        writer.write((len - 1) as u32, palette::bits(profile));
    } else if len <= 64 {
        writer.write(0, 1);
        writer.write((len - 1) as u32, 6);
    } else if len <= 128 {
        writer.write(1, 2);
        writer.write((len - 65) as u32, 6);
    } else if len <= 384 {
        writer.write(3, 3);
        writer.write((len - 129) as u32, 8);
    } else {
        writer.write(7, 4);
        writer.write((len - 385) as u32, 7);
    }
    for &color in pal {
        write_color(color, profile, writer)?;
    }
    Ok(())
}

fn write_block(
    pixels: &[u16],
    profile: u8,
    algorithm: Algorithm,
    row_length: usize,
    writer: &mut LsbBitWriter,
) -> Result<(), McoImageError> {
    if algorithm == Algorithm::RawGlobal {
        for &color in pixels {
            write_color(color, profile, writer)?;
        }
        return Ok(());
    }
    let mut present = [false; 512];
    for &c in pixels {
        present[usize::from(c)] = true;
    }
    let mut pal = Vec::new();
    let mut local_index = [0u16; 512];
    for (ref_val, &used) in present.iter().enumerate() {
        if used {
            local_index[ref_val] = pal.len() as u16;
            pal.push(ref_val as u16);
        }
    }
    write_palette(&pal, profile, writer)?;
    let indexes: Vec<usize> = pixels
        .iter()
        .map(|&c| usize::from(local_index[usize::from(c)]))
        .collect();
    let bits = bit_width_v3(pal.len() - 1);
    match algorithm {
        Algorithm::Rle => {
            let mut position = 0usize;
            while position < indexes.len() {
                let mut end = position + 1;
                while end < indexes.len() && indexes[end] == indexes[position] {
                    end += 1;
                }
                writer.write(indexes[position] as u32, bits);
                writer.bounded(end - position - 1, indexes.len() - position - 1);
                position = end;
            }
        }
        Algorithm::RowRepeat => {
            let row_count = indexes.len() / row_length;
            for row in 0..row_count {
                let start = row * row_length;
                let same = row > 0
                    && indexes[start..(start + row_length)] == indexes[(start - row_length)..start];
                if row > 0 {
                    writer.write(u32::from(same), 1);
                }
                if !same {
                    for &index in &indexes[start..(start + row_length)] {
                        writer.write(index as u32, bits);
                    }
                }
            }
        }
        _ => {
            for index in indexes {
                writer.write(index as u32, bits);
            }
        }
    }
    Ok(())
}

fn write_sparse(
    pixels: &[u16],
    background: u16,
    profile: u8,
    writer: &mut LsbBitWriter,
) -> Result<(), McoImageError> {
    let mut present = [false; 512];
    for &c in pixels {
        if c != background {
            present[usize::from(c)] = true;
        }
    }
    let mut pal = Vec::new();
    let mut local_index = [0u16; 512];
    for (ref_val, &used) in present.iter().enumerate() {
        if used {
            local_index[ref_val] = pal.len() as u16;
            pal.push(ref_val as u16);
        }
    }
    write_palette(&pal, profile, writer)?;
    let mut runs = Vec::<(usize, usize, u16)>::new();
    let mut position = 0usize;
    while position < pixels.len() {
        if pixels[position] == background {
            position += 1;
            continue;
        }
        let mut end = position + 1;
        while end < pixels.len() && pixels[end] == pixels[position] {
            end += 1;
        }
        runs.push((position, end - position, pixels[position]));
        position = end;
    }
    writer.bounded(runs.len() - 1, pixels.len() - 1);
    let bits = bit_width_v3(pal.len() - 1);
    position = 0;
    for (start, length, color) in runs {
        writer.bounded(start - position, pixels.len() - position - 1);
        writer.write(u32::from(local_index[usize::from(color)]), bits);
        writer.bounded(length - 1, pixels.len() - start - 1);
        position = start + length;
    }
    Ok(())
}

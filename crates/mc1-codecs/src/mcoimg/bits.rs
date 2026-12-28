use super::McoImageError;

const BITS_PER_BYTE: usize = 8;
const VARUINT_MAX_BYTES: usize = 5;
const VARUINT_PAYLOAD_BITS: u32 = 7;
const VARUINT_PAYLOAD_MASK: u64 = 0x7F;
const VARUINT_CONTINUATION: u64 = 0x80;

pub const fn bit_width_v3(value: usize) -> u32 {
    if value == 0 {
        0
    } else {
        usize::BITS - value.leading_zeros()
    }
}

pub const fn bit_width_v4(maximum: usize) -> u32 {
    if maximum == 0 {
        1
    } else {
        usize::BITS - maximum.leading_zeros()
    }
}

pub struct LsbBitReader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> LsbBitReader<'a> {
    pub fn new(bytes: &'a [u8], byte_offset: usize) -> Result<Self, McoImageError> {
        let pos = byte_offset
            .checked_mul(BITS_PER_BYTE)
            .ok_or(McoImageError::Damaged)?;
        if byte_offset > bytes.len() {
            return Err(McoImageError::Damaged);
        }
        Ok(Self { bytes, pos })
    }

    pub fn remaining(&self) -> usize {
        self.bytes
            .len()
            .saturating_mul(BITS_PER_BYTE)
            .saturating_sub(self.pos)
    }

    pub fn read(&mut self, bits: u32) -> Result<u32, McoImageError> {
        if bits > 32 {
            return Err(McoImageError::Damaged);
        }
        let bit_count = bits as usize;
        if bit_count > self.remaining() {
            return Err(McoImageError::Damaged);
        }
        let mut value = 0u32;
        for shift in 0..bits {
            let bit = (self.bytes[self.pos / BITS_PER_BYTE] >> (self.pos % BITS_PER_BYTE)) & 1;
            value |= u32::from(bit) << shift;
            self.pos += 1;
        }
        Ok(value)
    }

    pub fn read_usize(&mut self, bits: u32) -> Result<usize, McoImageError> {
        Ok(self.read(bits)? as usize)
    }

    pub fn bit(&mut self) -> Result<bool, McoImageError> {
        Ok(self.read(1)? != 0)
    }

    pub fn prefix(&mut self, limit: usize) -> Result<usize, McoImageError> {
        for length in 0..limit {
            if !self.bit()? {
                return Ok(length);
            }
        }
        Ok(limit)
    }

    pub fn var_uint_v3(&mut self) -> Result<u64, McoImageError> {
        let mut result = 0u64;
        for index in 0..VARUINT_MAX_BYTES {
            let byte = u64::from(self.read(8)?);
            result |= (byte & VARUINT_PAYLOAD_MASK) << (index as u32 * VARUINT_PAYLOAD_BITS);
            if (byte & VARUINT_CONTINUATION) == 0 {
                return Ok(result);
            }
        }
        Err(McoImageError::Damaged)
    }

    pub fn var_uint_v4(&mut self) -> Result<u64, McoImageError> {
        let mut result = 0u64;
        for index in 0..VARUINT_MAX_BYTES {
            let byte = u64::from(self.read(8)?);
            let payload = byte & VARUINT_PAYLOAD_MASK;
            result |= payload << (index as u32 * VARUINT_PAYLOAD_BITS);
            if (byte & VARUINT_CONTINUATION) == 0 {
                if index > 0 && payload == 0 {
                    return Err(McoImageError::Damaged);
                }
                return Ok(result);
            }
        }
        Err(McoImageError::Damaged)
    }

    pub fn compact_v3(&mut self) -> Result<u64, McoImageError> {
        match self.prefix(3)? {
            0 => Ok(u64::from(self.read(2)?)),
            1 => Ok(u64::from(self.read(4)?) + 4),
            2 => Ok(u64::from(self.read(8)?) + 20),
            _ => self.var_uint_v3(),
        }
    }

    pub fn compact_v4(&mut self) -> Result<u64, McoImageError> {
        if !self.bit()? {
            return Ok(u64::from(self.read(2)?));
        }
        if !self.bit()? {
            return Ok(u64::from(self.read(4)?) + 4);
        }
        if !self.bit()? {
            return Ok(u64::from(self.read(8)?) + 20);
        }
        let value = self.var_uint_v4()?;
        if value <= 275 {
            return Err(McoImageError::Damaged);
        }
        Ok(value)
    }

    pub fn range_v3(&mut self, maximum: usize) -> Result<usize, McoImageError> {
        let value = if maximum <= 7 {
            u64::from(self.read(bit_width_v3(maximum))?)
        } else {
            self.compact_v3()?
        };
        let value = usize::try_from(value).map_err(|_| McoImageError::Damaged)?;
        if value > maximum {
            return Err(McoImageError::Damaged);
        }
        Ok(value)
    }

    pub fn bounded_v3(&mut self, maximum: usize) -> Result<usize, McoImageError> {
        if maximum <= 7 {
            return self.range_v3(maximum);
        }
        let value = match self.prefix(3)? {
            0 => usize::try_from(self.read(2)?).map_err(|_| McoImageError::Damaged)?,
            1 => (self.read(4)? as usize) + 4,
            2 => (self.read(8)? as usize) + 20,
            _ => {
                let extra = maximum.checked_sub(276).ok_or(McoImageError::Damaged)?;
                (self.read(bit_width_v3(extra))? as usize) + 276
            }
        };
        if value > maximum {
            return Err(McoImageError::Damaged);
        }
        Ok(value)
    }

    pub fn signed_v3(&mut self) -> Result<i64, McoImageError> {
        let encoded = self.compact_v3()?;
        if (encoded & 1) == 0 {
            i64::try_from(encoded / 2).map_err(|_| McoImageError::Damaged)
        } else {
            let mag = (encoded / 2)
                .checked_add(1)
                .and_then(|v| i64::try_from(v).ok())
                .ok_or(McoImageError::Damaged)?;
            Ok(-mag)
        }
    }

    pub fn signed_v4(&mut self, bits: u32) -> Result<i32, McoImageError> {
        let value = self.read(bits)?;
        if (value & 1) == 0 {
            i32::try_from(value >> 1).map_err(|_| McoImageError::Damaged)
        } else {
            let mag = i32::try_from((value >> 1) + 1).map_err(|_| McoImageError::Damaged)?;
            Ok(-mag)
        }
    }

    pub fn read_bytes(&mut self, count: usize) -> Result<Vec<u8>, McoImageError> {
        if count > self.remaining() / BITS_PER_BYTE {
            return Err(McoImageError::Damaged);
        }
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            out.push(self.read(8)? as u8);
        }
        Ok(out)
    }

    pub fn finish_v3(&mut self) -> Result<(), McoImageError> {
        let padding = (BITS_PER_BYTE - (self.pos % BITS_PER_BYTE)) % BITS_PER_BYTE;
        if self.read(padding as u32)? != 0 || self.remaining() != 0 {
            return Err(McoImageError::Damaged);
        }
        Ok(())
    }

    pub fn finish_byte_v4(&mut self) -> Result<(), McoImageError> {
        let remainder = self.pos % BITS_PER_BYTE;
        if remainder != 0 && self.read((BITS_PER_BYTE - remainder) as u32)? != 0 {
            return Err(McoImageError::Damaged);
        }
        Ok(())
    }
}

#[derive(Default)]
pub struct LsbBitWriter {
    bytes: Vec<u8>,
    pos: usize,
}

impl LsbBitWriter {
    pub fn write(&mut self, value: u32, bits: u32) {
        for shift in 0..bits {
            if self.pos.is_multiple_of(BITS_PER_BYTE) {
                self.bytes.push(0);
            }
            let bit = ((value >> shift) & 1) as u8;
            let idx = self.pos / BITS_PER_BYTE;
            self.bytes[idx] |= bit << (self.pos % BITS_PER_BYTE);
            self.pos += 1;
        }
    }

    pub fn var_uint(&mut self, mut value: usize) {
        loop {
            let mut byte = (value & 0x7F) as u32;
            value >>= 7;
            if value != 0 {
                byte |= 0x80;
            }
            self.write(byte, 8);
            if value == 0 {
                break;
            }
        }
    }

    pub fn compact(&mut self, value: usize) {
        match value {
            0..=3 => {
                self.write(0, 1);
                self.write(value as u32, 2);
            }
            4..=19 => {
                self.write(1, 2);
                self.write((value - 4) as u32, 4);
            }
            20..=275 => {
                self.write(3, 3);
                self.write((value - 20) as u32, 8);
            }
            _ => {
                self.write(7, 3);
                self.var_uint(value);
            }
        }
    }

    pub fn bounded(&mut self, value: usize, maximum: usize) {
        if maximum <= 7 {
            self.write(value as u32, bit_width_v3(maximum));
        } else if value <= 275 {
            self.compact(value);
        } else {
            self.write(7, 3);
            self.write((value - 276) as u32, bit_width_v3(maximum - 276));
        }
    }

    pub fn into_bytes(self) -> Vec<u8> {
        self.bytes
    }
}

pub struct MsbBitReader<'a> {
    bytes: &'a [u8],
    limit: usize,
    offset: usize,
}

impl<'a> MsbBitReader<'a> {
    pub fn new(bytes: &'a [u8], bit_length: usize) -> Result<Self, McoImageError> {
        let max_bits = bytes
            .len()
            .checked_mul(BITS_PER_BYTE)
            .ok_or(McoImageError::Damaged)?;
        if bit_length > max_bits {
            return Err(McoImageError::Damaged);
        }
        Ok(Self {
            bytes,
            limit: bit_length,
            offset: 0,
        })
    }

    pub fn remaining(&self) -> usize {
        self.limit.saturating_sub(self.offset)
    }

    pub fn read(&mut self, count: u32) -> Result<u32, McoImageError> {
        if count > 32 || (count as usize) > self.remaining() {
            return Err(McoImageError::Damaged);
        }
        let mut value = 0u32;
        for _ in 0..count {
            let bit = (self.bytes[self.offset / BITS_PER_BYTE]
                >> (BITS_PER_BYTE - 1 - (self.offset % BITS_PER_BYTE)))
                & 1;
            value = (value << 1) | u32::from(bit);
            self.offset += 1;
        }
        Ok(value)
    }

    pub fn bit(&mut self) -> Result<bool, McoImageError> {
        Ok(self.read(1)? != 0)
    }

    pub fn header_field(&mut self) -> Result<u32, McoImageError> {
        let value = self.read(3)?;
        if value == 7 {
            Ok(7 + self.read(8)?)
        } else {
            Ok(value)
        }
    }
}

use super::{
    McoImageError,
    bits::MsbBitReader,
    text_models::{GENERATION, MODELS, PUNCTUATION, TextModel},
};

const VERSION: u32 = 1;
const LANGUAGE_BITS: u32 = 3;
const LANGUAGE_ESCAPE: u32 = 7;
const GLOBAL_LANGUAGE_NONE: u32 = 255;
const SYMBOL_BITS: u32 = 5;
const EXTENDED_BITS: u32 = 3;
const BYTE_BITS: u32 = 8;
const RAW_PADDING_BITS: u32 = 4;
const PREDICTION_COUNT: usize = 4;
const SPACE: u32 = 0x20;
const LINE_FEED: u32 = 0x0A;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Context {
    Start,
    Punctuation,
    Symbol,
}

struct Decoder<'a> {
    reader: MsbBitReader<'a>,
    language_a: usize,
    language_b: Option<usize>,
    language: usize,
    context: Context,
    previous: Option<u32>,
    shift: bool,
    capitals: bool,
    output: String,
}

pub fn decode(data: &[u8], bit_length: usize) -> Result<String, McoImageError> {
    let mut decoder = Decoder {
        reader: MsbBitReader::new(data, bit_length)?,
        language_a: 0,
        language_b: None,
        language: 0,
        context: Context::Start,
        previous: None,
        shift: false,
        capitals: false,
        output: String::new(),
    };
    decoder.decode()
}

impl Decoder<'_> {
    fn decode(&mut self) -> Result<String, McoImageError> {
        if self.reader.header_field()? != VERSION {
            return Err(McoImageError::Unsupported);
        }
        let generation = self.reader.header_field()?;
        let first = self.reader.read(LANGUAGE_BITS)?;
        let second = self.reader.read(LANGUAGE_BITS)?;
        if first == LANGUAGE_ESCAPE {
            if second == 1 {
                if self.reader.read(RAW_PADDING_BITS)? != 0
                    || !self.reader.remaining().is_multiple_of(BYTE_BITS as usize)
                {
                    return Err(McoImageError::Damaged);
                }
                let byte_count = self.reader.remaining() / (BYTE_BITS as usize);
                return self.utf8(byte_count);
            }
            if second != 0 {
                return Err(McoImageError::Damaged);
            }
            self.language_a = self.reader.read(BYTE_BITS)? as usize;
            let partner = self.reader.read(BYTE_BITS)?;
            self.language_b = (partner != GLOBAL_LANGUAGE_NONE).then_some(partner as usize);
        } else {
            self.language_a = first as usize;
            self.language_b = (second != LANGUAGE_ESCAPE).then_some(second as usize);
        }
        if self.language_a >= MODELS.len()
            || self.language_b.is_some_and(|lang| lang >= MODELS.len())
        {
            return Err(McoImageError::Damaged);
        }
        if generation != GENERATION {
            return Err(McoImageError::Unsupported);
        }
        self.language = self.language_a;
        while self.reader.remaining() > 0 {
            self.token()?;
        }
        if self.shift {
            return Err(McoImageError::Damaged);
        }
        Ok(std::mem::take(&mut self.output))
    }

    fn token(&mut self) -> Result<(), McoImageError> {
        let model = MODELS[self.language];
        match self.token_prefix()? {
            0 => {
                let rank = self.top4_rank()?;
                let symbol_idx = match self.context {
                    Context::Start => usize::from(model.start[rank]),
                    Context::Punctuation => usize::from(model.punctuation_start[rank]),
                    Context::Symbol => {
                        let prev = self.previous.ok_or(McoImageError::Damaged)?;
                        let idx = model.symbol_index(prev).ok_or(McoImageError::Damaged)?;
                        let offset = idx * PREDICTION_COUNT + rank;
                        usize::from(*model.top4.get(offset).ok_or(McoImageError::Damaged)?)
                    }
                };
                let rune = model.symbol_at(symbol_idx).ok_or(McoImageError::Damaged)?;
                self.emit(rune, model)
            }
            1 => {
                let index = self.reader.read(SYMBOL_BITS)? as usize;
                let &rune = model.primary.get(index).ok_or(McoImageError::Damaged)?;
                self.emit(rune, model)
            }
            2 => {
                self.require_no_shift()?;
                let index = self.reader.read(SYMBOL_BITS)? as usize;
                let &rune = PUNCTUATION.get(index).ok_or(McoImageError::Damaged)?;
                self.append(rune)?;
                if rune == LINE_FEED {
                    self.reset();
                } else if rune == SPACE {
                    if self.context != Context::Symbol {
                        self.reset();
                    }
                } else {
                    self.context = Context::Punctuation;
                    self.previous = None;
                }
                Ok(())
            }
            3 => {
                let index = self.reader.read(SYMBOL_BITS)? as usize;
                let &rune = model.extension.get(index).ok_or(McoImageError::Damaged)?;
                self.emit(rune, model)
            }
            4 => {
                if self.shift {
                    return Err(McoImageError::Damaged);
                }
                self.shift = true;
                Ok(())
            }
            5 => {
                self.require_no_shift()?;
                let partner = self.language_b.ok_or(McoImageError::Damaged)?;
                if self.language != self.language_a && self.language != partner {
                    return Err(McoImageError::Damaged);
                }
                self.language = if self.language == self.language_a {
                    partner
                } else {
                    self.language_a
                };
                self.reset();
                Ok(())
            }
            _ => self.extended(),
        }
    }

    fn token_prefix(&mut self) -> Result<usize, McoImageError> {
        for count in 0..6 {
            if !self.reader.bit()? {
                return Ok(count);
            }
        }
        Ok(6)
    }

    fn top4_rank(&mut self) -> Result<usize, McoImageError> {
        if !self.reader.bit()? {
            return Ok(0);
        }
        if !self.reader.bit()? {
            return Ok(1);
        }
        Ok(if self.reader.bit()? { 3 } else { 2 })
    }

    fn extended(&mut self) -> Result<(), McoImageError> {
        self.require_no_shift()?;
        match self.reader.read(EXTENDED_BITS)? {
            0 => {
                let next = self.reader.read(BYTE_BITS)? as usize;
                if next >= MODELS.len() {
                    return Err(McoImageError::Damaged);
                }
                self.language = next;
                self.reset();
                Ok(())
            }
            1 => {
                self.reset();
                Ok(())
            }
            2 => {
                let count = (self.reader.read(SYMBOL_BITS)? as usize) + 1;
                let text = self.utf8(count)?;
                self.output.push_str(&text);
                self.reset();
                Ok(())
            }
            3 => {
                self.capitals = !self.capitals;
                Ok(())
            }
            _ => Err(McoImageError::Damaged),
        }
    }

    fn emit(&mut self, rune: u32, model: &TextModel) -> Result<(), McoImageError> {
        let uppercase = model.uppercase_of(rune);
        if self.shift && uppercase.is_none() {
            return Err(McoImageError::Damaged);
        }
        let emitted = match uppercase {
            Some(upper) if self.capitals != self.shift => upper,
            _ => rune,
        };
        self.append(emitted)?;
        self.context = Context::Symbol;
        self.previous = Some(rune);
        self.shift = false;
        Ok(())
    }

    fn append(&mut self, rune: u32) -> Result<(), McoImageError> {
        let ch = char::from_u32(rune).ok_or(McoImageError::Damaged)?;
        self.output.push(ch);
        Ok(())
    }

    fn utf8(&mut self, count: usize) -> Result<String, McoImageError> {
        if count > self.reader.remaining() / (BYTE_BITS as usize) {
            return Err(McoImageError::Damaged);
        }
        let mut bytes = Vec::with_capacity(count);
        for _ in 0..count {
            bytes.push(self.reader.read(BYTE_BITS)? as u8);
        }
        String::from_utf8(bytes).map_err(|_| McoImageError::Damaged)
    }

    fn require_no_shift(&self) -> Result<(), McoImageError> {
        if self.shift {
            return Err(McoImageError::Damaged);
        }
        Ok(())
    }

    fn reset(&mut self) {
        self.context = Context::Start;
        self.previous = None;
    }
}

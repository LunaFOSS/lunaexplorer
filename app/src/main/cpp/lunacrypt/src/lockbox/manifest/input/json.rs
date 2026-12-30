// Adapted from LunaLockbox CLI 7ddc5b1, GPL-3.0-only.
use std::io::{BufRead, Read};

use lunalockbox::{Error, MAX_PATH, MAX_TAG_BYTES, Result};
use serde::Deserialize;
use zeroize::Zeroizing;

use super::{MAX_LINE, MAX_TAGS, Row};

pub(super) enum Layout {
    Lines,
    Array,
    Map,
}

impl Layout {
    pub(super) fn open(input: &mut impl BufRead) -> Result<Self> {
        let mut json = Json {
            input,
            lines: false,
        };
        let layout = match json.peek()? {
            Some(b'[') => Self::Array,
            Some(b'{') => Self::Map,
            _ => return Err(Error::InvalidInput),
        };
        input.consume(1);
        Ok(layout)
    }

    pub(super) fn next(&self, input: &mut impl BufRead, number: &mut u64) -> Result<Option<Row>> {
        let mut json = Json {
            input,
            lines: matches!(self, Self::Lines),
        };
        *number += 1;
        if json.lines {
            while json.eat(b'\n')? {
                *number += 1;
            }
            if json.peek()?.is_none() {
                return Ok(None);
            }
            let row = json.row()?;
            if !json.eat(b'\n')? && json.peek()?.is_some() {
                return Err(Error::InvalidInput);
            }
            return Ok(Some(row));
        }

        let map = matches!(self, Self::Map);
        if json.eat(if map { b'}' } else { b']' })? {
            if json.peek()?.is_some() {
                return Err(Error::InvalidInput);
            }
            return Ok(None);
        }
        if *number > 1 {
            json.require(b',')?;
        }
        if map {
            let path = json.string(MAX_PATH)?;
            json.require(b':')?;
            Ok(Some((path, json.labels()?)))
        } else {
            json.row().map(Some)
        }
    }
}

struct Json<'a, R> {
    input: &'a mut R,
    lines: bool,
}

impl<R: BufRead> Json<'_, R> {
    fn peek(&mut self) -> Result<Option<u8>> {
        let mut skipped = 0;
        loop {
            let bytes = self.input.fill_buf()?;
            let n = bytes
                .iter()
                .take_while(|&&b| matches!(b, b' ' | b'\t' | b'\r') || (!self.lines && b == b'\n'))
                .count();
            skipped += n;
            if skipped > MAX_LINE {
                return Err(Error::TooLarge);
            }
            let byte = bytes.get(n).copied();
            self.input.consume(n);
            if byte.is_some() || n == 0 {
                return Ok(byte);
            }
        }
    }

    fn eat(&mut self, token: u8) -> Result<bool> {
        if self.peek()? == Some(token) {
            self.input.consume(1);
            return Ok(true);
        }
        Ok(false)
    }

    fn require(&mut self, token: u8) -> Result<()> {
        self.eat(token)?.then_some(()).ok_or(Error::InvalidInput)
    }

    fn string(&mut self, limit: usize) -> Result<String> {
        if self.peek()? != Some(b'"') {
            return Err(Error::InvalidInput);
        }
        // One decoded ASCII byte can occupy six bytes as a Unicode escape.
        let bounded = self.input.take((6 * limit + 2) as u64);
        let mut decoder = serde_json::Deserializer::from_reader(bounded);
        let text = String::deserialize(&mut decoder).map_err(|e| {
            if e.is_io() {
                Error::Unavailable
            } else {
                Error::InvalidInput
            }
        })?;
        if text.len() > limit {
            return Err(Error::TooLarge);
        }
        Ok(text)
    }

    fn labels(&mut self) -> Result<Vec<String>> {
        self.require(b'[')?;
        let mut labels = Zeroizing::new(Vec::new());
        let mut budget = super::super::MAX_METADATA;
        while !self.eat(b']')? {
            if labels.len() == MAX_TAGS {
                return Err(Error::TooLarge);
            }
            if !labels.is_empty() {
                self.require(b',')?;
            }
            labels.push(self.string(MAX_TAG_BYTES)?);
            budget = budget
                .checked_sub(labels.last().ok_or(Error::InvalidInput)?.capacity() + 64)
                .ok_or(Error::TooLarge)?;
        }
        Ok(std::mem::take(&mut *labels))
    }

    fn row(&mut self) -> Result<Row> {
        self.require(b'{')?;
        let mut path = None;
        let mut tags = None;
        for i in 0..2 {
            if i != 0 {
                self.require(b',')?;
            }
            let key = self.string(4)?;
            self.require(b':')?;
            match key.as_str() {
                "path" if path.is_none() => path = Some(self.string(MAX_PATH)?),
                "tags" if tags.is_none() => tags = Some(self.labels()?),
                _ => return Err(Error::InvalidInput),
            }
        }
        self.require(b'}')?;
        path.zip(tags).ok_or(Error::InvalidInput)
    }
}

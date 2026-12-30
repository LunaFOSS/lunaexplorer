// Adapted from LunaLockbox CLI 7ddc5b1, GPL-3.0-only.
use super::{
    Emit, INVALID_MANIFEST, NativeResult, PATH, PLAN_TOO_LARGE, open, regular, require_unchanged,
};
use lunalockbox::{Error, Result, parse_tag_list};
use std::{
    fs::{File, Metadata},
    io::{self, BufRead, BufReader, Read},
    os::unix::fs::MetadataExt,
    path::Path,
};
use zeroize::{Zeroize, Zeroizing};

mod json;
type Row = (String, Vec<String>);
const MAX_TAGS: usize = u16::MAX as usize;
const MAX_LINE: usize = 1024 * 1024;

struct Reader<'a> {
    file: File,
    emit: &'a Emit<'a>,
    error: Option<i32>,
    bytes: u64,
}

impl Read for Reader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if let Err(code) = (self.emit)(&[], 0) {
            self.error = Some(code);
            return Err(io::ErrorKind::Other.into());
        }
        let n = self.file.read(buf)?;
        self.bytes += n as u64;
        Ok(n)
    }
}

pub(super) struct Manifest<'a> {
    base: &'a File,
    path: &'a str,
    pub(super) before: Metadata,
    reader: BufReader<Reader<'a>>,
    rows: Rows,
    number: u64,
    rows_left: usize,
    paths_left: usize,
}

impl<'a> Manifest<'a> {
    pub(super) fn new(base: &'a File, path: &'a str, emit: &'a Emit<'a>) -> NativeResult<Self> {
        if !path.starts_with('/') {
            return Err(INVALID_MANIFEST);
        }
        let (parent, name) = super::export::outside_parent(path).map_err(|_| INVALID_MANIFEST)?;
        let file = regular(&parent, name).map_err(|_| INVALID_MANIFEST)?;
        let before = file.metadata().map_err(|_| INVALID_MANIFEST)?;
        if before.nlink() != 1 {
            return Err(INVALID_MANIFEST);
        }
        let ext = Path::new(path)
            .extension()
            .and_then(|s| s.to_str())
            .unwrap_or("");
        let mut reader = BufReader::with_capacity(
            64 * 1024,
            Reader {
                file,
                emit,
                error: None,
                bytes: 0,
            },
        );
        let rows = Rows::new(ext, &mut reader)
            .map_err(|_| reader.get_ref().error.unwrap_or(INVALID_MANIFEST))?;
        Ok(Self {
            base,
            path,
            before,
            reader,
            rows,
            number: 0,
            rows_left: 8 * 1024 * 1024,
            paths_left: lunalockbox::MAX_PATH_BYTES,
        })
    }

    pub(super) fn recheck(&self) -> io::Result<()> {
        require_unchanged(&self.before, &open(self.base, self.path, PATH)?)
    }

    pub(super) fn next(&mut self) -> NativeResult<Option<Zeroizing<Row>>> {
        let result = self
            .rows
            .next(&mut self.reader, &mut self.number)
            .map(|row| row.map(Zeroizing::new));
        let reader = self.reader.get_ref();
        if let Some(error) = reader.error {
            return Err(error);
        }
        if !matches!(result, Ok(None)) {
            (reader.emit)(&[], self.number)?;
            if let Ok(Some(row)) = &result {
                self.rows_left = self.rows_left.checked_sub(1).ok_or(PLAN_TOO_LARGE)?;
                self.paths_left = self
                    .paths_left
                    .checked_sub(row.0.len())
                    .ok_or(PLAN_TOO_LARGE)?;
            }
            return result.map_err(|error| match error {
                Error::TooLarge => PLAN_TOO_LARGE,
                _ => INVALID_MANIFEST,
            });
        }
        (reader.emit)(&[], 0)?;
        if reader.bytes != self.before.len() || !self.reader.buffer().is_empty() {
            return Err(INVALID_MANIFEST);
        }
        require_unchanged(&self.before, &reader.file)
            .and_then(|_| self.recheck())
            .map_err(|_| INVALID_MANIFEST)?;
        Ok(None)
    }
}

enum Rows {
    Json(json::Layout),
    Lines {
        separator: Option<char>,
        header: bool,
        buffer: Zeroizing<Vec<u8>>,
    },
}

impl Rows {
    fn new(ext: &str, input: &mut impl BufRead) -> Result<Self> {
        if input.fill_buf()?.starts_with(b"\xef\xbb\xbf") {
            input.consume(3);
        }
        let separator = match ext.to_ascii_lowercase().as_str() {
            "csv" => Some(','),
            "tsv" => Some('\t'),
            "txt" => None,
            "json" => return Ok(Self::Json(json::Layout::open(input)?)),
            _ => return Ok(Self::Json(json::Layout::Lines)),
        };
        Ok(Self::Lines {
            separator,
            header: true,
            buffer: Zeroizing::new(Vec::with_capacity(MAX_LINE + 2)),
        })
    }

    fn next(&mut self, input: &mut impl BufRead, number: &mut u64) -> Result<Option<Row>> {
        let (separator, header, buffer) = match self {
            Self::Lines {
                separator,
                header,
                buffer,
            } => (separator, header, buffer),
            Self::Json(layout) => return layout.next(input, number),
        };
        loop {
            buffer.as_mut_slice().zeroize();
            buffer.clear();
            if input
                .take((MAX_LINE + 2) as u64)
                .read_until(b'\n', buffer)?
                == 0
            {
                return Ok(None);
            }
            *number += 1;
            let line = buffer.strip_suffix(b"\n").unwrap_or(buffer);
            let line = line.strip_suffix(b"\r").unwrap_or(line);
            if line.len() > MAX_LINE {
                return Err(Error::TooLarge);
            }
            if line.is_empty() {
                continue;
            }
            let line = std::str::from_utf8(line).map_err(|_| Error::InvalidInput)?;
            let Some(delim) = *separator else {
                let (path, labels) = line.split_once('\t').ok_or(Error::InvalidInput)?;
                let mut tags = parse_tag_list(labels)?;
                return Ok(Some((path.into(), std::mem::take(&mut *tags))));
            };
            // Exact, unquoted header only. Quote "path" to import it as data.
            if std::mem::take(header)
                && matches!(line.split_once(delim), Some(("path", "tags" | "tag")))
            {
                continue;
            }
            return delimited(line, delim).map(Some);
        }
    }
}

// Vault paths and tags cannot contain CR or LF. Require balanced CSV quoting
// on one physical line and preserve all whitespace in nonempty cells.
fn delimited(mut line: &str, delimiter: char) -> Result<Row> {
    let mut fields = Zeroizing::new(Vec::new());
    loop {
        let field = if let Some(mut quoted) = line.strip_prefix('"') {
            let mut value = Zeroizing::new(String::new());
            loop {
                let (part, rest) = quoted.split_once('"').ok_or(Error::InvalidInput)?;
                value.push_str(part);
                if let Some(next) = rest.strip_prefix('"') {
                    value.push('"');
                    quoted = next;
                } else {
                    line = rest;
                    break std::mem::take(&mut *value);
                }
            }
        } else {
            let (value, rest) = line.split_at(line.find(delimiter).unwrap_or(line.len()));
            if value.contains('"') {
                return Err(Error::InvalidInput);
            }
            line = rest;
            value.to_owned()
        };
        if fields.is_empty() || !field.is_empty() {
            fields.push(field);
            if fields.len() > 1 + MAX_TAGS {
                return Err(Error::TooLarge);
            }
        }
        if line.is_empty() {
            break;
        }
        line = line.strip_prefix(delimiter).ok_or(Error::InvalidInput)?;
    }
    Ok((fields.remove(0), std::mem::take(&mut *fields)))
}

#[cfg(test)]
mod tests;

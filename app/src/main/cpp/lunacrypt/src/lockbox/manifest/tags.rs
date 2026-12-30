use super::{
    DRY_RUN, Emit, INVALID, INVALID_MANIFEST, Label, MAX_METADATA, MISSING_ENTRIES, Manifest,
    NativeResult, PLAN_TOO_LARGE, STRICT, charge, code, folder_prefix, marker, marker_name,
    summary,
};
use lunalockbox::{Error, TagMode, Vault, store::Store};
use std::collections::HashMap;
use zeroize::Zeroizing;

const REMOVE: i64 = 32;
const REPLACE: i64 = 64;

struct Guard {
    reserved: bool,
    tags: Zeroizing<Vec<String>>,
}

impl Guard {
    fn check(&self, path: &str, tags: &[String], mode: TagMode) -> bool {
        if self.reserved {
            return false;
        }
        let mut edited: Vec<_> = tags.iter().map(String::as_str).collect();
        edited.sort_unstable();
        edited.dedup();
        match mode {
            TagMode::Replace => !marker(path, &edited),
            TagMode::Add => !self.tags.is_empty() || !marker(path, &edited),
            TagMode::Remove => {
                let kept: Vec<_> = self
                    .tags
                    .iter()
                    .map(String::as_str)
                    .filter(|tag| edited.binary_search(tag).is_err())
                    .collect();
                !marker(path, &kept)
            }
        }
    }
}

// Protect empty-folder markers even when removing labels would create a new one.
fn guards(
    vault: &Vault<impl Store>,
    base: &str,
    emit: &Emit,
) -> NativeResult<HashMap<Label, Guard>> {
    let mut guards = HashMap::new();
    let mut budget = MAX_METADATA;
    for (index, file) in vault.files().map_err(code)?.iter().enumerate() {
        if index.is_multiple_of(256) {
            emit(&[], 0)?;
        }
        let path = file.path();
        let Some(relative) = path.strip_prefix(base) else {
            continue;
        };
        if file.size() != 0 || !path.contains('/') || !marker_name(path) {
            continue;
        }
        let tags = vault.tags(path).map_err(code)?;
        let reserved = marker(path, &tags);
        charge(&mut budget, 256 + relative.len())?;
        let mut saved = Zeroizing::new(Vec::new());
        saved
            .try_reserve_exact(tags.len())
            .map_err(|_| PLAN_TOO_LARGE)?;
        for tag in tags {
            charge(&mut budget, 64 + tag.len())?;
            saved.push(tag.to_owned());
        }
        guards.try_reserve(1).map_err(|_| PLAN_TOO_LARGE)?;
        guards.insert(
            Label(relative.to_owned()),
            Guard {
                reserved,
                tags: saved,
            },
        );
    }
    Ok(guards)
}

pub(crate) fn import_tags(
    vault: &mut Vault<impl Store>,
    fields: &[&str],
    flags: i64,
    emit: &Emit,
) -> NativeResult<i64> {
    let [path, prefix] = fields else {
        return Err(INVALID);
    };
    if flags & !(DRY_RUN | STRICT | REMOVE | REPLACE) != 0 {
        return Err(INVALID);
    }
    let mode = match flags & (REMOVE | REPLACE) {
        0 => TagMode::Add,
        REMOVE => TagMode::Remove,
        REPLACE => TagMode::Replace,
        _ => return Err(INVALID),
    };
    let base = folder_prefix(prefix)?;
    let guards = guards(vault, &base, emit)?;
    let root = super::root()?;
    let mut input = Manifest::new(&root, path, emit)?;
    let mut failure = None;
    let mut eof = false;
    let rows = std::iter::from_fn(|| match input.next() {
        Err(code) => {
            failure = Some(code);
            Some(Err(Error::InvalidInput))
        }
        Ok(None) => {
            eof = true;
            None
        }
        Ok(Some(mut row)) => {
            if let Some(guard) = guards.get(row.0.as_str())
                && !guard.check(&row.0, &row.1, mode)
            {
                return Some(Err(Error::InvalidInput));
            }
            Some(Ok(std::mem::take(&mut *row)))
        }
    });
    let mut report = vault
        .import_tags(
            prefix,
            rows,
            mode,
            flags & STRICT != 0,
            flags & DRY_RUN != 0,
        )
        .map_err(|error| {
            failure.unwrap_or_else(|| match error {
                Error::NotFound => MISSING_ENTRIES,
                Error::InvalidInput | Error::Conflict if !eof => INVALID_MANIFEST,
                other => code(other),
            })
        })?;
    report.unlisted = report
        .unlisted
        .saturating_sub(guards.values().filter(|guard| guard.reserved).count());
    summary(emit, &report, 0)?;
    Ok(report.files as i64)
}

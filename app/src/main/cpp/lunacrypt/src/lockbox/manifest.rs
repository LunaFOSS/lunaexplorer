use super::{DIRECTORY, INVALID, NativeResult, PATH, READ, TOO_LARGE, code, directory, entries};
use lunalockbox::{
    Error, Import, ImportReport, TreeOptions, Vault,
    store::{HEAD, Store},
    validate_path, validate_tag,
};
use rustix::fs::{self, Mode, OFlags};
use sha2::{Digest, Sha256};
use std::{
    borrow::Borrow,
    cell::Cell,
    collections::HashMap,
    fs::{File, Metadata},
    io::{self, Read},
    os::unix::fs::MetadataExt,
    path::Path,
};
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

const INVALID_MANIFEST: i32 = 17;
const MISSING_ENTRIES: i32 = 18;
const PLAN_TOO_LARGE: i32 = 19;

mod export;
mod input;
mod tags;
pub(super) use export::{export_new, export_tags, outside_parent};
use input::Manifest;
pub(super) use tags::import_tags;

const VERIFY: i64 = 1;
const DRY_RUN: i64 = 2;
const STRICT: i64 = 4;
const LISTED_ONLY: i64 = 8;
const EXCLUDE_HIDDEN: i64 = 16;
const SINGLE: i64 = 128;
const MAX_METADATA: usize = 32 * 1024 * 1024;
// Allow for hash table slack, allocation overhead and the dense lookup table.
const LABEL_OVERHEAD: usize = 128;
type Emit<'a> = dyn Fn(&[u16], u64) -> NativeResult<()> + 'a;

struct Source {
    path: Zeroizing<String>,
    metadata: Metadata,
    tags: Zeroizing<Vec<u32>>,
    listed: bool,
}

struct Tree {
    files: Vec<Source>,
    directories: Vec<Folder>,
}

struct Folder {
    relative: Zeroizing<String>,
    metadata: Metadata,
    children: usize,
}

fn root() -> NativeResult<File> {
    fs::open("/", DIRECTORY, Mode::empty())
        .map(File::from)
        .map_err(|_| INVALID)
}

fn summary(emit: &Emit, r: &ImportReport, bytes: u64) -> NativeResult<()> {
    let text = format!(
        "\0R{},{},{},{},{},{},{}",
        r.files, r.matched, r.missing, r.unlisted, r.duplicates_removed, r.hidden, r.unsupported
    );
    emit(&text.encode_utf16().collect::<Vec<_>>(), bytes)
}

fn open(root: &File, path: &str, flags: OFlags) -> io::Result<File> {
    let (parent, name) = path.rsplit_once('/').unwrap_or(("", path));
    let dir = directory(root, parent)?;
    Ok(File::from(fs::openat(dir, name, flags, Mode::empty())?))
}

fn regular(root: &File, path: &str) -> io::Result<File> {
    let file = open(root, path, READ)?;
    if !file.metadata()?.is_file() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    Ok(file)
}

fn same_file(a: &Metadata, b: &Metadata) -> bool {
    a.dev() == b.dev() && a.ino() == b.ino()
}

fn unchanged(a: &Metadata, b: &Metadata) -> bool {
    same_file(a, b)
        && a.len() == b.len()
        && (a.mtime(), a.mtime_nsec()) == (b.mtime(), b.mtime_nsec())
        && (a.ctime(), a.ctime_nsec()) == (b.ctime(), b.ctime_nsec())
}

fn charge(budget: &mut usize, bytes: usize) -> NativeResult<()> {
    *budget = budget.checked_sub(bytes).ok_or(PLAN_TOO_LARGE)?;
    Ok(())
}

fn scan(
    root: &File,
    manifest: Option<&Metadata>,
    prefixes: (&str, &str),
    options: TreeOptions,
    budget: &mut usize,
    report: &mut ImportReport,
    emit: &Emit,
) -> NativeResult<Tree> {
    let (prefix, final_prefix) = prefixes;
    let mut files = Vec::new();
    let mut directories = Vec::new();
    let mut pending = vec![Zeroizing::new(String::new())];
    while let Some(relative) = pending.pop() {
        emit(&[], 0)?;
        let dir = directory(root, &relative).map_err(|_| INVALID)?;
        let before = dir.metadata().map_err(|_| INVALID)?;
        let mut children = 0usize;
        for item in entries(&dir).map_err(|_| INVALID)? {
            let item = item.map_err(|_| INVALID)?;
            let name = item.file_name();
            emit(&[], 0)?;
            children = children.checked_add(1).ok_or(TOO_LARGE)?;
            if name.to_bytes().eq_ignore_ascii_case(HEAD.as_bytes()) {
                return Err(INVALID);
            }
            if options.exclude_hidden && name.to_bytes().starts_with(b".") {
                report.hidden = report.hidden.checked_add(1).ok_or(TOO_LARGE)?;
                continue;
            }
            let fd = fs::openat(&dir, name, PATH, Mode::empty()).map_err(|_| INVALID)?;
            let metadata = File::from(fd).metadata().map_err(|_| INVALID)?;
            if manifest.is_some_and(|m| same_file(&metadata, m)) {
                return Err(INVALID_MANIFEST);
            }
            let check = || {
                if !metadata.is_file() && !metadata.is_dir() {
                    return Err(INVALID);
                }
                let name = name.to_str().map_err(|_| INVALID)?;
                let path = Zeroizing::new([prefix, &relative, name].concat());
                validate_path(&path).map_err(code)?;
                if final_prefix.len() > prefix.len() {
                    let final_path = Zeroizing::new([final_prefix, &relative, name].concat());
                    validate_path(&final_path).map_err(code)?;
                }
                Ok(path)
            };
            let path = match check() {
                Ok(path) => path,
                Err(_) if options.listed_only => {
                    report.unsupported = report.unsupported.checked_add(1).ok_or(TOO_LARGE)?;
                    continue;
                }
                Err(error) => return Err(error),
            };
            charge(budget, 512 + path.len())?;
            if metadata.is_dir() {
                pending.push(Zeroizing::new([&path[prefix.len()..], "/"].concat()));
            } else {
                files.push(Source {
                    path,
                    metadata,
                    tags: Zeroizing::default(),
                    listed: false,
                });
            }
        }
        directories.push(Folder {
            relative,
            metadata: before,
            children,
        });
    }
    Ok(Tree { files, directories })
}

fn require_unchanged(old: &Metadata, current: &File) -> io::Result<()> {
    if !unchanged(old, &current.metadata()?) {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(())
}

fn token(path: &str) -> Option<&str> {
    let token = path.rsplit('/').next()?.strip_prefix(".luna-directory-")?;
    (token.len() == 36
        && token.bytes().enumerate().all(|(i, byte)| match i {
            8 | 13 | 18 | 23 => byte == b'-',
            _ => matches!(byte, b'0'..=b'9' | b'a'..=b'f'),
        }))
    .then_some(token)
}

fn marker_name(path: &str) -> bool {
    token(path).is_some()
}

// A matching zero-byte file would disappear as an Explorer directory marker.
pub(super) fn marker(path: &str, tags: &[&str]) -> bool {
    let [tag] = tags else { return false };
    token(path).is_some_and(|id| tag.strip_prefix("luna-directory:") == Some(id))
}

#[derive(Eq, PartialEq, Hash, ZeroizeOnDrop)]
struct Label(String);

impl Borrow<str> for Label {
    fn borrow(&self) -> &str {
        &self.0
    }
}

#[derive(Default)]
struct Vocabulary(HashMap<Label, u32>);

impl Vocabulary {
    fn intern(&mut self, name: &mut String, budget: &mut usize) -> NativeResult<u32> {
        if let Some(&id) = self.0.get(name.as_str()) {
            return Ok(id);
        }
        charge(budget, LABEL_OVERHEAD + name.capacity())?;
        let id = u32::try_from(self.0.len()).map_err(|_| PLAN_TOO_LARGE)?;
        self.0.try_reserve(1).map_err(|_| PLAN_TOO_LARGE)?;
        self.0.insert(Label(std::mem::take(name)), id);
        Ok(id)
    }

    fn into_names(self) -> NativeResult<Zeroizing<Vec<String>>> {
        let mut names = Zeroizing::new(Vec::new());
        names
            .try_reserve_exact(self.0.len())
            .map_err(|_| PLAN_TOO_LARGE)?;
        names.resize_with(self.0.len(), String::new);
        for (mut label, id) in self.0 {
            names[id as usize] = std::mem::take(&mut label.0);
        }
        Ok(names)
    }
}

fn read_rows(
    input: &mut Manifest,
    files: &mut [Source],
    skip: usize,
    mut budget: usize,
    report: &mut ImportReport,
) -> NativeResult<Zeroizing<Vec<String>>> {
    let mut vocabulary = Vocabulary::default();
    let mut pending: HashMap<_, _> = files
        .iter_mut()
        .map(|file| {
            (
                &file.path[skip..],
                (file.metadata.len(), &mut file.listed, &mut file.tags),
            )
        })
        .collect();
    while let Some(mut row) = input.next()? {
        validate_path(&row.0).map_err(|_| INVALID_MANIFEST)?;
        if row.1.len() > u16::MAX as usize || row.1.iter().any(|tag| validate_tag(tag).is_err()) {
            return Err(INVALID_MANIFEST);
        }
        row.1.sort_unstable();
        let count = row.1.len();
        row.1.dedup_by(|next, prior| {
            if next == prior {
                next.zeroize();
                true
            } else {
                false
            }
        });
        report.duplicates_removed += (count - row.1.len()) as u64;
        let Some((size, listed, tags)) = pending.get_mut(row.0.as_str()) else {
            report.missing = report.missing.checked_add(1).ok_or(TOO_LARGE)?;
            continue;
        };
        if **listed || (*size == 0 && row.1.len() == 1 && marker(&row.0, &[&row.1[0]])) {
            return Err(INVALID_MANIFEST);
        }
        **listed = true;
        report.matched += 1;
        // Each compact ID is replaced by a larger borrowed string slice before add_many.
        charge(&mut budget, row.1.len() * size_of::<&str>())?;
        tags.try_reserve_exact(row.1.len())
            .map_err(|_| PLAN_TOO_LARGE)?;
        for name in &mut row.1 {
            tags.push(vocabulary.intern(name, &mut budget)?);
        }
    }
    report.unlisted = pending.len() - report.matched;
    drop(pending);
    vocabulary.into_names()
}

fn tag_lists<'a>(
    files: &mut [Source],
    names: &'a [String],
    emit: &Emit,
) -> NativeResult<Vec<Vec<&'a str>>> {
    let mut lists = Vec::new();
    lists
        .try_reserve_exact(files.len())
        .map_err(|_| PLAN_TOO_LARGE)?;
    for (index, file) in files.iter_mut().enumerate() {
        if index.is_multiple_of(256) {
            emit(&[], 0)?;
        }
        let ids = std::mem::take(&mut file.tags);
        let mut tags = Vec::new();
        tags.try_reserve_exact(ids.len())
            .map_err(|_| PLAN_TOO_LARGE)?;
        tags.extend(ids.iter().map(|&id| names[id as usize].as_str()));
        lists.push(tags);
    }
    Ok(lists)
}

struct Transfer<'a> {
    base: &'a File,
    source: &'a str,
    manifest: Option<&'a Manifest<'a>>,
    single: Option<&'a str>,
    tree: &'a Tree,
    root: &'a File,
    skip: usize,
    verify: bool,
    done: Cell<usize>,
    bytes: Cell<u64>,
    emit: &'a Emit<'a>,
}

fn progress(emit: &Emit, files: usize, bytes: u64) -> NativeResult<()> {
    emit(
        &format!("\0{files}").encode_utf16().collect::<Vec<_>>(),
        bytes,
    )
}

impl<'a> Transfer<'a> {
    fn recheck(&self) -> io::Result<()> {
        let check = || (self.emit)(&[], 0).map_err(|_| io::ErrorKind::Other);
        if self.single.is_some() {
            check()?;
            return require_unchanged(
                &self.tree.files[0].metadata,
                &open(self.base, self.source, PATH)?,
            );
        }
        for file in &self.tree.files {
            check()?;
            let relative = &file.path[self.skip..];
            require_unchanged(&file.metadata, &open(self.root, relative, PATH)?)?;
        }
        for folder in self.tree.directories.iter().rev() {
            check()?;
            let dir = directory(self.root, &folder.relative)?;
            // Coarse timestamps alone can miss an added file.
            let mut remaining = folder.children;
            for entry in entries(&dir)? {
                entry?;
                check()?;
                remaining = remaining.checked_sub(1).ok_or(io::ErrorKind::InvalidData)?;
            }
            if remaining != 0 {
                return Err(io::ErrorKind::InvalidData.into());
            }
            require_unchanged(&folder.metadata, &dir)?;
        }
        check()?;
        if let Some(manifest) = self.manifest {
            manifest.recheck()?;
        }
        require_unchanged(
            &self.tree.directories[0].metadata,
            &directory(self.base, self.source)?,
        )
    }

    fn open(&'a self, source: &'a Source) -> lunalockbox::Result<CheckedFile<'a>> {
        (self.emit)(&[], 0).map_err(|_| Error::Unavailable)?;
        let path = self.single.unwrap_or(&source.path[self.skip..]);
        let file = regular(self.root, path)?;
        if !unchanged(&source.metadata, &file.metadata()?) {
            return Err(Error::Unavailable);
        }
        Ok(CheckedFile {
            transfer: self,
            file,
            path,
            metadata: &source.metadata,
            digest: self.verify.then(Sha256::new),
        })
    }
}

struct CheckedFile<'a> {
    transfer: &'a Transfer<'a>,
    file: File,
    path: &'a str,
    metadata: &'a Metadata,
    digest: Option<Sha256>,
}

impl Read for CheckedFile<'_> {
    fn read(&mut self, output: &mut [u8]) -> io::Result<usize> {
        if output.is_empty() {
            return Ok(0);
        }
        let t = self.transfer;
        let n = self.file.read(output)?;
        if n != 0 {
            if let Some(digest) = self.digest.as_mut() {
                digest.update(&output[..n]);
            }
            t.bytes.set(t.bytes.get() + n as u64);
        } else {
            // Lockbox probes EOF after uploading all chunks, including for empty files.
            if !unchanged(self.metadata, &self.file.metadata()?) {
                return Err(io::ErrorKind::InvalidData.into());
            }
            let mut row = Zeroizing::new(Vec::with_capacity(self.path.len() + 33));
            row.extend(self.path.encode_utf16());
            if let Some(digest) = self.digest.take() {
                row.push(0);
                let mut hash = digest.finalize();
                row.extend(hash.iter().copied().map(u16::from));
                hash.as_mut_slice().zeroize();
            }
            if let Ok(modified) = self.metadata.modified() {
                let millis = match modified.duration_since(std::time::UNIX_EPOCH) {
                    Ok(duration) => duration.as_millis() as i128,
                    Err(error) => -(error.duration().as_nanos().div_ceil(1_000_000) as i128),
                };
                if let Ok(millis) = i64::try_from(millis) {
                    let stamp = Zeroizing::new(format!("\0T{millis}"));
                    let units = Zeroizing::new(stamp.encode_utf16().collect::<Vec<_>>());
                    (t.emit)(&units, 0).map_err(|_| io::ErrorKind::Other)?;
                }
            }
            (t.emit)(&row, self.metadata.len()).map_err(|_| io::ErrorKind::Other)?;
            t.done.set(t.done.get() + 1);
        }
        progress(t.emit, t.done.get(), t.bytes.get()).map_err(|_| io::ErrorKind::Other)?;
        if n == 0 && t.done.get() == t.tree.files.len() {
            t.recheck()?;
        }
        Ok(n)
    }
}

fn folder_prefix(prefix: &str) -> NativeResult<Zeroizing<String>> {
    if prefix.is_empty() {
        Ok(Zeroizing::default())
    } else {
        validate_path(prefix).map_err(code)?;
        Ok(Zeroizing::new([prefix, "/"].concat()))
    }
}

fn preview_paths(
    vault: &Vault<impl Store>,
    transfer: &Transfer,
    destination: &str,
) -> NativeResult<()> {
    let existing = vault.files().map_err(code)?;
    for file in &transfer.tree.files {
        (transfer.emit)(&[], 0)?;
        let path = if transfer.single.is_some() {
            Zeroizing::new(destination.to_owned())
        } else {
            Zeroizing::new([destination, &file.path[transfer.skip..]].concat())
        };
        if path
            .match_indices('/')
            .map(|(i, _)| &path[..i])
            .chain([path.as_str()])
            .any(|part| {
                existing
                    .binary_search_by_key(&part, |entry| entry.path())
                    .is_ok()
            })
        {
            return Err(code(Error::Conflict));
        }
        let prefix = Zeroizing::new([path.as_str(), "/"].concat());
        let start = existing.partition_point(|entry| entry.path() < prefix.as_str());
        if existing
            .get(start)
            .is_some_and(|entry| entry.path().starts_with(prefix.as_str()))
        {
            return Err(code(Error::Conflict));
        }
    }
    transfer.recheck().map_err(|_| INVALID)
}

pub(super) fn import(
    vault: &mut Vault<impl Store>,
    fields: &[&str],
    flags: i64,
    emit: &Emit,
) -> NativeResult<i64> {
    let [source, manifest, prefix, final_prefix, shared @ ..] = fields else {
        return Err(INVALID);
    };
    let options = TreeOptions {
        exclude_hidden: flags & EXCLUDE_HIDDEN != 0,
        listed_only: flags & LISTED_ONLY != 0,
        strict: flags & STRICT != 0,
        dry_run: flags & DRY_RUN != 0,
    };
    let single = flags & SINGLE != 0;
    if flags & !(VERIFY | DRY_RUN | STRICT | LISTED_ONLY | EXCLUDE_HIDDEN | SINGLE) != 0
        || !source.starts_with('/')
        || (options.listed_only && options.strict)
        || (manifest.is_empty() && (options.strict || options.listed_only))
        || (!manifest.is_empty()
            && (single || !shared.is_empty() || Path::new(manifest).starts_with(source)))
        || shared.len() > u16::MAX as usize
    {
        return Err(INVALID_MANIFEST);
    }
    let mut report = ImportReport::default();
    for tag in shared {
        validate_tag(tag).map_err(code)?;
    }
    let mut shared = shared.to_vec();
    shared.sort_unstable();
    let original = shared.len();
    shared.dedup();
    report.duplicates_removed = (original - shared.len()) as u64;
    let base = root()?;
    let mut input = (!manifest.is_empty())
        .then(|| Manifest::new(&base, manifest, emit))
        .transpose()?;
    let mut budget = MAX_METADATA;
    let (root, mut tree, skip, single_name, destination) = if single {
        validate_path(prefix).map_err(code)?;
        validate_path(final_prefix).map_err(code)?;
        let (parent, name) = source.rsplit_once('/').ok_or(INVALID)?;
        if name.eq_ignore_ascii_case(HEAD) || matches!(name, "" | "." | "..") {
            return Err(INVALID);
        }
        let root = directory(&base, parent).map_err(|_| INVALID)?;
        let metadata = open(&root, name, PATH)
            .and_then(|file| file.metadata())
            .map_err(|_| INVALID)?;
        if !metadata.is_file() || (metadata.len() == 0 && marker(final_prefix, &shared)) {
            return Err(INVALID);
        }
        let tree = Tree {
            files: vec![Source {
                path: Zeroizing::new((*prefix).to_owned()),
                metadata,
                tags: Zeroizing::default(),
                listed: false,
            }],
            directories: Vec::new(),
        };
        (
            root,
            tree,
            0,
            Some(name),
            Zeroizing::new((*final_prefix).to_owned()),
        )
    } else {
        let prefix = folder_prefix(prefix)?;
        let final_prefix = folder_prefix(final_prefix)?;
        let root = directory(&base, source).map_err(|_| INVALID)?;
        let tree = scan(
            &root,
            input.as_ref().map(|i| &i.before),
            (&prefix, &final_prefix),
            options,
            &mut budget,
            &mut report,
            emit,
        )?;
        (root, tree, prefix.len(), None, final_prefix)
    };
    let names = if let Some(input) = input.as_mut() {
        let names = read_rows(input, &mut tree.files, skip, budget, &mut report)?;
        if options.strict && (report.missing != 0 || report.unlisted != 0) {
            return Err(MISSING_ENTRIES);
        }
        if options.listed_only {
            tree.files.retain(|file| file.listed);
        }
        Some(names)
    } else {
        if tree
            .files
            .iter()
            .any(|file| file.metadata.len() == 0 && marker(&file.path, &shared))
        {
            return Err(INVALID_MANIFEST);
        }
        None
    };
    report.files = tree.files.len();
    let bytes = tree
        .files
        .iter()
        .try_fold(0u64, |size, file| size.checked_add(file.metadata.len()))
        .ok_or(TOO_LARGE)?;
    let tags = names
        .as_ref()
        .map(|names| tag_lists(&mut tree.files, names, emit))
        .transpose()?;
    let transfer = Transfer {
        base: &base,
        source,
        manifest: input.as_ref(),
        single: single_name,
        tree: &tree,
        root: &root,
        skip,
        verify: flags & VERIFY != 0,
        done: Cell::new(0),
        bytes: Cell::new(0),
        emit,
    };
    if options.dry_run {
        preview_paths(vault, &transfer, &destination)?;
        summary(emit, &report, bytes)?;
        return Ok(report.files as i64);
    }
    if let Some(input) = input.as_ref() {
        input.recheck().map_err(|_| INVALID_MANIFEST)?;
    }
    summary(emit, &report, bytes)?;
    progress(emit, report.files, bytes)?;
    if report.files == 0 {
        return Ok(0);
    }
    vault
        .add_many(tree.files.iter().enumerate().map(|(index, file)| Import {
            path: &file.path,
            size: file.metadata.len(),
            modified: file.metadata.modified().ok(),
            tags: tags.as_ref().map_or(shared.as_slice(), |tags| &tags[index]),
            open: || transfer.open(file),
        }))
        .map_err(code)?;
    Ok(report.files as i64)
}

#[cfg(all(test, target_os = "linux"))]
mod tests;

use super::{CopyRead, JavaInput, NativeResult, ReadStream, guard, handle, input, value};
use lunalockbox::{
    CipherId, Edit, Entry, Error, Import, Query, Result, TagMode, Vault,
    store::{HEAD_LIMIT, Revision, Store, check_name},
};
use rustix::fs::{self, Mode, OFlags};
use std::{
    cell::Cell,
    collections::{BTreeMap, HashMap},
    ffi::c_void,
    fs::File,
    io,
    sync::{Arc, Mutex, OnceLock},
};
use zeroize::{Zeroize, Zeroizing};

mod extract;
mod local;
#[cfg(any(
    all(target_os = "android", target_pointer_width = "32"),
    all(test, target_os = "linux")
))]
mod locking;
mod maintenance;
mod manifest;
#[cfg(any(
    all(target_os = "android", target_pointer_width = "32"),
    all(test, target_os = "linux")
))]
mod shared;

const INVALID: i32 = 1;
const CLOSED: i32 = 9;
const TOO_LARGE: i32 = 10;

const PATH: OFlags = OFlags::PATH.union(OFlags::NOFOLLOW).union(OFlags::CLOEXEC);
const DIRECTORY: OFlags = PATH.union(OFlags::DIRECTORY);

const READ: OFlags = OFlags::RDONLY
    .union(OFlags::NOFOLLOW)
    .union(OFlags::CLOEXEC)
    .union(OFlags::NONBLOCK)
    .union(OFlags::NOCTTY);

// Android allows traversal of some storage ancestors without directory reads.
fn directory(base: &File, path: &str) -> io::Result<File> {
    let mut dir = base.try_clone()?;
    for name in path.split('/').filter(|n| !n.is_empty()) {
        if matches!(name, "." | "..") {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        dir = fs::openat(dir, name, DIRECTORY, Mode::empty())?.into();
    }
    Ok(dir)
}

fn entries(dir: &File) -> io::Result<impl Iterator<Item = rustix::io::Result<fs::DirEntry>>> {
    let readable = fs::openat(dir, ".", READ | OFlags::DIRECTORY, Mode::empty())?;
    Ok(fs::Dir::new(readable)?.filter(
        |item| !matches!(item, Ok(entry) if matches!(entry.file_name().to_bytes(), b"." | b"..")),
    ))
}

fn code(error: Error) -> i32 {
    match error {
        Error::InvalidInput | Error::Unsupported => INVALID,
        Error::NotFound => 2,
        Error::Conflict => 3,
        Error::ReadOnly => 4,
        Error::Corrupt => 5,
        Error::Authentication => 6,
        Error::CommitUncertain => 8,
        Error::Closed => CLOSED,
        Error::TooLarge => TOO_LARGE,
        Error::Protection => 16,
        Error::History => 20,
        Error::CleanupIncomplete => 21,
        _ => 7,
    }
}

type Exchange = extern "C" fn(
    *mut c_void,
    i32,
    *const u8,
    usize,
    *const u8,
    usize,
    *const u8,
    usize,
    i32,
    *mut c_void,
    CopyRead,
) -> i32;
type EmitRow<'a> = dyn Fn(&[u16], u64) -> NativeResult<()> + 'a;
type Emit = extern "C" fn(*mut c_void, *const u16, usize, i64) -> i32;

#[derive(Clone, Copy)]
struct Binding {
    context: *mut c_void,
    exchange: Exchange,
    inventory: Option<[u8; 32]>,
}

// Store calls are synchronous. Never bind a JNI environment to a long-lived vault or a worker.
thread_local! {
    static CURRENT: Cell<Option<Binding>> = const { Cell::new(None) };
}

struct BindingGuard;
impl Drop for BindingGuard {
    fn drop(&mut self) {
        CURRENT.set(None);
    }
}

struct Backend;
type Session = Arc<Mutex<Vault<Backend>>>;

fn sessions() -> &'static Mutex<HashMap<i64, Session>> {
    static SESSIONS: OnceLock<Mutex<HashMap<i64, Session>>> = OnceLock::new();
    SESSIONS.get_or_init(Default::default)
}

extern "C" fn receive(reply: *mut c_void, data: *const u8, len: usize) -> i32 {
    match guard(|| {
        // The C callback returns before request drops this vector.
        let reply = unsafe { &mut *reply.cast::<Vec<Vec<u8>>>() };
        if reply.len() >= 2 {
            return Err(INVALID);
        }
        reply.push(input(data, len)?.to_vec());
        Ok(())
    }) {
        Ok(()) => 1,
        Err(_) => 0,
    }
}

fn request(
    action: i32,
    name: &str,
    expected: Option<&Revision>,
    body: &[u8],
    limit: usize,
) -> Result<Vec<Vec<u8>>> {
    let binding = CURRENT.get().ok_or(Error::Closed)?;
    let token = expected.map_or(&[][..], |revision| revision.0.as_slice());
    let mut reply: Vec<Vec<u8>> = Vec::new();
    let ok = (binding.exchange)(
        binding.context,
        action,
        name.as_ptr(),
        name.len(),
        token.as_ptr(),
        token.len(),
        body.as_ptr(),
        body.len(),
        limit.try_into().map_err(|_| Error::TooLarge)?,
        (&mut reply as *mut Vec<Vec<u8>>).cast(),
        receive,
    );
    if ok != 1 {
        return Err(if action == 6 {
            Error::CommitUncertain
        } else {
            Error::Unavailable
        });
    }
    Ok(reply)
}

impl Store for Backend {
    fn prepare_create(&self) -> Result<()> {
        request(1, "", None, &[], 0).map(drop)
    }
    fn prepare_update(&self) -> Result<()> {
        request(2, "", None, &[], 0).map(drop)
    }

    fn read(&self, name: &str, limit: usize) -> Result<Vec<u8>> {
        check_name(name)?;
        request(3, name, None, &[], limit)?
            .pop()
            .filter(|b| b.len() <= limit)
            .ok_or(Error::Corrupt)
    }

    fn head(&self, limit: usize) -> Result<(Vec<u8>, Revision)> {
        let limit = limit.min(HEAD_LIMIT);
        let mut reply = request(4, "", None, &[], limit)?;
        let revision = reply.pop().ok_or(Error::Unavailable)?;
        let head = reply
            .pop()
            .filter(|b| b.len() <= limit)
            .ok_or(Error::Corrupt)?;
        Ok((head, Revision(revision)))
    }

    fn create(&self, name: &str, bytes: &[u8]) -> Result<()> {
        check_name(name)?;
        if name == lunalockbox::store::HEAD {
            return Err(Error::InvalidInput);
        }
        request(5, name, None, bytes, 0).map(drop)
    }

    fn publish(&self, expected: Option<&Revision>, bytes: &[u8]) -> Result<Revision> {
        if expected.is_some_and(|token| !token.is_writable()) {
            return Err(Error::ReadOnly);
        }
        request(6, "", expected, bytes, HEAD_LIMIT)?
            .pop()
            .filter(|token| !token.is_empty())
            .map(Revision)
            .ok_or(Error::CommitUncertain)
    }
}

// Emit zero-count rows as NUL-delimited path batches (or empty cancellation
// checkpoints), positive counts as tag names. A summary never exports paths.
fn browse(
    vault: &Vault<Backend>,
    query: Option<&str>,
    bounds: u64,
    emit: impl Fn(&[u16], u64) -> NativeResult<()>,
) -> NativeResult<i64> {
    let min = (bounds >> 32) as usize;
    let max = (bounds as u32) as usize;
    if min > max {
        return Err(INVALID);
    }
    let all = query.unwrap_or_default().is_empty() && min == 0 && max >= u16::MAX as usize;
    // For a full listing the existing postings know the totals. For a
    // filtered result, borrow only matching tag names from the open vault.
    let mut counts = if all {
        vault.tag_counts("").map_err(code)?
    } else {
        BTreeMap::new()
    };
    if query.is_none() && counts.is_empty() {
        return Ok(0);
    }
    let mut tagged = 0i64;
    let mut scanned = 0usize;
    let mut paths = Zeroizing::new(Vec::<u16>::with_capacity(lunalockbox::MAX_PATH + 1));
    let mut visit = |entry: &Entry| -> NativeResult<()> {
        scanned += 1;
        let path = entry.path();
        // UTF-8 length bounds UTF-16 length. Flush before growth to avoid
        // leaving plaintext in a freed allocation, even for very long paths.
        if scanned % 256 == 0 || paths.len() + path.len() + 1 > paths.capacity() {
            emit(&paths, 0)?;
            paths.as_mut_slice().zeroize();
            paths.clear();
        }
        // Only the summary also needs the number of distinct tagged files.
        if !all || query.is_none() {
            let tags = vault.tags(path).map_err(code)?;
            if !(min..=max).contains(&tags.len()) {
                return Ok(());
            }
            if query.is_none() {
                tagged += i64::from(!tags.is_empty());
            } else {
                for tag in tags {
                    *counts.entry(tag).or_default() += 1;
                }
            }
        }
        if query.is_some() {
            paths.extend(path.encode_utf16());
            paths.push(0);
        }
        Ok(())
    };
    if let Some(expression) = query.filter(|text| !text.is_empty()) {
        let parsed = Query::parse(expression).map_err(code)?;
        for entry in vault.search(&parsed).map_err(code)? {
            visit(entry)?;
        }
    } else {
        for entry in vault.files().map_err(code)? {
            visit(entry)?;
        }
    }
    if !paths.is_empty() {
        emit(&paths, 0)?;
    }
    for (tag, count) in counts {
        if count > 0 {
            let mut name = Zeroizing::new(Vec::with_capacity(tag.len()));
            name.extend(tag.encode_utf16());
            emit(&name, count as u64)?;
        }
    }
    Ok(tagged)
}

#[unsafe(no_mangle)]
extern "C" fn lockbox_call(
    id: i64,
    command: i32,
    args: *const u16,
    args_len: usize,
    number: i64,
    password: *const u8,
    password_len: usize,
    context: *mut c_void,
    exchange: Exchange,
    emit: Emit,
    stream: *mut c_void,
    read: ReadStream,
    destination: *mut c_void,
    copy: CopyRead,
    length: i32,
) -> i64 {
    value(|| {
        if CURRENT.get().is_some() {
            return Err(CLOSED);
        }
        CURRENT.set(Some(Binding {
            context,
            exchange,
            inventory: None,
        }));
        let _guard = BindingGuard;
        let storage = || sessions().lock().map_err(|_| CLOSED);
        let args = Zeroizing::new(String::from_utf16(input(args, args_len)?).map_err(|_| INVALID)?);
        let fields: Vec<&str> = args.split_terminator('\0').collect();
        if command == 1 {
            if id != 0 || !(1..=4096).contains(&password_len) {
                return Err(INVALID);
            }
            let password = Zeroizing::new(input(password, password_len)?.to_vec());
            let id = handle()?;
            let vault = if number == 0 {
                let checkpoint = fields
                    .first()
                    .map(|path| maintenance::read_checkpoint(path))
                    .transpose()?;
                Vault::open(Backend, password, checkpoint)
            } else {
                let cipher = u8::try_from(number).map_err(|_| INVALID)?;
                Vault::create_with_cipher(
                    Backend,
                    &password,
                    CipherId::try_from(cipher).map_err(code)?,
                )
            }
            .map_err(code)?;
            storage()?.insert(id, Arc::new(Mutex::new(vault)));
            return Ok(id);
        }
        if command == 2 {
            let previous = storage()?.remove(&id);
            drop(previous);
            return Ok(0);
        }
        let session = storage()?.get(&id).cloned().ok_or(CLOSED)?;
        let mut vault = session.lock().map_err(|_| CLOSED)?;
        let path = || fields.first().copied().ok_or(INVALID);
        let emit_units = |data: &[u16], size: u64| {
            if emit(
                context,
                data.as_ptr(),
                data.len(),
                size.try_into().map_err(|_| TOO_LARGE)?,
            ) != 1
            {
                return Err(CLOSED);
            }
            Ok(())
        };
        let output = |name: &str, size: u64| {
            let mut data = Zeroizing::new(Vec::with_capacity(name.len()));
            data.extend(name.encode_utf16());
            emit_units(&data, size)
        };
        match command {
            3 => return Ok(vault.cipher().map_err(code)? as i64),
            14 => return Ok(i64::from(lunalockbox::FORMAT_VERSION)),
            4 => {
                for entry in vault.files().map_err(code)? {
                    if let Some(time) = entry.modified_nanos() {
                        output(&format!("\0T{}", time.div_euclid(1_000_000)), 0)?;
                    }
                    output(entry.path(), entry.size())?;
                }
            }
            5 => {
                let query = Query::parse(path()?).map_err(code)?;
                for entry in vault.search(&query).map_err(code)? {
                    output(entry.path(), entry.size())?;
                }
            }
            6 => {
                for tag in vault.tags(path()?).map_err(code)? {
                    output(tag, 0)?;
                }
            }
            7 => vault.set_tags(path()?, &fields[1..]).map_err(code)?,
            8 => {
                let size = u64::try_from(number).map_err(|_| INVALID)?;
                if stream.is_null() {
                    return Err(INVALID);
                }
                let mut source = JavaInput {
                    context: stream,
                    get: read,
                    remaining: size,
                };
                if size == 0 {
                    source.finish().map_err(|_| INVALID)?;
                }
                let modified = match fields.get(1).ok_or(INVALID)? {
                    &"" => None,
                    text => {
                        let ms = text.parse::<i64>().map_err(|_| INVALID)?;
                        let duration = std::time::Duration::from_millis(ms.unsigned_abs());
                        let epoch = std::time::UNIX_EPOCH;
                        Some(
                            if ms < 0 {
                                epoch.checked_sub(duration)
                            } else {
                                epoch.checked_add(duration)
                            }
                            .ok_or(INVALID)?,
                        )
                    }
                };
                vault
                    .add_many([Import {
                        path: path()?,
                        tags: &fields[2..],
                        size,
                        modified,
                        open: || Ok(source),
                    }])
                    .map_err(code)?;
            }
            9 => {
                let (pairs, tail) = fields.as_chunks::<2>();
                if !tail.is_empty() {
                    return Err(INVALID);
                }
                vault
                    .edit_many(pairs.iter().map(|&[path, destination]| {
                        if destination.is_empty() {
                            Edit::Remove { path }
                        } else {
                            Edit::Rename { path, destination }
                        }
                    }))
                    .map_err(code)?;
            }
            10 => {
                let offset = u64::try_from(number).map_err(|_| INVALID)?;
                let capacity = usize::try_from(length)
                    .map_err(|_| INVALID)?
                    .min(1024 * 1024);
                let mut buffer = Zeroizing::new(vec![0; capacity]);
                let count = vault.read_at(path()?, offset, &mut buffer).map_err(code)?;
                if count > 0 && copy(destination, buffer.as_ptr(), count) != 1 {
                    return Err(CLOSED);
                }
                return Ok(count as i64);
            }
            11 | 12 => {
                let query = if command == 11 { None } else { Some(path()?) };
                return browse(
                    &vault,
                    query,
                    number.try_into().map_err(|_| INVALID)?,
                    emit_units,
                );
            }
            13 => return manifest::import(&mut vault, &fields, number, &emit_units),
            15 => return manifest::import_tags(&mut vault, &fields, number, &emit_units),
            16 => return manifest::export_tags(&vault, &fields, &emit_units),
            17 => {
                let (mode, items) = fields.split_first().ok_or(INVALID)?;
                let (tags, pairs) = items
                    .split_at_checked(usize::try_from(number).map_err(|_| INVALID)?)
                    .ok_or(INVALID)?;
                let (pairs, tail) = pairs.as_chunks::<2>();
                if !tail.is_empty() || pairs.is_empty() {
                    return Err(INVALID);
                }
                let mode = match *mode {
                    "DELETE" | "MOVE" if tags.is_empty() => None,
                    "ADD" => Some(TagMode::Add),
                    "REMOVE" => Some(TagMode::Remove),
                    "REPLACE" => Some(TagMode::Replace),
                    _ => return Err(INVALID),
                };
                if pairs
                    .iter()
                    .any(|pair| pair[1].is_empty() != (fields[0] == "DELETE"))
                {
                    return Err(INVALID);
                }
                vault
                    .edit_many(pairs.iter().map(|&[path, destination]| match mode {
                        Some(mode) => Edit::MoveAndTag {
                            path,
                            destination,
                            mode,
                            tags,
                        },
                        None if destination.is_empty() => Edit::Remove { path },
                        None => Edit::Rename { path, destination },
                    }))
                    .map_err(code)?;
            }
            18 => vault.verify().map_err(code)?,
            19 => {
                let secrets = input(password, password_len)?;
                let (current, next) = secrets
                    .split_at_checked(usize::try_from(number).map_err(|_| INVALID)?)
                    .ok_or(INVALID)?;
                if !(1..=4096).contains(&current.len()) || !(1..=4096).contains(&next.len()) {
                    return Err(INVALID);
                }
                vault.change_password(current, next).map_err(code)?;
            }
            20 => {
                let pin = vault.checkpoint().map_err(code)?;
                if let Some(target) = fields.first() {
                    use std::io::Write;
                    let token = Zeroizing::new(pin.to_hex());
                    manifest::export_new(target, |file| {
                        writeln!(file, "{}", token.as_str()).map_err(|_| 7)
                    })?;
                }
                return i64::try_from(pin.generation()).map_err(|_| TOO_LARGE);
            }
            22 => return extract::extract(&vault, &fields, &emit_units),
            21 => {
                return maintenance::prune(
                    &mut vault,
                    &fields,
                    input(password, password_len)?,
                    &emit_units,
                );
            }
            _ => return Err(INVALID),
        }
        Ok(0)
    })
}

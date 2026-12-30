use std::{
    borrow::Borrow,
    collections::{BTreeMap, BTreeSet, HashMap},
    ffi::c_void,
    fs::{File, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::{FileExt, OpenOptionsExt},
    panic::{AssertUnwindSafe, catch_unwind},
    path::Path,
    slice,
    sync::{Arc, Mutex, Once, OnceLock},
};

use focaccia::CaseFold;
use lunacrypt::{
    CipherId, CreateOptions, FileInfo, FileRevision, KdfParams, Password, VaultError,
    VaultFileReader, Volume, validate_vault_path,
};
use rustix::fs::{FlockOperation, OFlags, flock};
use sha2::{Digest, Sha256};
use unicode_normalization::UnicodeNormalization;
use zeroize::{Zeroize, Zeroizing};

mod lockbox;

const INVALID: i32 = 1;
const NOT_FOUND: i32 = 2;
const CONFLICT: i32 = 3;
const READ_ONLY: i32 = 4;
const CORRUPT: i32 = 5;
const AUTHENTICATION: i32 = 6;
const UNAVAILABLE: i32 = 7;
const COMMIT_UNCERTAIN: i32 = 8;
const IO: i32 = 9;
const READ_REVOKED: i32 = 10;
const INTERNAL: i32 = 11;
const NO_SPACE: i32 = 12;
const PERMISSION: i32 = 13;
const BACKING_UNSUPPORTED: i32 = 14;
#[cfg(any(target_os = "android", all(test, target_os = "linux")))]
const CREATE_FAILED: i32 = 15;
const LOCKED_KEY: i32 = 16;
const BACKING_BUSY: i32 = 17;
const CREDENTIAL_CHANGED: i32 = 18;
const KDF: i32 = 19;

const PASSWORD_CONFIG_SIZE: usize = 2 * 4096;
const PASSWORD_DIGEST_SIZE: usize = 32;

const DESTINATION: i32 = 1;
const CREATE_TEMPORARY: i32 = 2;
const LOCK_BACKING: i32 = 3;
const SIZE_BACKING: i32 = 4;
const INITIALIZE: i32 = 5;
const SYNC_BACKING: i32 = 6;
const PUBLISH: i32 = 7;
const SYNC_DIRECTORY: i32 = 8;
const OPEN_BACKING: i32 = 9;
const INSPECT_BACKING: i32 = 10;
#[cfg(any(target_os = "android", all(test, target_os = "linux")))]
const CREATE_FINAL: i32 = 11;

type NativeResult<T> = Result<T, i32>;
type Mount = Arc<Mutex<Option<Mounted>>>;
type EmitEntry = extern "C" fn(*mut c_void, *const u16, usize, i64, i32, i64) -> i32;
type StartList = extern "C" fn(*mut c_void, i32) -> i32;
type ReadStream = extern "C" fn(*mut c_void, *mut u8, usize) -> i32;
type CopyRead = extern "C" fn(*mut c_void, *const u8, usize) -> i32;

static NEXT_HANDLE: Mutex<i64> = Mutex::new(1);
static PANIC_HOOK: Once = Once::new();
static MOUNTS: OnceLock<Mutex<HashMap<i64, Mount>>> = OnceLock::new();
static READERS: OnceLock<Mutex<HashMap<i64, OpenReader>>> = OnceLock::new();

struct OpenReader {
    mount: i64,
    reader: VaultFileReader,
}

#[derive(PartialEq, Eq, PartialOrd, Ord)]
struct StoredPath(String);

impl Borrow<str> for StoredPath {
    fn borrow(&self) -> &str {
        &self.0
    }
}

impl Drop for StoredPath {
    fn drop(&mut self) {
        self.0.zeroize();
    }
}

struct Mounted {
    volume: Volume,
    revisions: BTreeMap<StoredPath, (i64, FileRevision)>,
}

impl Mounted {
    fn entry(&mut self, info: &FileInfo, ctx: *mut c_void, emit: EmitEntry) -> NativeResult<()> {
        let revision = if info.is_directory {
            0
        } else {
            self.token(&info.path)?
        };
        emit_info(
            ctx,
            emit,
            &info.path,
            info.size,
            info.is_directory,
            revision,
        )
    }

    fn token(&mut self, path: &str) -> NativeResult<i64> {
        let revision = self.volume.file_revision(path).map_err(vault_error)?;
        if let Some((token, current)) = self.revisions.get(path)
            && current == &revision
        {
            return Ok(*token);
        }
        let token = handle()?;
        self.revisions
            .insert(StoredPath(path.to_owned()), (token, revision));
        Ok(token)
    }

    fn expected(&self, path: &str, token: i64) -> NativeResult<&FileRevision> {
        self.revisions
            .get(path)
            .filter(|(saved, _)| *saved == token)
            .map(|(_, revision)| revision)
            .ok_or(CONFLICT)
    }

    fn move_tokens(&mut self, source: &str, destination: &str) {
        for (path, revision) in std::mem::take(&mut self.revisions) {
            if let Some(suffix) = path
                .0
                .strip_prefix(source)
                .filter(|suffix| suffix.is_empty() || suffix.starts_with('/'))
            {
                self.revisions
                    .insert(StoredPath(format!("{destination}{suffix}")), revision);
            } else {
                self.revisions.insert(path, revision);
            }
        }
    }
}

fn mounts() -> &'static Mutex<HashMap<i64, Mount>> {
    MOUNTS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn readers() -> &'static Mutex<HashMap<i64, OpenReader>> {
    READERS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn handle() -> NativeResult<i64> {
    let mut next = NEXT_HANDLE.lock().map_err(|_| INTERNAL)?;
    let handle = *next;
    *next = handle.checked_add(1).ok_or(INTERNAL)?;
    Ok(handle)
}

fn vault_error(error: VaultError) -> i32 {
    match error {
        VaultError::SecretKeyProtection(_) => LOCKED_KEY,
        VaultError::Poisoned(_) => UNAVAILABLE,
        VaultError::CryptoError(_) => AUTHENTICATION,
        VaultError::Corrupt(_) => CORRUPT,
        VaultError::ReadOnly => READ_ONLY,
        VaultError::EntryChanged => CONFLICT,
        VaultError::ReaderRevoked(_) => READ_REVOKED,
        VaultError::CommitUncertain(_) => COMMIT_UNCERTAIN,
        VaultError::KdfError(_) => INVALID,
        // The pinned crate reports portable-name collisions and fragmentation through FileError.
        VaultError::FileError(message)
            if message
                == "that path conflicts with an existing path on a case-insensitive filesystem" =>
        {
            CONFLICT
        }
        VaultError::FileError(message)
            if message == "vault does not have enough contiguous free space" =>
        {
            NO_SPACE
        }
        VaultError::FileError(_) => IO,
    }
}

fn operation_error(status: i32, phase: i32, errno: i32) -> i32 {
    status | phase << 16 | errno << 8
}

fn os_error_number(message: &str) -> i32 {
    message
        .rsplit_once(" (os error ")
        .and_then(|(_, number)| number.strip_suffix(')'))
        .and_then(|number| number.parse::<u8>().ok())
        .map_or(0, i32::from)
}

fn io_status(phase: i32, errno: i32) -> i32 {
    match errno {
        1 | 13 | 30 => PERMISSION,
        2 | 20 => NOT_FOUND,
        17 => CONFLICT,
        28 | 122 => NO_SPACE,
        11 if phase == LOCK_BACKING => BACKING_BUSY,
        22 | 38 | 95 if matches!(phase, LOCK_BACKING | PUBLISH) => BACKING_UNSUPPORTED,
        27 | 29 => BACKING_UNSUPPORTED,
        _ => IO,
    }
}

fn mount_io_error(message: &str) -> i32 {
    // The pinned library folds file I/O errors into text. Only emit the phase and OS error number.
    let operation = message
        .split_once(':')
        .map_or(message, |(operation, _)| operation);
    let phase = match operation {
        "failed to open the destination directory" | "failed to inspect the destination" => {
            DESTINATION
        }
        "failed to create a temporary file" | "could not choose a unique temporary filename" => {
            CREATE_TEMPORARY
        }
        "failed to acquire the vault lock" => LOCK_BACKING,
        "failed to size the new vault" => SIZE_BACKING,
        "failed to synchronize the new vault" => SYNC_BACKING,
        "failed to publish the new file" => PUBLISH,
        "failed to open the vault" => OPEN_BACKING,
        "failed to inspect the vault"
        | "failed to inspect the vault backing"
        | "failed to inspect the new vault backing"
        | "failed to inspect vault handle access"
        | "failed to inspect vault handle flags" => INSPECT_BACKING,
        _ => 0,
    };
    let errno = os_error_number(message);
    let status = if message.starts_with("refusing to overwrite existing destination '") {
        CONFLICT
    } else if message.starts_with("requested data capacity must be between ")
        || message.starts_with("chunk size must be a power of two between ")
        || message.starts_with("metadata capacity must be between ")
        || message == "requested vault requires too many chunks"
    {
        INVALID
    } else {
        io_status(phase, errno)
    };
    operation_error(status, phase, errno)
}

fn mount_error(error: VaultError, default_phase: i32) -> i32 {
    match error {
        VaultError::FileError(message) => {
            let code = mount_io_error(&message);
            if code >> 16 == 0 {
                code | (default_phase << 16)
            } else {
                code
            }
        }
        VaultError::CommitUncertain(message)
            if message.contains("directory durability was not confirmed:") =>
        {
            operation_error(COMMIT_UNCERTAIN, SYNC_DIRECTORY, os_error_number(&message))
        }
        VaultError::KdfError(_) => operation_error(KDF, default_phase, 0),
        error => operation_error(vault_error(error), default_phase, 0),
    }
}

fn backing_error(error: io::Error, phase: i32) -> i32 {
    let errno = error.raw_os_error().unwrap_or(0);
    operation_error(io_status(phase, errno), phase, errno)
}

fn lock_for_password_check(file: &File, read_only: bool) -> io::Result<()> {
    let action = if read_only {
        FlockOperation::NonBlockingLockShared
    } else {
        FlockOperation::NonBlockingLockExclusive
    };
    let result = flock(file, action);
    #[cfg(all(target_os = "android", target_pointer_width = "64"))]
    if result == Err(rustix::io::Errno::NOSYS) {
        use nix::{
            errno::Errno,
            fcntl::{FcntlArg, fcntl},
            libc,
            sys::statfs::{FUSE_SUPER_MAGIC, fstatfs},
        };

        // Match LunaCrypt's fallback so the header check shares the lock used to open the vault.
        if fstatfs(file)?.filesystem_type() == FUSE_SUPER_MAGIC {
            let lock_type = if read_only {
                libc::F_RDLCK
            } else {
                libc::F_WRLCK
            };
            let range = libc::flock {
                l_type: lock_type as _,
                l_whence: libc::SEEK_SET as _,
                l_start: 0,
                l_len: 0,
                l_pid: 0,
            };
            loop {
                match fcntl(file, FcntlArg::F_OFD_SETLK(&range)) {
                    Err(Errno::EINTR) => continue,
                    result => return result.map(|_| ()).map_err(io::Error::from),
                }
            }
        }
    }
    result.map_err(io::Error::from)
}

fn open_with_password_config(
    path: &Path,
    password: &Password,
    read_only: bool,
    expected_digest: &[u8],
) -> NativeResult<Volume> {
    if expected_digest.len() != PASSWORD_DIGEST_SIZE {
        return Err(INVALID);
    }
    let file = OpenOptions::new()
        .read(true)
        .write(!read_only)
        .custom_flags(OFlags::NONBLOCK.bits() as i32)
        .open(path)
        .map_err(|error| backing_error(error, OPEN_BACKING))?;
    let metadata = file
        .metadata()
        .map_err(|error| backing_error(error, INSPECT_BACKING))?;
    if !metadata.is_file() || metadata.len() < PASSWORD_CONFIG_SIZE as u64 {
        return Err(CREDENTIAL_CHANGED);
    }
    lock_for_password_check(&file, read_only)
        .map_err(|error| backing_error(error, LOCK_BACKING))?;
    let mut config = [0; PASSWORD_CONFIG_SIZE];
    file.read_exact_at(&mut config, 0).map_err(|error| {
        if error.kind() == io::ErrorKind::UnexpectedEof {
            CREDENTIAL_CHANGED
        } else {
            backing_error(error, INSPECT_BACKING)
        }
    })?;
    if Sha256::digest(config).as_slice() != expected_digest {
        return Err(CREDENTIAL_CHANGED);
    }
    let volume = if read_only {
        Volume::open_container_file_read_only(file, "LunaCrypt vault", password)
    } else {
        Volume::open_container_file(file, "LunaCrypt vault", password)
    };
    volume.map_err(|error| mount_error(error, OPEN_BACKING))
}

struct PasswordConfig<'a> {
    bytes: &'a mut [u8; PASSWORD_CONFIG_SIZE],
    copied: usize,
}

impl Write for PasswordConfig<'_> {
    fn write(&mut self, buffer: &[u8]) -> io::Result<usize> {
        let count = buffer.len().min(self.bytes.len() - self.copied);
        self.bytes[self.copied..self.copied + count].copy_from_slice(&buffer[..count]);
        self.copied += count;
        if self.copied == self.bytes.len() {
            return Err(io::Error::other("vault header prefix collected"));
        }
        Ok(count)
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn password_config(volume: &Volume, bytes: &mut [u8; PASSWORD_CONFIG_SIZE]) -> NativeResult<()> {
    let mut header = PasswordConfig { bytes, copied: 0 };
    // Export reads from the mounted file. The writer stops it after the two v0.4.0 header slots.
    let result = volume.export_container_to_writer(&mut header);
    if header.copied == PASSWORD_CONFIG_SIZE {
        return Ok(());
    }
    Err(result
        .err()
        .map_or(CORRUPT, |error| mount_error(error, INSPECT_BACKING)))
}

#[cfg(any(target_os = "android", all(test, target_os = "linux")))]
fn create_direct_supported(code: i32) -> bool {
    code >> 16 == PUBLISH
        && matches!((code >> 8) & 0xff, 22 | 38 | 95)
        && code & 0xff == BACKING_UNSUPPORTED
}

#[cfg(any(target_os = "android", all(test, target_os = "linux")))]
fn create_direct(
    path: &Path,
    password: &Password,
    size: u64,
    chunk: u32,
    options: CreateOptions,
    kdf: KdfParams,
) -> NativeResult<Volume> {
    use std::{
        fs::{self, File, OpenOptions},
        os::{
            fd::AsRawFd,
            unix::fs::{MetadataExt, OpenOptionsExt},
        },
    };

    let name = path.file_name().ok_or(INVALID)?;
    let parent = path
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let io_error = |phase, error: io::Error| {
        let errno = error.raw_os_error().unwrap_or(0);
        operation_error(io_status(phase, errno), phase, errno)
    };
    let parent = File::open(parent).map_err(|error| io_error(DESTINATION, error))?;
    let target = Path::new("/proc/self/fd")
        .join(parent.as_raw_fd().to_string())
        .join(name);
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&target)
        .map_err(|error| io_error(CREATE_FINAL, error))?;
    // Until initialization finishes, leave a failed exclusive name for inspection.
    let identity = file.metadata().map_err(|error| {
        operation_error(
            CREATE_FAILED,
            INSPECT_BACKING,
            error.raw_os_error().unwrap_or(0),
        )
    })?;
    let volume = Volume::create_container_on_file_with_kdf_and_options(
        file,
        "LunaCrypt vault",
        password,
        size,
        chunk,
        options,
        kdf,
    )
    .map_err(|error| (mount_error(error, INITIALIZE) & !0xff) | CREATE_FAILED)?;
    let visible = fs::symlink_metadata(&target).map_err(|error| {
        operation_error(COMMIT_UNCERTAIN, PUBLISH, error.raw_os_error().unwrap_or(0))
    })?;
    if identity.dev() != visible.dev() || identity.ino() != visible.ino() {
        return Err(operation_error(COMMIT_UNCERTAIN, PUBLISH, 0));
    }
    parent.sync_all().map_err(|error| {
        operation_error(
            COMMIT_UNCERTAIN,
            SYNC_DIRECTORY,
            error.raw_os_error().unwrap_or(0),
        )
    })?;
    Ok(volume)
}

fn guard<T>(call: impl FnOnce() -> NativeResult<T>) -> NativeResult<T> {
    catch_unwind(AssertUnwindSafe(|| {
        PANIC_HOOK.call_once(|| std::panic::set_hook(Box::new(|_| {})));
        call()
    }))
    .unwrap_or(Err(INTERNAL))
}

fn status(call: impl FnOnce() -> NativeResult<()>) -> i32 {
    guard(call).err().unwrap_or(0)
}

fn value(call: impl FnOnce() -> NativeResult<i64>) -> i64 {
    guard(call).unwrap_or_else(|code| -i64::from(code))
}

fn with_mount<T>(
    handle: i64,
    call: impl FnOnce(&mut Mounted) -> NativeResult<T>,
) -> NativeResult<T> {
    let mounted = mounts()
        .lock()
        .map_err(|_| INTERNAL)?
        .get(&handle)
        .cloned()
        .ok_or(UNAVAILABLE)?;
    let mut mount = mounted.lock().map_err(|_| INTERNAL)?;
    call(mount.as_mut().ok_or(UNAVAILABLE)?)
}

fn insert(volume: Volume) -> NativeResult<i64> {
    let id = handle()?;
    let mount = Mounted {
        volume,
        revisions: BTreeMap::new(),
    };
    mounts()
        .lock()
        .map_err(|_| INTERNAL)?
        .insert(id, Arc::new(Mutex::new(Some(mount))));
    Ok(id)
}

fn input<'a, T>(pointer: *const T, length: usize) -> NativeResult<&'a [T]> {
    if length == 0 {
        return Ok(&[]);
    }
    if pointer.is_null() {
        return Err(INVALID);
    }
    // The JNI caller keeps the buffer alive for the synchronous invocation.
    Ok(unsafe { slice::from_raw_parts(pointer, length) })
}

fn path(pointer: *const u16, length: usize) -> NativeResult<Zeroizing<String>> {
    String::from_utf16(input(pointer, length)?)
        .map(Zeroizing::new)
        .map_err(|_| INVALID)
}

fn password(pointer: *const u8, length: usize) -> NativeResult<Password> {
    if !(1..=4096).contains(&length) {
        return Err(INVALID);
    }
    Ok(Password::new(Box::new(input(pointer, length)?.to_vec())))
}

fn internal_path(path: &str) -> NativeResult<()> {
    validate_vault_path(path).map_err(|_| INVALID)
}

fn lookup(volume: &Volume, path: &str) -> NativeResult<Option<FileInfo>> {
    match volume.stat(path) {
        Ok(entry) => Ok(Some(entry)),
        Err(VaultError::FileError(_)) => Ok(None),
        Err(error) => Err(vault_error(error)),
    }
}

fn vacant(volume: &Volume, path: &str) -> NativeResult<()> {
    if lookup(volume, path)?.is_some() {
        Err(CONFLICT)
    } else {
        Ok(())
    }
}

fn emit_info(
    ctx: *mut c_void,
    emit: EmitEntry,
    path: &str,
    size: u64,
    directory: bool,
    revision: i64,
) -> NativeResult<()> {
    let name = Zeroizing::new(path.encode_utf16().collect::<Vec<_>>());
    let size = i64::try_from(size).map_err(|_| INTERNAL)?;
    if emit(
        ctx,
        name.as_ptr(),
        name.len(),
        size,
        i32::from(directory),
        revision,
    ) == 0
    {
        return Err(INTERNAL);
    }
    Ok(())
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_create(
    name: *const u16,
    len: usize,
    secret: *const u8,
    secret_len: usize,
    size: i64,
    chunk: i32,
    cipher: i32,
    metadata: i64,
    fill: i32,
    memory_kib: i32,
    passes: i32,
    lanes: i32,
) -> i64 {
    value(|| {
        let name = path(name, len)?;
        let password = password(secret, secret_len)?;
        let cipher = match cipher {
            0 => CipherId::XChaCha20Poly1305,
            1 => CipherId::Aes256GcmSiv,
            2 => CipherId::Cascade,
            _ => return Err(INVALID),
        };
        let size = u64::try_from(size).map_err(|_| INVALID)?;
        let chunk = u32::try_from(chunk).map_err(|_| INVALID)?;
        let metadata = u64::try_from(metadata).map_err(|_| INVALID)?;
        let options = CreateOptions {
            cipher,
            metadata_capacity: (metadata != 0).then_some(metadata),
            fill_data_area: fill != 0,
        };
        let kdf = KdfParams::argon2id(
            u32::try_from(memory_kib).map_err(|_| INVALID)?,
            u32::try_from(passes).map_err(|_| INVALID)?,
            u32::try_from(lanes).map_err(|_| INVALID)?,
        )
        .map_err(vault_error)?;
        let path = Path::new(name.as_str());
        let volume = Volume::create_container_with_kdf_and_options(
            path, &password, size, chunk, options, kdf,
        )
        .map_err(|error| mount_error(error, INITIALIZE));
        #[cfg(target_os = "android")]
        let volume = match volume {
            Err(code) if create_direct_supported(code) => {
                create_direct(path, &password, size, chunk, options, kdf)
            }
            outcome => outcome,
        };
        insert(volume?)
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_open(
    name: *const u16,
    len: usize,
    secret: *const u8,
    secret_len: usize,
    read_only: i32,
    expected_digest: *const u8,
    expected_digest_len: usize,
) -> i64 {
    value(|| {
        let name = path(name, len)?;
        let password = password(secret, secret_len)?;
        let path = Path::new(name.as_str());
        let expected_digest = input(expected_digest, expected_digest_len)?;
        if !expected_digest.is_empty() {
            return insert(open_with_password_config(
                path,
                &password,
                read_only != 0,
                expected_digest,
            )?);
        }
        let open = if read_only != 0 {
            Volume::open_container_read_only
        } else {
            Volume::open_container
        };
        insert(open(path, &password).map_err(|error| mount_error(error, OPEN_BACKING))?)
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_password_config(id: i64, ctx: *mut c_void, copy: CopyRead) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let mut config = [0; PASSWORD_CONFIG_SIZE];
            password_config(&mount.volume, &mut config)?;
            if copy(ctx, config.as_ptr(), config.len()) == 0 {
                return Err(INTERNAL);
            }
            Ok(())
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_close(id: i64) -> i32 {
    status(|| {
        let mount = mounts().lock().map_err(|_| INTERNAL)?.remove(&id);
        if let Some(mount) = mount {
            let mut mounted = mount.lock().unwrap_or_else(|error| error.into_inner());
            mounted.take();
            readers()
                .lock()
                .map_err(|_| INTERNAL)?
                .retain(|_, open| open.mount != id);
        }
        Ok(())
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_names_equal(
    first: *const u16,
    first_len: usize,
    second: *const u16,
    second_len: usize,
) -> i64 {
    value(|| {
        let first = path(first, first_len)?;
        let second = path(second, second_len)?;
        let first = Zeroizing::new(first.nfkc().collect::<String>());
        let second = Zeroizing::new(second.nfkc().collect::<String>());
        Ok(i64::from(CaseFold::Full.case_eq(&first, &second)))
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_stat(
    id: i64,
    name: *const u16,
    len: usize,
    ctx: *mut c_void,
    emit: EmitEntry,
) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let name = path(name, len)?;
            if name.is_empty() {
                mount.volume.info().map_err(vault_error)?;
                return emit_info(ctx, emit, "", 0, true, 0);
            }
            internal_path(&name)?;
            let info = lookup(&mount.volume, &name)?.ok_or(NOT_FOUND)?;
            mount.entry(&info, ctx, emit)
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_list(
    id: i64,
    name: *const u16,
    len: usize,
    ctx: *mut c_void,
    start: StartList,
    emit: EmitEntry,
) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let name = path(name, len)?;
            let entries = if name.is_empty() {
                mount.volume.list_files()
            } else {
                internal_path(&name)?;
                let directory = lookup(&mount.volume, &name)?.ok_or(NOT_FOUND)?;
                if !directory.is_directory {
                    return Err(INVALID);
                }
                mount.volume.list_subtree(&name)
            }
            .map_err(vault_error)?;
            let direct = entries.iter().filter(|entry| {
                entry
                    .path
                    .rsplit_once('/')
                    .map_or(name.is_empty(), |(parent, _)| parent == name.as_str())
                    && entry.path != name.as_str()
            });
            let count = i32::try_from(direct.clone().count()).map_err(|_| INTERNAL)?;
            if start(ctx, count) == 0 {
                return Err(INTERNAL);
            }
            for entry in direct {
                mount.entry(entry, ctx, emit)?;
            }
            Ok(())
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_mkdir(id: i64, name: *const u16, len: usize) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let name = path(name, len)?;
            internal_path(&name)?;
            vacant(&mount.volume, &name)?;
            mount.volume.mkdir(&name).map_err(vault_error)
        })
    })
}

struct JavaInput {
    context: *mut c_void,
    get: ReadStream,
    remaining: u64,
}

impl JavaInput {
    fn finish(&mut self) -> io::Result<()> {
        let mut extra = Zeroizing::new([0u8]);
        if (self.get)(self.context, extra.as_mut_ptr(), 1) != -1 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid stream length",
            ));
        }
        Ok(())
    }
}

impl Read for JavaInput {
    fn read(&mut self, data: &mut [u8]) -> io::Result<usize> {
        if data.is_empty() || self.remaining == 0 {
            return Ok(0);
        }
        let length = data
            .len()
            .min(usize::try_from(self.remaining).unwrap_or(usize::MAX));
        let count = (self.get)(self.context, data.as_mut_ptr(), length);
        if count == -1 {
            return Ok(0);
        }
        let count = usize::try_from(count).map_err(|_| io::Error::other("input stream failed"))?;
        if count == 0 || count > length {
            return Err(io::Error::other("invalid input stream read"));
        }
        self.remaining -= count as u64;
        if self.remaining == 0 {
            self.finish()?;
        }
        Ok(count)
    }
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_add(
    id: i64,
    name: *const u16,
    len: usize,
    size: i64,
    ctx: *mut c_void,
    read: ReadStream,
) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let name = path(name, len)?;
            internal_path(&name)?;
            let size = u64::try_from(size).map_err(|_| INVALID)?;
            let info = mount.volume.info().map_err(vault_error)?;
            if size.div_ceil(u64::from(info.chunk_size))
                > info.free_space / u64::from(info.chunk_size)
            {
                return Err(NO_SPACE);
            }
            vacant(&mount.volume, &name)?;
            let mut stream = JavaInput {
                context: ctx,
                get: read,
                remaining: size,
            };
            if size == 0 {
                stream.finish().map_err(|_| IO)?;
            }
            mount
                .volume
                .add_file_from_reader(&name, size, &mut stream)
                .map_err(vault_error)
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_move(
    id: i64,
    from: *const u16,
    from_len: usize,
    to: *const u16,
    to_len: usize,
) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let from = path(from, from_len)?;
            let to = path(to, to_len)?;
            internal_path(&from)?;
            internal_path(&to)?;
            lookup(&mount.volume, &from)?.ok_or(NOT_FOUND)?;
            vacant(&mount.volume, &to)?;
            mount.volume.move_entry(&from, &to).map_err(vault_error)?;
            mount.move_tokens(&from, &to);
            Ok(())
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_remove(id: i64, name: *const u16, len: usize) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let name = path(name, len)?;
            internal_path(&name)?;
            let entry = lookup(&mount.volume, &name)?.ok_or(NOT_FOUND)?;
            if entry.is_directory
                && mount.volume.list_subtree(&name).map_err(vault_error)?.len() > 1
            {
                return Err(CONFLICT);
            }
            mount.volume.remove(&name, false).map_err(vault_error)?;
            mount.revisions.remove(name.as_str());
            Ok(())
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_remove_many(
    id: i64,
    names: *const u16,
    len: usize,
    count: i32,
    generation: i64,
) -> i32 {
    status(|| {
        let packed = path(names, len)?;
        let paths: Vec<_> = packed.split('\0').collect();
        if count < 1 || paths.len() != count as usize {
            return Err(INVALID);
        }
        for name in &paths {
            internal_path(name)?;
        }
        let selected: BTreeSet<_> = paths.iter().copied().collect();
        with_mount(id, |mount| {
            let info = mount.volume.info().map_err(vault_error)?;
            if u64::try_from(generation) != Ok(info.metadata_generation) {
                return Err(CONFLICT);
            }
            mount
                .volume
                .remove_many(&paths, true)
                .map_err(vault_error)?;
            mount.revisions.retain(|key, _| {
                let path = key.0.as_str();
                !selected.contains(path)
                    && !path
                        .match_indices('/')
                        .any(|(i, _)| selected.contains(&path[..i]))
            });
            Ok(())
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_available(id: i64) -> i64 {
    value(|| {
        with_mount(id, |mount| {
            let free = mount.volume.info().map_err(vault_error)?.free_space;
            i64::try_from(free).map_err(|_| INTERNAL)
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_details(id: i64, out: *mut i64, len: usize) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let info = mount.volume.info().map_err(vault_error)?;
            let cipher = match info.cipher {
                CipherId::XChaCha20Poly1305 => 0,
                CipherId::Aes256GcmSiv => 1,
                CipherId::Cascade => 2,
            };
            let [memory, passes, lanes] = match mount.volume.kdf_params().map_err(vault_error)? {
                KdfParams::Argon2id {
                    memory_cost,
                    time_cost,
                    parallelism,
                    ..
                } => [
                    i64::from(memory_cost),
                    i64::from(time_cost),
                    i64::from(parallelism),
                ],
                _ => return Err(UNAVAILABLE),
            };
            let details = [
                i64::try_from(info.data_capacity).map_err(|_| INTERNAL)?,
                i64::try_from(info.data_used).map_err(|_| INTERNAL)?,
                i64::try_from(info.free_space).map_err(|_| INTERNAL)?,
                i64::try_from(info.metadata_capacity).map_err(|_| INTERNAL)?,
                i64::try_from(info.metadata_used).map_err(|_| INTERNAL)?,
                i64::from(info.chunk_size),
                i64::try_from(info.file_count).map_err(|_| INTERNAL)?,
                i64::from(info.redundancy_degraded),
                cipher,
                memory,
                passes,
                lanes,
                i64::try_from(info.metadata_generation).map_err(|_| INTERNAL)?,
            ];
            if out.is_null() || len != details.len() {
                return Err(INVALID);
            }
            unsafe { out.copy_from_nonoverlapping(details.as_ptr(), details.len()) };
            Ok(())
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_open_reader(id: i64, name: *const u16, len: usize) -> i64 {
    value(|| {
        with_mount(id, |mount| {
            let name = path(name, len)?;
            internal_path(&name)?;
            let reader = mount.volume.open_file_reader(&name).map_err(vault_error)?;
            let handle = handle()?;
            readers()
                .lock()
                .map_err(|_| INTERNAL)?
                .insert(handle, OpenReader { mount: id, reader });
            Ok(handle)
        })
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_reader_read(
    id: i64,
    position: i64,
    length: i32,
    ctx: *mut c_void,
    copy: CopyRead,
) -> i64 {
    value(|| {
        let position = u64::try_from(position).map_err(|_| INVALID)?;
        let length = usize::try_from(length)
            .map_err(|_| INVALID)?
            .min(128 * 1024);
        if length == 0 {
            return Ok(0);
        }
        let reader = readers()
            .lock()
            .map_err(|_| INTERNAL)?
            .get(&id)
            .map(|open| open.reader.clone())
            .ok_or(READ_REVOKED)?;
        let mut bytes = Zeroizing::new(vec![0; length]);
        let count = reader.read_at(position, &mut bytes).map_err(vault_error)?;
        if count == 0 {
            return Ok(0);
        }
        if copy(ctx, bytes.as_ptr(), count) == 0 {
            return Err(INTERNAL);
        }
        Ok(count as i64)
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_close_reader(id: i64) -> i32 {
    status(|| {
        readers().lock().map_err(|_| INTERNAL)?.remove(&id);
        Ok(())
    })
}

#[unsafe(no_mangle)]
extern "C" fn lcrypt_publish(
    id: i64,
    from: *const u16,
    from_len: usize,
    source: i64,
    to: *const u16,
    to_len: usize,
    destination: i64,
) -> i32 {
    status(|| {
        with_mount(id, |mount| {
            let from = path(from, from_len)?;
            let to = path(to, to_len)?;
            let stage = mount.expected(&from, source)?.clone();
            let expected = if destination == 0 {
                None
            } else {
                Some(mount.expected(&to, destination)?.clone())
            };
            mount
                .volume
                .publish_file(&from, &stage, &to, expected.as_ref())
                .map_err(vault_error)?;
            mount.revisions.remove(to.as_str());
            mount.move_tokens(&from, &to);
            Ok(())
        })
    })
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use std::{
        fs,
        path::PathBuf,
        time::{SystemTime, UNIX_EPOCH},
    };

    use super::*;

    pub(super) struct Fixture(pub(super) PathBuf);

    impl Fixture {
        pub(super) fn new() -> Self {
            let suffix = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos();
            let temporary = std::env::temp_dir()
                .join(format!("lunacrypt-create-{}-{suffix}", std::process::id()));
            fs::create_dir(&temporary).unwrap();
            Self(temporary)
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn mount_errors_keep_only_operation_and_errno() {
        let mapped =
            |message: &str| mount_error(VaultError::FileError(message.to_owned()), INITIALIZE);
        assert_eq!(
            mapped("failed to open the vault: Permission denied (os error 13)"),
            operation_error(PERMISSION, OPEN_BACKING, 13)
        );
        assert_eq!(
            mapped("failed to create a temporary file: No space left on device (os error 28)"),
            operation_error(NO_SPACE, CREATE_TEMPORARY, 28)
        );
        assert_eq!(
            mapped(
                "failed to acquire the vault lock: Resource temporarily unavailable (os error 11)"
            ),
            operation_error(BACKING_BUSY, LOCK_BACKING, 11)
        );
        assert_eq!(
            mapped("refusing to overwrite existing destination 'test.luna'"),
            operation_error(CONFLICT, INITIALIZE, 0)
        );
        assert!(create_direct_supported(mapped(
            "failed to publish the new file: Invalid argument (os error 22)"
        )));
        assert!(!create_direct_supported(mapped(
            "failed to acquire the vault lock: Invalid argument (os error 22)"
        )));
        assert!(!create_direct_supported(mapped(
            "failed to publish the new file: Permission denied (os error 13)"
        )));
        assert!(!create_direct_supported(mount_error(
            VaultError::CommitUncertain(
                "directory durability was not confirmed: invalid argument (os error 22)".into()
            ),
            INITIALIZE
        )));
        assert!(!create_direct_supported(mapped(
            "failed to publish the new file: I/O error (os error 5)"
        )));
    }

    #[test]
    fn native_creation_checks_and_preserves_argon2id_costs() {
        let fixture = Fixture::new();
        let path = fixture.0.join("kdf.luna");
        let name: Vec<u16> = path.to_str().unwrap().encode_utf16().collect();
        let secret = b"native test password";
        let create = |memory_kib, passes, lanes| {
            lcrypt_create(
                name.as_ptr(),
                name.len(),
                secret.as_ptr(),
                secret.len(),
                1024 * 1024,
                64 * 1024,
                0,
                0,
                0,
                memory_kib,
                passes,
                lanes,
            )
        };
        for (memory_kib, passes, lanes) in [(8191, 1, 1), (8192, 129, 1), (8192, 1, 33), (-1, 1, 1)]
        {
            assert_eq!(create(memory_kib, passes, lanes), -i64::from(INVALID));
            assert!(fixture.0.read_dir().unwrap().next().is_none());
        }

        let mount = create(12 * 1024, 7, 12);
        assert!(mount > 0, "creation failed with {mount}");
        assert_eq!(lcrypt_close(mount), 0);
        let password = Password::new(Box::new(secret.to_vec()));
        let opened = Volume::open_container_read_only(&path, &password).unwrap();
        assert_eq!(
            opened.kdf_params().unwrap(),
            KdfParams::argon2id(12 * 1024, 7, 12).unwrap()
        );
    }

    #[test]
    fn exclusive_creation_produces_a_normal_vault_without_replacing_any_file() {
        let fixture = Fixture::new();
        let path = fixture.0.join("trip.luna");
        let password = Password::new(Box::new(b"native test password".to_vec()));
        let options = CreateOptions::default();
        let kdf = KdfParams::argon2id(8 * 1024, 2, 2).unwrap();
        fs::write(&path, b"existing data").unwrap();
        let result = create_direct(&path, &password, 1024 * 1024, 64 * 1024, options, kdf);
        assert!(matches!(result, Err(code) if code == operation_error(CONFLICT, CREATE_FINAL, 17)));
        assert_eq!(fs::read(&path).unwrap(), b"existing data");

        let created = fixture.0.join("new vault.luna");
        let volume =
            create_direct(&created, &password, 1024 * 1024, 64 * 1024, options, kdf).unwrap();
        drop(volume);
        let opened = Volume::open_container_read_only(&created, &password).unwrap();
        assert_eq!(opened.info().unwrap().free_space, 1024 * 1024);
        assert_eq!(opened.kdf_params().unwrap(), kdf);
    }

    #[test]
    fn saved_password_config_stays_bound_to_the_locked_vault_after_path_replacement() {
        let fixture = Fixture::new();
        let path = fixture.0.join("vault");
        let moved = fixture.0.join("moved");
        let password = Password::new(Box::new(b"native test password".to_vec()));
        let create = |path: &Path| {
            Volume::create_container_with_kdf_and_options(
                path,
                &password,
                1024 * 1024,
                64 * 1024,
                CreateOptions::default(),
                KdfParams::argon2id(8 * 1024, 1, 1).unwrap(),
            )
            .unwrap()
        };
        let volume = create(&path);
        let mut config = [0; PASSWORD_CONFIG_SIZE];
        password_config(&volume, &mut config).unwrap();
        let digest = Sha256::digest(config);
        assert!(matches!(
            open_with_password_config(&path, &password, false, &digest),
            Err(code) if code & 0xff == BACKING_BUSY
        ));

        fs::rename(&path, &moved).unwrap();
        drop(create(&path));
        let replacement = fs::read(&path).unwrap();
        let mut mounted_config = [0; PASSWORD_CONFIG_SIZE];
        password_config(&volume, &mut mounted_config).unwrap();
        assert_eq!(mounted_config, config);
        assert!(matches!(
            open_with_password_config(&path, &password, false, &digest),
            Err(CREDENTIAL_CHANGED)
        ));
        assert_eq!(fs::read(&path).unwrap(), replacement);

        drop(volume);
        let reader = open_with_password_config(&moved, &password, true, &digest).unwrap();
        let other_reader = open_with_password_config(&moved, &password, true, &digest).unwrap();
        drop((reader, other_reader));
        open_with_password_config(&moved, &password, false, &digest).unwrap();
    }
}

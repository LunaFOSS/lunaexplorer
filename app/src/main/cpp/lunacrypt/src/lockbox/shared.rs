//! Adapter for Android FUSE on 32-bit Bionic, where OFD locking requires flock64.
use super::{NativeResult, code, entries, locking};
use crate::{COMMIT_UNCERTAIN, CONFLICT, CORRUPT, INVALID, UNAVAILABLE, operation_error};
use lunalockbox::store::{HEAD, HEAD_LIMIT, Revision, check_name};
use rustix::{
    fs::{self, AtFlags, Mode, OFlags, RenameFlags},
    io::Errno,
};
use sha2::{Digest, Sha256};
use std::{
    fs::File,
    io::{self, Read, Write},
    sync::atomic::{AtomicBool, Ordering},
};

const SAFE: OFlags = OFlags::NOFOLLOW
    .union(OFlags::CLOEXEC)
    .union(OFlags::NONBLOCK)
    .union(OFlags::NOCTTY);
const NEW: OFlags = OFlags::WRONLY.union(OFlags::CREATE).union(OFlags::EXCL);
const LOCK: &str = ".publish.lock";

#[derive(Clone, Copy)]
#[repr(i32)]
enum Phase {
    Session = super::local::SESSION,
    Inspect,
    PublicationLock,
    Read,
    Create,
    Write,
    Publish,
    Sync,
}

impl Phase {
    fn error(self, error: io::Error) -> i32 {
        let errno = error
            .raw_os_error()
            .and_then(|e| u8::try_from(e).ok())
            .unwrap_or(0);
        let status = match (self, error.kind()) {
            (Self::Session | Self::PublicationLock, io::ErrorKind::WouldBlock) => CONFLICT,
            (Self::Create | Self::Publish, io::ErrorKind::AlreadyExists) => CONFLICT,
            (Self::Publish | Self::Sync, _) => COMMIT_UNCERTAIN,
            _ => UNAVAILABLE,
        };
        operation_error(status, self as i32, errno.into())
    }
}

pub(super) struct SharedFolder {
    dir: File,
    exclusive_create: AtomicBool,
}

impl SharedFolder {
    #[cfg(target_os = "android")]
    pub(super) fn on_android(parent: &File, name: &str) -> NativeResult<Option<Self>> {
        let dir = File::from(
            fs::openat(
                parent,
                name,
                SAFE | OFlags::RDONLY | OFlags::DIRECTORY,
                Mode::empty(),
            )
            .map_err(|e| super::local::open_error(e.into()))?,
        );
        let info = fs::fstatfs(&dir).map_err(|e| Phase::Inspect.error(e.into()))?;
        if info.f_type as u32 != libc::FUSE_SUPER_MAGIC as u32 {
            return Ok(None);
        }
        Self::open(dir).map(Some)
    }

    fn open(dir: File) -> NativeResult<Self> {
        locking::lock(&dir, true).map_err(|e| Phase::Session.error(e))?;
        Ok(Self {
            dir,
            exclusive_create: AtomicBool::new(false),
        })
    }

    pub(super) fn prepare_create(&self) -> NativeResult<()> {
        let first = entries(&self.dir)
            .map_err(|e| Phase::Inspect.error(e))?
            .next()
            .transpose()
            .map_err(|e| Phase::Inspect.error(e.into()))?;
        if first.is_some() {
            return Err(CONFLICT);
        }
        Ok(())
    }

    fn regular(&self, name: &str, flags: OFlags, phase: Phase) -> NativeResult<(File, u64)> {
        let fd = fs::openat(&self.dir, name, SAFE | flags, Mode::RUSR | Mode::WUSR)
            .map_err(|e| phase.error(e.into()))?;
        let file = File::from(fd);
        let meta = file.metadata().map_err(|e| Phase::Inspect.error(e))?;
        if !meta.is_file() {
            return Err(CORRUPT);
        }
        Ok((file, meta.len()))
    }

    pub(super) fn read(&self, name: &str, limit: usize) -> NativeResult<Vec<u8>> {
        check_name(name).map_err(code)?;
        let (file, size) = self.regular(name, OFlags::RDONLY, Phase::Read)?;
        if size > limit.min(HEAD_LIMIT) as u64 {
            return Err(super::TOO_LARGE);
        }
        let mut bytes = Vec::with_capacity(size as usize + 1);
        file.take(size + 1)
            .read_to_end(&mut bytes)
            .map_err(|e| Phase::Read.error(e))?;
        if bytes.len() as u64 != size {
            return Err(CORRUPT);
        }
        Ok(bytes)
    }

    pub(super) fn head(&self, limit: usize) -> NativeResult<(Vec<u8>, Revision)> {
        let bytes = self.read(HEAD, limit)?;
        let revision = Revision(Sha256::digest(&bytes).to_vec());
        Ok((bytes, revision))
    }

    pub(super) fn create(&self, name: &str, bytes: &[u8]) -> NativeResult<()> {
        check_name(name).map_err(code)?;
        if name == HEAD {
            return Err(INVALID);
        }
        self.install(name, bytes, false)
    }

    pub(super) fn publish(
        &self,
        expected: Option<&Revision>,
        bytes: &[u8],
    ) -> NativeResult<Revision> {
        let (lock, _) =
            self.regular(LOCK, OFlags::RDWR | OFlags::CREATE, Phase::PublicationLock)?;
        locking::lock(&lock, false).map_err(|e| Phase::PublicationLock.error(e))?;
        let next = Revision(Sha256::digest(bytes).to_vec());
        if let Some(previous) = expected
            && (next == *previous || self.head(HEAD_LIMIT)?.1 != *previous)
        {
            return Err(CONFLICT);
        }
        self.install(HEAD, bytes, expected.is_some())?;
        Ok(next)
    }

    fn install(&self, name: &str, bytes: &[u8], replace: bool) -> NativeResult<()> {
        if name != HEAD && self.exclusive_create.load(Ordering::Relaxed) {
            return self.create_new(name, bytes);
        }
        let mut nonce = [0_u8; 16];
        getrandom::fill(&mut nonce).map_err(|_| UNAVAILABLE)?;
        let temp = format!(".tmp-{:032x}", u128::from_le_bytes(nonce));
        let (mut file, _) = self.regular(&temp, NEW, Phase::Create)?;
        let written = file.write_all(bytes).and_then(|_| file.sync_all());
        drop(file);
        if let Err(error) = written {
            let _ = fs::unlinkat(&self.dir, temp.as_str(), AtFlags::empty());
            return Err(Phase::Write.error(error));
        }
        let result = if replace {
            fs::renameat(&self.dir, temp.as_str(), &self.dir, name)
        } else {
            fs::renameat_with(
                &self.dir,
                temp.as_str(),
                &self.dir,
                name,
                RenameFlags::NOREPLACE,
            )
        };
        self.finish(&temp, name, bytes, replace, result)
    }

    fn finish(
        &self,
        temp: &str,
        name: &str,
        bytes: &[u8],
        replace: bool,
        result: rustix::io::Result<()>,
    ) -> NativeResult<()> {
        if let Err(error) = result {
            if replace || !matches!(error, Errno::NOSYS | Errno::INVAL | Errno::OPNOTSUPP) {
                let _ = fs::unlinkat(&self.dir, temp, AtFlags::empty());
                return Err(Phase::Publish.error(error.into()));
            }
            self.exclusive_create.store(true, Ordering::Relaxed);
            if name != HEAD {
                fs::unlinkat(&self.dir, temp, AtFlags::empty())
                    .map_err(|e| Phase::Write.error(e.into()))?;
                return self.create_new(name, bytes);
            }
            // All writers hold .publish.lock across this absence check, rename and sync.
            let publish = match fs::statat(&self.dir, HEAD, AtFlags::SYMLINK_NOFOLLOW) {
                Ok(_) => Err(CONFLICT),
                Err(Errno::NOENT) => fs::renameat(&self.dir, temp, &self.dir, HEAD)
                    .map_err(|e| Phase::Publish.error(e.into())),
                Err(e) => Err(Phase::Inspect.error(e.into())),
            };
            if let Err(error) = publish {
                let _ = fs::unlinkat(&self.dir, temp, AtFlags::empty());
                return Err(error);
            }
        }
        self.dir.sync_all().map_err(|e| Phase::Sync.error(e))
    }

    fn create_new(&self, name: &str, bytes: &[u8]) -> NativeResult<()> {
        if name == HEAD {
            return Err(INVALID);
        }
        let (mut file, _) = self.regular(name, NEW, Phase::Create)?;
        file.write_all(bytes)
            .and_then(|_| file.sync_all())
            .map_err(|e| Phase::Sync.error(e))?;
        self.confirm_created(name, &file, bytes.len())
    }

    fn confirm_created(&self, name: &str, file: &File, size: usize) -> NativeResult<()> {
        let written = fs::fstat(file).map_err(|e| Phase::Sync.error(e.into()))?;
        let visible = fs::statat(&self.dir, name, AtFlags::SYMLINK_NOFOLLOW)
            .map_err(|e| Phase::Sync.error(e.into()))?;
        if written.st_dev != visible.st_dev
            || written.st_ino != visible.st_ino
            || usize::try_from(visible.st_size).ok() != Some(size)
        {
            return Err(operation_error(COMMIT_UNCERTAIN, Phase::Publish as i32, 0));
        }
        self.dir.sync_all().map_err(|e| Phase::Sync.error(e))
    }
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;
    use crate::tests::Fixture;
    use lunalockbox::store::{Local, Store};
    use std::{fs as files, os::unix::fs::symlink, path::Path};

    fn open(path: &Path) -> SharedFolder {
        SharedFolder::open(File::open(path).unwrap()).unwrap()
    }

    #[test]
    fn publication_and_revisions_interoperate_with_local_and_respect_its_locks() {
        let folder = Fixture::new();
        let shared = open(&folder.0);
        shared.prepare_create().unwrap();
        let desktop = Local::open(&folder.0).unwrap();
        let first = shared.publish(None, b"one").unwrap();
        assert!(shared.prepare_create().is_err());
        assert_eq!(desktop.head(100).unwrap().1.0, first.0);
        let second = desktop.publish(Some(&first), b"two").unwrap();
        assert_eq!(shared.publish(Some(&first), b"stale").err(), Some(CONFLICT));
        let lock = File::open(folder.0.join(LOCK)).unwrap();
        lock.try_lock().unwrap();
        let failure = shared.publish(Some(&second), b"busy").err().unwrap();
        assert_eq!(failure & 255, CONFLICT);
        assert_eq!(failure >> 16, Phase::PublicationLock as i32);
        assert_eq!(shared.head(100).unwrap().0, b"two");
        drop(lock);
        shared.publish(Some(&second), b"three").unwrap();
        assert_eq!(desktop.head(100).unwrap().0, b"three");
        drop(shared);
        drop(desktop);
        let exclusive = File::open(&folder.0).unwrap();
        exclusive.try_lock().unwrap();
        let failure = SharedFolder::open(File::open(&folder.0).unwrap())
            .err()
            .unwrap();
        assert_eq!(failure & 255, CONFLICT);
        assert_eq!(failure >> 16, Phase::Session as i32);
    }

    #[test]
    fn missing_no_replace_publishes_the_staged_head_without_truncating_other_entries() {
        let folder = Fixture::new();
        let shared = open(&folder.0);
        let lock = File::create(folder.0.join(LOCK)).unwrap();
        lock.try_lock().unwrap();
        let temp = folder.0.join(".tmp-test");
        let head = folder.0.join(HEAD);
        let attempt = || shared.finish(".tmp-test", HEAD, b"catalog", false, Err(Errno::OPNOTSUPP));
        files::write(&temp, b"catalog").unwrap();
        let staged = File::open(&temp).unwrap();
        staged.sync_all().unwrap();
        attempt().unwrap();
        assert_eq!(
            fs::fstat(&staged).unwrap().st_ino,
            fs::stat(&head).unwrap().st_ino
        );
        files::write(&temp, b"other").unwrap();
        assert_eq!(attempt().unwrap_err() & 255, CONFLICT);
        assert_eq!(files::read(&head).unwrap(), b"catalog");
        assert!(!temp.exists());
        files::remove_file(&head).unwrap();
        symlink("missing", &head).unwrap();
        files::write(&temp, b"other").unwrap();
        assert_eq!(attempt().unwrap_err() & 255, CONFLICT);
        assert!(head.is_symlink());
        assert!(!temp.exists());
    }

    #[test]
    fn unsupported_no_replace_uses_exclusive_creation_and_never_truncates() {
        for errno in [Errno::NOSYS, Errno::INVAL, Errno::OPNOTSUPP] {
            let folder = Fixture::new();
            let shared = open(&folder.0);
            files::write(folder.0.join(".tmp-test"), b"initial").unwrap();
            shared
                .finish(".tmp-test", HEAD, b"initial", false, Err(errno))
                .unwrap();
            assert!(!folder.0.join(".tmp-test").exists());
            assert!(shared.publish(None, b"replacement").is_err());
            let key = "a".repeat(64);
            shared.create(&key, b"data").unwrap();
            assert!(shared.create(&key, b"overwritten").is_err());
            assert_eq!(shared.read(&key, 4).unwrap(), b"data");
            assert_eq!(shared.read(&key, 3).err(), Some(super::super::TOO_LARGE));
            let (bytes, revision) = shared.head(100).unwrap();
            assert_eq!(bytes, b"initial");
            let pinned = File::open(folder.0.join(HEAD)).unwrap();
            shared.publish(Some(&revision), b"next").unwrap();
            assert_eq!(io::read_to_string(pinned).unwrap(), "initial");
            assert_eq!(shared.head(100).unwrap().0, b"next");
        }
    }

    #[test]
    fn direct_creation_never_confirms_a_missing_truncated_or_replaced_record() {
        let folder = Fixture::new();
        let shared = open(&folder.0);
        assert_eq!(shared.create_new(HEAD, b"no").unwrap_err(), INVALID);
        let key = "d".repeat(64);
        let path = folder.0.join(&key);
        let (mut original, _) = shared.regular(&key, NEW, Phase::Create).unwrap();
        original.write_all(b"one").unwrap();
        let check = || shared.confirm_created(&key, &original, 3).unwrap_err() & 255;
        original.set_len(1).unwrap();
        assert_eq!(check(), COMMIT_UNCERTAIN);
        files::remove_file(&path).unwrap();
        assert_eq!(check(), COMMIT_UNCERTAIN);
        files::write(&path, b"two").unwrap();
        assert_eq!(check(), COMMIT_UNCERTAIN);
        assert_eq!(files::read(&path).unwrap(), b"two");
    }

    #[test]
    fn no_direct_retry_after_ambiguous_publication_or_a_failed_update() {
        let folder = Fixture::new();
        let shared = open(&folder.0);
        for (replace, errno) in [
            (false, Errno::IO),
            (false, Errno::ACCESS),
            (true, Errno::INVAL),
        ] {
            files::write(folder.0.join(".tmp-test"), b"data").unwrap();
            let failure = shared
                .finish(".tmp-test", HEAD, b"data", replace, Err(errno))
                .unwrap_err();
            assert_eq!(failure & 255, COMMIT_UNCERTAIN);
            assert_eq!((failure >> 8) & 255, errno.raw_os_error());
            assert!(!folder.0.join(HEAD).exists());
        }
    }

    #[test]
    fn shared_objects_and_locks_cannot_follow_links_or_escape_the_open_directory() {
        let folder = Fixture::new();
        let path = folder.0.join("vault");
        files::create_dir(&path).unwrap();
        let shared = open(&path);
        let moved = folder.0.join("moved");
        files::rename(&path, &moved).unwrap();
        files::create_dir(&path).unwrap();
        let key = "b".repeat(64);
        let other = folder.0.join("outside");
        files::write(&other, b"untouched").unwrap();
        for name in [LOCK, HEAD, &key] {
            symlink(&other, moved.join(name)).unwrap();
        }
        assert!(shared.read(&key, 100).is_err());
        assert!(shared.head(100).is_err());
        assert!(shared.publish(None, b"data").is_err());
        assert!(shared.create(&key, b"data").is_err());
        assert!(shared.create("../outside", b"data").is_err());
        assert!(shared.create(HEAD, b"data").is_err());
        let other_key = "c".repeat(64);
        shared.create(&other_key, b"data").unwrap();
        assert!(moved.join(&other_key).exists());
        assert_eq!(files::read_dir(path).unwrap().count(), 0);
        assert_eq!(files::read(other).unwrap(), b"untouched");
    }
}

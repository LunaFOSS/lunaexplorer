//! Extract only to the explicitly approved, previously absent directory.
//! Reserve the final names before reading plaintext. Never publish a staging path.
use super::{
    DIRECTORY, EmitRow, INVALID, NativeResult, PATH, TOO_LARGE, code, directory, entries,
    manifest::{marker, outside_parent},
};
use lunalockbox::{
    Entry, Error, Vault,
    store::{HEAD, Store},
    validate_path,
};
use rustix::fs::{self, AtFlags, Mode, OFlags};
use sha2::{Digest, Sha256};
use std::{
    cell::Cell,
    fs::File,
    io::{Read, Seek, Write},
    os::unix::fs::MetadataExt,
};
use zeroize::{Zeroize, Zeroizing};

const IO: i32 = 7;
const CONFLICT: i32 = 3;
const CHUNK: usize = 1024 * 1024;
const MAX_RECORDS: usize = 32 * 1024 * 1024 / size_of::<Slot>();

fn create_error(error: rustix::io::Errno) -> i32 {
    match error {
        rustix::io::Errno::EXIST => CONFLICT,
        rustix::io::Errno::INVAL | rustix::io::Errno::NAMETOOLONG => INVALID,
        _ => IO,
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct Stamp {
    device: u64,
    inode: u64,
    size: u64,
    changed: (i64, i64),
}

impl Stamp {
    fn read(file: &File, dir: bool) -> NativeResult<Self> {
        let m = file.metadata().map_err(|_| IO)?;
        if (dir && !m.is_dir()) || (!dir && (!m.is_file() || m.nlink() != 1)) {
            return Err(CONFLICT);
        }
        // Creating or removing descendants changes directory size and ctime.
        Ok(Self {
            device: m.dev(),
            inode: m.ino(),
            size: if dir { 0 } else { m.len() },
            changed: if dir {
                (0, 0)
            } else {
                (m.ctime(), m.ctime_nsec())
            },
        })
    }

    fn at(parent: &File, name: &str, dir: bool) -> NativeResult<Self> {
        let fd = fs::openat(parent, name, PATH, Mode::empty()).map_err(|_| CONFLICT)?;
        Self::read(&fd.into(), dir)
    }

    fn check(&self, parent: &File, name: &str, dir: bool) -> NativeResult<()> {
        if *self != Self::at(parent, name, dir)? {
            return Err(CONFLICT);
        }
        Ok(())
    }
}

// A trailing slash distinguishes directory keys. Borrow the authenticated paths
// so a long chain needs one small record per level, not copies of each prefix.
struct Slot<'a> {
    path: &'a str,
    source: Option<&'a Entry>,
    stamp: Cell<Stamp>,
}

impl Slot<'_> {
    fn location<'a>(&'a self, root: &File) -> NativeResult<(File, &'a str)> {
        let path = self.path.trim_end_matches('/');
        let (parent, name) = path.rsplit_once('/').unwrap_or(("", path));
        Ok((directory(root, parent).map_err(|_| CONFLICT)?, name))
    }
}

struct Output<'a> {
    target: &'a str,
    parent: File,
    root: File,
    name: &'a str,
    anchor: Stamp,
    slots: Vec<Slot<'a>>,
    complete: bool,
}

impl<'a> Output<'a> {
    fn create(target: &'a str) -> NativeResult<Self> {
        let (parent, name) = outside_parent(target)?;
        fs::mkdirat(&parent, name, Mode::RWXU).map_err(create_error)?;
        let root =
            File::from(fs::openat(&parent, name, DIRECTORY, Mode::empty()).map_err(|_| CONFLICT)?);
        let anchor = Stamp::read(&root, true)?;
        Ok(Self {
            target,
            parent,
            root,
            name,
            anchor,
            slots: Vec::new(),
            complete: false,
        })
    }

    fn check_root(&self) -> NativeResult<()> {
        let (parent, _) = outside_parent(self.target)?;
        if Stamp::read(&parent, true)? != Stamp::read(&self.parent, true)? {
            return Err(CONFLICT);
        }
        self.anchor.check(&parent, self.name, true)
    }

    // Even an open descriptor may have been moved out of the approved tree.
    // Check each directory identity and reject injected vault markers again
    // before writing a chunk, including after a slow remote read.
    fn checked_parent(&self, path: &str) -> NativeResult<File> {
        let mut dir = self.root.try_clone().map_err(|_| IO)?;
        let mut start = 0;
        for (end, _) in path
            .match_indices('/')
            .chain(std::iter::once((path.len(), "")))
        {
            if !matches!(
                fs::statat(&dir, HEAD, AtFlags::SYMLINK_NOFOLLOW),
                Err(rustix::io::Errno::NOENT)
            ) {
                return Err(CONFLICT);
            }
            if end == path.len() {
                break;
            }
            let key = &path[..=end];
            let index = self
                .slots
                .binary_search_by(|s| s.path.cmp(key))
                .map_err(|_| CONFLICT)?;
            dir = fs::openat(&dir, &path[start..end], DIRECTORY, Mode::empty())
                .map_err(|_| CONFLICT)?
                .into();
            if self.slots[index].stamp.get() != Stamp::read(&dir, true)? {
                return Err(CONFLICT);
            }
            start = end + 1;
        }
        Ok(dir)
    }

    fn reserve(&mut self, path: &'a str, source: Option<&'a Entry>) -> NativeResult<()> {
        if self.slots.len() >= MAX_RECORDS {
            return Err(TOO_LARGE);
        }
        self.slots.try_reserve(1).map_err(|_| TOO_LARGE)?;
        let key = path.trim_end_matches('/');
        let name = key.rsplit('/').next().ok_or(INVALID)?;
        let parent = self.checked_parent(key)?;
        let stamp = if source.is_none() {
            fs::mkdirat(&parent, name, Mode::RWXU).map_err(create_error)?;
            Stamp::at(&parent, name, true)?
        } else {
            let flags =
                OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::CLOEXEC | OFlags::NOFOLLOW;
            let fd =
                fs::openat(&parent, name, flags, Mode::RUSR | Mode::WUSR).map_err(create_error)?;
            Stamp::read(&fd.into(), false)?
        };
        self.slots.push(Slot {
            path,
            source,
            stamp: Cell::new(stamp),
        });
        Ok(())
    }

    // O_EXCL catches aliases. Check actual directory spellings as well, for
    // filesystems that silently normalize a single name even without a collision.
    fn check_tree(&self, emit: &EmitRow<'_>, bytes: u64) -> NativeResult<()> {
        self.check_root()?;
        let mut found = false;
        for (i, item) in entries(&self.parent).map_err(|_| IO)?.enumerate() {
            if i.is_multiple_of(128) {
                emit(&[], bytes)?;
            }
            if item.map_err(|_| IO)?.file_name().to_bytes() == self.name.as_bytes() {
                found = true;
                break;
            }
        }
        if !found {
            return Err(CONFLICT);
        }
        let mut count = 0usize;
        let mut path = Zeroizing::new(String::new());
        let folders = self
            .slots
            .iter()
            .filter(|s| s.source.is_none())
            .map(|s| s.path);
        for prefix in std::iter::once("").chain(folders) {
            let dir = directory(&self.root, prefix).map_err(|_| CONFLICT)?;
            for item in entries(&dir).map_err(|_| IO)? {
                if count.is_multiple_of(128) {
                    emit(&[], bytes)?;
                }
                let item = item.map_err(|_| IO)?;
                let name = item.file_name().to_str().map_err(|_| CONFLICT)?;
                path.clear();
                path.push_str(prefix);
                path.push_str(name);
                let handle =
                    File::from(fs::openat(&dir, name, PATH, Mode::empty()).map_err(|_| CONFLICT)?);
                let folder = handle.metadata().map_err(|_| IO)?.is_dir();
                if folder {
                    path.push('/');
                }
                let i = self
                    .slots
                    .binary_search_by(|s| s.path.cmp(path.as_str()))
                    .map_err(|_| CONFLICT)?;
                if self.slots[i].stamp.get() != Stamp::read(&handle, folder)? {
                    return Err(CONFLICT);
                }
                count += 1;
            }
        }
        if count != self.slots.len() {
            return Err(CONFLICT);
        }
        emit(&[], bytes)?;
        self.check_root()
    }

    fn write(
        &self,
        vault: &Vault<impl Store>,
        slot: &Slot<'_>,
        entry: &Entry,
        transfer: &mut Transfer<'_>,
    ) -> NativeResult<()> {
        let (dir, name) = slot.location(&self.root)?;
        let expected = slot.stamp.get();
        expected.check(&dir, name, false)?;
        // No truncation, no symlinks. Reject a linked, changed or replaced placeholder.
        let flags = OFlags::CLOEXEC
            | OFlags::NOFOLLOW
            | OFlags::NONBLOCK
            | OFlags::NOCTTY
            | if transfer.verify {
                OFlags::RDWR
            } else {
                OFlags::WRONLY
            };
        let mut file =
            File::from(fs::openat(&dir, name, flags, Mode::empty()).map_err(|_| CONFLICT)?);
        if expected.size != 0 || Stamp::read(&file, false)? != expected {
            return Err(CONFLICT);
        }
        let anchor = |file: &File| -> NativeResult<Stamp> {
            self.check_root()?;
            let parent = self.checked_parent(slot.path)?;
            let current = Stamp::read(file, false)?;
            current.check(&parent, name, false)?;
            Ok(current)
        };
        let result = (|| {
            let mut digest = transfer.verify.then(Sha256::new);
            let mut offset = 0;
            while offset < entry.size() {
                let len = (entry.size() - offset).min(CHUNK as u64) as usize;
                let bytes = &mut transfer.buffer[..len];
                if vault.read_at(entry.path(), offset, bytes).map_err(code)? != len {
                    return Err(code(Error::Corrupt));
                }
                (transfer.emit)(&[], transfer.bytes)?;
                if anchor(&file)?.size != offset {
                    return Err(CONFLICT);
                }
                file.write_all(bytes).map_err(|_| IO)?;
                if let Some(digest) = &mut digest {
                    digest.update(&*bytes);
                }
                bytes.zeroize();
                offset += len as u64;
                transfer.bytes = transfer.bytes.checked_add(len as u64).ok_or(TOO_LARGE)?;
                (transfer.emit)(&[], transfer.bytes)?;
            }
            if entry.modified_nanos().is_some() {
                file.set_modified(entry.modified().ok_or(INVALID)?)
                    .map_err(|_| IO)?;
            }
            file.sync_all().map_err(|_| IO)?;
            if let Some(digest) = digest {
                file.rewind().map_err(|_| IO)?;
                let mut output = Sha256::new();
                let mut left = entry.size();
                while left > 0 {
                    (transfer.emit)(&[], transfer.bytes)?;
                    let len = left.min(CHUNK as u64) as usize;
                    let bytes = &mut transfer.buffer[..len];
                    file.read_exact(bytes).map_err(|_| IO)?;
                    output.update(&*bytes);
                    bytes.zeroize();
                    left -= len as u64;
                }
                if digest.finalize() != output.finalize() {
                    return Err(IO);
                }
            }
            let final_stamp = anchor(&file)?;
            if final_stamp.size != entry.size() {
                return Err(CONFLICT);
            }
            slot.stamp.set(final_stamp);
            Ok(())
        })();
        if result.is_err() {
            // Only the descriptor already known to be ours can be truncated.
            let _ = file.set_len(0);
            if let Ok(stamp) = Stamp::read(&file, false) {
                slot.stamp.set(stamp);
            }
        }
        result
    }
}

impl Drop for Output<'_> {
    fn drop(&mut self) {
        if self.complete {
            return;
        }
        // Never recursively delete an output path. Leave replacements alone,
        // including anything another app may have added while we were running.
        for slot in self.slots.iter().rev() {
            let Ok((parent, name)) = slot.location(&self.root) else {
                continue;
            };
            let folder = slot.source.is_none();
            if slot.stamp.get().check(&parent, name, folder).is_ok() {
                let flags = if folder {
                    AtFlags::REMOVEDIR
                } else {
                    AtFlags::empty()
                };
                let _ = fs::unlinkat(parent, name, flags);
            }
        }
        if self.anchor.check(&self.parent, self.name, true).is_ok() {
            let _ = fs::unlinkat(&self.parent, self.name, AtFlags::REMOVEDIR);
        }
    }
}

struct Transfer<'a> {
    emit: &'a EmitRow<'a>,
    buffer: Zeroizing<Vec<u8>>,
    bytes: u64,
    verify: bool,
}

pub(super) fn extract(
    vault: &Vault<impl Store>,
    fields: &[&str],
    emit: &EmitRow<'_>,
) -> NativeResult<i64> {
    let [prefix, target, rest @ ..] = fields else {
        return Err(INVALID);
    };
    let verify = match rest {
        [] => false,
        ["verify"] => true,
        _ => return Err(INVALID),
    };
    let mut folder = Zeroizing::new(String::new());
    if !prefix.is_empty() {
        validate_path(prefix).map_err(code)?;
        folder.push_str(prefix);
        folder.push('/');
    }
    let files = vault.files().map_err(code)?;
    let first = files.partition_point(|file| file.path() < folder.as_str());
    let selected = &files[first..];
    if !prefix.is_empty()
        && !selected
            .first()
            .is_some_and(|f| f.path().starts_with(folder.as_str()))
    {
        return Err(code(Error::NotFound));
    }

    emit(&[], 0)?;
    let mut output = Output::create(target)?;
    let mut previous = "";
    for entry in selected {
        let Some(path) = entry.path().strip_prefix(folder.as_str()) else {
            break;
        };
        emit(&[], 0)?;
        output.check_root()?;
        for (slash, _) in path.match_indices('/') {
            let dir = &path[..=slash];
            if !previous.starts_with(dir) {
                emit(&[], 0)?;
                output.reserve(dir, None)?;
            }
        }
        if entry.size() != 0
            || !entry.path().contains('/')
            || !marker(entry.path(), &vault.tags(entry.path()).map_err(code)?)
        {
            output.reserve(path, Some(entry))?;
        }
        previous = path;
    }
    output.check_tree(emit, 0)?;
    let mut transfer = Transfer {
        emit,
        buffer: Zeroizing::new(vec![0; CHUNK]),
        bytes: 0,
        verify,
    };
    let mut count = 0;
    for slot in &output.slots {
        if let Some(entry) = slot.source {
            emit(&[], transfer.bytes)?;
            output.write(vault, slot, entry, &mut transfer)?;
            count += 1;
        }
    }
    output.check_tree(emit, transfer.bytes)?;
    output.complete = true;
    Ok(count)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::Fixture;
    use lunalockbox::{Import, store::Local};
    use std::{
        fs, io,
        os::unix::fs::symlink,
        time::{Duration, UNIX_EPOCH},
    };

    fn sample(temp: &Fixture) -> Vault<Local> {
        Vault::create(
            Local::create(temp.0.join("vault")).unwrap(),
            b"synthetic credential",
        )
        .unwrap()
    }

    #[test]
    fn verified_subtree_preserves_names_dates_and_empty_directories() -> io::Result<()> {
        let temp = Fixture::new();
        let mut vault = sample(&temp);
        let modified = UNIX_EPOCH + Duration::new(1234567890, 123456789);
        let ordinary = "album/.luna-directory-00000000-0000-0000-0000-000000000000";
        let inputs = [
            (
                "album/empty/.luna-directory-00000000-0000-0000-0000-000000000000",
                &["luna-directory:00000000-0000-0000-0000-000000000000"][..],
                "",
            ),
            (ordinary, &[], ""),
            ("album/猫/01.png", &[], "first"),
            ("album/猫/02.png", &[], "second"),
            ("album-2/also", &[], "unrelated"),
            ("albums/private", &[], "unrelated"),
        ];
        vault
            .add_many(inputs.map(|(path, tags, content)| Import {
                path,
                tags,
                size: content.len() as u64,
                modified: Some(modified),
                open: move || Ok(content.as_bytes()),
            }))
            .unwrap();
        let target = temp.0.join("extract");
        let name = target.to_str().unwrap();
        let emit = |text: &[u16], n| {
            assert!(text.is_empty() && n <= 11);
            Ok(())
        };
        assert_eq!(extract(&vault, &["album", name, "verify"], &emit), Ok(3));
        assert_eq!(fs::read_dir(&target)?.count(), 3);
        assert_eq!(fs::read_dir(target.join("empty"))?.count(), 0);
        assert!(target.join(&ordinary[6..]).is_file());
        assert_eq!(fs::read_to_string(target.join("猫/01.png"))?, "first");
        assert_eq!(fs::read_to_string(target.join("猫/02.png"))?, "second");
        assert_eq!(
            fs::metadata(target.join("猫/02.png"))?.modified()?,
            modified
        );
        assert_eq!(extract(&vault, &["album", name], &emit), Err(CONFLICT));
        assert_eq!(
            extract(&vault, &["missing", name], &emit),
            Err(code(Error::NotFound))
        );
        assert_eq!(extract(&vault, &["../bad", name], &emit), Err(INVALID));
        assert_eq!(
            extract(&vault, &["album", name, "replace"], &emit),
            Err(INVALID)
        );
        let empty = temp.0.join("no-files");
        assert_eq!(
            extract(&vault, &["album/empty", empty.to_str().unwrap()], &emit),
            Ok(0)
        );
        assert_eq!(fs::read_dir(empty)?.count(), 0);
        Ok(())
    }

    #[test]
    fn cancel_mid_chunk_and_failed_verification_remove_only_our_outputs() -> io::Result<()> {
        let temp = Fixture::new();
        let mut vault = sample(&temp);
        let data = vec![22u8; CHUNK + 17];
        vault
            .add("photos/input", &[], data.len() as u64, data.as_slice())
            .unwrap();
        let target = temp.0.join("final");
        let args = ["", target.to_str().unwrap(), "verify"];
        let cancel = |_: &[u16], n| {
            if n > 0 {
                Err(super::super::CLOSED)
            } else {
                Ok(())
            }
        };
        assert_eq!(
            extract(&vault, &args[..2], &cancel),
            Err(super::super::CLOSED)
        );
        assert!(!target.exists());
        let path = target.join("photos/input");
        let corrupt = Cell::new(false);
        assert_eq!(
            extract(&vault, &args, &|_, n| {
                if n == data.len() as u64 && !corrupt.replace(true) {
                    File::options()
                        .write(true)
                        .open(&path)
                        .unwrap()
                        .write_all(&[3])
                        .unwrap();
                }
                Ok(())
            }),
            Err(IO)
        );
        assert!(corrupt.get() && !target.exists());
        assert_eq!(
            extract(&vault, &args, &|_, n| {
                if n > 0 {
                    fs::write(target.join("other"), "keep").unwrap();
                    return Err(super::super::CLOSED);
                }
                Ok(())
            }),
            Err(super::super::CLOSED)
        );
        assert_eq!(fs::read_to_string(target.join("other"))?, "keep");
        assert!(!path.exists());
        Ok(())
    }

    #[test]
    fn untrusted_directory_changes_are_rejected_before_writing() -> io::Result<()> {
        let temp = Fixture::new();
        let path = temp.0.join("output");
        let mut output = Output::create(path.to_str().unwrap()).unwrap();
        output.reserve("nested/", None).unwrap();
        assert!(output.checked_parent("nested/file").is_ok());
        fs::write(path.join("nested/head.llb"), "keep")?;
        assert!(output.checked_parent("nested/file").is_err());
        fs::rename(path.join("nested"), path.join("other"))?;
        fs::create_dir(path.join("nested"))?;
        assert!(output.checked_parent("nested/file").is_err());
        drop(output);
        assert!(path.join("nested").exists());
        assert_eq!(fs::read_to_string(path.join("other/head.llb"))?, "keep");
        Ok(())
    }

    #[test]
    fn rejects_vault_destinations_symlinks_and_replaced_or_linked_files() -> io::Result<()> {
        let temp = Fixture::new();
        let mut vault = sample(&temp);
        vault.add("sub/note", &[], 7, &b"private"[..]).unwrap();
        let other = temp.0.join("other");
        fs::create_dir(&other)?;
        symlink(&other, temp.0.join("link"))?;
        let emit = |_: &[u16], _: u64| Ok(());
        for path in [
            "vault/output",
            "link/output",
            "link",
            "head.llb",
            "../output",
        ] {
            let target = temp.0.join(path);
            assert!(extract(&vault, &["", target.to_str().unwrap()], &emit).is_err());
        }
        assert_eq!(fs::read_dir(&other)?.count(), 0);
        let keep = other.join("keep");
        fs::write(&keep, "keep")?;
        for link in ["symlink", "hardlink", "rename"] {
            let target = temp.0.join(link);
            let leaf = target.join("sub/note");
            let swapped = Cell::new(false);
            let result = extract(&vault, &["", target.to_str().unwrap()], &|_, _| {
                if leaf.exists() && !swapped.replace(true) {
                    match link {
                        "symlink" => {
                            fs::remove_file(&leaf).unwrap();
                            symlink(&keep, &leaf).unwrap();
                        }
                        "hardlink" => fs::hard_link(&leaf, other.join("linked")).unwrap(),
                        _ => fs::rename(&leaf, target.join("sub/NOTE")).unwrap(),
                    }
                }
                Ok(())
            });
            assert!(swapped.get() && result.is_err());
            assert_eq!(fs::read_to_string(&keep)?, "keep");
        }
        assert_eq!(fs::metadata(other.join("linked"))?.len(), 0);
        Ok(())
    }
}

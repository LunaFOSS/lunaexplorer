use super::{Backend, DIRECTORY, INVALID, NativeResult, READ, code, directory, request};
use lunalockbox::{
    Checkpoint, Error, Result, Vault,
    store::{Local, MaintenanceStore},
};
use rustix::fs::{self, Mode};
use sha2::{Digest, Sha256};
use std::{
    fs::File,
    io::Read,
    os::{fd::AsRawFd, unix::fs::MetadataExt},
    path::Path,
};
use zeroize::Zeroizing;

pub(super) fn folder_identity(parent: &File, name: &str) -> NativeResult<String> {
    let info = fs::statat(parent, name, fs::AtFlags::SYMLINK_NOFOLLOW).map_err(|_| 7)?;
    Ok(format!("{}:{}", info.st_dev, info.st_ino))
}

// Bind the user's preview to the same inventory even if the directory enumeration order changes.
fn stamp(mut rows: Vec<[u8; 32]>) -> [u8; 32] {
    rows.sort_unstable();
    Sha256::digest(rows.as_flattened()).into()
}

fn local_stamp(dir: &File, emit: &super::EmitRow<'_>) -> NativeResult<[u8; 32]> {
    let mut rows = Vec::new();
    for entry in super::entries(dir).map_err(|_| 7)? {
        let entry = entry.map_err(|_| 7)?;
        let name = entry.file_name();
        if name.to_bytes().len() != 64
            || !name
                .to_bytes()
                .iter()
                .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
        {
            continue;
        }
        if rows.len() >= 512 * 1024 {
            return Err(super::TOO_LARGE);
        }
        if rows.len().is_multiple_of(256) {
            emit(&[], 0)?;
        }
        let file = File::from(fs::openat(dir, name, super::PATH, Mode::empty()).map_err(|_| 7)?);
        let meta = file.metadata().map_err(|_| 7)?;
        if !meta.is_file() || meta.nlink() != 1 {
            return Err(INVALID);
        }
        let mut item = Sha256::new();
        item.update(name.to_bytes());
        item.update(meta.dev().to_le_bytes());
        item.update(meta.ino().to_le_bytes());
        item.update(meta.len().to_le_bytes());
        item.update(meta.ctime().to_le_bytes());
        item.update(meta.ctime_nsec().to_le_bytes());
        rows.try_reserve(1).map_err(|_| super::TOO_LARGE)?;
        rows.push(item.finalize().into());
    }
    Ok(stamp(rows))
}

pub(super) fn read_checkpoint(path: &str) -> NativeResult<Checkpoint> {
    let (dir, name) = super::manifest::outside_parent(path)?;
    let file = File::from(fs::openat(dir, name, READ, Mode::empty()).map_err(|_| INVALID)?);
    let info = file.metadata().map_err(|_| INVALID)?;
    if !info.is_file() || info.nlink() != 1 || !(80..=82).contains(&info.len()) {
        return Err(INVALID);
    }
    let mut text = Zeroizing::new(String::with_capacity(83));
    file.take(83)
        .read_to_string(&mut text)
        .map_err(|_| INVALID)?;
    Checkpoint::from_hex(text.trim_end_matches(['\r', '\n'])).map_err(code)
}

impl MaintenanceStore for Backend {
    type Identity = Vec<u8>;
    fn identity_heap_bytes(&self, value: &Self::Identity) -> usize {
        value.capacity()
    }
    fn visit_objects(
        &self,
        visit: &mut dyn FnMut([u8; 32], u64, Vec<u8>) -> Result<()>,
    ) -> Result<()> {
        let max = 16 * 1024 * 1024;
        let listing = request(7, "", None, &[], max)?
            .pop()
            .ok_or(Error::Unavailable)?;
        if listing.len() > max {
            return Err(Error::TooLarge);
        }
        let mut rows = Vec::new();
        let mut data = listing.as_slice();
        while !data.is_empty() {
            let mut id = [0; 32];
            let mut size = [0; 8];
            let mut length = [0; 2];
            data.read_exact(&mut id)?;
            data.read_exact(&mut size)?;
            data.read_exact(&mut length)?;
            let n = usize::from(u16::from_be_bytes(length));
            if !(1..=4096).contains(&n) || n > data.len() {
                return Err(Error::Corrupt);
            }
            rows.try_reserve(1).map_err(|_| Error::TooLarge)?;
            rows.push(
                Sha256::new()
                    .chain_update(id)
                    .chain_update(size)
                    .chain_update(&data[..n])
                    .finalize()
                    .into(),
            );
            visit(id, u64::from_be_bytes(size), data[..n].to_vec())?;
            data = &data[n..];
        }
        let mut binding = super::CURRENT.get().ok_or(Error::Closed)?;
        binding.inventory = Some(stamp(rows));
        super::CURRENT.set(Some(binding));
        Ok(())
    }
    fn prepare_cleanup(&self) -> Result<()> {
        request(8, "", None, &[], 0).map(drop)
    }
    fn delete_object(&self, id: &[u8; 32], identity: &Vec<u8>) -> Result<()> {
        use std::fmt::Write;
        let mut name = String::with_capacity(64);
        for byte in id {
            write!(&mut name, "{byte:02x}").map_err(|_| Error::Unavailable)?;
        }
        request(9, &name, None, identity, 0).map(drop)
    }
}

pub(super) fn prune(
    vault: &mut Vault<Backend>,
    fields: &[&str],
    password: &[u8],
    emit: &super::EmitRow<'_>,
) -> NativeResult<i64> {
    let [directory_path, pin_path, confirmed, identity] = fields else {
        return Err(INVALID);
    };
    let expected = vault.checkpoint().map_err(code)?;
    let trusted = if confirmed.is_empty() {
        None
    } else {
        let pin = read_checkpoint(pin_path)?;
        if pin != expected {
            return Err(code(Error::History));
        }
        Some(pin)
    };
    let review = |objects: usize, bytes: u64, deferred: usize, inventory: [u8; 32]| {
        use std::fmt::Write;
        let hash = Sha256::new()
            .chain_update(expected.to_hex())
            .chain_update(identity.as_bytes())
            .chain_update(inventory)
            .finalize();
        let mut totals = format!("{objects},{bytes},{deferred},");
        for byte in hash {
            write!(&mut totals, "{byte:02x}").map_err(|_| INVALID)?;
        }
        if !confirmed.is_empty() && *confirmed != totals {
            return Err(code(Error::Conflict));
        }
        emit(&totals.encode_utf16().collect::<Vec<_>>(), 0)
    };
    if directory_path.is_empty() {
        let plan = vault.remote_prune_plan().map_err(code)?;
        let stamp = super::CURRENT
            .get()
            .and_then(|b| b.inventory)
            .ok_or(INVALID)?;
        review(plan.objects(), plan.bytes(), plan.deferred(), stamp)?;
        if let Some(checkpoint) = trusted {
            plan.apply(checkpoint).map_err(code)?;
        }
    } else {
        if !directory_path.starts_with('/') || !(1..=4096).contains(&password.len()) {
            return Err(INVALID);
        }
        let (parent, name) = directory_path.rsplit_once('/').ok_or(INVALID)?;
        if matches!(name, "" | "." | "..") {
            return Err(INVALID);
        }
        let base = File::from(fs::open("/", DIRECTORY, Mode::empty()).map_err(|_| INVALID)?);
        let parent = directory(&base, parent).map_err(|_| INVALID)?;
        let path = Path::new("/proc/self/fd")
            .join(parent.as_raw_fd().to_string())
            .join(name);
        let dir = directory(&parent, name).map_err(|_| INVALID)?;
        let check = || -> NativeResult<()> {
            if folder_identity(&parent, name)? != *identity
                || folder_identity(&dir, ".")? != *identity
            {
                return Err(code(Error::Conflict));
            }
            Ok(())
        };
        check()?;
        let store = Local::open_for_maintenance(path).map_err(code)?;
        check()?;
        let mut local = Vault::open(store, password, Some(expected)).map_err(code)?;
        if local.checkpoint().map_err(code)? != expected {
            return Err(code(Error::Conflict));
        }
        let inventory = local_stamp(&dir, emit)?;
        let plan = local.prune_plan().map_err(code)?;
        check()?;
        if inventory != local_stamp(&dir, emit)? {
            return Err(code(Error::Conflict));
        }
        review(plan.objects(), plan.bytes(), 0, inventory)?;
        if let Some(checkpoint) = trusted {
            plan.apply(checkpoint).map_err(code)?;
        }
    }
    Ok(0)
}

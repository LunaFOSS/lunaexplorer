use super::{
    CLOSED, CopyRead, DIRECTORY, INVALID, NativeResult, code, directory, handle, input, value,
};
use crate::{CONFLICT, UNAVAILABLE, operation_error};
use lunalockbox::{
    Error,
    store::{HEAD_LIMIT, Local, Revision, Store},
};
use rustix::fs::{self, Mode};
use std::{
    collections::HashMap,
    ffi::c_void,
    fs::File,
    io,
    os::fd::AsRawFd,
    path::Path,
    sync::{Arc, Mutex, OnceLock},
};
use zeroize::Zeroizing;

struct Directory {
    store: Backing,
    identity: String,
    writable: bool,
}

enum Backing {
    Standard(Local),
    #[cfg(all(target_os = "android", target_pointer_width = "32"))]
    Shared(super::shared::SharedFolder),
}

fn stores() -> &'static Mutex<HashMap<i64, Arc<Directory>>> {
    static STORES: OnceLock<Mutex<HashMap<i64, Arc<Directory>>>> = OnceLock::new();
    STORES.get_or_init(Default::default)
}

pub(super) const SESSION: i32 = 2;

pub(super) fn open_error(error: io::Error) -> i32 {
    let errno = error
        .raw_os_error()
        .and_then(|e| u8::try_from(e).ok())
        .unwrap_or(0);
    operation_error(UNAVAILABLE, 1, errno.into())
}

fn backing(dir: &File, name: &str, writable: bool) -> NativeResult<Backing> {
    // Only 32-bit Bionic needs the separate flock64 adapter on FUSE.
    #[cfg(all(target_os = "android", target_pointer_width = "32"))]
    if let Some(folder) = super::shared::SharedFolder::on_android(dir, name)? {
        return Ok(Backing::Shared(folder));
    }
    // Local checks the final component. The parent stays bound to its checked descriptor.
    let anchored = Path::new("/proc/self/fd")
        .join(dir.as_raw_fd().to_string())
        .join(name);
    let store = Local::open(anchored).map_err(|error| match error {
        Error::Conflict => operation_error(CONFLICT, SESSION, 0),
        _ => code(error),
    })?;
    if writable {
        store.prepare_update().map_err(code)?;
    }
    Ok(Backing::Standard(store))
}

fn open(path: &str, writable: bool) -> NativeResult<i64> {
    let (parent, name) = path.rsplit_once('/').ok_or(INVALID)?;
    if !path.starts_with('/') || matches!(name, "" | "." | "..") {
        return Err(INVALID);
    }
    let base =
        File::from(fs::open("/", DIRECTORY, Mode::empty()).map_err(|e| open_error(e.into()))?);
    let dir = directory(&base, parent).map_err(open_error)?;
    let identity = super::maintenance::folder_identity(&dir, name)?;
    let store = backing(&dir, name, writable)?;
    if identity != super::maintenance::folder_identity(&dir, name)? {
        return Err(CONFLICT);
    }
    let id = handle()?;
    stores().lock().map_err(|_| CLOSED)?.insert(
        id,
        Arc::new(Directory {
            store,
            writable,
            identity,
        }),
    );
    Ok(id)
}

#[cfg(all(test, target_os = "linux"))]
#[test]
fn opening_during_exclusive_maintenance_reports_a_busy_session() {
    let folder = crate::tests::Fixture::new();
    let owner = File::open(&folder.0).unwrap();
    owner.try_lock().unwrap();
    for writable in [false, true] {
        let failure = open(folder.0.to_str().unwrap(), writable).unwrap_err();
        assert_eq!(failure & 255, crate::CONFLICT);
        assert_eq!(failure >> 16, 2);
    }
}

#[unsafe(no_mangle)]
extern "C" fn lockbox_local(
    id: i64,
    action: i32,
    chars: *const u16,
    chars_len: usize,
    limit: i32,
    expected: *const u8,
    expected_len: usize,
    data: *const u8,
    data_len: usize,
    reply: *mut c_void,
    send: CopyRead,
) -> i64 {
    value(|| {
        let name =
            Zeroizing::new(String::from_utf16(input(chars, chars_len)?).map_err(|_| INVALID)?);
        if id == 0 && matches!(action, 1 | 2) {
            return open(&name, action == 2);
        }
        if action == 3 {
            stores().lock().map_err(|_| CLOSED)?.remove(&id);
            return Ok(0);
        }
        let location = stores()
            .lock()
            .map_err(|_| CLOSED)?
            .get(&id)
            .cloned()
            .ok_or(CLOSED)?;
        if !location.writable && !matches!(action, 6 | 7 | 10) {
            return Err(code(Error::ReadOnly));
        }
        let store = &location.store;
        let bound = usize::try_from(limit).map_err(|_| INVALID)?.min(HEAD_LIMIT);
        let emit = |bytes: &[u8]| {
            if send(reply, bytes.as_ptr(), bytes.len()) == 1 {
                Ok(())
            } else if action == 9 {
                Err(code(Error::CommitUncertain))
            } else {
                Err(UNAVAILABLE)
            }
        };
        match action {
            10 => emit(location.identity.as_bytes())?,
            4 => match store {
                Backing::Standard(store) => store.prepare_create().map_err(code)?,
                #[cfg(all(target_os = "android", target_pointer_width = "32"))]
                Backing::Shared(store) => store.prepare_create()?,
            },
            5 => match store {
                Backing::Standard(store) => store.prepare_update().map_err(code)?,
                #[cfg(all(target_os = "android", target_pointer_width = "32"))]
                Backing::Shared(_) => (),
            },
            6 => emit(&match store {
                Backing::Standard(store) => store.read(&name, bound).map_err(code)?,
                #[cfg(all(target_os = "android", target_pointer_width = "32"))]
                Backing::Shared(store) => store.read(&name, bound)?,
            })?,
            7 => {
                let (bytes, revision) = match store {
                    Backing::Standard(store) => store.head(bound).map_err(code)?,
                    #[cfg(all(target_os = "android", target_pointer_width = "32"))]
                    Backing::Shared(store) => store.head(bound)?,
                };
                emit(&bytes)?;
                emit(if location.writable { &revision.0 } else { &[] })?;
            }
            8 | 9 => {
                if data_len == 0 || data_len > HEAD_LIMIT {
                    return Err(INVALID);
                }
                let bytes = input(data, data_len)?;
                if action == 8 {
                    match store {
                        Backing::Standard(store) => store.create(&name, bytes).map_err(code)?,
                        #[cfg(all(target_os = "android", target_pointer_width = "32"))]
                        Backing::Shared(store) => store.create(&name, bytes)?,
                    }
                } else {
                    let revision = match expected_len {
                        0 => None,
                        32 => Some(Revision(input(expected, expected_len)?.to_vec())),
                        _ => return Err(INVALID),
                    };
                    let next = match store {
                        Backing::Standard(store) => {
                            store.publish(revision.as_ref(), bytes).map_err(code)?
                        }
                        #[cfg(all(target_os = "android", target_pointer_width = "32"))]
                        Backing::Shared(store) => store.publish(revision.as_ref(), bytes)?,
                    };
                    emit(&next.0)?;
                }
            }
            _ => return Err(INVALID),
        }
        Ok(0)
    })
}

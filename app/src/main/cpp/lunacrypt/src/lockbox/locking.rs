use rustix::{
    fs::{FlockOperation, flock, fstatfs},
    io::{Errno, retry_on_intr},
};
use std::{fs::File, io, os::fd::AsRawFd};

pub(super) fn lock(file: &File, shared: bool) -> io::Result<()> {
    let operation = if shared {
        FlockOperation::NonBlockingLockShared
    } else {
        FlockOperation::NonBlockingLockExclusive
    };
    let result = retry_on_intr(|| flock(file, operation));
    after_flock(file, shared, result, || {
        Ok(cfg!(target_os = "android")
            && fstatfs(file)?.f_type as u32 == libc::FUSE_SUPER_MAGIC as u32)
    })
}

fn after_flock(
    file: &File,
    shared: bool,
    result: rustix::io::Result<()>,
    is_fuse: impl FnOnce() -> io::Result<bool>,
) -> io::Result<()> {
    // flock and OFD locks are independent. Never change protocols on contention.
    if result != Err(Errno::NOSYS) || !is_fuse()? {
        return result.map_err(Into::into);
    }
    // Bionic expects flock64 for F_OFD_SETLK even on 32-bit Android.
    let range = libc::flock64 {
        l_type: if shared { libc::F_RDLCK } else { libc::F_WRLCK } as _,
        l_whence: libc::SEEK_SET as _,
        l_start: 0,
        l_len: 0,
        l_pid: 0,
    };
    loop {
        if unsafe { libc::fcntl(file.as_raw_fd(), libc::F_OFD_SETLK, &raw const range) } == 0 {
            return Ok(());
        }
        let error = io::Error::last_os_error();
        match error.raw_os_error() {
            Some(libc::EINTR) => continue,
            Some(libc::EACCES) => return Err(io::Error::from_raw_os_error(libc::EAGAIN)),
            _ => return Err(error),
        }
    }
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;
    use rustix::fs::{MemfdFlags, memfd_create};

    fn independent_handles() -> (File, File) {
        let first = File::from(memfd_create("lockbox", MemfdFlags::CLOEXEC).unwrap());
        let second = File::options()
            .read(true)
            .write(true)
            .open(format!("/proc/self/fd/{}", first.as_raw_fd()))
            .unwrap();
        (first, second)
    }

    fn fuse_lock(file: &File, shared: bool) -> io::Result<()> {
        after_flock(file, shared, Err(Errno::NOSYS), || Ok(true))
    }

    #[test]
    fn fallback_requires_enosys_and_a_successful_fuse_probe() {
        let (file, _) = independent_handles();
        for errno in [Errno::ACCESS, Errno::AGAIN, Errno::IO, Errno::OPNOTSUPP] {
            let error = after_flock(&file, false, Err(errno), || panic!()).unwrap_err();
            assert_eq!(error.raw_os_error(), Some(errno.raw_os_error()));
        }
        let error = after_flock(&file, false, Err(Errno::NOSYS), || Ok(false)).unwrap_err();
        assert_eq!(error.raw_os_error(), Some(libc::ENOSYS));
        let error =
            after_flock(&file, false, Err(Errno::NOSYS), || Err(Errno::IO.into())).unwrap_err();
        assert_eq!(error.raw_os_error(), Some(libc::EIO));
    }

    #[test]
    fn a_busy_flock_cannot_be_bypassed_by_an_ofd_lock() {
        let (owner, contender) = independent_handles();
        lock(&owner, false).unwrap();
        for shared in [true, false] {
            assert_eq!(
                lock(&contender, shared).unwrap_err().kind(),
                io::ErrorKind::WouldBlock
            );
        }
        drop(owner);
        lock(&contender, false).unwrap();
    }

    #[test]
    fn shared_session_fallback_accepts_read_only_directories() {
        let path = std::env::temp_dir();
        let first = File::open(&path).unwrap();
        let second = File::open(path).unwrap();
        fuse_lock(&first, true).unwrap();
        fuse_lock(&second, true).unwrap();
    }

    #[test]
    fn ofd_locks_cover_separate_opens_until_the_last_duplicate_closes() {
        let (owner, contender) = independent_handles();
        fuse_lock(&owner, false).unwrap();
        let duplicate = owner.try_clone().unwrap();
        drop(owner);
        for shared in [true, false] {
            assert_eq!(
                fuse_lock(&contender, shared).unwrap_err().kind(),
                io::ErrorKind::WouldBlock
            );
        }
        drop(duplicate);
        fuse_lock(&contender, false).unwrap();
    }
}

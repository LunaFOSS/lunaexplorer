package fusefrontend

import (
	"fmt"
	"io"
	"os"
	"syscall"

	"golang.org/x/sys/unix"

	"libgocryptfs/v2/internal/cryptocore"
	"libgocryptfs/v2/internal/nametransform"
	"libgocryptfs/v2/internal/syscallcompat"
)

// mkdirWithIv - create a new directory and corresponding diriv file. dirfd
// should be a handle to the parent directory, cName is the name of the new
// directory and mode specifies the access permissions to use.
// If DeterministicNames is set, the diriv file is NOT created.
func (rn *RootNode) mkdirWithIv(dirfd int, cName string, mode uint32) (rolledBack bool, err error) {
	if rn.args.PlaintextNames || rn.args.DeterministicNames {
		return false, unix.Mkdirat(dirfd, cName, mode)
	}

	// Between the creation of the directory and the creation of gocryptfs.diriv
	// the directory is inconsistent. Take the lock to prevent other readers
	// from seeing it.
	rn.dirIVLock.Lock()
	defer rn.dirIVLock.Unlock()
	err = unix.Mkdirat(dirfd, cName, mode)
	if err != nil {
		return false, err
	}
	dirfd2, err := syscallcompat.Openat(dirfd, cName, syscall.O_DIRECTORY|syscall.O_NOFOLLOW|syscallcompat.O_PATH, 0)
	if err == nil {
		// Create gocryptfs.diriv
		err = nametransform.WriteDirIVAt(dirfd2)
		syscall.Close(dirfd2)
	}
	if err != nil {
		// Delete inconsistent directory (missing gocryptfs.diriv!)
		if syscallcompat.Unlinkat(dirfd, cName, unix.AT_REMOVEDIR) != nil {
			return false, unix.EIO
		}
		return true, err
	}
	return false, nil
}

// Mkdir - FUSE call. Create a directory at "newPath" with permissions "mode".
//
// Symlink-safe through use of Mkdirat().
func (rn *RootNode) Mkdir(name string, mode uint32) error {
	dirfd, cName, err := rn.prepareAtSyscall(name)
	if err != nil {
		return err
	}
	defer syscall.Close(dirfd)

	var st syscall.Stat_t
	// We need write and execute permissions to create gocryptfs.diriv.
	// Also, we need read permissions to open the directory (to avoid
	// race-conditions between getting and setting the mode).
	origMode := mode
	if !rn.args.PlaintextNames {
		mode |= 0700
	}

	longName := !rn.args.PlaintextNames && nametransform.IsLongContent(cName)
	if longName {
		if err := rn.nameTransform.WriteLongNameAt(dirfd, cName, name); err != nil {
			return err
		}
	}
	rolledBack, err := rn.mkdirWithIv(dirfd, cName, mode)
	if err != nil {
		if longName && (rolledBack || definiteNamespaceFailure(err)) && nametransform.DeleteLongNameAt(dirfd, cName) != nil {
			return unix.EIO
		}
		return err
	}

	// Fill `st`
	fd, err := syscallcompat.Openat(dirfd, cName,
		syscall.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return err
	}
	defer syscall.Close(fd)

	err = syscall.Fstat(fd, &st)
	if err != nil {
		return err
	}

	// Fix permissions
	if origMode != mode {
		// Preserve SGID bit if it was set due to inheritance.
		origMode = uint32(st.Mode&^0777) | origMode
		syscall.Fchmod(fd, origMode)
	}

	if unix.Fsync(fd) != nil || syscallcompat.SyncDirectoryAt(dirfd) != nil {
		return unix.EIO
	}
	return nil
}

// Rmdir - FUSE call.
//
// Symlink-safe through Unlinkat() + AT_REMOVEDIR.
func (rn *RootNode) Rmdir(name string) (err error) {
	parentDirFd, cName, err := rn.prepareAtSyscall(name)
	if err != nil {
		return err
	}
	defer syscall.Close(parentDirFd)

	if rn.args.PlaintextNames || rn.args.DeterministicNames {
		if err := unix.Unlinkat(parentDirFd, cName, unix.AT_REMOVEDIR); err != nil {
			return err
		}
	} else if err := rn.removeDirectoryWithIV(parentDirFd, cName); err != nil {
		return err
	}
	if !rn.args.PlaintextNames && nametransform.IsLongContent(cName) {
		if err := nametransform.DeleteLongNameAt(parentDirFd, cName); err != nil {
			return unix.EIO
		}
	}
	return nil
}

func (rn *RootNode) removeDirectoryWithIV(parentfd int, name string) error {
	fd, err := syscallcompat.Openat(parentfd, name, syscall.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW, 0)
	if err != nil {
		return err
	}
	dir := os.NewFile(uintptr(fd), "")
	defer dir.Close()
	rn.dirIVLock.Lock()
	defer rn.dirIVLock.Unlock()
	names, err := dir.Readdirnames(2)
	if err != nil && err != io.EOF {
		return err
	}
	if len(names) == 0 {
		return unix.EIO
	}
	if len(names) != 1 || names[0] != nametransform.DirIVFilename {
		return unix.ENOTEMPTY
	}
	iv, err := rn.nameTransform.ReadDirIVAt(fd)
	if err != nil {
		return err
	}
	// Keep the IV recoverable until rmdir or exclusive restoration succeeds.
	backup := fmt.Sprintf("%s.rmdir.%d", nametransform.DirIVFilename, cryptocore.RandUint64())
	if err := nametransform.WriteExistingDirIVAt(parentfd, backup, iv); err != nil {
		return err
	}
	if err := syscallcompat.SyncDirectoryAt(parentfd); err != nil {
		return unix.EIO
	}
	if err := unix.Unlinkat(fd, nametransform.DirIVFilename, 0); err != nil {
		return unix.EIO
	}
	err = unix.Unlinkat(parentfd, name, unix.AT_REMOVEDIR)
	if err != nil {
		if nametransform.WriteExistingDirIVAt(fd, nametransform.DirIVFilename, iv) != nil || unix.Fsync(fd) != nil {
			return unix.EIO
		}
	}
	if syscallcompat.SyncDirectoryAt(parentfd) != nil || unix.Unlinkat(parentfd, backup, 0) != nil {
		return unix.EIO
	}
	return err
}

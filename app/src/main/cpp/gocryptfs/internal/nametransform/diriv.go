package nametransform

import (
	"bytes"
	"fmt"
	"os"

	"golang.org/x/sys/unix"

	"libgocryptfs/v2/internal/cryptocore"
	"libgocryptfs/v2/internal/syscallcompat"
)

const (
	// DirIVLen is identical to AES block size
	DirIVLen = 16
	// DirIVFilename is the filename used to store directory IV.
	// Exported because we have to ignore this name in directory listing.
	DirIVFilename = "gocryptfs.diriv"
)

// ReadDirIVAt reads "gocryptfs.diriv" from the directory that is opened as "dirfd".
// Using the dirfd makes it immune to concurrent renames of the directory.
// Retries on EINTR.
// If deterministicNames is set it returns an all-zero slice.
func (n *NameTransform) ReadDirIVAt(dirfd int) (iv []byte, err error) {
	if n.deterministicNames {
		return make([]byte, DirIVLen), nil
	}
	iv, err = syscallcompat.ReadRegularAt(dirfd, DirIVFilename, DirIVLen)
	if err != nil {
		return nil, err
	}
	if len(iv) != DirIVLen {
		return nil, fmt.Errorf("wanted %d bytes, got %d", DirIVLen, len(iv))
	}
	if bytes.Equal(iv, allZeroDirIV) {
		return nil, fmt.Errorf("diriv is all-zero")
	}
	return iv, nil
}

var allZeroDirIV = make([]byte, DirIVLen)

// WriteDirIVAt - create a new gocryptfs.diriv file in the directory opened at
// "dirfd". On error we try to delete the incomplete file.
// This function is exported because it is used from fusefrontend, main,
// and also the automated tests.
func WriteDirIVAt(dirfd int) error {
	return writeMetadataAt(dirfd, DirIVFilename, cryptocore.RandBytes(DirIVLen), dirivPerms, true)
}

func WriteExistingDirIVAt(dirfd int, name string, iv []byte) error {
	// Preserve recovery metadata on a failed rmdir or restoration.
	return writeMetadataAt(dirfd, name, iv, dirivPerms, false)
}

func writeMetadataAt(dirfd int, name string, data []byte, mode uint32, cleanup bool) error {
	fd, err := syscallcompat.Openat(dirfd, name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, mode)
	if err != nil {
		return err
	}
	f := os.NewFile(uintptr(fd), "")
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	var created, current unix.Stat_t
	identified := cleanup && unix.Fstat(fd, &created) == nil
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil && identified && syscallcompat.Fstatat(dirfd, name, &current, unix.AT_SYMLINK_NOFOLLOW) == nil &&
		current.Dev == created.Dev && current.Ino == created.Ino {
		syscallcompat.Unlinkat(dirfd, name, 0)
	}
	return err
}

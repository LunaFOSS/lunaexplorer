package fusefrontend

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"testing"

	"golang.org/x/sys/unix"

	"libgocryptfs/v2/internal/nametransform"
)

func TestMkdirAfterIncompleteIV(t *testing.T) {
	parent, err := os.Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	defer parent.Close()
	fd := int(parent.Fd())
	var root RootNode
	var limit unix.Rlimit
	if err := unix.Getrlimit(unix.RLIMIT_FSIZE, &limit); err != nil {
		t.Fatal(err)
	}
	// Force a short write of the new directory's IV.
	reduced := limit
	reduced.Cur = nametransform.DirIVLen / 2
	if err := unix.Setrlimit(unix.RLIMIT_FSIZE, &reduced); err != nil {
		t.Fatal(err)
	}
	rolledBack, err := root.mkdirWithIv(fd, "child", 0700)
	if restore := unix.Setrlimit(unix.RLIMIT_FSIZE, &limit); restore != nil {
		t.Fatal(restore)
	}
	if err == nil || !rolledBack {
		t.Fatal("short IV write did not roll back folder creation")
	}
	if _, err := root.mkdirWithIv(fd, "child", 0700); err != nil {
		t.Fatalf("retry after failed IV write: %v", err)
	}
	child, err := os.Open(filepath.Join(parent.Name(), "child"))
	if err != nil {
		t.Fatal(err)
	}
	defer child.Close()
	iv := filepath.Join(child.Name(), nametransform.DirIVFilename)
	before, err := os.ReadFile(iv)
	if err != nil || len(before) != nametransform.DirIVLen {
		t.Fatal("missing or incomplete IV on retry")
	}
	if err := nametransform.WriteDirIVAt(int(child.Fd())); !errors.Is(err, unix.EEXIST) {
		t.Fatalf("expected existing IV conflict, got %v", err)
	}
	after, err := os.ReadFile(iv)
	if err != nil || !bytes.Equal(before, after) {
		t.Fatal("existing IV changed on conflict")
	}
}

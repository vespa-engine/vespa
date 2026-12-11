// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

//go:build linux

package osutil

import (
	"io"
	"os"
	"os/exec"
	"os/user"
	"strconv"
	"syscall"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
)

func statT(t *testing.T, path string) *syscall.Stat_t {
	info, err := os.Stat(path)
	assert.Nil(t, err)
	return info.Sys().(*syscall.Stat_t)
}

func mode(t *testing.T, path string) os.FileMode {
	info, err := os.Stat(path)
	assert.Nil(t, err)
	return info.Mode() & chmodBits
}

// waitForCtimeTick sleeps past the coarse clock that ctime is taken from, so
// a ctime update is visible.
func waitForCtimeTick() {
	time.Sleep(50 * time.Millisecond)
}

func ownSpec() FixSpec {
	return FixSpec{UserId: os.Getuid(), GroupId: os.Getgid(), DirMode: 0o755, FileMode: 0o644}
}

func newFile(t *testing.T, path string, m os.FileMode) {
	assert.Nil(t, os.WriteFile(path, []byte{10}, 0o600))
	assert.Nil(t, os.Chmod(path, m)) // undo umask
}

func newDir(t *testing.T, path string, m os.FileMode) {
	assert.Nil(t, os.Mkdir(path, 0o700))
	assert.Nil(t, os.Chmod(path, m))
}

func TestFixKeepsCtimeWhenNothingChanges(t *testing.T) {
	tmpDir := t.TempDir()
	dir := tmpDir + "/d"
	file := tmpDir + "/d/f"
	newDir(t, dir, 0o755)
	newFile(t, file, 0o644)
	spec := ownSpec()
	dirBefore, fileBefore := statT(t, dir).Ctim, statT(t, file).Ctim

	waitForCtimeTick()
	spec.FixDir(dir)
	spec.FixFile(file)

	assert.Equal(t, dirBefore, statT(t, dir).Ctim)
	assert.Equal(t, fileBefore, statT(t, file).Ctim)
}

func TestFixChmodsWhenModeDiffers(t *testing.T) {
	spec := ownSpec()
	for _, m := range []os.FileMode{0o600, 0o666, 0o755, 0o644 | os.ModeSetuid, 0o644 | os.ModeSetgid} {
		file := t.TempDir() + "/f"
		newFile(t, file, m)
		before := statT(t, file).Ctim
		waitForCtimeTick()
		spec.FixFile(file)
		assert.Equal(t, os.FileMode(0o644), mode(t, file), "file from %v", m)
		assert.NotEqual(t, before, statT(t, file).Ctim, "file from %v", m)
	}
	for _, m := range []os.FileMode{0o700, 0o775, 0o755 | os.ModeSticky, 0o755 | os.ModeSetgid} {
		dir := t.TempDir() + "/d"
		newDir(t, dir, m)
		before := statT(t, dir).Ctim
		waitForCtimeTick()
		spec.FixDir(dir)
		assert.Equal(t, os.FileMode(0o755), mode(t, dir), "dir from %v", m)
		assert.NotEqual(t, before, statT(t, dir).Ctim, "dir from %v", m)
	}
}

func TestFixChmodsWithUnsetIds(t *testing.T) {
	spec := NewFixSpec() // UserId and GroupId are -1: leave the owner alone
	file := t.TempDir() + "/f"
	newFile(t, file, 0o600)
	spec.FixFile(file)
	assert.Equal(t, os.FileMode(0o644), mode(t, file))
	assert.Equal(t, uint32(os.Getuid()), statT(t, file).Uid)

	before := statT(t, file).Ctim
	waitForCtimeTick()
	spec.FixFile(file)
	assert.Equal(t, before, statT(t, file).Ctim)
}

// A non-root user can chgrp to any group it is a member of.
func otherGroup(t *testing.T) int {
	groups, err := os.Getgroups()
	assert.Nil(t, err)
	for _, g := range groups {
		if g != os.Getgid() {
			return g
		}
	}
	return -1
}

func TestFixChgrpsWhenGroupDiffers(t *testing.T) {
	other := otherGroup(t)
	if other < 0 {
		t.Skip("needs a supplementary group")
	}
	tmpDir := t.TempDir()
	dir := tmpDir + "/d"
	file := tmpDir + "/f"
	newDir(t, dir, 0o755)
	newFile(t, file, 0o600) // group and mode both wrong
	spec := ownSpec()
	spec.GroupId = other

	spec.FixDir(dir)
	spec.FixFile(file)

	assert.Equal(t, uint32(other), statT(t, dir).Gid)
	assert.Equal(t, uint32(other), statT(t, file).Gid)
	assert.Equal(t, os.FileMode(0o644), mode(t, file))
	assert.Equal(t, uint32(os.Getuid()), statT(t, file).Uid)
}

func TestFixChownsWhenOwnerDiffers(t *testing.T) {
	if os.Getuid() != 0 {
		t.Skip("needs root")
	}
	nobody, err := user.Lookup("nobody")
	if err != nil {
		t.Skip("needs user nobody")
	}
	uid, _ := strconv.Atoi(nobody.Uid)
	tmpDir := t.TempDir()
	dir := tmpDir + "/d"
	file := tmpDir + "/f"
	newDir(t, dir, 0o755)
	newFile(t, file, 0o644)
	spec := FixSpec{UserId: uid, GroupId: -1, DirMode: 0o755, FileMode: 0o644}

	spec.FixDir(dir)
	spec.FixFile(file)

	assert.Equal(t, uint32(uid), statT(t, dir).Uid)
	assert.Equal(t, uint32(uid), statT(t, file).Uid)
	assert.Equal(t, uint32(0), statT(t, file).Gid, "GroupId -1 must leave the group alone")

	before := statT(t, file).Ctim
	waitForCtimeTick()
	spec.FixFile(file)
	assert.Equal(t, before, statT(t, file).Ctim)
}

// TestFixHelper runs FixDir/FixFile in a child process started by
// runFixAs; it does nothing in a normal test run.
func TestFixHelper(t *testing.T) {
	path := os.Getenv("FIX_HELPER_PATH")
	if path == "" {
		return
	}
	spec := NewFixSpec()
	if os.Getenv("FIX_HELPER_KIND") == "dir" {
		spec.FixDir(path)
	} else {
		spec.FixFile(path)
	}
}

// runFixAs runs FixDir or FixFile on path as uid/gid, from a copy of the test
// binary that the user can execute.
func runFixAs(t *testing.T, binDir string, uid, gid int, kind, path string) error {
	bin := binDir + "/osutil.test"
	if _, err := os.Stat(bin); err != nil {
		src, err := os.Open(os.Args[0])
		assert.Nil(t, err)
		defer src.Close()
		dst, err := os.OpenFile(bin, os.O_CREATE|os.O_WRONLY, 0o755)
		assert.Nil(t, err)
		_, err = io.Copy(dst, src)
		assert.Nil(t, err)
		assert.Nil(t, dst.Close())
	}
	cmd := exec.Command(bin, "-test.run=^TestFixHelper$")
	cmd.Env = append(os.Environ(), "FIX_HELPER_KIND="+kind, "FIX_HELPER_PATH="+path)
	cmd.SysProcAttr = &syscall.SysProcAttr{Credential: &syscall.Credential{Uid: uint32(uid), Gid: uint32(gid)}}
	return cmd.Run()
}

// When nothing needs fixing but the file belongs to someone else, still check
// that we can write to it, as the failing chmod used to make us do.
func TestFixChecksWritableWhenNotOwner(t *testing.T) {
	if os.Getuid() != 0 {
		t.Skip("needs root")
	}
	nobody, err := user.Lookup("nobody")
	if err != nil {
		t.Skip("needs user nobody")
	}
	uid, _ := strconv.Atoi(nobody.Uid)
	gid, _ := strconv.Atoi(nobody.Gid)
	base, err := os.MkdirTemp("", "fixspec")
	assert.Nil(t, err)
	defer os.RemoveAll(base)
	assert.Nil(t, os.Chmod(base, 0o755))
	work := base + "/work"
	newDir(t, work, 0o755)
	assert.Nil(t, os.Chown(work, uid, gid))

	file := work + "/rootfile"
	newFile(t, file, 0o644)
	assert.Nil(t, runFixAs(t, base, uid, gid, "file", file))
	_, err = os.Stat(file)
	assert.True(t, os.IsNotExist(err), "a file the user cannot write is removed")

	writable := work + "/writable"
	newFile(t, writable, 0o666)
	assert.Nil(t, runFixAs(t, base, uid, gid, "file", writable))
	assert.FileExists(t, writable)

	dir := work + "/rootdir"
	newDir(t, dir, 0o755)
	assert.NotNil(t, runFixAs(t, base, uid, gid, "dir", dir), "a directory the user cannot write is fatal")
}

// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

//go:build !windows

package osutil

import (
	"os"
	"syscall"
)

func (spec *FixSpec) ownerMatches(info os.FileInfo) bool {
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return false
	}
	return (spec.UserId < 0 || int(st.Uid) == spec.UserId) &&
		(spec.GroupId < 0 || int(st.Gid) == spec.GroupId)
}

// callerOwns reports whether chmod by this process would succeed.
func callerOwns(info os.FileInfo) bool {
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return false
	}
	euid := os.Geteuid()
	return euid == 0 || int(st.Uid) == euid
}

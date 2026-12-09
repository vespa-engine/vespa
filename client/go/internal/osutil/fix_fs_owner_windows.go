// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

//go:build windows

package osutil

import "os"

func (spec *FixSpec) ownerMatches(info os.FileInfo) bool {
	return false
}

func callerOwns(info os.FileInfo) bool {
	return false
}

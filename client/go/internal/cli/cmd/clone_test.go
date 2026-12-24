// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
// init command tests
// Author: bratseth

package cmd

import (
	"archive/zip"
	"bytes"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"github.com/vespa-engine/vespa/client/go/internal/ioutil"
	"github.com/vespa-engine/vespa/client/go/internal/mock"
)

func TestClone(t *testing.T) {
	origWd, err := os.Getwd()
	require.Nil(t, err)
	sampleAppName := "text-search"
	app := "mytestapp"
	tempDir := t.TempDir()
	app1 := filepath.Join(tempDir, "app1")
	t.Cleanup(func() {
		os.Chdir(origWd)
		os.RemoveAll(app)
	})
	httpClient := &mock.HTTPClient{}
	cli, stdout, stderr := newTestCLI(t)
	cli.httpClient = httpClient
	testdata, err := os.ReadFile(filepath.Join("testdata", "sample-apps-master.zip"))
	require.Nil(t, err)

	// Initial cloning. GitHub includes the ETag header, but we don't require it
	httpClient.NextResponseBytes(200, testdata)
	require.Nil(t, cli.Run("clone", sampleAppName, app1))
	assert.Equal(t, "Cloned into "+app1+"\n", stdout.String())
	assertFiles(t, app1)

	// Clone with cache hit
	httpClient.NextStatus(http.StatusNotModified)
	stdout.Reset()
	app2 := filepath.Join(tempDir, "app2")
	require.Nil(t, cli.Run("clone", sampleAppName, app2))
	assert.Equal(t, "Using cached sample apps ...\nCloned into "+app2+"\n", stdout.String())
	assertFiles(t, app2)
	stdout.Reset()

	// Clone to current directory (dot)
	emptyDir := filepath.Join(tempDir, "mypath1")
	require.Nil(t, os.Mkdir(emptyDir, 0o755))
	require.Nil(t, os.Chdir(emptyDir))
	httpClient.NextStatus(http.StatusNotModified)
	require.Nil(t, cli.Run("clone", sampleAppName, "."))
	assert.Equal(t, "Using cached sample apps ...\nCloned into .\n", stdout.String())
	assertFiles(t, ".")
	stdout.Reset()

	// Clone to non-empty directory
	httpClient.NextStatus(http.StatusNotModified)
	nonEmptyDir := filepath.Join(tempDir, "mypath2")
	require.Nil(t, os.MkdirAll(filepath.Join(nonEmptyDir, "more"), 0o755))
	require.NotNil(t, cli.Run("clone", sampleAppName, nonEmptyDir))
	assert.Equal(t, "Error: could not create directory: "+nonEmptyDir+" already exists and is not empty\n", stderr.String())
	stderr.Reset()

	// Clone while ignoring cache
	headers := make(http.Header)
	headers.Set("etag", `W/"id1"`)
	httpClient.NextResponse(mock.HTTPResponse{Status: 200, Body: testdata, Header: headers})
	stdout.Reset()
	app3 := filepath.Join(tempDir, "app3")
	require.Nil(t, cli.Run("clone", "-f", sampleAppName, app3))
	assert.Equal(t, "Cloned into "+app3+"\n", stdout.String())
	assertFiles(t, app3)

	// Cloning falls back to cached copy if GitHub is unavailable
	httpClient.NextStatus(500)
	stdout.Reset()
	app4 := filepath.Join(tempDir, "app4")
	require.Nil(t, cli.Run("clone", "-f=false", sampleAppName, app4))
	assert.Equal(t, "Warning: could not download sample apps: github returned status 500\n", stderr.String())
	assert.Equal(t, "Using cached sample apps ...\nCloned into "+app4+"\n", stdout.String())
	assertFiles(t, app4)

	// The only cached file is the latest one
	dirEntries, err := os.ReadDir(cli.config.cacheDir)
	require.Nil(t, err)
	var zipFiles []string
	for _, de := range dirEntries {
		name := de.Name()
		if strings.HasPrefix(name, sampleAppsNamePrefix) {
			zipFiles = append(zipFiles, name)
		}
	}
	assert.Equal(t, []string{"sample-apps-master_id1.zip"}, zipFiles)
}

func TestCloneRejectsUnsafeZipEntryPaths(t *testing.T) {
	tests := []struct {
		name string
		path string
	}{
		{name: "traversal", path: "../../outside"},
		{name: "absolute suffix", path: "/outside"},
	}
	if runtime.GOOS == "windows" {
		tests = append(tests, struct{ name, path string }{name: "drive-prefixed suffix", path: `C:/outside`})
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			tempDir := t.TempDir()
			nestedDir := filepath.Join(tempDir, "nested")
			require.NoError(t, os.Mkdir(nestedDir, 0o755))
			destination := filepath.Join(nestedDir, "app")
			sentinel := filepath.Join(tempDir, "outside")
			const sentinelContents = "keep this file unchanged"
			require.NoError(t, os.WriteFile(sentinel, []byte(sentinelContents), 0o644))

			archive := zipFixture(t, map[string]string{"sample-apps-master/app/" + tt.path: "malicious"})
			cli, _, _ := newTestCLI(t)
			httpClient := &mock.HTTPClient{}
			httpClient.NextResponseBytes(http.StatusOK, archive)
			cli.httpClient = httpClient

			err := (&cloner{cli: cli}).Clone("app", destination)
			require.Error(t, err)
			contents, readErr := os.ReadFile(sentinel)
			require.NoError(t, readErr)
			assert.Equal(t, sentinelContents, string(contents))
		})
	}
}

func TestCloneCopiesValidNestedZipEntry(t *testing.T) {
	tempDir := t.TempDir()
	destination := filepath.Join(tempDir, "app")
	const contents = "nested fixture contents"
	archive := zipFixture(t, map[string]string{"sample-apps-master/app/nested/file.txt": contents})
	cli, _, _ := newTestCLI(t)
	httpClient := &mock.HTTPClient{}
	httpClient.NextResponseBytes(http.StatusOK, archive)
	cli.httpClient = httpClient

	require.NoError(t, (&cloner{cli: cli}).Clone("app", destination))
	actual, err := os.ReadFile(filepath.Join(destination, "nested", "file.txt"))
	require.NoError(t, err)
	assert.Equal(t, contents, string(actual))
}

func zipFixture(t *testing.T, entries map[string]string) []byte {
	t.Helper()
	var buf bytes.Buffer
	w := zip.NewWriter(&buf)
	for name, contents := range entries {
		file, err := w.Create(name)
		require.NoError(t, err)
		_, err = file.Write([]byte(contents))
		require.NoError(t, err)
	}
	require.NoError(t, w.Close())
	return buf.Bytes()
}

func assertFiles(t *testing.T, app string) {
	t.Helper()
	assert.True(t, ioutil.Exists(filepath.Join(app, "README.md")))
	assert.True(t, ioutil.Exists(filepath.Join(app, "src", "main", "application")))
	assert.True(t, ioutil.IsDir(filepath.Join(app, "src", "main", "application")))

	servicesStat, err := os.Stat(filepath.Join(app, "src", "main", "application", "services.xml"))
	require.Nil(t, err)
	servicesSize := int64(1772)
	assert.Equal(t, servicesSize, servicesStat.Size())

	scriptStat, err := os.Stat(filepath.Join(app, "bin", "convert-msmarco.sh"))
	require.Nil(t, err)
	assert.Equal(t, os.FileMode(0o755), scriptStat.Mode())
}

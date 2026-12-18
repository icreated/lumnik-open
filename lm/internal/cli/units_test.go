package cli

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// #2525: lm units — the tenant's display (#2522): apply one, read the one it reads, remove its own.

func TestUnitsApplySendsTheFile(t *testing.T) {
	var reqs, bodies []string
	srv := vitalHub(t, 200, `{"name":"us-office","revision":2}`, &reqs, &bodies)
	f := filepath.Join(t.TempDir(), "u.yaml")
	require.NoError(t, os.WriteFile(f, []byte("kind: Units\n"), 0o600))
	out, _, err := runLm(t, srv, "units", "apply", "-f", f)
	require.NoError(t, err)
	assert.Equal(t, "Applied units \"us-office\" (revision 2)\n", out)
	assert.Equal(t, []string{"POST /api/units/apply"}, reqs)
	assert.Equal(t, []string{"kind: Units\n|application/yaml"}, bodies)
}

func TestUnitsApplyRefusesABlankOrPaddedFileBeforeAnyRequest(t *testing.T) {
	for _, f := range []string{"", "   ", " u.yaml "} {
		var reqs []string
		srv := vitalHub(t, 200, `{}`, &reqs, nil)
		_, _, err := runLm(t, srv, "units", "apply", "-f", f)
		require.Error(t, err, "%q", f)
		assert.Empty(t, reqs, "%q", f)
	}
}

// unitsTable reads the one row lm units get prints, by column.
func unitsTable(t *testing.T, out string) map[string]string {
	t.Helper()
	lines := strings.Split(strings.TrimRight(out, "\n"), "\n")
	require.Len(t, lines, 2, out)
	headers := []string{"NAME", "LOCALE", "SYSTEM", "UNITS", "SOURCE", "REVISION"}
	assert.Equal(t, headers, strings.Fields(lines[0]))
	row := map[string]string{}
	for i, h := range headers {
		start := strings.Index(lines[0], h)
		end := len(lines[1])
		if i+1 < len(headers) {
			end = min(strings.Index(lines[0], headers[i+1]), len(lines[1]))
		}
		row[h] = "" // a trailing empty cell leaves the line short
		if start < len(lines[1]) {
			row[h] = strings.TrimSpace(lines[1][start:end])
		}
	}
	return row
}

func TestUnitsGetPrintsTheTenantsOwnDisplay(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `{"name":"us-office","locale":"en-US","system":"us","units":{"length":"mi","mass":"lb"},
		"shared":false,"revision":2,"appliedAt":"2026-12-16T10:00:00Z"}`, &reqs, nil)
	out, _, err := runLm(t, srv, "units", "get")
	require.NoError(t, err)
	assert.Equal(t, map[string]string{"NAME": "us-office", "LOCALE": "en-US", "SYSTEM": "us",
		"UNITS": "length=mi, mass=lb", "SOURCE": "own", "REVISION": "2"}, unitsTable(t, out))
	assert.Equal(t, []string{"GET /api/units"}, reqs)
}

func TestUnitsGetSaysTheSharedOneAndTodays(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `{"name":"hub-default","locale":"en-GB","system":"uk","units":{},"shared":true,"revision":1,
		"appliedAt":"2026-12-16T10:00:00Z"}`, &reqs, nil)
	out, _, err := runLm(t, srv, "units", "get")
	require.NoError(t, err)
	row := unitsTable(t, out)
	assert.Equal(t, "shared", row["SOURCE"])
	assert.Equal(t, "", row["UNITS"])

	srv = vitalHub(t, 200, `{"locale":"fr-FR","units":{}}`, &reqs, nil)
	out, _, err = runLm(t, srv, "units", "get")
	require.NoError(t, err)
	assert.Equal(t, map[string]string{"NAME": "", "LOCALE": "fr-FR", "SYSTEM": "as stored", "UNITS": "",
		"SOURCE": "default", "REVISION": ""}, unitsTable(t, out), "no system chosen: every figure as stored")
}

func TestUnitsGetStructuredOutputKeepsTheDoorsFields(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `{"locale":"fr-FR","units":{}}`, &reqs, nil)
	out, _, err := runLm(t, srv, "units", "get", "-o", "json")
	require.NoError(t, err)
	assert.JSONEq(t, `{"locale":"fr-FR","units":{}}`, out)
}

func TestUnitsRmRemovesTheTenantsOwn(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 204, ``, &reqs, nil)
	out, _, err := runLm(t, srv, "units", "rm")
	require.NoError(t, err)
	assert.Equal(t, "units removed: your tenant reads the shared display again, else the default\n", out)
	assert.Equal(t, []string{"DELETE /api/units"}, reqs)

	srv = vitalHub(t, 404, `{"error":"no units of this tenant"}`, &reqs, nil)
	_, _, err = runLm(t, srv, "units", "rm")
	require.Error(t, err)
	assert.Contains(t, err.Error(), "no units of this tenant")
}

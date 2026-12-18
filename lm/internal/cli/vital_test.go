package cli

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// vitalHub is a fake hub that records each request as "METHOD URI" and each body with its content type.
func vitalHub(t *testing.T, status int, body string, requests, bodies *[]string) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		*requests = append(*requests, r.Method+" "+r.URL.RequestURI())
		if bodies != nil {
			*bodies = append(*bodies, string(b)+"|"+r.Header.Get("Content-Type"))
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestVitalApplySendsTheFile(t *testing.T) {
	var reqs, bodies []string
	srv := vitalHub(t, 200, `{"name":"overdue-share","revision":3}`, &reqs, &bodies)
	f := filepath.Join(t.TempDir(), "v.yaml")
	require.NoError(t, os.WriteFile(f, []byte("kind: Vital\n"), 0o600))
	out, _, err := runLm(t, srv, "vital", "apply", "-f", f)
	require.NoError(t, err)
	assert.Equal(t, "Applied vital \"overdue-share\" (revision 3)\n", out)
	assert.Equal(t, []string{"POST /api/vitals/apply"}, reqs)
	assert.Equal(t, []string{"kind: Vital\n|application/yaml"}, bodies)
}

// #2476: the unit its thresholds are written in, against the measure's, is said on stderr; the apply is done.
func TestVitalApply_saysTheHubsWarnings(t *testing.T) {
	var reqs, bodies []string
	warning := `spec.unit: the vital reads °F, and the measure holds °C. The thresholds are compared with the measure's number.`
	srv := vitalHub(t, 200, `{"name":"cold","revision":1,"warnings":["`+warning+`"]}`, &reqs, &bodies)
	f := filepath.Join(t.TempDir(), "v.yaml")
	require.NoError(t, os.WriteFile(f, []byte("kind: Vital\n"), 0o600))

	out, errOut, err := runLm(t, srv, "vital", "apply", "-f", f)
	require.NoError(t, err)
	assert.Equal(t, "Applied vital \"cold\" (revision 1)\n", out)
	assert.Equal(t, "warning: "+warning+"\n", errOut)

	out, errOut, err = runLm(t, srv, "vital", "apply", "-f", f, "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"warnings"`)
	assert.Empty(t, errOut)
}

func TestVitalListPrintsTheTable(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `[
	{"name":"overdue-share","metric":"overdue","measure":"share","direction":"above","watch":0.05,"critical":0.2,"owner":"anna","revision":3,"appliedAt":"2026-12-11T10:00:00Z"},
	{"name":"stock-days","metric":"stock","measure":"days","direction":"below","watch":10,"critical":3,"revision":1,"appliedAt":"2026-12-11T10:00:00Z"}]`, &reqs, nil)
	out, _, err := runLm(t, srv, "vital", "list")
	require.NoError(t, err)
	lines := strings.Split(strings.TrimRight(out, "\n"), "\n")
	require.Len(t, lines, 3, out)
	assert.Equal(t, []string{"NAME", "METRIC", "MEASURE", "DIRECTION", "WATCH", "CRITICAL", "OWNER", "REVISION"}, strings.Fields(lines[0]))
	assert.Equal(t, []string{"overdue-share", "overdue", "share", "above", "0.05", "0.2", "anna", "3"}, strings.Fields(lines[1]))
	assert.Equal(t, []string{"stock-days", "stock", "days", "below", "10", "3", "1"}, strings.Fields(lines[2]), "an absent owner is an empty cell")
	assert.Equal(t, []string{"GET /api/vitals"}, reqs)
}

func TestVitalListStructuredOutput(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `[{"name":"a","metric":"m","measure":"x","direction":"above","watch":1,"critical":2,"revision":1,"appliedAt":"t"}]`, &reqs, nil)
	out, _, err := runLm(t, srv, "vital", "list", "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"appliedAt"`)
}

// A threshold is the hub's exact decimal, never rounded through a float: in the table, in -o json and in -o yaml.
func TestVitalThresholdsKeepTheHubsExactDecimal(t *testing.T) {
	vital := `{"name":"big","metric":"m","measure":"x","direction":"above","watch":12345678901234567.25,` +
		`"critical":12345678901234568.5,"revision":1,"appliedAt":"t"}`
	var reqs []string
	one := vitalHub(t, 200, vital, &reqs, nil)
	all := vitalHub(t, 200, "["+vital+"]", &reqs, nil)
	for _, run := range []struct {
		srv  *httptest.Server
		args []string
		want []string
	}{
		{one, []string{"vital", "get", "big"}, []string{"12345678901234567.25", "12345678901234568.5"}},
		{all, []string{"vital", "list"}, []string{"12345678901234567.25", "12345678901234568.5"}},
		{one, []string{"vital", "get", "big", "-o", "json"}, []string{`"watch": 12345678901234567.25`, `"critical": 12345678901234568.5`}},
		{all, []string{"vital", "list", "-o", "json"}, []string{`"watch": 12345678901234567.25`, `"critical": 12345678901234568.5`}},
		{one, []string{"vital", "get", "big", "-o", "yaml"}, []string{"watch: 12345678901234567.25", "critical: 12345678901234568.5"}},
	} {
		out, _, err := runLm(t, run.srv, run.args...)
		require.NoError(t, err, "%v", run.args)
		for _, w := range run.want {
			assert.Contains(t, out, w, "%v", run.args)
		}
	}
}

// The table writes a threshold as a plain decimal, digit for digit, never in the hub's scientific form; -o json and
// -o yaml keep the hub's number as it wrote it.
func TestVitalTableWritesAPlainDecimal(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `[{"name":"tiny","metric":"m","measure":"x","direction":"above","watch":1.5E-7,`+
		`"critical":1.50E+2,"revision":1,"appliedAt":"t"}]`, &reqs, nil)
	out, _, err := runLm(t, srv, "vital", "list")
	require.NoError(t, err)
	lines := strings.Split(strings.TrimRight(out, "\n"), "\n")
	require.Len(t, lines, 2, out)
	assert.Equal(t, []string{"tiny", "m", "x", "above", "0.00000015", "150", "1"}, strings.Fields(lines[1]))

	out, _, err = runLm(t, srv, "vital", "list", "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"watch": 1.5E-7`)
	out, _, err = runLm(t, srv, "vital", "list", "-o", "yaml")
	require.NoError(t, err)
	assert.Contains(t, out, "watch: 1.5E-7")
}

func TestPlainDecimal(t *testing.T) {
	for in, want := range map[string]string{
		"1.5E-7": "0.00000015", "1.50E+2": "150", "1.25E1": "12.5", "1e2": "100", "-2.5E-3": "-0.0025",
		"0.5E-3": "0.0005", "0E-8": "0.00000000", "0E+5": "0", "5": "5", "0.10": "0.10",
		"12345678901234567.25": "12345678901234567.25", "": "",
	} {
		assert.Equal(t, want, plainDecimal(json.Number(in)), in)
	}
}

// An exponent bomb (#1090) is printed as the hub wrote it, at once: never expanded into its digits, never an overflow.
func TestPlainDecimalBoundsTheExponent(t *testing.T) {
	for _, in := range []string{"1E-65", "1E+65", "1E+9223372036854775807", "1E-9223372036854775808",
		"1E99999999999999999999", "1E-999999999", "1E999999999"} {
		assert.Equal(t, in, plainDecimal(json.Number(in)), in)
	}
	assert.Equal(t, "0."+strings.Repeat("0", 63)+"1", plainDecimal("1E-64"))
	assert.Equal(t, "1"+strings.Repeat("0", 64), plainDecimal("1E+64"))
}

// A vital the hub no longer reads is listed with what is known of it, and said so under the table; -o json keeps the
// hub's answer, with no threshold it does not have.
func TestVitalListSaysAVitalTheHubNoLongerReads(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `[{"name":"old","metric":"m","revision":2,"appliedAt":"t","status":"invalid"}]`, &reqs, nil)
	out, _, err := runLm(t, srv, "vital", "list")
	require.NoError(t, err)
	lines := strings.Split(strings.TrimRight(out, "\n"), "\n")
	require.GreaterOrEqual(t, len(lines), 2, out)
	assert.Equal(t, []string{"old", "m", "2"}, strings.Fields(lines[1]))
	assert.Contains(t, out, "\nold: no longer valid on this hub — apply it again, or remove it\n")

	out, _, err = runLm(t, srv, "vital", "list", "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"status": "invalid"`)
	for _, absent := range []string{`"measure"`, `"direction"`, `"watch"`, `"critical"`} {
		assert.NotContains(t, out, absent)
	}
}

func TestVitalGetAndRmCallTheirDoors(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `{"name":"overdue-share","metric":"overdue","measure":"share","direction":"above","watch":0.05,"critical":0.2,"owner":"anna","revision":3,"appliedAt":"2026-12-11T10:00:00Z"}`, &reqs, nil)
	out, _, err := runLm(t, srv, "vital", "get", "overdue-share")
	require.NoError(t, err)
	assert.Contains(t, out, "overdue-share")
	assert.Contains(t, out, "0.05")

	srv2 := vitalHub(t, 204, ``, &reqs, nil)
	out, _, err = runLm(t, srv2, "vital", "rm", "overdue-share")
	require.NoError(t, err)
	assert.Equal(t, "vital overdue-share removed\n", out)
	assert.Equal(t, []string{"GET /api/vitals/overdue-share", "DELETE /api/vitals/overdue-share"}, reqs)
}

func TestVitalNameArgumentIsChecked(t *testing.T) {
	var reqs []string
	srv := vitalHub(t, 200, `{}`, &reqs, nil)
	for _, name := range []string{"", "   ", " x "} {
		for _, verb := range []string{"get", "rm"} {
			_, _, err := runLm(t, srv, "vital", verb, name)
			require.Error(t, err, "%s %q", verb, name)
			assert.Contains(t, err.Error(), "vital name")
		}
	}
	assert.Empty(t, reqs)
}

func TestVitalApplyRefusesABlankOrPaddedFileBeforeAnyRequest(t *testing.T) {
	for _, file := range []string{"", "   ", " x "} {
		var reqs []string
		srv := vitalHub(t, 200, `{}`, &reqs, nil)
		_, _, err := runLm(t, srv, "vital", "apply", "-f", file)
		require.Error(t, err, "%q", file)
		assert.Empty(t, reqs, "%q must not reach the hub", file)
	}
}

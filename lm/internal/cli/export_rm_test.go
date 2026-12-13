package cli

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// rmServer answers DELETE /api/exports/{name} with status and body, and records each request it saw.
func rmServer(t *testing.T, status int, body string, saw *[]string) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		*saw = append(*saw, r.Method+" "+r.URL.EscapedPath())
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return srv
}

// lm export rm says what lm process rm says (#2394): one DELETE, one line, exit 0.
func TestExportRm_deletesAndSaysSo(t *testing.T) {
	var saw []string
	srv := rmServer(t, http.StatusNoContent, "", &saw)

	out, _, err := runLm(t, srv, "export", "rm", "carrier-parcels")
	if err != nil {
		t.Fatalf("rm: %v", err)
	}
	if len(saw) != 1 || saw[0] != "DELETE /api/exports/carrier-parcels" {
		t.Errorf("requests = %v", saw)
	}
	if want := "export carrier-parcels deleted\n"; out != want {
		t.Errorf("out = %q, want %q", out, want)
	}
}

// A run in flight, an unknown name, a scope not held: the hub's sentence, a non-zero exit, nothing printed.
func TestExportRm_refusalCarriesTheHubSentence(t *testing.T) {
	for _, tc := range []struct {
		status int
		error  string
	}{
		{http.StatusConflict, "export 'carrier-parcels' has a run in flight: wait for it to end, then remove it"},
		{http.StatusNotFound, "no export named 'carrier-parcels'"},
		{http.StatusForbidden, "scope not granted"},
	} {
		var saw []string
		srv := rmServer(t, tc.status, `{"error":"`+tc.error+`"}`, &saw)
		out, _, err := runLm(t, srv, "export", "rm", "carrier-parcels")
		if err == nil || !strings.Contains(err.Error(), tc.error) {
			t.Errorf("%d: err = %v, want the hub's sentence", tc.status, err)
		}
		if out != "" {
			t.Errorf("%d: out = %q, want nothing", tc.status, out)
		}
	}
}

// A name no export is stored under is refused before any request; a missing one is a usage error.
func TestExportRm_refusesABlankOrPaddedNameBeforeAnyRequest(t *testing.T) {
	var saw []string
	srv := rmServer(t, http.StatusNoContent, "", &saw)
	for name, want := range map[string]string{
		"":                 "export name must not be empty or blank",
		"   ":              "export name must not be empty or blank",
		" carrier-parcels": `export name " carrier-parcels" must not start or end with whitespace`,
		"carrier-parcels ": `export name "carrier-parcels " must not start or end with whitespace`,
	} {
		_, _, err := runLm(t, srv, "export", "rm", name)
		if err == nil || err.Error() != want {
			t.Errorf("%q: err = %v, want %q", name, err, want)
		}
	}
	for _, args := range [][]string{{"export", "rm"}, {"export", "rm", "a", "b"}} {
		if _, _, err := runLm(t, srv, args...); err == nil || !strings.Contains(err.Error(), "accepts 1 arg") {
			t.Errorf("%v: err = %v, want a usage error", args, err)
		}
	}
	if len(saw) != 0 {
		t.Errorf("requests = %v, want none", saw)
	}
}

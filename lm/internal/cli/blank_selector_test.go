package cli

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// #2707: a selector given blank, most often a shell variable that is not set, is refused before any request. Read as
// absent it widened a discard to every endpoint of the connector; as an id prefix it named the only entry of the list.
func TestABlankSelectorIsRefusedBeforeAnyRequest(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Errorf("no request expected, got %s %s", r.Method, r.URL.Path)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	const conn = "c0c0c0c0-0000-4000-8000-00000000c0c0"
	const run = "acacacac-0000-4000-8000-00000000acac"
	// BLANK stands for the blank value; every other argument is well formed.
	for _, tc := range []struct{ args, named string }{
		{"dlq discard BLANK", "dead letter ID"},
		{"dlq discard BLANK --connector " + conn, "dead letter ID"},
		{"dlq discard --connector BLANK", "--connector"},
		{"dlq discard --run BLANK", "--run"},
		{"dlq discard --connector " + conn + " --endpoint BLANK", "--endpoint"},
		{"dlq discard --connector " + conn + " --run BLANK", "--run"},
		{"dlq replayed BLANK --new-run-id " + run, "dead letter ID"},
		{"dlq replayed --run " + run + " --new-run-id BLANK", "run ID"},
		{"dlq replayed --connector BLANK --new-run-id " + run, "--connector"},
		{"dlq replayed --connector " + conn + " --endpoint BLANK --new-run-id " + run, "--endpoint"},
		{"dlq get BLANK", "dead letter ID"},
		{"dlq list --connector " + conn + " --endpoint BLANK", "--endpoint"},
		{"dlq list --run BLANK", "--run"},
		{"run get BLANK", "run ID"},
		{"run cancel BLANK", "run ID"},
		{"run accept-loss BLANK", "run ID"},
		{"run accept-loss --connector BLANK", "--connector"},
		{"run accept-loss --connector " + conn + " --endpoint BLANK", "--endpoint"},
		{"run accept-loss " + run + " --connector BLANK", "--connector"},
		{"run list --connector BLANK", "--connector"},
		{"export retry nightly BLANK", "export run ID"},
		{"export status nightly BLANK", "export run ID"},
	} {
		for _, blank := range []string{"", "   ", "\t"} {
			args := strings.Fields(tc.args)
			for i, a := range args {
				if a == "BLANK" {
					args[i] = blank
				}
			}
			cmd := NewRootCmd()
			cmd.SetOut(new(bytes.Buffer))
			cmd.SetErr(new(bytes.Buffer))
			cmd.SetArgs(args)
			err := cmd.Execute()
			if err == nil || !strings.Contains(err.Error(), tc.named) || !strings.Contains(err.Error(), "blank") {
				t.Errorf("%q with %q: err = %v, want %q said blank", tc.args, blank, err, tc.named)
			}
		}
	}
}

// A padded id is no blank: it matches no entry, and nothing is closed.
func TestAPaddedIDMatchesNoEntry(t *testing.T) {
	dlqHub(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			t.Errorf("nothing may be closed, got %s %s", r.Method, r.URL.Path)
		}
		_, _ = w.Write([]byte(`[{"id":"d1000000-0000-4000-8000-000000000001"}]`))
	})
	if _, err := runDlq("discard", " d1 "); err == nil || !strings.Contains(err.Error(), "no dead letter matches") {
		t.Errorf("err = %v, want no match", err)
	}
}

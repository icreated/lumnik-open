package cli

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// #2294: an Export of a scope's open decisions shows the Processes it reads, where a metric shows its name.

func TestExportApply_ofDecisionsListsTheProcesses(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `{"name":"portfolio","scope":"desk","processes":["late-invoice","big-order"]}`)
	}))
	t.Cleanup(srv.Close)
	f := filepath.Join(t.TempDir(), "e.yaml")
	if err := os.WriteFile(f, []byte("kind: Export\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	out, _, err := runLm(t, srv, "export", "apply", "-f", f)
	if err != nil {
		t.Fatalf("apply: %v", err)
	}
	if out != "Applied export \"portfolio\" → decisions: late-invoice, big-order, scope desk\n" {
		t.Errorf("out = %q", out)
	}
}

func TestExportList_sourceColumnShowsTheProcesses(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `[{"name":"portfolio","scope":"desk","entityName":null,"processes":["late-invoice","big-order"],
			"destinationKind":"sftp","schedule":"0 6 * * *"}]`)
	}))
	t.Cleanup(srv.Close)
	out, _, err := runLm(t, srv, "export", "list")
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	if !strings.Contains(out, "decisions: late-invoice, big-order") {
		t.Errorf("table lacks the source:\n%s", out)
	}
}

func TestExportStatus_ofADecisionsRunSaysSo(t *testing.T) {
	h := &exportHub{getRun: func(int) string {
		return exportRunJSON(exportRunID, "Unchanged", `"entity":"","decisions":true,"trigger":"schedule",
			"sameAsRun":"9a000000-0000-0000-0000-000000000002","sameAsLocation":"/out/portfolio-1.csv"`)
	}}
	srv := h.serve(t)
	out, _, err := runLm(t, srv, "export", "status", "portfolio", exportRunID)
	if err != nil {
		t.Fatalf("status: %v", err)
	}
	for _, want := range []string{"Source", "open decisions", "Same as", "/out/portfolio-1.csv"} {
		if !strings.Contains(out, want) {
			t.Errorf("block lacks %q:\n%s", want, out)
		}
	}
}

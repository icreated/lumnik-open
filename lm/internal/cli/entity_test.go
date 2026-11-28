package cli

import (
	"bytes"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestEntityApplyCmd_printsApplied(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/api/entities/apply" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprint(w, `{"name":"Customer","view":"connector.\"v_customer\""}`)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	dir := t.TempDir()
	f := filepath.Join(dir, "customer.yaml")
	if err := os.WriteFile(f, []byte("kind: Entity\nname: Customer\n"), 0o600); err != nil {
		t.Fatal(err)
	}

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"entity", "apply", "-f", f})
	if err := cmd.Execute(); err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if !strings.Contains(buf.String(), "Customer") {
		t.Errorf("expected entity name in output, got: %s", buf.String())
	}
}

// #2150: the metrics the apply left invalid are said, one line each, on stderr like a warning; a reason's line
// break is shown, never obeyed.
func TestEntityApplyCmd_printsTheMetricsItLeftInvalid(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprint(w, `{"name":"DeskOrder","view":"connector.\"v_deskorder\"","metricsInvalidated":[`+
			`{"name":"open_orders","reason":"spec.measures.open_amount.sum: DeskOrder has no column 'amount'"},`+
			`{"name":"late","reason":"two\nlines"}]}`)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	dir := t.TempDir()
	f := filepath.Join(dir, "order.yaml")
	if err := os.WriteFile(f, []byte("kind: Entity\nname: DeskOrder\n"), 0o600); err != nil {
		t.Fatal(err)
	}

	cmd := NewRootCmd()
	out, errOut := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(out)
	cmd.SetErr(errOut)
	cmd.SetArgs([]string{"entity", "apply", "-f", f})
	if err := cmd.Execute(); err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if got, want := out.String(), "Applied entity \"DeskOrder\" → connector.\"v_deskorder\"\n"; got != want {
		t.Errorf("stdout = %q, want %q", got, want)
	}
	want := "metric open_orders is now invalid: spec.measures.open_amount.sum: DeskOrder has no column 'amount'\n" +
		"metric late is now invalid: two\\nlines\n"
	if got := errOut.String(); got != want {
		t.Errorf("stderr = %q, want %q", got, want)
	}
}

func TestEntityApplyCmd_serverError_returnsError(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusBadRequest)
		_, _ = fmt.Fprint(w, `{"error":"kind must be Entity"}`)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	dir := t.TempDir()
	f := filepath.Join(dir, "bad.yaml")
	if err := os.WriteFile(f, []byte("kind: Connector\n"), 0o600); err != nil {
		t.Fatal(err)
	}

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"entity", "apply", "-f", f})
	if err := cmd.Execute(); err == nil {
		t.Fatal("expected error on 400, got nil")
	}
}

func TestEntityDeleteCmd_printsDeleted(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodDelete || r.URL.Path != "/api/entities/Customer" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"entity", "delete", "Customer", "--force"})
	if err := cmd.Execute(); err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if !strings.Contains(buf.String(), "deleted: Customer") {
		t.Errorf("expected 'deleted: Customer' in output, got: %s", buf.String())
	}
}

func TestEntityDeleteCmd_serverError_returnsError(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNotFound)
		_, _ = fmt.Fprint(w, `{"error":"entity nope not found"}`)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"entity", "delete", "nope", "--force"})
	if err := cmd.Execute(); err == nil {
		t.Fatal("expected error on 404, got nil")
	}
}

package cli

import (
	"bytes"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestConflictsList_printsEntityKeyColumnsSources(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`[{"entity":"FusedCustomer","key":"C-200","columns":["name"],
			"conflicts":{"name":[{"src":"t_erp","value":"Marie"},{"src":"t_csv","value":"MARIE A."}]}}]`))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	out := new(bytes.Buffer)
	cmd.SetOut(out)
	cmd.SetErr(new(bytes.Buffer))
	cmd.SetArgs([]string{"conflicts", "list"})
	if err := cmd.Execute(); err != nil {
		t.Fatalf("execute: %v", err)
	}
	got := out.String()
	for _, want := range []string{"ENTITY", "FusedCustomer", "C-200", "name", "t_erp", "t_csv"} {
		if !strings.Contains(got, want) {
			t.Errorf("output missing %q:\n%s", want, got)
		}
	}
}

// #2745: an entity the hub could not read is no « no conflict »: the rows are printed, the entity is named, and the
// exit is not 0 — in every format, whose stdout stays the rows alone.
func TestConflictsList_anEntityNotReadIsNamedAndExitsNonZero(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Lumnik-Not-Read", "BigDisputed,%C3%89cole")
		_, _ = w.Write([]byte(`[{"entity":"FusedCustomer","key":"C-200","columns":["name"],"conflicts":{"name":[]}}]`))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)
	for _, format := range []string{"table", "json", "yaml"} {
		cmd := NewRootCmd()
		var out, errOut bytes.Buffer
		cmd.SetArgs([]string{"conflicts", "list", "-o", format})
		if code := Run(cmd, &out, &errOut); code != 1 {
			t.Errorf("%s: exit %d, want 1", format, code)
		}
		if !strings.Contains(out.String(), "C-200") || strings.Contains(out.String(), "BigDisputed") {
			t.Errorf("%s: stdout is the rows alone, got %q", format, out.String())
		}
		if want := "could not read BigDisputed, École: the conflicts there are unknown, not none"; !strings.Contains(errOut.String(), want) {
			t.Errorf("%s: stderr %q, want %q", format, errOut.String(), want)
		}
	}
}

func TestConflictsList_ofAnEntityNotReadSaysTheHubsReason(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
		_, _ = w.Write([]byte(`{"error":"the conflicts of BigDisputed are unknown: the read took longer than 5 s"}`))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)
	cmd := NewRootCmd()
	var out, errOut bytes.Buffer
	cmd.SetArgs([]string{"conflicts", "list", "--entity", "BigDisputed"})
	if code := Run(cmd, &out, &errOut); code != 1 || !strings.Contains(errOut.String(), "took longer than 5 s") {
		t.Errorf("exit %d, stderr %q", code, errOut.String())
	}
}

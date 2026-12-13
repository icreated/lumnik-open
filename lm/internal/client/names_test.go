package client

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/config"
)

func TestCheckName_refusesEmptyBlankAndPadded(t *testing.T) {
	for name, want := range map[string]string{
		"":       "export name must not be empty or blank",
		"   ":    "export name must not be empty or blank",
		" x":     `export name " x" must not start or end with whitespace`,
		"x ":     `export name "x " must not start or end with whitespace`,
		"\tx\n":  `export name "\tx\n" must not start or end with whitespace`,
		"orders": "",
	} {
		err := CheckName("export", name)
		got := ""
		if err != nil {
			got = err.Error()
		}
		if got != want {
			t.Errorf("CheckName(%q) = %q, want %q", name, got, want)
		}
	}
}

// Every export method that takes a name refuses one no export is stored under, before any request (#2394).
func TestExportMethods_refuseABlankOrPaddedNameBeforeAnyRequest(t *testing.T) {
	requests := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		requests++
		w.WriteHeader(http.StatusTeapot)
	}))
	t.Cleanup(srv.Close)
	c := New(config.Context{Server: srv.URL, Token: "x"})
	ctx := context.Background()
	methods := map[string]func(string) error{
		"ExportManifest": func(n string) error { _, err := c.ExportManifest(n); return err },
		"ExportRunStart": func(n string) error { _, err := c.ExportRunStart(ctx, n); return err },
		"ExportDelivery": func(n string) error { _, err := c.ExportDelivery(ctx, n, "d1"); return err },
		"ExportRunRetry": func(n string) error { _, err := c.ExportRunRetry(ctx, n, "r1"); return err },
		"ExportPending":  func(n string) error { _, err := c.ExportPending(ctx, n); return err },
		"ExportRuns":     func(n string) error { _, err := c.ExportRuns(ctx, n, 20); return err },
		"ExportRunGet":   func(n string) error { _, err := c.ExportRunGet(ctx, n, "r1"); return err },
		"ExportDelete":   c.ExportDelete,
		"ExportResume":   func(n string) error { _, err := c.ExportResume(ctx, n); return err },
	}
	for method, call := range methods {
		for _, name := range []string{"", "   ", " orders", "orders "} {
			err := call(name)
			if err == nil || err.Error() != CheckName("export", name).Error() {
				t.Errorf("%s(%q): err = %v, want the name refusal", method, name, err)
			}
		}
	}
	if requests != 0 {
		t.Errorf("%d request(s) reached the hub, want none", requests)
	}
}

// The metric methods share the same refusal (#2394: one helper, not two copies).
func TestMetricName_refusesWithTheSharedWords(t *testing.T) {
	for _, name := range []string{"", "   ", " revenue", "revenue "} {
		err := checkMetricName(name)
		if err == nil || err.Error() != CheckName("metric", name).Error() {
			t.Errorf("checkMetricName(%q) = %v, want %v", name, err, CheckName("metric", name))
		}
	}
}

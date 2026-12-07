package cli

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/output"
)

// #2242: an Export of a metric's newest result, sent by hand — its source, the Unchanged run, and a hand run that
// answers a delivery, which --wait follows to its run.

const deliveryID = "d1000000-0000-0000-0000-000000000001"

func pendingDelivery(w http.ResponseWriter) {
	w.WriteHeader(http.StatusAccepted)
	_, _ = fmt.Fprintf(w, `{"status":"Pending","deliveryId":%q}`, deliveryID)
}

const unchangedExtra = `"entity":"","trigger":"metric","metric":"coverage","generation":748,"endedAt":"2026-12-01T09:00:03Z",
	"rowCount":3,"byteCount":42,"sha256":"ab12cd","sameAsRun":"9a000000-0000-0000-0000-000000000002",
	"sameAsLocation":"/inbound/coverage-741.csv"`

func TestExportApply_ofAMetricSaysMetric(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `{"name":"supplier-a","scope":"purchasing","metric":"coverage"}`)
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
	if out != "Applied export \"supplier-a\" → metric coverage, scope purchasing\n" {
		t.Errorf("out = %q", out)
	}
}

func TestExportList_sourceColumnShowsTheMetric(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `[{"name":"customers-daily","scope":"sales","entityName":"Customer","destinationKind":"sftp"},
			{"name":"supplier-a","scope":"purchasing","entityName":null,"metric":"coverage","destinationKind":"sftp"}]`)
	}))
	t.Cleanup(srv.Close)
	out, _, err := runLm(t, srv, "export", "list")
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	if !strings.Contains(out, "SOURCE") || strings.Contains(out, "ENTITY") {
		t.Errorf("header:\n%s", out)
	}
	for _, want := range []string{"Customer", "metric coverage"} {
		if !strings.Contains(out, want) {
			t.Errorf("table lacks %q:\n%s", want, out)
		}
	}
}

// #2243: a metric Export on its publication names the product under ON, and why it cannot fire under STATE.
func TestExportList_showsTheMetricSubscription(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `[{"name":"supplier-a","scope":"purchasing","entityName":null,"metric":"coverage",
			"destinationKind":"sftp","on":"newest result of coverage","waiting":"metric coverage is not computed yet"}]`)
	}))
	t.Cleanup(srv.Close)
	out, _, err := runLm(t, srv, "export", "list")
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	for _, want := range []string{"newest result of coverage", "waiting: metric coverage is not computed yet"} {
		if !strings.Contains(out, want) {
			t.Errorf("table lacks %q:\n%s", want, out)
		}
	}
}

func TestExportRuns_unchangedSaysTheFileItMatches(t *testing.T) {
	h := &exportHub{list: "[" + exportRunJSON(exportRunID, "Unchanged", unchangedExtra) + "]"}
	srv := h.serve(t)
	out, _, err := runLm(t, srv, "export", "runs", "supplier-a")
	if err != nil {
		t.Fatalf("runs: %v", err)
	}
	for _, want := range []string{"Unchanged", "metric", "#748", "same bytes as /inbound/coverage-741.csv"} {
		if !strings.Contains(out, want) {
			t.Errorf("table lacks %q:\n%s", want, out)
		}
	}
}

func TestExportStatus_unchangedTableJSONYAML(t *testing.T) {
	h := &exportHub{getRun: func(int) string { return exportRunJSON(exportRunID, "Unchanged", unchangedExtra) }}
	srv := h.serve(t)
	out, _, err := runLm(t, srv, "export", "status", "supplier-a", exportRunID)
	if err != nil {
		t.Fatalf("status: %v", err)
	}
	for _, want := range []string{"Unchanged", "Metric", "coverage", "Generation", "748", "Same as",
		"/inbound/coverage-741.csv"} {
		if !strings.Contains(out, want) {
			t.Errorf("block lacks %q:\n%s", want, out)
		}
	}
	if strings.Contains(out, "Document") {
		t.Errorf("a metric run's result is its Generation, not a Document:\n%s", out)
	}
	for _, format := range []string{"json", "yaml"} {
		out, _, err := runLm(t, srv, "export", "status", "supplier-a", exportRunID, "-o", format)
		if err != nil {
			t.Fatalf("status -o %s: %v", format, err)
		}
		for _, want := range []string{"sameAsLocation", "/inbound/coverage-741.csv", "generation", "748"} {
			if !strings.Contains(out, want) {
				t.Errorf("-o %s lacks %q:\n%s", format, want, out)
			}
		}
		if strings.Contains(out, "entity") {
			t.Errorf("-o %s shows an empty entity for a metric run:\n%s", format, out)
		}
	}
}

func TestExportRun_ofAMetricSaysItWaits(t *testing.T) {
	h := &exportHub{start: pendingDelivery}
	srv := h.serve(t)
	out, errOut, err := runLm(t, srv, "export", "run", "supplier-a")
	if err != nil {
		t.Fatalf("run: %v", err)
	}
	if out != "delivery d1000000 of export supplier-a waiting\n" {
		t.Errorf("out = %q", out)
	}
	if !strings.Contains(errOut, "lm export runs supplier-a") {
		t.Errorf("stderr = %q", errOut)
	}
	out, _, err = runLm(t, srv, "export", "run", "supplier-a", "-o", "json")
	if err != nil {
		t.Fatalf("run -o json: %v", err)
	}
	var got map[string]string
	if err := json.Unmarshal([]byte(out), &got); err != nil || got["deliveryId"] != deliveryID || got["status"] != "Pending" {
		t.Errorf("json = %q (%v)", out, err)
	}
}

func TestExportRun_ofAMetricWaitFollowsTheDeliveryToItsRun(t *testing.T) {
	h := &exportHub{start: pendingDelivery,
		delivery: func(call int) string {
			if call < 2 {
				return fmt.Sprintf(`{"id":%q,"status":"Pending","runId":null}`, deliveryID)
			}
			return fmt.Sprintf(`{"id":%q,"status":"Taken","runId":%q}`, deliveryID, exportRunID)
		},
		getRun: func(call int) string {
			if call < 2 {
				return exportRunJSON(exportRunID, "Running", `"trigger":"metric","metric":"coverage"`)
			}
			return exportRunJSON(exportRunID, "Unchanged", unchangedExtra)
		}}
	srv := h.serve(t)
	out, _, err := runLm(t, srv, "export", "run", "supplier-a", "--wait", "--interval", "1ms")
	if err != nil {
		t.Fatalf("run --wait: %v", err)
	}
	if h.dgets != 2 || h.gets != 2 {
		t.Errorf("polled the delivery %d times and the run %d times, want 2 and 2", h.dgets, h.gets)
	}
	for _, want := range []string{"Unchanged", "Same as", "/inbound/coverage-741.csv"} {
		if !strings.Contains(out, want) {
			t.Errorf("receipt lacks %q:\n%s", want, out)
		}
	}
}

func TestExportRun_ofAMetricWaitOnAClosedDeliveryPrintsTheRunThatHandledIt(t *testing.T) {
	h := &exportHub{start: pendingDelivery,
		delivery: func(int) string {
			return fmt.Sprintf(`{"id":%q,"status":"Closed","runId":%q}`, deliveryID, exportRunID)
		},
		getRun: func(int) string {
			return exportRunJSON(exportRunID, "Completed", completedExtra)
		}}
	srv := h.serve(t)
	out, errOut, err := runLm(t, srv, "export", "run", "supplier-a", "--wait", "--interval", "1ms")
	if err != nil {
		t.Fatalf("run --wait: %v", err)
	}
	if !strings.Contains(out, "Completed") || !strings.Contains(errOut, "already handled") {
		t.Errorf("out = %q, stderr = %q", out, errOut)
	}
}

func TestExportRun_ofAMetricWaitFailedRunExitsNonZero(t *testing.T) {
	h := &exportHub{start: pendingDelivery,
		delivery: func(int) string {
			return fmt.Sprintf(`{"id":%q,"status":"Taken","runId":%q}`, deliveryID, exportRunID)
		},
		getRun: func(int) string { return exportRunJSON(exportRunID, "Failed", failedExtra) }}
	srv := h.serve(t)
	_, _, err := runLm(t, srv, "export", "run", "supplier-a", "--wait", "--interval", "1ms")
	if err == nil || !strings.Contains(err.Error(), "failed (publication)") {
		t.Errorf("err = %v", err)
	}
}

func TestExportRun_ofAMetricWaitTimeoutWhileStillPending(t *testing.T) {
	h := &exportHub{start: pendingDelivery,
		delivery: func(int) string { return fmt.Sprintf(`{"id":%q,"status":"Pending","runId":null}`, deliveryID) }}
	srv := h.serve(t)
	_, _, err := runLm(t, srv, "export", "run", "supplier-a", "--wait", "--interval", "1ms", "--timeout", "30ms")
	if err == nil || !strings.Contains(err.Error(), "stopped waiting") || !strings.Contains(err.Error(), "lm export runs supplier-a") {
		t.Errorf("err = %v", err)
	}
}

// #2288: an entity run that wrote a joined metric's values says which result of it its rows were read from.
func TestExportStatus_anEntityRunSaysTheResultItRead(t *testing.T) {
	extra := completedExtra + `,"metricsRead":[{"metric":"open_by_customer","generation":3,"definitionVersion":1,` +
		`"asOf":"2026-12-05T09:28:15.155782Z"}]`
	h := &exportHub{getRun: func(int) string { return exportRunJSON(exportRunID, "Completed", extra) }}
	srv := h.serve(t)
	out, _, err := runLm(t, srv, "export", "status", "customers-daily", exportRunID)
	if err != nil {
		t.Fatalf("status: %v", err)
	}
	want := "open_by_customer · result 3 · as of " + output.HumanTimeStr("2026-12-05T09:28:15.155782Z")
	if !strings.Contains(out, "Read") || !strings.Contains(out, want) {
		t.Errorf("block lacks the result read %q:\n%s", want, out)
	}
}

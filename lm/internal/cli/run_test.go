package cli

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/icreated/lumnik-open/lm/internal/types"
)

// The run ledger exists for human diagnosis — the CONNECTOR column must speak the
// connector's NAME when the hub provides it (the first real Windows test could not
// map a Failed run back to its connector from a truncated UUID), and fall back to
// the short id against older hubs that don't send the name yet.
func TestRunRow_prefersConnectorName(t *testing.T) {
	named := runRow(types.Run{ID: "r1", ConnectorID: "cbcdc361-dead-beef", ConnectorName: "siebel-customers"})
	if named[1] != "siebel-customers" {
		t.Errorf("CONNECTOR cell should carry the name, got %q", named[1])
	}
	bare := runRow(types.Run{ID: "r2", ConnectorID: "cbcdc361-dead-beef"})
	if bare[1] != "cbcdc361" {
		t.Errorf("CONNECTOR cell should fall back to the short id, got %q", bare[1])
	}
}

// A connector fans out over its endpoints and writes ONE run row per endpoint, so a two-table
// jdbc connector logs two rows per run. Before the ENDPOINT column those rows were
// indistinguishable — same connector, same trigger, same minute — and the docs told the reader to
// tell them apart by their counters. The cell names the endpoint (the source TABLE for jdbc, the
// author's endpoint id for rest), falls back to the short id, and stays EMPTY for a run that has
// no endpoint at all rather than inventing a placeholder.
func TestRunRow_namesTheEndpoint(t *testing.T) {
	named := runRow(types.Run{ID: "r1", ConnectorName: "demo-erp",
		EndpointID: "9f2c1d40-dead-beef", EndpointName: "warehouses"})
	if named[2] != "warehouses" {
		t.Errorf("ENDPOINT cell should carry the endpoint name, got %q", named[2])
	}
	bare := runRow(types.Run{ID: "r2", ConnectorName: "demo-erp", EndpointID: "9f2c1d40-dead-beef"})
	if bare[2] != "9f2c1d40" {
		t.Errorf("ENDPOINT cell should fall back to the short id, got %q", bare[2])
	}
	none := runRow(types.Run{ID: "r3", ConnectorName: "demo-erp"})
	if none[2] != "" {
		t.Errorf("a run with no endpoint must render an empty cell, got %q", none[2])
	}
}

// The two sibling rows of one fan-out are told apart by that column and nothing else: same
// connector, same status, same counters shape. This is the defect the column exists for.
func TestRunRows_ofOneConnectorDifferByEndpoint(t *testing.T) {
	a := runRow(types.Run{ID: "41b06fa9", ConnectorName: "demo-erp", EndpointName: "warehouses"})
	b := runRow(types.Run{ID: "18c3897f", ConnectorName: "demo-erp", EndpointName: "price_list"})
	if a[1] != b[1] {
		t.Fatalf("test setup: both rows must be the same connector, got %q and %q", a[1], b[1])
	}
	if a[2] == b[2] {
		t.Errorf("two rows of one connector must not read identically: both %q", a[2])
	}
}

// Header and row must stay the same width, or every cell after an added column lands under the
// wrong title — which is exactly how the ENDPOINT column could have been shipped. The header's
// CONTENT is pinned by TestRunHeaders_includesSkippedBetweenOutAndDeadLetters; this pins that the
// row still answers it.
func TestRunRow_widthMatchesHeaders(t *testing.T) {
	row := runRow(types.Run{ID: "r1"})
	if len(row) != len(runHeaders) {
		t.Fatalf("runRow has %d cells, runHeaders has %d: %v vs %v", len(row), len(runHeaders), row, runHeaders)
	}
}

// STARTED/ENDED must render like every other date column in the CLI (output.HumanTime:
// reader-local, "2006-01-02 15:04") — before this, runRow formatted them by hand with
// time.RFC3339, so a run table printed "2026-09-03T13:43:24.11856Z" while lm connector
// list's LAST RUN column, one command over, printed "2026-09-03 15:43". Expected value
// computed the same way HumanTime's own test computes it, not hardcoded, so this does not
// depend on the machine running it being on any particular timezone.
func TestRunRow_datesRenderHuman(t *testing.T) {
	started := time.Date(2026, 9, 3, 13, 43, 24, 118560000, time.UTC)
	ended := time.Date(2026, 9, 3, 13, 43, 55, 465597000, time.UTC)
	wantStarted := started.In(time.Local).Format("2006-01-02 15:04")
	wantEnded := ended.In(time.Local).Format("2006-01-02 15:04")

	row := runRow(types.Run{ID: "r1", ConnectorID: "c1", StartedAt: &started, EndedAt: &ended})
	if row[8] != wantStarted {
		t.Errorf("STARTED cell = %q, want %q (was RFC3339 before the fix)", row[8], wantStarted)
	}
	if row[9] != wantEnded {
		t.Errorf("ENDED cell = %q, want %q (was RFC3339 before the fix)", row[9], wantEnded)
	}
}

// A queued run has no StartedAt and no EndedAt (the hub reports startedAt null until it leaves the
// queue): both cells render empty, never "0001-01-01" and never a nil-pointer panic.
func TestRunRow_aQueuedRunHasNoStartAndRendersEmpty(t *testing.T) {
	row := runRow(types.Run{ID: "r1", ConnectorID: "c1", Status: "Queued"})
	if row[8] != "" {
		t.Errorf("STARTED cell for a queued run = %q, want empty", row[8])
	}
	if row[9] != "" {
		t.Errorf("ENDED cell for a queued run = %q, want empty", row[9])
	}
}

// SKIPPED joins the run table between OUT and DEAD-LETTERS — the true conservation
// invariant (recordsIn = recordsOut + recordsSkipped) is now readable at a glance
// instead of requiring a mental subtraction.
func TestRunHeaders_includesSkippedBetweenOutAndDeadLetters(t *testing.T) {
	want := []string{"ID", "CONNECTOR", "ENDPOINT", "STATUS", "IN", "OUT", "SKIPPED", "DEAD-LETTERS", "STARTED", "ENDED", "COVERAGE"}
	if len(runHeaders) != len(want) {
		t.Fatalf("runHeaders = %v, want %v", runHeaders, want)
	}
	for i, h := range want {
		if runHeaders[i] != h {
			t.Errorf("runHeaders[%d] = %q, want %q", i, runHeaders[i], h)
		}
	}
}

func TestRunRow_includesSkippedCount(t *testing.T) {
	row := runRow(types.Run{ID: "r1", ConnectorID: "c1",
		RecordsIn: 10, RecordsOut: 7, RecordsSkipped: 3, DeadLetterCount: 1})
	if row[6] != "3" {
		t.Errorf("SKIPPED cell = %q, want %q", row[6], "3")
	}
	if row[7] != "1" {
		t.Errorf("DEAD-LETTERS cell (shifted by SKIPPED) = %q, want %q", row[7], "1")
	}
}

// A Failed run's error message must reach the human — 'run scheduled' then a mute
// Failed in the list was one of the test night's silences. Stderr, like the
// quarantine alert: stdout stays machine-parseable.
func TestRunGet_failedRunSurfacesErrorOnStderr(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "07070707-0000-4000-8000-000000000007", "connectorId": "c1", "connectorName": "siebel-customers",
			"status": "Failed", "errorMessage": "connect refused: host.docker.internal:8077",
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "07070707-0000-4000-8000-000000000007", "-o", "json"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(errBuf.String(), "connect refused") {
		t.Errorf("the failure reason should be on stderr: %q", errBuf.String())
	}
	if strings.Contains(outBuf.String(), "✖") {
		t.Errorf("stdout (json) must not carry the alert: %q", outBuf.String())
	}
}

// A Cancelled run carries an errorMessage too ("cancelled by user", "skipped:
// another run is already active…") — labeling it "run failed" would lie. The
// note's label must follow the status.
func TestRunGet_cancelledRunIsNotLabeledFailed(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "06060606-0000-4000-8000-000000000006", "connectorId": "c1",
			"status": "Cancelled", "errorMessage": "cancelled by user",
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "06060606-0000-4000-8000-000000000006", "-o", "json"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(errBuf.String(), "run failed") {
		t.Errorf("a Cancelled run must not be labeled failed: %q", errBuf.String())
	}
	if !strings.Contains(errBuf.String(), "cancelled by user") {
		t.Errorf("the reason should still reach stderr: %q", errBuf.String())
	}
}

func TestRunGet_quarantineAlertOnStderrNotStdout(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "09090909-0000-4000-8000-000000000009", "connectorId": "c1", "status": "Completed",
			"recordsIn": 10, "recordsOut": 7, "deadLetterCount": 3,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "09090909-0000-4000-8000-000000000009", "-o", "json"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	// Alert on stderr (human-facing) ...
	if !strings.Contains(errBuf.String(), "quarantined") || !strings.Contains(errBuf.String(), "lm dlq list --run 09090909-0000-4000-8000-000000000009") {
		t.Errorf("alert should be on stderr: %q", errBuf.String())
	}
	// ... and stdout stays clean, parseable JSON (machine consumers / OTK).
	if strings.Contains(outBuf.String(), "quarantined") {
		t.Errorf("stdout (json) must not contain the alert: %q", outBuf.String())
	}
	var parsed []map[string]any
	if err := json.Unmarshal(outBuf.Bytes(), &parsed); err != nil {
		t.Errorf("stdout is not valid JSON: %v\n%s", err, outBuf.String())
	}
}

// Five cell hooks (parse-date, parse-number, parse-email, parse-phone, lookup) null a value
// they cannot parse and let the row through — cell_errors on the run is the only trace. `run
// get`'s detail must surface it on stderr, the same door as the quarantine alert, so an
// installer staring at a column that "arrives empty" gets a lead instead of silence.
func TestRunGet_cellErrorsAlertOnStderr(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "10101010-0000-4000-8000-000000000010", "connectorId": "c1", "status": "Completed",
			"recordsIn": 10, "recordsOut": 10, "cellErrors": 4,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "10101010-0000-4000-8000-000000000010", "-o", "json"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(errBuf.String(), "4") || !strings.Contains(errBuf.String(), "hook") {
		t.Errorf("cell_errors alert should be on stderr: %q", errBuf.String())
	}
	// stdout is JSON and legitimately carries the "cellErrors" field name — the alert
	// itself (the glyph + "hook" wording) is what must stay off stdout.
	if strings.Contains(outBuf.String(), "⚠") || strings.Contains(outBuf.String(), "hook") {
		t.Errorf("stdout (json) must not carry the alert: %q", outBuf.String())
	}
}

// #2740: « waits its turn » is not « reads a slow source »: the table and stderr say it, the JSON carries since when.
func TestRun_waitingItsTurnIsSaid(t *testing.T) {
	const run = `{"id":"13131313-0000-4000-8000-000000000013","connectorId":"c1","status":"Running","waitsTurnSince":"2026-12-27T10:00:00Z"}`
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, "/runs") {
			_, _ = w.Write([]byte("[" + run + "]"))
			return
		}
		_, _ = w.Write([]byte(run))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)
	for _, c := range []struct {
		args        []string
		out, errOut string
	}{
		{[]string{"run", "list"}, "Running (waits its turn)", ""},
		{[]string{"run", "get", "13131313-0000-4000-8000-000000000013"}, "Running (waits its turn)", "the hub is reading other large answers"},
		{[]string{"run", "get", "13131313-0000-4000-8000-000000000013", "-o", "json"}, `"waitsTurnSince": "2026-12-27T10:00:00Z"`, "lm run cancel ends the wait"},
	} {
		cmd := NewRootCmd()
		var out, errOut bytes.Buffer
		cmd.SetArgs(c.args)
		if code := Run(cmd, &out, &errOut); code != 0 {
			t.Fatalf("%v: exit %d, %s", c.args, code, errOut.String())
		}
		if !strings.Contains(out.String(), c.out) || !strings.Contains(errOut.String(), c.errOut) {
			t.Errorf("%v: stdout %q, stderr %q", c.args, out.String(), errOut.String())
		}
	}
}

func TestRunGet_noCellErrorsAlertWhenZero(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "11111111-0000-4000-8000-000000000011", "connectorId": "c1", "status": "Completed",
			"recordsIn": 10, "recordsOut": 10, "cellErrors": 0,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"run", "get", "11111111-0000-4000-8000-000000000011"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(buf.String(), "hook") {
		t.Errorf("unexpected cell_errors alert: %s", buf.String())
	}
}

// #1195: a csv connector reading one local file removes the rows the file no longer holds; #1196: a
// jdbc table's first keyed run removes the older versions of a key. The count lives beside the
// conservation identity, not in it, so `run get` says it on stderr — a table that shrank must say
// why, in words true of both.
func TestRunGet_removedRowsNoteOnStderr(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "12121212-0000-4000-8000-000000000012", "connectorId": "c1", "status": "Completed",
			"recordsIn": 9, "recordsOut": 0, "recordsSkipped": 9, "recordsRemoved": 1,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "12121212-0000-4000-8000-000000000012"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(errBuf.String(), "1 row(s) removed — the source no longer holds them") {
		t.Errorf("the removal should be said on stderr: %q", errBuf.String())
	}
	if strings.Contains(outBuf.String(), "removed") {
		t.Errorf("stdout must not carry the note: %q", outBuf.String())
	}
}

func TestRunGet_noAlertWhenZeroDeadLetters(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "08080808-0000-4000-8000-000000000008", "connectorId": "c1", "status": "Completed",
			"recordsIn": 10, "recordsOut": 10, "deadLetterCount": 0,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"run", "get", "08080808-0000-4000-8000-000000000008"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	out := buf.String()
	if strings.Contains(out, "quarantined") {
		t.Errorf("unexpected quarantine alert: %s", out)
	}
}

// A successful cancel request is not a query result — it goes to stderr, same
// contract as run get's alerts, so stdout stays machine-parseable for every
// output format. The 202 body carries no useful fields for a human beyond
// what the note already says, so nothing is printed to stdout at all.
func TestRunCancel_acceptedPrintsNoteOnStderr(t *testing.T) {
	id := "aaaaaaaa-0000-4000-8000-00000000aaaa"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || !strings.HasSuffix(r.URL.Path, "/cancel") {
			t.Errorf("unexpected request: %s %s", r.Method, r.URL.Path)
		}
		w.WriteHeader(http.StatusAccepted)
		_ = json.NewEncoder(w).Encode(map[string]any{"status": "cancellation requested", "runId": id})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "cancel", id})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	want := "cancellation requested — the run ends at once, or after the batch it is writing; re-read with: lm run get " + id
	if !strings.Contains(errBuf.String(), want) {
		t.Errorf("stderr note = %q, want it to contain %q", errBuf.String(), want)
	}
	if outBuf.String() != "" {
		t.Errorf("stdout must stay empty, got %q", outBuf.String())
	}
}

// A queued run is ended at once by the hub: the note must say it never started, not that it "ends
// at once, or after the batch it is writing".
func TestRunCancel_aQueuedRunIsSaidToHaveNeverStarted(t *testing.T) {
	id := "cccccccc-0000-4000-8000-00000000cccc"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusAccepted)
		_ = json.NewEncoder(w).Encode(map[string]any{"status": "cancelled", "runId": id})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "cancel", id})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(errBuf.String(), "cancelled — the run never started; re-read with: lm run get "+id) {
		t.Errorf("stderr note = %q", errBuf.String())
	}
	if strings.Contains(errBuf.String(), "batch it is writing") {
		t.Errorf("a run that never started has no current chunk: %q", errBuf.String())
	}
}

// A 409 means the hub refused for a specific, diagnosable reason (already
// ended, or orphaned) — that reason must reach the human unchanged, not a
// generic "request failed".
func TestRunCancel_terminalRunSurfacesHubReason(t *testing.T) {
	id := "bbbbbbbb-0000-4000-8000-00000000bbbb"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusConflict)
		_ = json.NewEncoder(w).Encode(map[string]any{"error": "run " + id + " already ended (Completed)"})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "cancel", id})
	err := cmd.Execute()
	if err == nil {
		t.Fatal("expected an error for a run that already ended")
	}
	if !strings.Contains(err.Error(), "already ended (Completed)") {
		t.Errorf("the hub's reason should reach the human unchanged: %v", err)
	}
}

// What `run list` displays (an 8-character id) must work as the argument to
// `run cancel` — the same wiring TestRunGet_acceptsTheIdThatListDisplayed
// guards for `run get`.
func TestRunCancel_resolvesIDPrefix(t *testing.T) {
	full := "cccccccc-0000-4000-8000-0000000000cc"
	var fetched string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		if r.Method == http.MethodGet && strings.HasSuffix(r.URL.Path, "/runs") {
			_, _ = io.WriteString(w, `[{"id":"`+full+`","status":"Running"}]`)
			return
		}
		fetched = strings.TrimSuffix(strings.TrimPrefix(r.URL.Path, "/api/platform/runs/"), "/cancel")
		w.WriteHeader(http.StatusAccepted)
		_, _ = io.WriteString(w, `{"status":"cancellation requested","runId":"`+full+`"}`)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"run", "cancel", full[:8]})
	if err := cmd.Execute(); err != nil {
		t.Fatalf("the id `run list` displayed was refused: %v (out=%s)", err, buf.String())
	}
	if fetched != full {
		t.Errorf("fetched %q, want the full id %q", fetched, full)
	}
}

// The silence this fixes: `lm run list --connector X` fetched the newest 50 runs of the WHOLE
// hub and filtered them client-side, so a connector whose runs had scrolled out of that window
// printed a bare header — which a reader takes for "this connector never ran". The stub below IS
// that window: it answers the connector's run only when the request carries ?connector=, and
// otherwise hands back a busy hub's global page in which the connector does not appear.
func TestRunList_connectorFilterReachesTheHub(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/api/platform/connectors":
			_, _ = w.Write([]byte(`[{"id":"c-1","name":"demo-erp"}]`))
		case r.URL.Query().Get("connector") == "c-1":
			_, _ = w.Write([]byte(`[{"id":"41b06fa9-0000-4000-8000-000000000001","connectorId":"c-1",` +
				`"connectorName":"demo-erp","endpointName":"warehouses","status":"Completed"}]`))
		default:
			// The global page of a busy hub: newer runs of OTHER connectors, filling the window.
			_, _ = w.Write([]byte(`[{"id":"99999999-0000-4000-8000-000000000009","connectorId":"c-9",` +
				`"connectorName":"noisy-neighbour","status":"Completed"}]`))
		}
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	out := new(bytes.Buffer)
	cmd.SetOut(out)
	cmd.SetErr(out)
	cmd.SetArgs([]string{"run", "list", "--connector", "demo-erp"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out.String(), "warehouses") {
		t.Errorf("the connector's run must be listed, got:\n%s", out.String())
	}
	if strings.Contains(out.String(), "noisy-neighbour") {
		t.Errorf("another connector's run must not appear under --connector, got:\n%s", out.String())
	}
}

// A full page is a boundary, not an end — the sibling door (`lm dlq list`) has said so for a
// while, and the run ledger, whose page is 50 by default, never did: a reader who narrows to a
// connector and gets exactly 50 rows cannot tell that history from the whole of it. Same note,
// same wording, and the same heuristic the DLQ note owns — len == limit can be an exact fit,
// which is why it says "may". That the note APPEARS on a full page is pinned once for every
// paging command by TestEveryPagingCommandAnnouncesAFullPage; what is specific to this one lives
// here: that it stays silent below the limit, and that it measures against the hub's cap.
func TestRunList_truncationHint(t *testing.T) {
	page := func(n int) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			runs := make([]map[string]any, n)
			for i := range runs {
				runs[i] = map[string]any{"id": fmt.Sprintf("r%d", i), "status": "Completed"}
			}
			_ = json.NewEncoder(w).Encode(runs)
		}
	}

	t.Run("absent when the page is not full", func(t *testing.T) {
		srv := httptest.NewServer(page(2))
		defer srv.Close()
		setupCfg(t, srv.URL)

		cmd := NewRootCmd()
		buf := new(bytes.Buffer)
		cmd.SetOut(buf)
		cmd.SetErr(buf)
		cmd.SetArgs([]string{"run", "list", "--limit", "5"})
		if err := cmd.Execute(); err != nil {
			t.Fatal(err)
		}
		if strings.Contains(buf.String(), "there may be more") {
			t.Errorf("unexpected truncation note: %q", buf.String())
		}
	})

	// The hub clamps the page to 200. Comparing against the RAW --limit would silence the note
	// exactly where the page is most certainly truncated.
	t.Run("compares against the hub's cap, not the raw --limit", func(t *testing.T) {
		srv := httptest.NewServer(page(200))
		defer srv.Close()
		setupCfg(t, srv.URL)

		cmd := NewRootCmd()
		out, errBuf := new(bytes.Buffer), new(bytes.Buffer)
		cmd.SetOut(out)
		cmd.SetErr(errBuf)
		cmd.SetArgs([]string{"run", "list", "--limit", "500"})
		if err := cmd.Execute(); err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(errBuf.String(), "there may be more") {
			t.Errorf("expected the truncation note on stderr, got: %q", errBuf.String())
		}
	})
}

// A full id needs no lookup. Resolving it anyway costs a second HTTP round trip — and server-side
// a listing that runs one "latest run" query per connector — purely to map a UUID onto itself.
// `lm dlq list` has always read its filters this way; this pins that `run list` does too.
func TestRunList_aFullConnectorIdSkipsTheNameLookup(t *testing.T) {
	var paths []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		paths = append(paths, r.URL.Path)
		_, _ = w.Write([]byte(`[]`))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"run", "list", "--connector", "9f2c1d40-0000-4000-8000-000000000001"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	for _, p := range paths {
		if strings.HasPrefix(p, "/api/platform/connectors") {
			t.Errorf("a full id must not trigger a connector listing, got requests: %v", paths)
		}
	}
}

// #1351: EVALUATED appears only when the hub answered for some run — a tenant without an enabled
// Process keeps the table every capture in the docs shows.
func TestRunColumns_evaluatedOnlyWhenTheHubAnswered(t *testing.T) {
	headers, _ := runColumns([]types.Run{{ID: "r1"}})
	if headers[len(headers)-1] == "EVALUATED" {
		t.Fatalf("no run carries evaluated, yet the column is there: %v", headers)
	}
	yes, no := true, false
	headers, row := runColumns([]types.Run{{ID: "r1", Evaluated: &yes}, {ID: "r2", Evaluated: &no}, {ID: "r3"}})
	if headers[len(headers)-1] != "EVALUATED" {
		t.Fatalf("headers = %v, want EVALUATED last", headers)
	}
	for _, c := range []struct {
		run  types.Run
		want string
	}{{types.Run{Evaluated: &yes}, "yes"}, {types.Run{Evaluated: &no}, "no"}, {types.Run{}, "—"}} {
		cells := row(c.run)
		if len(cells) != len(headers) || cells[len(cells)-1] != c.want {
			t.Fatalf("row = %v, want %d cells ending in %q", cells, len(headers), c.want)
		}
	}
}

// #1353: --wait-evaluated polls until the hub says kind:Process has evaluated the run.
func TestRunGet_waitEvaluatedPollsUntilTrue(t *testing.T) {
	polls := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		polls++
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "0a0a0a0a-0000-4000-8000-00000000000a", "connectorId": "c1", "status": "Completed",
			"evaluated": polls >= 3,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf := new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(io.Discard)
	cmd.SetArgs([]string{"run", "get", "0a0a0a0a-0000-4000-8000-00000000000a", "--wait-evaluated", "--interval", "1ms", "-o", "json"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if polls != 3 || !strings.Contains(outBuf.String(), `"evaluated": true`) {
		t.Fatalf("polls = %d, out = %s; want 3 polls ending on evaluated true", polls, outBuf.String())
	}
}

// null is the hub saying it cannot answer (no enabled Process reads the run's table, one that does
// changed since the run started, a run from before the hub recorded it): waiting would never end,
// and exit 0 would read as "evaluated" to a script.
func TestRunGet_waitEvaluatedRefusesANullAnswer(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "0b0b0b0b-0000-4000-8000-00000000000b", "connectorId": "c1", "status": "Completed",
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	cmd.SetOut(io.Discard)
	cmd.SetErr(io.Discard)
	cmd.SetArgs([]string{"run", "get", "0b0b0b0b-0000-4000-8000-00000000000b", "--wait-evaluated", "--interval", "1ms"})
	err := cmd.Execute()
	if err == nil || !strings.Contains(err.Error(), "cannot say") {
		t.Fatalf("err = %v, want a refusal saying the hub cannot say", err)
	}
}

func TestRunGet_waitEvaluatedGivesUpAtTheTimeout(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "0c0c0c0c-0000-4000-8000-00000000000c", "connectorId": "c1", "status": "Completed", "evaluated": false,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	cmd.SetOut(io.Discard)
	cmd.SetErr(io.Discard)
	cmd.SetArgs([]string{"run", "get", "0c0c0c0c-0000-4000-8000-00000000000c", "--wait-evaluated", "--interval", "1ms", "--timeout", "30ms"})
	err := cmd.Execute()
	if err == nil || !strings.Contains(err.Error(), "gave up waiting") {
		t.Fatalf("err = %v, want a timeout", err)
	}
}

// #1371: a run that read nothing because the file had not changed says so, so IN 0 is not a mystery.
func TestRunGet_saysAnUnchangedFileWasNotRead(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "13131313-0000-4000-8000-000000000013", "connectorId": "c1", "status": "Completed",
			"recordsIn": 0, "recordsOut": 0, "recordsSkipped": 0, "filesUnchanged": 1,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "13131313-0000-4000-8000-000000000013"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(errBuf.String(), "1 file(s) unchanged since they were last read — not read again") {
		t.Errorf("the skip should be said on stderr: %q", errBuf.String())
	}
}

// #1382: a file read and left in the source folder because after_process failed is said on the run.
func TestRunGet_saysAFileCouldNotBeArchived(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "13821382-0000-4000-8000-000000001382", "connectorId": "c1", "status": "Completed",
			"recordsIn": 1, "recordsOut": 1, "recordsSkipped": 0, "filesNotArchived": 1,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "13821382-0000-4000-8000-000000001382"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(errBuf.String(), "1 file(s) read but not archived — still in the source folder (after_process failed; see the hub log)") {
		t.Errorf("the failed archive should be said on stderr: %q", errBuf.String())
	}
}

// #1430: the operator replaced a Kotlin script on 1 January; `run get` says which version produced the run's rows,
// with the fingerprint `lm hook scripts` shows — one line per version, two when it was replaced mid-run.
func TestRunGet_namesTheScriptVersionsItRan(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "12121212-0000-4000-8000-000000000012", "connectorId": "c1", "status": "Completed",
			"recordsIn": 3, "recordsOut": 3,
			"scripts": []map[string]string{
				{"name": "hooks:shipping-fee.kts", "sha256": "23ba31c1b1827ff8"},
				{"name": "hooks:shipping-fee.kts", "sha256": "c1c59e5c7b81302d"},
			},
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf, errBuf := new(bytes.Buffer), new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "12121212-0000-4000-8000-000000000012", "-o", "json"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		"• script hooks:shipping-fee.kts  sha256 23ba31c1b1827ff8\n",
		"• script hooks:shipping-fee.kts  sha256 c1c59e5c7b81302d\n",
	} {
		if !strings.Contains(errBuf.String(), want) {
			t.Errorf("stderr should carry %q: %q", want, errBuf.String())
		}
	}
	var parsed []types.Run
	if err := json.Unmarshal(outBuf.Bytes(), &parsed); err != nil {
		t.Fatalf("stdout is not valid JSON: %v\n%s", err, outBuf.String())
	}
	if len(parsed[0].Scripts) != 2 || parsed[0].Scripts[1].SHA256 != "c1c59e5c7b81302d" {
		t.Errorf("-o json should carry the scripts: %+v", parsed[0].Scripts)
	}
}

// Review of #1431: a hub that ran no script returns `scripts: []`; `-o json` keeps it, as the docs say.
func TestRunGet_jsonKeepsAnEmptyScriptsList(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "13131313-0000-4000-8000-000000000013", "connectorId": "c1", "status": "Completed",
			"scripts": []map[string]string{},
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf := new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(new(bytes.Buffer))
	cmd.SetArgs([]string{"run", "get", "13131313-0000-4000-8000-000000000013", "-o", "json"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(outBuf.String(), `"scripts": []`) {
		t.Errorf("-o json should keep scripts: [], got %s", outBuf.String())
	}
}

// #1778: cell_errors has two origins - a hook, and a promoted value that did not read as its declared type
// (rest, kafka). The line must not send a reader of a hook-less connector looking for a transformer.
func TestCellErrorsWarning_NamesBothOrigins(t *testing.T) {
	got := cellErrorsWarning(3)
	want := "⚠ 3 cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written"
	if got != want {
		t.Errorf("cellErrorsWarning(3) = %q, want %q", got, want)
	}
}

// #2274: a run shows the coverage it attests — the newest file read to its end — and nothing when it read nothing new.
func TestRunRow_showsTheCoverageItAttests(t *testing.T) {
	cov := time.Date(2026, 12, 2, 5, 58, 0, 0, time.UTC)
	row := runRow(types.Run{ID: "r1", ConnectorID: "c1", Status: "Completed", SourceCoverageAt: &cov})
	if row[10] != output.HumanTime(&cov) {
		t.Errorf("COVERAGE cell = %q, want %q", row[10], output.HumanTime(&cov))
	}
	if empty := runRow(types.Run{ID: "r2", ConnectorID: "c1", Status: "Completed"}); empty[10] != "" {
		t.Errorf("COVERAGE cell of a run that read nothing new = %q, want empty", empty[10])
	}
}

// #2470: accept-loss names the run, posts its door, and says how many runs it accepted on stdout.
func TestRunAcceptLoss_oneRunPostsItsDoor(t *testing.T) {
	id := "acacacac-0000-4000-8000-00000000acac"
	var calls []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls = append(calls, r.Method+" "+r.URL.RequestURI())
		_ = json.NewEncoder(w).Encode(map[string]any{"accepted": 1})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf := new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(new(bytes.Buffer))
	cmd.SetArgs([]string{"run", "accept-loss", id})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if got, want := strings.Join(calls, ","), "POST /api/platform/runs/"+id+"/accept-loss"; got != want {
		t.Errorf("calls = %q, want %q", got, want)
	}
	if got, want := outBuf.String(), "accepted: 1 run(s) with emptied cells\n"; got != want {
		t.Errorf("stdout = %q, want %q", got, want)
	}
}

// #2470: without an ID, every run of --connector (of --endpoint, by name) still owing values.
func TestRunAcceptLoss_aConnectorsRunsByEndpoint(t *testing.T) {
	conn := "c0c0c0c0-0000-4000-8000-00000000c0c0"
	ep := "e0e0e0e0-0000-4000-8000-00000000e0e0"
	var posted string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodGet && r.URL.Path == "/api/platform/connectors/"+conn+"/endpoints" {
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": ep, "name": "invoices"}})
			return
		}
		posted = r.Method + " " + r.URL.Path + "?" + r.URL.RawQuery
		_ = json.NewEncoder(w).Encode(map[string]any{"accepted": 3})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	outBuf := new(bytes.Buffer)
	cmd.SetOut(outBuf)
	cmd.SetErr(new(bytes.Buffer))
	cmd.SetArgs([]string{"run", "accept-loss", "--connector", conn, "--endpoint", "invoices"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if want := "POST /api/platform/runs/accept-loss?connector=" + conn + "&endpoint=" + ep; posted != want {
		t.Errorf("posted %q, want %q", posted, want)
	}
	if got, want := outBuf.String(), "accepted: 3 run(s) with emptied cells\n"; got != want {
		t.Errorf("stdout = %q, want %q", got, want)
	}
}

// #2470: a gesture never guesses what it accepts — no selection, an ID with --connector, an endpoint alone, or a blank
// ID (a prefix of every run) is refused before any request.
func TestRunAcceptLoss_refusesAnUnclearSelection(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Errorf("no request expected, got %s %s", r.Method, r.URL.Path)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)
	id := "acacacac-0000-4000-8000-00000000acac"
	conn := "c0c0c0c0-0000-4000-8000-00000000c0c0"
	for _, args := range [][]string{
		{"run", "accept-loss"},
		{"run", "accept-loss", id, "--connector", conn},
		{"run", "accept-loss", "--endpoint", "invoices"},
		{"run", "accept-loss", ""},
		{"run", "accept-loss", "   "},
	} {
		cmd := NewRootCmd()
		cmd.SetOut(new(bytes.Buffer))
		cmd.SetErr(new(bytes.Buffer))
		cmd.SetArgs(args)
		if err := cmd.Execute(); err == nil {
			t.Errorf("%v: want a refusal", args)
		}
	}
}

// #2470: the help says the values stay missing — accepted, never delivered or corrected.
func TestRunAcceptLoss_helpSaysTheValuesStayMissing(t *testing.T) {
	cmd := NewRootCmd()
	out := new(bytes.Buffer)
	cmd.SetOut(out)
	cmd.SetArgs([]string{"run", "accept-loss", "--help"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"missing", "does not deliver or correct them", "--connector", "--endpoint"} {
		if !strings.Contains(out.String(), want) {
			t.Errorf("help lacks %q:\n%s", want, out.String())
		}
	}
}

// #2470: run get says who accepted the loss, under the cell alert, which stays.
func TestRunGet_saysTheLossWasAccepted(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "10101010-0000-4000-8000-000000000011", "connectorId": "c1", "status": "Completed",
			"recordsIn": 2, "recordsOut": 2, "cellErrors": 1,
			"lossAcceptedAt": "2026-12-13T09:00:00Z", "lossAcceptedBy": 7,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	errBuf := new(bytes.Buffer)
	cmd.SetOut(new(bytes.Buffer))
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"run", "get", "10101010-0000-4000-8000-000000000011"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(errBuf.String(), "⚠ 1 cell(s)") {
		t.Errorf("the cell alert stays: %q", errBuf.String())
	}
	at := time.Date(2026, 12, 13, 9, 0, 0, 0, time.UTC)
	want := "• loss accepted " + output.HumanTime(&at) + " by user 7 — the cells stay as written"
	if !strings.Contains(errBuf.String(), want) {
		t.Errorf("stderr = %q, want it to contain %q", errBuf.String(), want)
	}
}

package cli

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/output"
)

func TestDlqList(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode([]map[string]any{
			{"id": "d1", "connectorId": "11111111-2222-3333-4444-555555555555", "connectorName": "orders-csv", "runId": "r1", "skipReason": "BAD_RECORD", "errorMessage": "boom", "attempts": 1},
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "list"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	out := buf.String()
	if !strings.Contains(out, "d1") || !strings.Contains(out, "orders-csv") {
		t.Errorf("the table names the connector, like run list: %s", out)
	}
	if strings.Contains(out, "11111111") {
		t.Errorf("a named connector must not also print its id in the table: %s", out)
	}
}

func TestDlqList_runFilter_resolvesAbbreviatedId(t *testing.T) {
	// The hub's `run` filter is a UUID; an 8-char abbreviation copied from `run list` must be
	// resolved to the full id before it is sent, or the hub answers "invalid UUID".
	full := "aaaaaaaa-1111-2222-3333-444444444444"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/api/platform/runs"):
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": full}})
		case r.URL.Path == "/api/platform/dlq":
			if got := r.URL.Query().Get("run"); got != full {
				t.Errorf("dlq run param = %q, want the resolved full id %q", got, full)
			}
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": "d9", "runId": full, "skipReason": "ValidationFailed"}})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "list", "--run", "aaaaaaaa"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(buf.String(), "d9") {
		t.Errorf("unexpected: %s", buf.String())
	}
}

func TestDlqList_connectorFilter_resolvesName(t *testing.T) {
	// `--connector NAME` must resolve to the connector's UUID before hitting the UUID-typed filter.
	connID := "bbbbbbbb-1111-2222-3333-444444444444"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/api/platform/connectors"):
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": connID, "name": "orders-csv"}})
		case r.URL.Path == "/api/platform/dlq":
			if got := r.URL.Query().Get("connector"); got != connID {
				t.Errorf("dlq connector param = %q, want the resolved id %q", got, connID)
			}
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": "d1", "connectorId": connID}})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "list", "--connector", "orders-csv"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(buf.String(), "d1") {
		t.Errorf("unexpected: %s", buf.String())
	}
}

func TestDlqList_sendsLimit(t *testing.T) {
	// --limit below the server cap passes through unchanged.
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Query().Get("limit") != "50" {
			t.Errorf("limit param = %q, want 50", r.URL.Query().Get("limit"))
		}
		_ = json.NewEncoder(w).Encode([]map[string]any{{"id": "d1"}})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "list", "--limit", "50"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
}

// TestDlqList_hintFiresAtServerCap: when the user passes --limit > server cap (200),
// the client must clamp the request to 200 and fire the hint when 200 items come back.
func TestDlqList_hintFiresAtServerCap(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// (a) client must send the clamped limit, not the user-supplied 500
		if r.URL.Query().Get("limit") != "200" {
			t.Errorf("limit param = %q, want 200 (server cap)", r.URL.Query().Get("limit"))
		}
		// (b) server returns exactly 200 items (its maximum)
		items := make([]map[string]any, 200)
		for i := range items {
			items[i] = map[string]any{"id": fmt.Sprintf("d%d", i)}
		}
		_ = json.NewEncoder(w).Encode(items)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	out := new(bytes.Buffer)
	errBuf := new(bytes.Buffer)
	cmd.SetOut(out)
	cmd.SetErr(errBuf)
	cmd.SetArgs([]string{"dlq", "list", "--limit", "500"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(errBuf.String(), "there may be more") {
		t.Errorf("expected truncation hint in stderr, got: %q", errBuf.String())
	}
}

func TestDlqList_truncationHint(t *testing.T) {
	// When len(items) == effectiveLimit → hint must appear.
	// NOTE: len==limit is a heuristic — it's a deliberately-accepted false-positive
	// when the total result set is exactly `limit` with nothing more behind it.
	// The wording "there may be more" owns this uncertainty.
	t.Run("hint present when at limit", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			items := make([]map[string]any, 5)
			for i := range items {
				items[i] = map[string]any{"id": fmt.Sprintf("d%d", i)}
			}
			_ = json.NewEncoder(w).Encode(items)
		}))
		defer srv.Close()
		setupCfg(t, srv.URL)

		cmd := NewRootCmd()
		out := new(bytes.Buffer)
		errBuf := new(bytes.Buffer)
		cmd.SetOut(out)
		cmd.SetErr(errBuf)
		cmd.SetArgs([]string{"dlq", "list", "--limit", "5"})
		if err := cmd.Execute(); err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(errBuf.String(), "there may be more") {
			t.Errorf("expected truncation hint in stderr, got: %q", errBuf.String())
		}
	})

	// When len(items) < limit → hint must NOT appear
	t.Run("hint absent when below limit", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": "d1"}, {"id": "d2"}})
		}))
		defer srv.Close()
		setupCfg(t, srv.URL)

		cmd := NewRootCmd()
		out := new(bytes.Buffer)
		errBuf := new(bytes.Buffer)
		cmd.SetOut(out)
		cmd.SetErr(errBuf)
		cmd.SetArgs([]string{"dlq", "list", "--limit", "5"})
		if err := cmd.Execute(); err != nil {
			t.Fatal(err)
		}
		if strings.Contains(errBuf.String(), "there may be more") {
			t.Errorf("unexpected truncation hint in stderr: %q", errBuf.String())
		}
	})
}

func TestDlqGet_showsReasonDetailPayload(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/platform/dlq/d3000000-0000-0000-0000-000000000003" {
			t.Errorf("path = %q", r.URL.Path)
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "d3000000-0000-0000-0000-000000000003", "skipReason": "ValidationFailed",
			"connectorId": "11111111-2222-3333-4444-555555555555", "connectorName": "orders-csv",
			"errorMessage": "amount < 0", "skipDetail": `{"violations":["amount < 0"]}`,
			"payload": `{"amount":-5}`,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "get", "d3000000-0000-0000-0000-000000000003"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	out := buf.String()
	// Connector: the name for the reader AND the full id for the script.
	for _, want := range []string{"ValidationFailed", "amount < 0", `"amount":-5`, "violations",
		"Connector: orders-csv (11111111-2222-3333-4444-555555555555)"} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q in: %s", want, out)
		}
	}
}

// -o being a persistent root flag, `dlq get` accepted -o json and ignored it, always printing
// the aligned card (#532).
func TestDlqGetHonoursJson(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{
			"id": "d3000000-0000-0000-0000-000000000003", "skipReason": "ValidationFailed",
			"connectorId": "11111111-2222-3333-4444-555555555555", "connectorName": "orders-csv",
			"errorMessage": "amount < 0", "attempts": 2,
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "get", "d3000000-0000-0000-0000-000000000003", "-o", "json"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}

	var got map[string]any
	if err := json.Unmarshal(buf.Bytes(), &got); err != nil {
		t.Fatalf("-o json must emit parseable JSON, got %q: %v", buf.String(), err)
	}
	if got["skipReason"] != "ValidationFailed" || got["connectorName"] != "orders-csv" {
		t.Fatalf("the entry lost its shape: %v", got)
	}
}

// Registry case: the hub's POST /dlq/{id}/replayed takes an optional ?newRunId= linking
// the entry to the run that replayed it — the CLI never passed it.
func TestDlqReplayed_sendsNewRunId(t *testing.T) {
	var gotPath, gotNewRunID string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotNewRunID = r.URL.Query().Get("newRunId")
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "replayed", "d4200000-0000-0000-0000-000000000042", "--new-run-id", "99999999-0000-0000-0000-000000000099"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if gotPath != "/api/platform/dlq/d4200000-0000-0000-0000-000000000042/replayed" {
		t.Errorf("path = %q", gotPath)
	}
	if gotNewRunID != "99999999-0000-0000-0000-000000000099" {
		t.Errorf("newRunId sent = %q, want the full id", gotNewRunID)
	}
}

// #1377: there is no replay without the run that carried the row — lm refuses before any request.
func TestDlqReplayed_withoutFlag_isRefused(t *testing.T) {
	var called bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	cmd.SetOut(new(bytes.Buffer))
	cmd.SetErr(new(bytes.Buffer))
	cmd.SetArgs([]string{"dlq", "replayed", "d4200000-0000-0000-0000-000000000042"})
	err := cmd.Execute()
	if err == nil || !strings.Contains(err.Error(), "new-run-id") {
		t.Fatalf("err = %v, want the missing --new-run-id named", err)
	}
	if called {
		t.Error("the hub was called without a run")
	}
}

func TestDlqList_connectorFilter_resolves36CharName(t *testing.T) {
	// A connector name has no pattern constraint, so a 36-char name must still be resolved — not
	// mistaken for a UUID and forwarded raw (the length-only check bug Copilot caught).
	name := "orders" + strings.Repeat("x", 30) // exactly 36 chars, not a UUID
	if len(name) != 36 {
		t.Fatalf("test setup: name is %d chars, want 36", len(name))
	}
	connID := "bbbbbbbb-1111-2222-3333-444444444444"
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/api/platform/connectors"):
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": connID, "name": name}})
		case r.URL.Path == "/api/platform/dlq":
			if got := r.URL.Query().Get("connector"); got != connID {
				t.Errorf("dlq connector param = %q, want the resolved id %q (name not passed through)", got, connID)
			}
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": "d1", "connectorId": connID}})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "list", "--connector", name})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(buf.String(), "d1") {
		t.Errorf("unexpected: %s", buf.String())
	}
}

// #1252: --new-run-id takes the 8 characters `lm run list` shows, like --run does.
func TestDlqReplayed_newRunId_resolvesAbbreviatedId(t *testing.T) {
	full := "8778809f-1111-2222-3333-444444444444"
	var gotNewRunID string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasPrefix(r.URL.Path, "/api/platform/runs"):
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": full}})
		default:
			gotNewRunID = r.URL.Query().Get("newRunId")
			w.WriteHeader(http.StatusNoContent)
		}
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	cmd.SetOut(new(bytes.Buffer))
	cmd.SetErr(new(bytes.Buffer))
	cmd.SetArgs([]string{"dlq", "replayed", "d4200000-0000-0000-0000-000000000042", "--new-run-id", "8778809f"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	if gotNewRunID != full {
		t.Errorf("newRunId sent = %q, want the resolved full id %q", gotNewRunID, full)
	}
}

// #1252: a handled entry stays listed; the RESOLUTION column says so (empty while open).
func TestDlqList_showsResolution(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = json.NewEncoder(w).Encode([]map[string]any{
			{"id": "d1", "runId": "r1", "skipReason": "BAD_RECORD", "resolution": "REPLAYED"},
			{"id": "d2", "runId": "r1", "skipReason": "BAD_RECORD"},
		})
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)

	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs([]string{"dlq", "list"})
	if err := cmd.Execute(); err != nil {
		t.Fatal(err)
	}
	out := buf.String()
	if !strings.Contains(out, "RESOLUTION") || !strings.Contains(out, "REPLAYED") {
		t.Errorf("the list must show what was done with an entry: %s", out)
	}
}

// #1375: the card says how a letter was closed — by which run, when — and that an open one is open.
// #2570: and by whom, as an accepted loss does.
func TestDlqGet_showsResolution(t *testing.T) {
	at := output.HumanTimeStr("2026-10-22T13:40:00Z")
	for _, tc := range []struct {
		name string
		body map[string]any
		want string
	}{
		{"open", map[string]any{"id": "d1"}, "Resolution: open"},
		{"replayed", map[string]any{"id": "d1", "resolution": "REPLAYED",
			"resolvedRunId": "b4b1bbc9-0000-0000-0000-000000000000", "resolvedAt": "2026-10-22T13:40:00Z"},
			"Resolution: REPLAYED by run b4b1bbc9-0000-0000-0000-000000000000, "},
		{"discarded, older hub without resolvedBy", map[string]any{"id": "d1", "resolution": "DISCARDED",
			"resolvedAt": "2026-10-22T13:40:00Z"}, "Resolution: DISCARDED, " + at + "\n"},
		{"older hub, no resolvedAt", map[string]any{"id": "d1", "resolution": "DISCARDED"},
			"Resolution: DISCARDED\n"},
		{"discarded by a person", map[string]any{"id": "d1", "resolution": "DISCARDED", "resolvedAt": "2026-10-22T13:40:00Z",
			"resolvedBy": 7}, "Resolution: DISCARDED, " + at + " by user 7\n"},
		{"replayed by a person", map[string]any{"id": "d1", "resolution": "REPLAYED",
			"resolvedRunId": "b4b1bbc9-0000-0000-0000-000000000000", "resolvedAt": "2026-10-22T13:40:00Z", "resolvedBy": 8},
			"Resolution: REPLAYED by run b4b1bbc9-0000-0000-0000-000000000000, " + at + " by user 8\n"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_ = json.NewEncoder(w).Encode(tc.body)
			}))
			defer srv.Close()
			setupCfg(t, srv.URL)
			cmd := NewRootCmd()
			buf := new(bytes.Buffer)
			cmd.SetOut(buf)
			cmd.SetErr(buf)
			cmd.SetArgs([]string{"dlq", "get", "d3000000-0000-0000-0000-000000000003"})
			if err := cmd.Execute(); err != nil {
				t.Fatal(err)
			}
			if !strings.Contains(buf.String(), tc.want) {
				t.Errorf("missing %q in: %s", tc.want, buf.String())
			}
		})
	}
}

// #2441: Lux names the stream whose dead letters lower its trust; --endpoint narrows to it.
const (
	dlqConn = "bbbbbbbb-1111-2222-3333-444444444444"
	dlqEp   = "eeeeeeee-1111-2222-3333-444444444444"
)

// dlqHub answers the connector and endpoint lists by name and hands every dead-letter call to dlq.
func dlqHub(t *testing.T, dlq http.HandlerFunc) {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/api/platform/connectors/"+dlqConn+"/endpoints":
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": dlqEp, "name": "invoices"}})
		case strings.HasPrefix(r.URL.Path, "/api/platform/connectors"):
			_ = json.NewEncoder(w).Encode([]map[string]any{{"id": dlqConn, "name": "erp"}})
		case strings.HasPrefix(r.URL.Path, "/api/platform/dlq"):
			dlq(w, r)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	t.Cleanup(srv.Close)
	setupCfg(t, srv.URL)
}

func runDlq(args ...string) (string, error) {
	cmd := NewRootCmd()
	buf := new(bytes.Buffer)
	cmd.SetOut(buf)
	cmd.SetErr(buf)
	cmd.SetArgs(append([]string{"dlq"}, args...))
	err := cmd.Execute()
	return buf.String(), err
}

func TestDlqList_endpointFilter_resolvesItsName(t *testing.T) {
	dlqHub(t, func(w http.ResponseWriter, r *http.Request) {
		if got := r.URL.Query().Get("endpoint"); got != dlqEp {
			t.Errorf("endpoint param = %q, want the resolved id %q", got, dlqEp)
		}
		_ = json.NewEncoder(w).Encode([]map[string]any{{"id": "d1", "connectorId": dlqConn}})
	})
	if _, err := runDlq("list", "--connector", "erp", "--endpoint", "invoices"); err != nil {
		t.Fatal(err)
	}
}

func TestDlqEndpoint_withoutConnector_isRefused(t *testing.T) {
	called := false
	dlqHub(t, func(w http.ResponseWriter, r *http.Request) { called = true })
	_, err := runDlq("list", "--endpoint", "invoices")
	if err == nil || !strings.Contains(err.Error(), "--connector") {
		t.Fatalf("err = %v, want --connector named", err)
	}
	if called {
		t.Error("the hub was asked anyway")
	}
}

// #2441: a broken mapping dead-letters every row of a run; one gesture closes them all.
func TestDlqDiscard_ofARun_closesThemAll(t *testing.T) {
	run := "99999999-0000-0000-0000-000000000099"
	var path, gotRun string
	dlqHub(t, func(w http.ResponseWriter, r *http.Request) {
		path, gotRun = r.URL.Path, r.URL.Query().Get("run")
		_ = json.NewEncoder(w).Encode(map[string]any{"discarded": 3})
	})
	out, err := runDlq("discard", "--run", run)
	if err != nil {
		t.Fatal(err)
	}
	if path != "/api/platform/dlq/discard" || gotRun != run {
		t.Errorf("POST %s?run=%s, want /api/platform/dlq/discard?run=%s", path, gotRun, run)
	}
	if out != "discarded: 3 dead letter(s)\n" {
		t.Errorf("out = %q", out)
	}
}

func TestDlqReplayed_ofAStream_namesTheRunThatCarriedThem(t *testing.T) {
	run := "99999999-0000-0000-0000-000000000099"
	dlqHub(t, func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		if r.URL.Path != "/api/platform/dlq/replayed" || q.Get("connector") != dlqConn || q.Get("endpoint") != dlqEp ||
			q.Get("newRunId") != run || q.Get("run") != "" {
			t.Errorf("POST %s?%s", r.URL.Path, r.URL.RawQuery)
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"replayed": 2})
	})
	out, err := runDlq("replayed", "--connector", "erp", "--endpoint", "invoices", "--new-run-id", run)
	if err != nil {
		t.Fatal(err)
	}
	if out != "marked replayed: 2 dead letter(s)\n" {
		t.Errorf("out = %q", out)
	}
}

func TestDlqDiscard_ofARunAndAConnector_isRefused(t *testing.T) {
	called := false
	dlqHub(t, func(w http.ResponseWriter, r *http.Request) { called = true })
	_, err := runDlq("discard", "--run", "99999999-0000-0000-0000-000000000099", "--connector", "erp")
	if err == nil || !strings.Contains(err.Error(), "not both") {
		t.Fatalf("err = %v, want the two selections refused together", err)
	}
	if called {
		t.Error("the hub was asked to close anything")
	}
}

func TestDlqDiscard_withNeitherAnIdNorASelection_isRefused(t *testing.T) {
	called := false
	dlqHub(t, func(w http.ResponseWriter, r *http.Request) { called = true })
	_, err := runDlq("discard")
	if err == nil || !strings.Contains(err.Error(), "--run") || !strings.Contains(err.Error(), "--connector") {
		t.Fatalf("err = %v, want the two selections named", err)
	}
	if called {
		t.Error("the hub was asked to close everything")
	}
}

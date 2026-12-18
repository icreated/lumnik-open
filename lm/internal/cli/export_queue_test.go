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
	"time"

	"github.com/icreated/lumnik-open/lm/internal/output"
	"gopkg.in/yaml.v3"
)

// #2234: a held queue (paused or suspended) shows wherever an Export does, and lm export resume releases it.

const pausedQueue = `"queue":{"state":"paused","runId":"3f1c0000-0000-0000-0000-000000000001",
	"cause":"SFTP destination: sftp.carrier.test:22 is unreachable (connection failed)","failures":2,
	"nextAttemptAt":"2026-11-30T21:43:00Z","since":"2026-11-30T21:40:00Z","waiting":2}`

const suspendedQueue = `"queue":{"state":"suspended","runId":"3f1c0000-0000-0000-0000-000000000001",
	"cause":"SFTP destination: the host key of sftp.carrier.test:22 is refused","failures":1,
	"nextAttemptAt":null,"since":"2026-11-30T21:40:00Z","waiting":2}`

func exportListServer(t *testing.T, queue string) *httptest.Server {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `[{"name":"carrier-parcels","scope":"logistics","entityName":"Parcel",
			"destinationKind":"sftp","schedule":null,"on":"loading/ready-to-ship","waiting":null,`+queue+`}]`)
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestExportList_showsAPausedQueue(t *testing.T) {
	out, _, err := runLm(t, exportListServer(t, pausedQueue), "export", "list")
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	next := time.Date(2026, 11, 30, 21, 43, 0, 0, time.UTC)
	if want := "paused: 2 waiting, next attempt " + output.HumanTime(&next); !strings.Contains(out, want) {
		t.Errorf("table lacks %q:\n%s", want, out)
	}
}

func TestExportList_showsASuspendedQueue(t *testing.T) {
	out, _, err := runLm(t, exportListServer(t, suspendedQueue), "export", "list")
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	if want := "suspended: 2 waiting — lm export resume carrier-parcels"; !strings.Contains(out, want) {
		t.Errorf("table lacks %q:\n%s", want, out)
	}
}

// #2485: a unit moved under an Export suspends it until it is applied again — never resume, which the hub refuses.
func TestExportList_showsAUnitSuspension(t *testing.T) {
	out, _, err := runLm(t, exportListServer(t, `"queue":null,"unitSuspended":"the unit of weight changed, from kg to t"`),
		"export", "list")
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	if want := "suspended: the unit of weight changed, from kg to t — apply it again"; !strings.Contains(out, want) {
		t.Errorf("table lacks %q:\n%s", want, out)
	}
	if strings.Contains(out, "lm export resume") {
		t.Errorf("a unit suspension names no resume:\n%s", out)
	}
}

// statusHub answers the latest run from the list, then its detail carrying queue.
func statusHub(queue string) *exportHub {
	extra := failedExtra
	if queue != "" {
		extra += "," + queue
	}
	return &exportHub{
		list:   "[" + exportRunJSON(exportRunID, "Failed", failedExtra) + "]",
		getRun: func(int) string { return exportRunJSON(exportRunID, "Failed", extra) },
	}
}

func TestExportStatusTablePrintsTheQueue(t *testing.T) {
	// a later attempt holds the queue: its cause is not this run's reason
	later := strings.Replace(suspendedQueue, `"runId":"3f1c0000-0000-0000-0000-000000000001"`,
		`"runId":"9a000000-0000-0000-0000-000000000009"`, 1)
	out, errOut, err := runLm(t, statusHub(later).serve(t), "export", "status", "customers-daily")
	if err != nil {
		t.Fatalf("status: %v", err)
	}
	for _, want := range []string{"Queue", "suspended since", "Cause", "the host key of sftp.carrier.test:22 is refused",
		"Waiting", "2 deliveries", "Resume", "lm export resume customers-daily"} {
		if !strings.Contains(out, want) {
			t.Errorf("status lacks %q:\n%s", want, out)
		}
	}
	if strings.Contains(errOut, "lm export retry") || !strings.Contains(errOut, "lm export resume customers-daily") {
		t.Errorf("a held queue refuses a retry: stderr must point at resume, got %q", errOut)
	}
}

func TestExportStatusJSONCarriesTheQueue(t *testing.T) {
	out, _, err := runLm(t, statusHub(suspendedQueue).serve(t), "export", "status", "customers-daily", "-o", "json")
	if err != nil {
		t.Fatalf("status: %v", err)
	}
	var run struct {
		Queue *struct {
			State   string `json:"state"`
			Cause   string `json:"cause"`
			Waiting int    `json:"waiting"`
		} `json:"queue"`
	}
	if err := json.Unmarshal([]byte(out), &run); err != nil {
		t.Fatalf("json: %v\n%s", err, out)
	}
	if run.Queue == nil || run.Queue.State != "suspended" || run.Queue.Waiting != 2 ||
		!strings.Contains(run.Queue.Cause, "host key") {
		t.Errorf("queue = %+v\n%s", run.Queue, out)
	}
}

func TestExportStatusYAMLCarriesTheQueue(t *testing.T) {
	out, _, err := runLm(t, statusHub(pausedQueue).serve(t), "export", "status", "customers-daily", "-o", "yaml")
	if err != nil {
		t.Fatalf("status: %v", err)
	}
	var run struct {
		Queue *struct {
			State         string     `yaml:"state"`
			Cause         string     `yaml:"cause"`
			Waiting       int        `yaml:"waiting"`
			NextAttemptAt *time.Time `yaml:"nextAttemptAt"`
		} `yaml:"queue"`
	}
	if err := yaml.Unmarshal([]byte(out), &run); err != nil {
		t.Fatalf("yaml: %v\n%s", err, out)
	}
	if run.Queue == nil || run.Queue.State != "paused" || run.Queue.Waiting != 2 || run.Queue.NextAttemptAt == nil ||
		!strings.Contains(run.Queue.Cause, "unreachable") {
		t.Errorf("queue = %+v\n%s", run.Queue, out)
	}
}

func TestExportStatusOfTheLatestRunReadsItsDetail(t *testing.T) {
	h := statusHub(suspendedQueue)
	if _, _, err := runLm(t, h.serve(t), "export", "status", "customers-daily"); err != nil {
		t.Fatalf("status: %v", err)
	}
	want := []string{"GET /api/exports/customers-daily/runs?limit=1", "GET /api/exports/customers-daily/runs/" + exportRunID}
	if strings.Join(h.requests, ",") != strings.Join(want, ",") {
		t.Errorf("requests = %v, want %v", h.requests, want)
	}
}

func TestExportStatusOfAnUnheldExportPrintsNoQueue(t *testing.T) {
	out, _, err := runLm(t, statusHub("").serve(t), "export", "status", "customers-daily")
	if err != nil {
		t.Fatalf("status: %v", err)
	}
	if strings.Contains(out, "Queue") || strings.Contains(out, "Resume") {
		t.Errorf("no queue is held, none is shown:\n%s", out)
	}
	out, _, err = runLm(t, statusHub("").serve(t), "export", "status", "customers-daily", "-o", "json")
	if err != nil {
		t.Fatalf("status json: %v", err)
	}
	var run map[string]any
	if err := json.Unmarshal([]byte(out), &run); err != nil {
		t.Fatalf("json: %v", err)
	}
	if _, ok := run["queue"]; ok {
		t.Errorf("json carries a queue key:\n%s", out)
	}
}

func resumeServer(t *testing.T, status int, body string, saw *string) *httptest.Server {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		*saw = r.Method + " " + r.URL.Path
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = fmt.Fprint(w, body)
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestExportResumePrintsWhatResumed(t *testing.T) {
	var saw string
	srv := resumeServer(t, http.StatusAccepted, `{"resumed":"suspended","waiting":2}`, &saw)

	out, _, err := runLm(t, srv, "export", "resume", "carrier-parcels")
	if err != nil {
		t.Fatalf("resume: %v", err)
	}
	if saw != "POST /api/exports/carrier-parcels/resume" {
		t.Errorf("request = %q", saw)
	}
	if want := "export carrier-parcels resumes: 2 deliveries waiting, the oldest goes now.\n"; out != want {
		t.Errorf("out = %q, want %q", out, want)
	}
}

func TestExportResumeRefusalCarriesTheHubSentence(t *testing.T) {
	var saw string
	sentence := "export 'carrier-parcels' is not paused or suspended: nothing to resume"
	srv := resumeServer(t, http.StatusConflict, `{"error":"`+sentence+`"}`, &saw)

	_, _, err := runLm(t, srv, "export", "resume", "carrier-parcels")
	if err == nil || !strings.Contains(err.Error(), sentence) {
		t.Errorf("err = %v, want the hub's sentence", err)
	}
}

func TestExportApplySaysTheQueueResumes(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `{"name":"carrier-parcels","scope":"logistics","entity":"Parcel","waiting":2,"resumed":"suspended"}`)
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
	if want := "The queue was suspended: it resumes with this definition.\n"; !strings.HasSuffix(out, want) {
		t.Errorf("out = %q, want it to end with %q", out, want)
	}
}

// #2485: an apply lifting a unit suspension says what it acknowledges: the new unit it now delivers.
func TestExportApplySaysTheUnitSuspensionIsLifted(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = fmt.Fprint(w, `{"name":"carrier-weights","scope":"logistics","entity":"Parcel",`+
			`"unitSuspension":"the unit of weight changed, from kg to t"}`)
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
	want := "It was suspended: the unit of weight changed, from kg to t. It runs again with this definition.\n"
	if !strings.HasSuffix(out, want) {
		t.Errorf("out = %q, want it to end with %q", out, want)
	}
}

// The run that held the queue already says why in its Reason: its Cause line would repeat it word for word.
func TestExportStatusOfTheRunThatHeldTheQueueDoesNotRepeatItsReason(t *testing.T) {
	held := strings.Replace(suspendedQueue, `"runId":"3f1c0000-0000-0000-0000-000000000001"`, `"runId":"`+exportRunID+`"`, 1)
	out, _, err := runLm(t, statusHub(held).serve(t), "export", "status", "customers-daily")
	if err != nil {
		t.Fatalf("status: %v", err)
	}
	if strings.Contains(out, "Cause") || !strings.Contains(out, "Queue") {
		t.Errorf("the held queue shows without repeating the run's reason:\n%s", out)
	}
}

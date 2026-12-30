package resources

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"

	"github.com/gdamore/tcell/v2"
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/config"
)

// #2234: :exports shows a held queue — a STATE column, and its cause and next attempt in the describe, refreshed.

func TestExportCellsCarryTheQueueState(t *testing.T) {
	entry := func(q *client.ExportQueue, waiting string) exportRow {
		return exportRow{ExportSummary: client.ExportSummary{Name: "carrier-parcels", On: "loading/ready-to-ship",
			Queue: q, Waiting: waiting}}
	}
	for _, c := range []struct {
		row  exportRow
		want string
	}{
		{entry(&client.ExportQueue{State: "paused", Waiting: 2}, ""), "paused"},
		{entry(&client.ExportQueue{State: "suspended", Waiting: 2}, ""), "suspended"},
		{entry(nil, "workflow loading is disabled"), "waiting: workflow loading is disabled"},
		{exportRow{ExportSummary: client.ExportSummary{Name: "customers-daily", Schedule: "0 4 * * *"}}, ""},
		{exportRow{ExportSummary: client.ExportSummary{Name: "weights", UnitSuspended: "unit of weight moved"}},
			"suspended: unit of weight moved — apply it again"},
		{exportRow{ExportSummary: client.ExportSummary{Name: "parcels", Undelivered: 2}},
			"2 documents failed, not delivered since"},
		{exportRow{ExportSummary: client.ExportSummary{Name: "parcels", Undelivered: 1,
			Queue: &client.ExportQueue{State: "paused", Waiting: 3}}}, "paused; 1 document failed, not delivered since"},
		{exportRow{ExportSummary: client.ExportSummary{Name: "parcels", Undelivered: 2,
			Queue: &client.ExportQueue{State: "suspended", Waiting: 3}}}, "suspended; 2 documents failed, not delivered since"},
		{exportRow{ExportSummary: client.ExportSummary{Name: "parcels", Undelivered: 1, Waiting: "a run is writing a table"}},
			"waiting: a run is writing a table; 1 document failed, not delivered since"},
		{exportRow{ExportSummary: client.ExportSummary{Name: "parcels", Undelivered: 1, UnitSuspended: "unit of weight moved"}},
			"suspended: unit of weight moved — apply it again; 1 document failed, not delivered since"},
	} {
		cells := exportCells(c.row)
		if got := cells[len(cells)-1]; got != c.want {
			t.Errorf("STATE = %q, want %q (%+v)", got, c.want, c.row.ExportSummary)
		}
	}
}

// queueHub answers /api/exports with a suspended queue to its first `held` calls, then with none; a run's detail
// likewise to its first `heldDetails` calls.
type queueHub struct {
	mu          sync.Mutex
	lists       int
	held        int
	details     int
	heldDetails int
}

const heldQueue = `"queue":{"state":"suspended","runId":"aaaaaaaa-0000-0000-0000-000000000001",` +
	`"cause":"SFTP destination: the host key of sftp.carrier.test:22 is refused","failures":1,` +
	`"nextAttemptAt":null,"since":"2026-11-30T21:40:00Z","waiting":2}`

const failedRun = `{"id":"aaaaaaaa-0000-0000-0000-000000000001","export":"carrier-parcels",` +
	`"status":"Failed","trigger":"entry","attempt":1,"failureCode":"publication",` +
	`"failureReason":"SFTP destination: the host key of sftp.carrier.test:22 is refused"`

func (h *queueHub) serve(t *testing.T) *client.Client {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		defer h.mu.Unlock()
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/api/exports":
			h.lists++
			queue := ""
			if h.lists <= h.held {
				queue = "," + heldQueue
			}
			_, _ = w.Write([]byte(`[{"name":"carrier-parcels","scope":"logistics","entityName":"Parcel",` +
				`"destinationKind":"sftp","on":"loading/ready-to-ship"` + queue + `}]`))
		case r.Method == http.MethodGet && r.URL.Path == "/api/exports/carrier-parcels/runs":
			_, _ = w.Write([]byte("[" + failedRun + "}]"))
		case r.Method == http.MethodGet && r.URL.Path == "/api/exports/carrier-parcels/runs/aaaaaaaa-0000-0000-0000-000000000001":
			h.details++
			queue := ""
			if h.details <= h.heldDetails {
				queue = "," + heldQueue
			}
			_, _ = w.Write([]byte(failedRun + queue + "}"))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	t.Cleanup(srv.Close)
	return client.New(config.Context{Server: srv.URL})
}

func describe(t *testing.T, p *Exports) string {
	t.Helper()
	p.table.Select(1, 0)
	_, text, ok := p.SelectedDescribe()
	if !ok {
		t.Fatal("nothing selected to describe")
	}
	return text
}

func TestExportDescribeCarriesTheQueue(t *testing.T) {
	p := NewExports(nil, (&queueHub{held: 100}).serve(t), nil, nil)
	p.Refresh()

	if row := rowText(p.table, 1); !strings.Contains(row, "suspended") {
		t.Errorf("row %q lacks its queue's state", row)
	}
	text := describe(t, p)
	for _, want := range []string{"queue:", "suspended", "cause:", "the host key of sftp.carrier.test:22 is refused",
		"waiting:", "2"} {
		if !strings.Contains(text, want) {
			t.Errorf("describe lacks %q:\n%s", want, text)
		}
	}
}

// The runs page reads its export's queue from the newest run's detail at each refresh — never the whole list.
func TestRunsViewRefreshRereadsTheQueue(t *testing.T) {
	h := &queueHub{held: 100, heldDetails: 1}
	p := NewExports(nil, h.serve(t), nil, nil)
	p.Refresh() // the list, held
	p.table.Select(1, 0)
	exportKey(p, tcell.KeyEnter, 0) // detail 1: its runs, and the newest run's detail — still held

	if text := describe(t, p); !strings.Contains(text, "suspended") {
		t.Errorf("a run's describe lacks its export's held queue:\n%s", text)
	}

	p.Refresh() // detail 2: the queue resumed meanwhile

	if text := describe(t, p); strings.Contains(text, "queue:") {
		t.Errorf("a resumed queue still shows:\n%s", text)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.details != 2 || h.lists != 1 {
		t.Errorf("run details read %d times (want 2), the list %d times (want 1: only the list page reads it)",
			h.details, h.lists)
	}
}

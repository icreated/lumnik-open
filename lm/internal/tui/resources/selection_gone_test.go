package resources

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"

	"github.com/gdamore/tcell/v2"
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/config"
	"github.com/rivo/tview"
)

// rowsHub lists the rows of one door and records every other call.
type rowsHub struct {
	path string
	row  string // one row's JSON, %[1]s its name
	rows []string
	sent []string
}

func (h *rowsHub) client(t *testing.T) *client.Client {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method != http.MethodGet:
			h.sent = append(h.sent, r.Method+" "+r.URL.Path)
			_, _ = w.Write([]byte(`{}`))
		case r.URL.Path == h.path:
			var rows []string
			for _, n := range h.rows {
				rows = append(rows, fmt.Sprintf(h.row, n))
			}
			_, _ = w.Write([]byte("[" + strings.Join(rows, ",") + "]"))
		default:
			_, _ = w.Write([]byte(`{}`))
		}
	}))
	t.Cleanup(srv.Close)
	return client.New(config.Context{Server: srv.URL})
}

// #2886: the row under the cursor left the list — paused, closed or deleted elsewhere, or pushed off the page — and
// the cursor slid onto the next one, which the key then hit. Every page whose key acts without naming the object first.
func TestEveryPage_aKeyNeverHitsTheRowThatTookTheGoneOnesPlace(t *testing.T) {
	type page struct {
		refresh func()
		table   *tview.Table
		key     func(*tcell.EventKey) *tcell.EventKey
	}
	for name, tc := range map[string]struct {
		path, row string
		open      func(c *client.Client) page
		key       tcell.Key
		r         rune
		want      string // the call the key sends for B
	}{
		"sources R": {"/api/platform/connectors", `{"id":"%[1]s","name":"%[1]s","enabled":true}`,
			func(c *client.Client) page { p := NewSources(nil, c, nil, nil); return page{p.Refresh, p.table, p.handleKey} },
			tcell.KeyRune, 'R', "POST /api/platform/connectors/B/run"},
		"sources ^P": {"/api/platform/connectors", `{"id":"%[1]s","name":"%[1]s","enabled":true}`,
			func(c *client.Client) page { p := NewSources(nil, c, nil, nil); return page{p.Refresh, p.table, p.handleKey} },
			tcell.KeyCtrlP, 0, "POST /api/platform/connectors/B/pause"},
		"runs c": {"/api/platform/runs", `{"id":"%[1]s","status":"Running","connectorName":"%[1]s"}`,
			func(c *client.Client) page { p := NewRuns(nil, c, nil); return page{p.Refresh, p.table, p.handleKey} },
			tcell.KeyRune, 'c', "POST /api/platform/runs/B/cancel"},
		"dlq ^D": {"/api/platform/dlq", `{"id":"%[1]s"}`,
			func(c *client.Client) page { p := NewDLQ(nil, c, nil); return page{p.Refresh, p.table, p.handleKey} },
			tcell.KeyCtrlD, 0, "POST /api/platform/dlq/B/discard"},
		"endpoints ^P": {"/api/platform/connectors/c1/endpoints", `{"id":"%[1]s","name":"%[1]s","enabled":true}`,
			func(c *client.Client) page {
				p := NewEndpoints(nil, c, nil, nil)
				p.connectorID = "c1"
				return page{p.Refresh, p.table, p.handleKey}
			}, tcell.KeyCtrlP, 0, "PUT /api/platform/connectors/c1/endpoints/B"},
		"processes ^P": {"/api/processes", `{"name":"%[1]s","enabled":true}`,
			func(c *client.Client) page {
				p := NewManifests(nil, ProcessesSource(c), nil, nil)
				return page{p.Refresh, p.table, p.handleKey}
			}, tcell.KeyCtrlP, 0, "PUT /api/processes/B/enabled"},
		"exports R": {"/api/exports", `{"name":"%[1]s"}`,
			func(c *client.Client) page { p := NewExports(nil, c, nil, nil); return page{p.Refresh, p.table, p.handleKey} },
			tcell.KeyRune, 'R', "POST /api/exports/B/runs"},
		"exports runs ^R": {"/api/exports/monthly/runs", `{"id":"%[1]s","status":"Failed"}`,
			func(c *client.Client) page {
				p := NewExports(nil, c, nil, nil)
				p.export = "monthly"
				return page{p.Refresh, p.table, p.handleKey}
			}, tcell.KeyCtrlR, 0, "POST /api/exports/monthly/runs/B/retry"},
		"search R": {"/api/platform/search/index", `{"name":"%[1]s"}`,
			func(c *client.Client) page { p := NewSearch(nil, c, nil, nil, nil); return page{p.Refresh, p.table, p.handleKey} },
			tcell.KeyRune, 'R', "POST /api/platform/search/index/B/rebuild"},
	} {
		t.Run(name, func(t *testing.T) {
			h := &rowsHub{path: tc.path, row: tc.row, rows: []string{"A", "B", "C"}}
			p := tc.open(h.client(t))
			p.refresh()
			p.table.Select(2, 0)
			h.rows = []string{"A", "C"}
			p.refresh()
			screen := screenOf(p.table, 120, 10) // a draw moves a cursor left on an unselectable row
			if !strings.Contains(screen[3]+screen[2], "B") { // (border,) header, A, then B
				t.Errorf("B left the screen from under the cursor:\n%s", strings.Join(screen, "\n"))
			}
			if fg, _, _ := p.table.GetCell(2, 0).Style.Decompose(); fg != tcell.ColorGray {
				t.Errorf("the row that is gone is not grey: %v", fg)
			}

			p.key(tcell.NewEventKey(tc.key, tc.r, tcell.ModNone))

			if !slices.Equal(h.sent, []string{tc.want}) {
				t.Errorf("sent %v, want %s: the user was on B", h.sent, tc.want)
			}
		})
	}
}

// Deliveries are numbered, so :outputs has its own case.
func TestOutputs_aKeyNeverReplaysTheRowThatTookTheGoneOnesPlace(t *testing.T) {
	h := &rowsHub{path: "/api/platform/deliveries", row: `{"id":%[1]s,"succeeded":false}`, rows: []string{"3", "2", "1"}}
	o := NewOutputs(nil, h.client(t), nil, nil)
	o.Refresh()
	o.table.Select(2, 0)
	h.rows = []string{"3", "1"}
	o.Refresh()
	o.handleKey(tcell.NewEventKey(tcell.KeyCtrlR, 0, tcell.ModNone))
	if !slices.Equal(h.sent, []string{"POST /api/platform/deliveries/2/replay"}) {
		t.Errorf("sent %v, want delivery 2's replay", h.sent)
	}
}

// Under a / filter, a run that ends leaves a list filtered on Running: c must not cancel the next one.
func TestRuns_aRowThatLeavesTheFilterStaysUnderTheCursor(t *testing.T) {
	h := &rowsHub{path: "/api/platform/runs", row: `{"id":"%[1]s","status":"Running"}`, rows: []string{"A", "B", "C"}}
	r := NewRuns(nil, h.client(t), nil)
	r.Refresh()
	r.SetTextFilter("running")
	r.table.Select(2, 0)
	h.row, h.rows = `%s`, []string{`{"id":"A","status":"Running"}`, `{"id":"B","status":"Completed"}`, `{"id":"C","status":"Running"}`}
	r.Refresh()
	if run, ok := r.selected(); !ok || run.ID != "B" {
		t.Fatalf("the cursor slid to %q, want B", run.ID)
	}
}

// What the user changes himself — a filter, a drill-down, the acked decisions — brings the rows he asked for, no other.
func TestGoneRow_notKeptAcrossTheUsersOwnChange(t *testing.T) {
	h := &rowsHub{path: "/api/platform/runs", row: `{"id":"%[1]s","status":"Running","connectorName":"%[1]s"}`, rows: []string{"A", "B", "C"}}
	r := NewRuns(nil, h.client(t), nil)
	r.Refresh()
	r.table.Select(2, 0)
	r.SetTextFilter("C")
	if len(r.items) != 1 || r.items[0].ID != "C" {
		t.Errorf("the filter C shows %v", r.items)
	}
	r.SetTextFilter("")
	r.table.Select(2, 0)
	h.rows = []string{"D"}
	r.SetFilter("other", "")
	if len(r.items) != 1 || r.items[0].ID != "D" {
		t.Errorf("another connector's runs show %v", r.items)
	}

	in := &rowsHub{path: "/api/inbox", row: `{"id":%[1]s,"acked":true}`, rows: []string{"2", "1"}}
	i := NewInbox(nil, in.client(t), nil, nil)
	i.handleKey(tcell.NewEventKey(tcell.KeyRune, 'A', tcell.ModNone))
	i.table.Select(1, 0)
	in.rows = []string{"1"}
	i.handleKey(tcell.NewEventKey(tcell.KeyRune, 'A', tcell.ModNone))
	if len(i.items) != 1 {
		t.Errorf("A hides the acked decisions, the page shows %v", i.items)
	}
}

// A list the hub failed to answer once does not lose the user's row: the next one lands on it, not on its row number.
func TestInbox_theCursorComesBackToItsDecisionAfterAnError(t *testing.T) {
	i := NewInbox(nil, client.New(config.Context{Server: "http://127.0.0.1:0"}), nil, nil)
	i.renderList([]client.InboxEntry{{ID: 2}, {ID: 1}}, nil)
	i.table.Select(2, 0)
	i.renderList(nil, fmt.Errorf("down"))
	if _, ok := i.selected(); ok {
		t.Fatal("a decision no longer on the screen is still selected")
	}
	i.renderList([]client.InboxEntry{{ID: 3}, {ID: 2}, {ID: 1}}, nil)
	if e, _ := i.selected(); e.ID != 1 {
		t.Errorf("the cursor came back on %d, want 1", e.ID)
	}
}

// #2886 review: the list failed, then the user drilled into another source: the run held through the error is not that
// source's, and c would have cancelled it.
func TestRuns_aRunHeldThroughAnErrorDoesNotFollowToAnotherSource(t *testing.T) {
	h := &rowsHub{path: "/api/platform/runs", row: `{"id":"%[1]s","status":"Running","connectorName":"%[1]s"}`, rows: []string{"A1", "A2"}}
	p := NewRuns(nil, h.client(t), nil)
	p.SetFilter("a", "a")
	p.table.Select(2, 0)
	p.renderList(nil, fmt.Errorf("hub down"))

	h.rows = []string{"B1"}
	p.SetFilter("b", "b")
	if len(p.items) != 1 || p.items[0].ID != "B1" {
		t.Fatalf("listed %d runs under source b, the first %q", len(p.items), p.items[0].ID)
	}
}

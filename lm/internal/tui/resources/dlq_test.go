package resources

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/gdamore/tcell/v2"
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/config"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/icreated/lumnik-open/lm/internal/tui/style"
	"github.com/icreated/lumnik-open/lm/internal/types"
	"github.com/rivo/tview"
)

// The describe panel's "captured:" line renders local, second precision — not the raw
// RFC3339 the hub sends. Expected value computed, not hardcoded, so this does not depend on
// the machine running it being on any particular timezone.
func TestDLQDescribe_capturedIsLocal(t *testing.T) {
	captured, err := time.Parse(time.RFC3339, "2026-08-15T09:12:04Z")
	if err != nil {
		t.Fatalf("the sample timestamp must parse: %v", err)
	}
	d := &DLQ{table: tview.NewTable(), sortCol: style.NewColumnSort([]string{"CONNECTOR", "CAPTURED", "REASON"}),
		items: []types.DeadLetter{
			{ID: "dl1", ConnectorID: "c1", RunID: "r1", SkipReason: "row_error", CapturedAt: captured},
		}}
	d.render()
	d.table.Select(1, 0)
	_, body, ok := d.SelectedDescribe()
	if !ok {
		t.Fatal("describe !ok")
	}
	want := "captured:    " + captured.In(time.Local).Format("2006-01-02 15:04:05")
	if !strings.Contains(body, want) {
		t.Errorf("describe body missing %q:\n%s", want, body)
	}
	if strings.Contains(body, "2026-08-15T09:12:04Z") {
		t.Errorf("describe body should render local-formatted, not the raw ISO string:\n%s", body)
	}
}

// The TUI's CONNECTOR cell reads like the runs panel (the name), and describe carries name + id.
func TestDLQ_connectorNameInCellAndDescribe(t *testing.T) {
	d := &DLQ{table: tview.NewTable(), sortCol: style.NewColumnSort([]string{"CONNECTOR", "CAPTURED", "REASON"}),
		items: []types.DeadLetter{
			{ID: "dl1", ConnectorID: "11111111-2222-3333-4444-555555555555", ConnectorName: "orders-csv", RunID: "r1", SkipReason: "row_error"},
		}}
	d.render()
	if got := d.table.GetCell(1, 1).Text; got != "orders-csv" {
		t.Errorf("named connector cell = %q, want the name", got)
	}
	d.table.Select(1, 0)
	_, body, ok := d.SelectedDescribe()
	if !ok {
		t.Fatal("describe !ok")
	}
	for _, want := range []string{"orders-csv", "11111111-2222-3333-4444-555555555555"} {
		if !strings.Contains(body, want) {
			t.Errorf("describe must carry %q (name for the reader, id for the script):\n%s", want, body)
		}
	}
}

// #2570: describe says how, when and by whom an entry was closed, as `lm dlq get` does — Lux's drill-down lands here.
func TestDLQDescribe_saysWhoClosedIt(t *testing.T) {
	at := time.Date(2026, 12, 19, 1, 6, 0, 0, time.UTC)
	by := int64(7)
	d := &DLQ{table: tview.NewTable(), sortCol: style.NewColumnSort([]string{"CONNECTOR", "CAPTURED", "REASON"}),
		items: []types.DeadLetter{
			{ID: "dl1", RunID: "r1", Resolution: "DISCARDED", ResolvedAt: &at, ResolvedBy: &by},
			{ID: "dl2", RunID: "r1"},
		}}
	d.render()
	for row, want := range map[int]string{
		1: "resolution:  DISCARDED, " + output.HumanTime(&at) + " by user 7\n",
		2: "resolution:  open\n",
	} {
		d.table.Select(row, 0)
		if _, body, _ := d.SelectedDescribe(); !strings.Contains(body, want) {
			t.Errorf("describe missing %q:\n%s", want, body)
		}
	}
}

// #1252: a replayed or discarded entry stays in :dlq; its RESOLUTION cell says so, empty while open.
func TestDLQ_resolutionCell(t *testing.T) {
	d := &DLQ{table: tview.NewTable(), sortCol: style.NewColumnSort([]string{"CONNECTOR", "CAPTURED", "REASON"}),
		items: []types.DeadLetter{
			{ID: "dl1", RunID: "r1", Resolution: "DISCARDED"},
			{ID: "dl2", RunID: "r1"},
		}}
	d.render()
	if got := d.table.GetCell(0, 6).Text; got != "RESOLUTION" {
		t.Errorf("header = %q, want RESOLUTION", got)
	}
	if got := d.table.GetCell(1, 6).Text; got != "DISCARDED" {
		t.Errorf("handled entry's cell = %q, want DISCARDED", got)
	}
	if got := d.table.GetCell(2, 6).Text; got != "" {
		t.Errorf("open entry's cell = %q, want empty", got)
	}
}

// #2446: Lux names the stream a debt is owed to by its endpoint; :dlq shows it, and describe names it with its id.
func TestDLQ_endpointCellAndDescribe(t *testing.T) {
	d := &DLQ{table: tview.NewTable(), sortCol: style.NewColumnSort([]string{"CONNECTOR", "CAPTURED", "REASON"}),
		items: []types.DeadLetter{
			{ID: "dl1", RunID: "r1", EndpointID: "e1", EndpointName: "invoices"},
			{ID: "dl2", RunID: "r1"},
		}}
	d.render()
	if got := d.table.GetCell(0, 2).Text; got != "ENDPOINT" {
		t.Errorf("header = %q, want ENDPOINT beside CONNECTOR", got)
	}
	if got := d.table.GetCell(1, 2).Text; got != "invoices" {
		t.Errorf("endpoint cell = %q, want its name", got)
	}
	if got := d.table.GetCell(2, 2).Text; got != "" {
		t.Errorf("an entry of no endpoint = %q, want empty", got)
	}
	d.table.Select(1, 0)
	if _, body, _ := d.SelectedDescribe(); !strings.Contains(body, "endpoint:    invoices (e1)") {
		t.Errorf("describe does not name the endpoint:\n%s", body)
	}
}

// #2446: :endpoints leads here by endpoint, the stream Lux names; its name, the integrator's, is never markup.
func TestDLQ_filtersByEndpoint(t *testing.T) {
	var query string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		query = r.URL.RawQuery
		_, _ = w.Write([]byte(`[]`))
	}))
	defer srv.Close()
	d := NewDLQ(nil, client.New(config.Context{Server: srv.URL}), nil)

	d.SetEndpointFilter("c1", "e1", "[red]invoices")

	if !strings.Contains(query, "connector=c1") || !strings.Contains(query, "endpoint=e1") || strings.Contains(query, "run=") {
		t.Errorf("endpoint filter asks %q", query)
	}
	if !strings.Contains(d.table.GetTitle(), "endpoint=[red[]invoices") || !d.FilterActive() {
		t.Errorf("title %q, active %v", d.table.GetTitle(), d.FilterActive())
	}
}

// bulkHub lists list for every GET of the queue and answers a bulk close with closed; each POST it got is in posts.
// The connector's runs, newest first: another endpoint's, a failed one of e1, then e1's latest Completed one.
func bulkHub(t *testing.T, list string, closed int) (*client.Client, *[]string) {
	t.Helper()
	var posts []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodPost:
			posts = append(posts, r.URL.Path+"?"+r.URL.RawQuery)
			_, _ = fmt.Fprintf(w, `{"discarded":%d,"replayed":%d}`, closed, closed)
		case strings.Contains(r.URL.Path, "/runs"):
			_, _ = w.Write([]byte(`[` +
				`{"id":"run-other","endpointId":"e2","status":"Completed","startedAt":"2026-10-18T10:00:00Z"},` +
				`{"id":"run-failed","endpointId":"e1","status":"Failed","startedAt":"2026-10-17T10:00:00Z"},` +
				`{"id":"run-latest","endpointId":"e1","status":"Completed","startedAt":"2026-10-16T10:00:00Z"}]`))
		case list == "error":
			w.WriteHeader(http.StatusInternalServerError)
		default:
			_, _ = w.Write([]byte(list))
		}
	}))
	t.Cleanup(srv.Close)
	return client.New(config.Context{Server: srv.URL}), &posts
}

const twoOfThreePending = `[{"id":"dl1","connectorId":"c1","endpointId":"e1"},` +
	`{"id":"dl2","connectorId":"c1","endpointId":"e1"},` +
	`{"id":"dl3","connectorId":"c1","endpointId":"e1","resolution":"DISCARDED"}]`

func press(d *DLQ, k tcell.Key, r rune) { d.handleKey(tcell.NewEventKey(k, r, tcell.ModNone)) }

// #2446: Del discards every pending letter of the drill-down at once, after asking with how many, and says how many
// it closed. Not D: D is what opened the drill-down.
func TestDLQ_discardAllClosesTheDrillDownAfterAsking(t *testing.T) {
	c, posts := bulkHub(t, twoOfThreePending, 2)
	var asked, toasted string
	d := NewDLQ(nil, c, nil)
	d.SetConfirm(func(q, _ string, yes func()) { asked = q; yes() })
	d.SetToast(func(m string) { toasted = m })
	d.SetRunFilter("run-1234567890")

	press(d, tcell.KeyRune, 'D')
	if len(*posts) != 0 {
		t.Fatalf("D closed %v", *posts)
	}
	press(d, tcell.KeyDelete, 0)

	if !strings.Contains(asked, "2 pending") || !strings.Contains(asked, "run run-1234") {
		t.Errorf("asked %q, want the count and the run", asked)
	}
	if len(*posts) != 1 || !strings.HasPrefix((*posts)[0], "/api/platform/dlq/discard?") ||
		!strings.Contains((*posts)[0], "run=run-1234567890") {
		t.Fatalf("posts %v", *posts)
	}
	if toasted != "discarded: 2 dead letter(s)" {
		t.Errorf("toast %q", toasted)
	}
}

// #2446: R names the run that carried them again — Enter takes the stream's latest Completed run, never another
// endpoint's nor a failed one, which the hub would refuse — then asks, then closes.
func TestDLQ_replayAllNamesTheRunThenAsks(t *testing.T) {
	c, posts := bulkHub(t, twoOfThreePending, 2)
	var label, asked, toasted string
	d := NewDLQ(nil, c, nil)
	d.SetAsk(func(l string, _ bool, done func(string)) { label = l; done("") })
	d.SetConfirm(func(q, _ string, yes func()) { asked = q; yes() })
	d.SetToast(func(m string) { toasted = m })
	d.SetEndpointFilter("c1", "e1", "invoices")

	press(d, tcell.KeyRune, 'R')

	if !strings.Contains(label, "run-late") {
		t.Errorf("the prompt %q does not offer e1's latest Completed run", label)
	}
	if !strings.Contains(asked, "2 pending") || !strings.Contains(asked, "endpoint invoices") {
		t.Errorf("asked %q, want the count and the endpoint", asked)
	}
	if len(*posts) != 1 {
		t.Fatalf("posts %v", *posts)
	}
	for _, w := range []string{"/api/platform/dlq/replayed?", "connector=c1", "endpoint=e1", "newRunId=run-latest"} {
		if !strings.Contains((*posts)[0], w) {
			t.Errorf("post %s, want %q", (*posts)[0], w)
		}
	}
	if toasted != "marked replayed: 2 dead letter(s)" {
		t.Errorf("toast %q", toasted)
	}
}

// #2446: a bulk close never closes the whole queue, nor what a / filter hides, nor what the person did not confirm.
func TestDLQ_aBulkCloseClosesNothingUnlessNamedFilteredAndConfirmed(t *testing.T) {
	for _, c := range []struct {
		name, want string
		setup      func(d *DLQ)
	}{
		{"no drill-down", "drill-down", func(d *DLQ) {}},
		{"a / filter", "/ filter", func(d *DLQ) { d.SetRunFilter("run-1"); d.SetTextFilter("dl1") }},
		{"refused", "", func(d *DLQ) {
			d.SetRunFilter("run-1")
			d.SetConfirm(func(_, _ string, _ func()) {})
		}},
	} {
		t.Run(c.name, func(t *testing.T) {
			hub, posts := bulkHub(t, twoOfThreePending, 2)
			var said string
			d := NewDLQ(nil, hub, func(m string) { said = m })
			d.SetConfirm(func(_, _ string, yes func()) { yes() })
			c.setup(d)

			press(d, tcell.KeyDelete, 0)

			if len(*posts) != 0 {
				t.Errorf("closed %v", *posts)
			}
			if c.want == "" && said != "" || !strings.Contains(said, c.want) {
				t.Errorf("said %q, want %q", said, c.want)
			}
		})
	}
}

// #2446: a full page is only the newest of the drill-down: the question says the hub closes beyond it.
func TestDLQ_aBulkCloseOfAFullPageSaysTheresMore(t *testing.T) {
	c, _ := bulkHub(t, `[]`, 0)
	var asked string
	d := NewDLQ(nil, c, nil)
	d.SetConfirm(func(q, _ string, _ func()) { asked = q })
	d.SetConnectorFilter("c1")
	d.renderList(make([]types.DeadLetter, dlqPageCap), nil)

	press(d, tcell.KeyDelete, 0)

	if !strings.Contains(asked, "every pending dead letter of connector c1") || !strings.Contains(asked, "more beyond") {
		t.Errorf("asked %q", asked)
	}
}

// #2446 review: a new drill-down forgets the page of the one before, so a close never counts another one's letters.
func TestDLQ_aNewDrillDownForgetsThePreviousPage(t *testing.T) {
	c, posts := bulkHub(t, "error", 0) // the new page never lands
	var toasted string
	d := NewDLQ(nil, c, nil)
	d.SetConfirm(func(_, _ string, yes func()) { yes() })
	d.SetToast(func(m string) { toasted = m })
	d.renderList([]types.DeadLetter{{ID: "dl1", ConnectorID: "c1"}}, nil) // run A's page

	d.SetRunFilter("run-B")
	press(d, tcell.KeyDelete, 0)

	if len(*posts) != 0 || toasted != "no pending dead letter to close" {
		t.Errorf("posts %v, toast %q", *posts, toasted)
	}
}

// Errors are fixed from the run that produced them: :dlq can be narrowed to one run or one
// connector, says so in its title, and clears back to everything (#1111).
func TestDLQ_filtersByRunOrConnector(t *testing.T) {
	var queries []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		queries = append(queries, r.URL.RawQuery)
		_, _ = w.Write([]byte(`[]`))
	}))
	defer srv.Close()
	d := NewDLQ(nil, client.New(config.Context{Server: srv.URL}), nil)

	d.SetRunFilter("run-1234567890")
	if !strings.Contains(queries[len(queries)-1], "run=run-1234567890") || !strings.Contains(d.table.GetTitle(), "run=run-1234") {
		t.Errorf("run filter: query %q, title %q", queries[len(queries)-1], d.table.GetTitle())
	}
	d.SetConnectorFilter("c1")
	if q := queries[len(queries)-1]; !strings.Contains(q, "connector=c1") || strings.Contains(q, "run=") {
		t.Errorf("connector filter: query %q", q)
	}
	if !d.FilterActive() {
		t.Error("FilterActive() = false with a filter set")
	}
	d.ClearFilter()
	if q := queries[len(queries)-1]; strings.Contains(q, "connector=") || strings.Contains(q, "run=") || d.FilterActive() {
		t.Errorf("cleared filter still asks %q", q)
	}
}

// A full page says it is capped instead of passing for the whole queue (#1111).
func TestDLQ_aFullPageSaysItIsCapped(t *testing.T) {
	d := NewDLQ(nil, client.New(config.Context{Server: "http://127.0.0.1:0"}), nil)
	d.renderList(make([]types.DeadLetter, dlqPageCap), nil)
	if !strings.Contains(d.table.GetTitle(), "200+") {
		t.Errorf("title %q does not say the list is capped", d.table.GetTitle())
	}
}

// ^R names the run that carried the replay (#1127): it offers the letter's connector's latest run,
// Enter takes it, anything else is the run typed; "-" is no longer "none" (#1377), just a run id the
// hub will not find.
func TestDLQ_replayNamesTheRun(t *testing.T) {
	for _, c := range []struct{ answer, want string }{
		{"", "newRunId=run-latest"},
		{"-", "newRunId=-"},
		{"run-typed", "newRunId=run-typed"},
	} {
		var replayed string
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			switch {
			case strings.HasSuffix(r.URL.Path, "/replayed"):
				replayed = r.URL.RawQuery
			case strings.Contains(r.URL.Path, "/runs"):
				_, _ = w.Write([]byte(`[{"id":"run-old","status":"Completed","startedAt":"2026-10-15T10:00:00Z"},{"id":"run-latest","status":"Completed","startedAt":"2026-10-16T10:00:00Z"},{"id":"run-failed","status":"Failed","startedAt":"2026-10-17T10:00:00Z"}]`))
				return
			}
			_, _ = w.Write([]byte(`[]`))
		}))
		var label string
		d := NewDLQ(nil, client.New(config.Context{Server: srv.URL}), nil)
		d.SetAsk(func(l string, _ bool, done func(string)) { label = l; done(c.answer) })
		d.renderList([]types.DeadLetter{{ID: "dl1", ConnectorID: "c1"}}, nil)
		d.table.Select(1, 0)
		d.handleKey(tcell.NewEventKey(tcell.KeyCtrlR, 0, tcell.ModNone))
		srv.Close()
		if !strings.Contains(label, "run-late") {
			t.Errorf("the prompt %q does not offer the latest run", label)
		}
		if replayed != c.want {
			t.Errorf("answer %q: replayed with %q, want %q", c.answer, replayed, c.want)
		}
	}
}

// #1377: no run offered and none typed — ^R marks nothing and says to discard instead.
func TestDLQ_replayWithoutARunIsNotSent(t *testing.T) {
	var replayed bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		replayed = replayed || strings.HasSuffix(r.URL.Path, "/replayed")
		_, _ = w.Write([]byte(`[]`))
	}))
	defer srv.Close()
	var said string
	d := NewDLQ(nil, client.New(config.Context{Server: srv.URL}), func(msg string) { said = msg })
	d.SetAsk(func(_ string, _ bool, done func(string)) { done("") })
	d.renderList([]types.DeadLetter{{ID: "dl1", ConnectorID: "c1"}}, nil)
	d.table.Select(1, 0)
	d.handleKey(tcell.NewEventKey(tcell.KeyCtrlR, 0, tcell.ModNone))
	if replayed {
		t.Error("a replay with no run reached the hub")
	}
	if !strings.Contains(said, "^D discards it") {
		t.Errorf("said %q, want the pointer to ^D", said)
	}
}

// #2886 review: source A answers after the user opened source B's page: A's letters are not listed there, where ^D would
// have discarded one, and an error of A's is not said either.
func TestDLQ_aLateAnswerOfAnotherDrillDownIsNotListed(t *testing.T) {
	for _, tc := range []struct{ name, late string }{{"a page of letters", `[{"id":"A1","connectorId":"a"}]`}, {"an error", ""}} {
		t.Run(tc.name, func(t *testing.T) {
			asked, release := make(chan string, 4), map[string]chan struct{}{"a": make(chan struct{}), "b": make(chan struct{})}
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				source := r.URL.Query().Get("connector")
				asked <- source
				<-release[source]
				switch {
				case source == "b":
					_, _ = w.Write([]byte(`[{"id":"B1","connectorId":"b"}]`))
				case tc.late == "":
					w.WriteHeader(http.StatusInternalServerError)
				default:
					_, _ = w.Write([]byte(tc.late))
				}
			}))
			t.Cleanup(srv.Close)
			app := runningSimApp(t)
			var d *DLQ
			var said []string
			onLoopWithin(app, func() {
				d = NewDLQ(app, client.New(config.Context{Server: srv.URL}), func(m string) { said = append(said, m) })
				d.SetConnectorFilter("a")
			})
			<-asked
			onLoopWithin(app, func() { d.SetConnectorFilter("b") })
			close(release["a"])
			if source := <-asked; source != "b" { // A's answer has landed: its round is over
				t.Fatalf("asked %q, want b", source)
			}
			listed := func() (ids []string) {
				onLoopWithin(app, func() {
					for _, it := range d.items {
						ids = append(ids, it.ID)
					}
				})
				return ids
			}
			if ids := listed(); len(ids) != 0 {
				t.Errorf("under b's title, before b answered: %v", ids)
			}
			close(release["b"])
			deadline := time.Now().Add(5 * time.Second)
			for !slices.Contains(listed(), "B1") && time.Now().Before(deadline) {
				time.Sleep(5 * time.Millisecond)
			}
			if ids := listed(); !slices.Equal(ids, []string{"B1"}) {
				t.Errorf("listed %v, want B1 alone", ids)
			}
			onLoopWithin(app, func() {
				if len(said) != 0 {
					t.Errorf("said %v of a page no longer shown", said)
				}
			})
		})
	}
}

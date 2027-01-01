package resources

import (
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"sync"

	"github.com/gdamore/tcell/v2"
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/icreated/lumnik-open/lm/internal/tui/style"
	"github.com/icreated/lumnik-open/lm/internal/types"
	"github.com/rivo/tview"
)

type DLQ struct {
	table  *tview.Table
	client *client.Client
	items  []types.DeadLetter
	all    []types.DeadLetter // every letter the hub listed; items is what the / filter shows
	textFilter
	keeper[types.DeadLetter]
	mu       sync.Mutex
	app      *tview.Application
	offLoop  offLoop
	inFlight inFlight // the guard on ^R and ^D (#1147)
	onError  func(string)
	sortCol  *style.ColumnSort
	onSelect func()
	// The drill-down, at most one: :runs leads here by run, :sources by connector, :endpoints by endpoint (#2446).
	sel          client.DlqSelection
	endpointName string       // the drill-down's endpoint, for the title
	ask          Prompt       // wired by the App: ^R and R ask which run carried the replay
	confirm      ConfirmAs    // wired by the App: D and R ask before closing a drill-down
	toast        func(string) // wired by the App: how many D and R closed
}

// SetAsk is wired by the App; without it ^R and R mark nothing replayed: there is no replay without a run (#1377).
func (d *DLQ) SetAsk(fn Prompt) { d.ask = fn }

// SetConfirm and SetToast are wired by the App; without a confirm, D and R close nothing (#2446).
func (d *DLQ) SetConfirm(fn ConfirmAs)  { d.confirm = fn }
func (d *DLQ) SetToast(fn func(string)) { d.toast = fn }

// dlqPageCap is the page the hub serves (it clamps limit to 200).
const dlqPageCap = 200

func NewDLQ(app *tview.Application, c *client.Client, onError func(string)) *DLQ {
	t := newListTable()
	t.SetTitle(" :dlq ").SetBorder(true)
	style.ApplyChrome(t.Box)
	style.ApplyTableSelection(t)
	d := &DLQ{
		table:   t,
		client:  c,
		app:     app,
		onError: onError,
		sortCol: style.NewColumnSort([]string{"CONNECTOR", "CAPTURED", "REASON"}),
	}
	d.setHeader()
	t.SetInputCapture(d.handleKey)
	t.SetSelectionChangedFunc(func(row, col int) {
		if d.onSelect != nil {
			d.onSelect()
		}
	})
	return d
}

func (d *DLQ) View() tview.Primitive { return d.table }

func (d *DLQ) Hints() string {
	base := "^R: replay  ^D: discard  d: describe  y: yank  s: sort  r: refresh"
	if !d.FilterActive() {
		return base
	}
	return "Esc: clear filter  R: replay all  Del: discard all  " + base
}

func (d *DLQ) setHeader() {
	headers := []string{
		"ID",
		d.sortCol.HeaderLabel(0),
		"ENDPOINT",
		"RUN",
		d.sortCol.HeaderLabel(2),
		"ATTEMPTS",
		"RESOLUTION",
		"MESSAGE",
	}
	for i, h := range headers {
		d.table.SetCell(0, i, tview.NewTableCell(h).SetSelectable(false).SetExpansion(1))
	}
}

// Refresh lists off the event loop (offLoop): the live ticker and every run event call it while
// the page is in front (#1109).
func (d *DLQ) Refresh() {
	d.offLoop.run(d.app, func() func() {
		sel := d.selection()
		list, err := d.client.DlqList(sel, dlqPageCap)
		return func() {
			if d.selection() != sel {
				return // another drill-down landed meanwhile: its own round brings its letters
			}
			d.renderList(list, err)
		}
	})
}

func (d *DLQ) renderList(list []types.DeadLetter, err error) {
	if err != nil {
		if d.onError != nil {
			d.onError(fmt.Sprintf("dlq list: %v", err))
		}
		return
	}
	d.setTitle(len(list))
	d.mu.Lock()
	d.hold(d.table, d.items, dlqKey)
	d.all = list
	d.items = filterRows(list, d.q, func(it types.DeadLetter) []string {
		return []string{it.ID, it.ConnectorLabel(), it.RunID, it.SkipReason, it.ErrorMessage}
	})
	d.applySort()
	d.render()
	d.land(d.table, &d.items, dlqKey)
	d.mu.Unlock()
	if d.onSelect != nil { // an open describe panel follows the fresh row
		d.onSelect()
	}
}

// SetTextFilter narrows the table to the letters holding q (#1120); "" shows them all.
func (d *DLQ) SetTextFilter(q string) {
	d.drop(d.table, d.items, dlqKey)
	d.q = q
	d.renderList(d.all, nil)
}

func dlqKey(it types.DeadLetter) string { return it.ID }

// SetRunFilter narrows the queue to one run's dead letters (#1111). Empty = all.
func (d *DLQ) SetRunFilter(runID string) { d.setFilter(client.DlqSelection{Run: runID}, "") }

// SetConnectorFilter narrows the queue to one connector's dead letters. Empty = all.
func (d *DLQ) SetConnectorFilter(connectorID string) {
	d.setFilter(client.DlqSelection{Connector: connectorID}, "")
}

// SetEndpointFilter narrows the queue to one endpoint's pending dead letters: the stream Lux names (#2446).
func (d *DLQ) SetEndpointFilter(connectorID, endpointID, name string) {
	d.setFilter(client.DlqSelection{Connector: connectorID, Endpoint: endpointID}, name)
}

// ClearFilter shows the whole queue again.
func (d *DLQ) ClearFilter() { d.setFilter(client.DlqSelection{}, "") }

// FilterActive reports whether a drill-down is in force.
func (d *DLQ) FilterActive() bool { return d.selection().Named() }

// setFilter sets the drill-down and forgets the page of the one before: until the new page lands, R and Del count
// nothing of another drill-down's letters.
func (d *DLQ) setFilter(sel client.DlqSelection, endpointName string) {
	d.mu.Lock()
	d.sel, d.endpointName = sel, endpointName
	d.all, d.items = nil, nil
	d.render()
	d.mu.Unlock()
	d.setTitle(0)
	d.Refresh()
}

// selection reads the drill-down under the lock: Refresh carries it into the fetch goroutine.
func (d *DLQ) selection() client.DlqSelection {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.sel
}

// drillDown is the drill-down in force, its kind and a label for a person — a run's or a connector's short id, an
// endpoint's name (else its short id) — read once under the lock; "" when none.
func (d *DLQ) drillDown() (kind, label string) {
	d.mu.Lock()
	defer d.mu.Unlock()
	switch {
	case d.sel.Run != "":
		return "run", output.ShortID(d.sel.Run)
	case d.sel.Endpoint != "" && d.endpointName != "":
		return "endpoint", d.endpointName
	case d.sel.Endpoint != "":
		return "endpoint", output.ShortID(d.sel.Endpoint)
	case d.sel.Connector != "":
		return "connector", output.ShortID(d.sel.Connector)
	}
	return "", ""
}

// setTitle names the drill-down in force and, on a full page of the n letters listed, that the queue may go on beyond
// it: the hub serves at most dlqPageCap rows.
func (d *DLQ) setTitle(n int) {
	title := " :dlq "
	switch kind, label := d.drillDown(); kind {
	case "run":
		title = fmt.Sprintf(" :dlq [run=%s] ", label)
	case "endpoint": // a name the integrator chose: never read as a colour tag
		title = fmt.Sprintf(" :dlq [endpoint=%s] ", tview.Escape(label))
	case "connector":
		title = fmt.Sprintf(" :dlq [conn=%s] ", label)
	}
	d.table.SetTitle(title + cutNote(n, dlqPageCap, d.q))
}

func (d *DLQ) applySort() {
	idx, desc, sorted := d.sortCol.Active()
	if !sorted {
		return
	}
	sort.SliceStable(d.items, func(i, j int) bool {
		// Descending swaps the OPERANDS, never negates the result — see sources.go.
		a, b := d.items[i], d.items[j]
		if desc {
			a, b = b, a
		}
		switch idx {
		case 0:
			return a.ConnectorLabel() < b.ConnectorLabel()
		case 1:
			return a.CapturedAt.Before(b.CapturedAt)
		case 2:
			return a.SkipReason < b.SkipReason
		}
		return false
	})
}

func (d *DLQ) render() {
	d.table.Clear()
	d.setHeader()
	errorColor := tcell.NewRGBColor(0xEF, 0x44, 0x44)
	for i, it := range d.items {
		row := i + 1
		idCell := dataCell("● " + output.ShortID(it.ID)).SetExpansion(1)
		if style.ColorsEnabled() {
			idCell.SetTextColor(errorColor)
		}
		d.table.SetCell(row, 0, idCell)
		d.table.SetCell(row, 1, dataCell(it.ConnectorLabel()).SetExpansion(1))
		d.table.SetCell(row, 2, dataCell(it.EndpointLabel()).SetExpansion(1)) // the stream it is owed to (#2446)
		d.table.SetCell(row, 3, dataCell(output.ShortID(it.RunID)).SetExpansion(1))
		d.table.SetCell(row, 4, dataCell(it.SkipReason).SetExpansion(1))
		d.table.SetCell(row, 5, tview.NewTableCell(fmt.Sprintf("%d", it.Attempts)).SetExpansion(1))
		d.table.SetCell(row, 6, dataCell(it.Resolution).SetExpansion(1))
		// The same message, the same width, the same rule as `lm dlq list` — this used to slice
		// BYTES and could cut a rune in half (#498).
		d.table.SetCell(row, 7,
			dataCell(output.Truncate(it.ErrorMessage, output.DlqMessageWidth)).SetExpansion(2))
	}
}

func (d *DLQ) selected() (types.DeadLetter, bool) {
	row, _ := d.table.GetSelection()
	if row < 1 || row-1 >= len(d.items) {
		return types.DeadLetter{}, false
	}
	return d.items[row-1], true
}

func (d *DLQ) handleKey(ev *tcell.EventKey) *tcell.EventKey {
	switch ev.Key() {
	case tcell.KeyCtrlR:
		if it, ok := d.selected(); ok {
			d.replayed(it)
		}
		return nil
	case tcell.KeyCtrlD:
		if it, ok := d.selected(); ok {
			d.inFlight.background(d.app, "^D", d.onError, func() func() {
				err := d.client.DlqDiscard(it.ID)
				return func() {
					if err != nil {
						say(d.onError, fmt.Sprintf("discard: %v", err))
					}
					d.Refresh()
				}
			})
		}
		return nil
	case tcell.KeyDelete: // not D: D is what opened this drill-down from :runs, :sources and :endpoints
		d.discardAll()
		return nil
	}
	switch Typed(ev) {
	case 's':
		d.sortCol.Next()
		d.Refresh()
		return nil
	case 'r':
		d.Refresh()
		return nil
	case 'R':
		d.replayAll()
		return nil
	}
	return ev
}

// stream is the stream a replay must name a run of (the hub refuses any other, #2441): its connector, its endpoint
// ("" for a writer whose runs carry none), or any endpoint of the connector when anyEndpoint.
type stream struct {
	connectorID, endpointID string
	anyEndpoint             bool
}

// bulk is what R and Del would close: the drill-down, the words that name it in the question, and its stream.
type bulk struct {
	sel    client.DlqSelection
	what   string
	stream stream
}

// bulkTarget is what R and Del would close (#2446): every pending letter of the drill-down in force, named with how
// many the page shows — and that there may be more when it is full. Nothing without a drill-down (never the whole
// queue), under a / filter (the close is the drill-down's, not only the rows shown), while the same close is out,
// or without a question to ask first.
func (d *DLQ) bulkTarget(key string) (bulk, bool) {
	sel := d.selection()
	if !sel.Named() {
		say(d.onError, "R and Del close a drill-down's pending dead letters: open them with D from :runs, :sources or :endpoints")
		return bulk{}, false
	}
	if d.q != "" {
		say(d.onError, "clear the / filter first: R and Del close every pending dead letter of the drill-down, not only the rows shown")
		return bulk{}, false
	}
	if d.confirm == nil || d.inFlight.busy(key, d.onError) {
		return bulk{}, false
	}
	d.mu.Lock()
	all := d.all
	d.mu.Unlock()
	b := bulk{sel: sel, stream: stream{connectorID: sel.Connector, endpointID: sel.Endpoint,
		anyEndpoint: sel.Run == "" && sel.Endpoint == ""}}
	if sel.Run != "" && len(all) > 0 { // a run's letters are its own stream
		b.stream.connectorID, b.stream.endpointID = all[0].ConnectorID, all[0].EndpointID
	}
	pending := 0
	for _, it := range all {
		if it.Resolution == "" {
			pending++
		}
	}
	capped := len(all) >= dlqPageCap
	if pending == 0 && !capped {
		say(d.toast, "no pending dead letter to close")
		return bulk{}, false
	}
	kind, label := d.drillDown()
	b.what = fmt.Sprintf("the %d pending dead letter(s) of %s %s", pending, kind, label)
	if capped { // the page is the newest only: the hub closes every pending one, beyond it too
		b.what = fmt.Sprintf("every pending dead letter of %s %s (%d among the %d shown, more beyond them)",
			kind, label, pending, len(all))
	}
	return b, true
}

// discardAll discards every pending letter of the drill-down at once, after asking (#2446).
func (d *DLQ) discardAll() {
	b, ok := d.bulkTarget("Del")
	if !ok {
		return
	}
	d.confirm("Discard "+b.what+"?", "Discard", func() {
		d.closeAll("Del", "discard", "discarded: %d dead letter(s)", func() (int, error) {
			return d.client.DlqDiscardAll(b.sel)
		})
	})
}

// replayAll marks every pending letter of the drill-down replayed by the run that carried them again: it names the
// run as ^R does, then asks (#2446). The hub closes only those the run could have carried.
func (d *DLQ) replayAll() {
	b, ok := d.bulkTarget("R")
	if !ok {
		return
	}
	d.askRun("R", b.stream, func(runID string) {
		d.confirm(fmt.Sprintf("Mark %s replayed by run %s?", b.what, output.ShortID(runID)), "Mark replayed", func() {
			d.closeAll("R", "replayed", "marked replayed: %d dead letter(s)", func() (int, error) {
				return d.client.DlqReplayedAll(b.sel, runID)
			})
		})
	})
}

// closeAll runs one bulk close off the event loop, under key, and says how many it closed.
func (d *DLQ) closeAll(key, verb, done string, call func() (int, error)) {
	d.inFlight.background(d.app, key, d.onError, func() func() {
		n, err := call()
		return func() {
			if err != nil {
				say(d.onError, fmt.Sprintf("%s: %v", verb, err))
			} else {
				say(d.toast, fmt.Sprintf(done, n))
			}
			d.Refresh()
		}
	})
}

// Describable

func (d *DLQ) SelectedDescribe() (string, string, bool) {
	it, ok := d.selected()
	if !ok {
		return "", "", false
	}
	esc := tview.Escape
	var b strings.Builder
	fmt.Fprintf(&b, "id:          %s\n", esc(it.ID))
	fmt.Fprintf(&b, "connector:   %s\n", esc(it.ConnectorNameAndID()))
	if it.EndpointName != "" {
		fmt.Fprintf(&b, "endpoint:    %s (%s)\n", esc(it.EndpointName), esc(it.EndpointID))
	} else if it.EndpointID != "" {
		fmt.Fprintf(&b, "endpoint:    %s\n", esc(it.EndpointID))
	}
	fmt.Fprintf(&b, "run:         %s\n", esc(it.RunID))
	fmt.Fprintf(&b, "reason:      %s\n", esc(it.SkipReason))
	fmt.Fprintf(&b, "attempts:    %d\n", it.Attempts)
	fmt.Fprintf(&b, "captured:    %s\n", output.HumanTimeSeconds(&it.CapturedAt))
	fmt.Fprintf(&b, "resolution:  %s\n", esc(output.DlqResolution(it)))
	fmt.Fprintf(&b, "\n── error ──\n%s\n", esc(it.ErrorMessage))
	if it.Payload != "" {
		payload := it.Payload
		if lines := strings.Split(payload, "\n"); len(lines) > 50 {
			payload = strings.Join(lines[:50], "\n") + "\n… (truncated; yank for full payload)"
		}
		fmt.Fprintf(&b, "\n── payload ──\n%s\n", esc(payload))
	}
	return output.ShortID(it.ID), b.String(), true
}

func (d *DLQ) OnSelectionChange(cb func()) { d.onSelect = cb }

// Yankable

func (d *DLQ) SelectedYank() (string, bool) {
	it, ok := d.selected()
	if !ok {
		return "", false
	}
	type out struct {
		ID          string `json:"id"`
		ConnectorID string `json:"connectorId"`
		EndpointID  string `json:"endpointId,omitempty"`
		RunID       string `json:"runId"`
		Reason      string `json:"reason"`
		Error       string `json:"error"`
		Payload     string `json:"payload,omitempty"`
	}
	data, err := json.MarshalIndent(out{
		ID:          it.ID,
		ConnectorID: it.ConnectorID,
		EndpointID:  it.EndpointID,
		RunID:       it.RunID,
		Reason:      it.SkipReason,
		Error:       it.ErrorMessage,
		Payload:     it.Payload,
	}, "", "  ")
	if err != nil {
		return "", false
	}
	return string(data), true
}

const noRunToReplay = "replayed: name the run that carried the row — no run carried it? ^D discards it"

// replayed marks a letter replayed by the run that carried it (#1127, askRun). The lookup and the mark run off the
// event loop, each under ^R: a ^R pressed while either is out is dropped.
func (d *DLQ) replayed(it types.DeadLetter) {
	d.askRun("^R", stream{connectorID: it.ConnectorID, endpointID: it.EndpointID}, func(runID string) {
		d.inFlight.background(d.app, "^R", d.onError, func() func() {
			err := d.client.DlqReplayed(it.ID, runID)
			return func() {
				if err != nil {
					say(d.onError, fmt.Sprintf("replayed: %v", err))
				}
				d.Refresh()
			}
		})
	})
}

// askRun names the run that carried a replay: it offers the stream's latest Completed run — Enter takes it,
// anything else is the run typed — and hands it to then. There is no replay without a run (#1377): with none to
// offer and none typed, it says to discard instead. The lookup runs off the event loop, under key.
func (d *DLQ) askRun(key string, s stream, then func(runID string)) {
	if d.ask == nil { // no prompt to name the run with: there is no replay without one
		say(d.onError, noRunToReplay)
		return
	}
	d.inFlight.background(d.app, key, d.onError, func() func() {
		latest := latestRun(d.client, s)
		return func() {
			label := "Run that carried the replay: "
			if latest != "" {
				label = fmt.Sprintf("Run that carried the replay (Enter: %s, the latest Completed one): ", output.ShortID(latest))
			}
			d.ask(label, false, func(answer string) {
				if answer = strings.TrimSpace(answer); answer == "" {
					answer = latest
				}
				if answer == "" {
					say(d.onError, noRunToReplay)
					return
				}
				then(answer)
			})
		}
	})
}

// latestRun is the newest Completed run of stream s — the only runs the hub takes as a replay's carrier (#1375,
// #2441) — among its connector's newest; "" when it has none or the hub cannot say.
func latestRun(c *client.Client, s stream) string {
	runs, err := c.RunList(s.connectorID, s.endpointID, 20)
	if err != nil {
		return ""
	}
	var best types.Run
	for _, r := range runs {
		if r.Status != "Completed" || !s.anyEndpoint && r.EndpointID != s.endpointID {
			continue
		}
		if best.ID == "" || newestFirst(r, best) {
			best = r
		}
	}
	return best.ID
}

package resources

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/gdamore/tcell/v2"
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/icreated/lumnik-open/lm/internal/tui/style"
	"github.com/rivo/tview"
)

// exportsIntegratorOnly is what an lm_user is told: /api/exports/* answers 403 to anyone without
// lm_integrator, and an empty table would read as "no exports declared".
const exportsIntegratorOnly = "Exports are integrator-only: /api/exports/* needs the lm_integrator role, which this login does not hold."

// exportRow is one declared export and its newest run, nil when it never ran — or when the hub
// would not say (lastUnknown).
type exportRow struct {
	client.ExportSummary
	last        *client.ExportRun
	lastUnknown bool
}

// lastRunFanOut bounds the per-export last-run reads in flight at once.
const lastRunFanOut = 8

// exportRunsLimit is the runs of one export the page asks for, newest first.
const exportRunsLimit = 50

// Exports is :exports — the declared kind:Export manifests and their runs (#1131). Not built on
// the Manifests page: its gestures are a run ledger (Enter: the runs, R: run now, ^R: retry a
// failed run), not the stored-manifest doors Manifests offers, and the hub has no export delete
// or enable door for the doors Manifests does share.
type Exports struct {
	app    *tview.Application
	client *client.Client
	table  *tview.Table
	all    []exportRow
	items  []exportRow // what the / filter shows
	textFilter
	offLoop  offLoop
	inFlight inFlight // the guard on e, R and ^R (#1147)
	listErr  error
	export   string // "" lists the exports; a name shows its runs
	exportOn string // the Workflow entry the export shown delivers on (#2233); "" for any other (ExportSummary.EntryOn)
	// exportQueue is the export shown's held queue (#2234), reread from its newest run's detail at each refresh; nil
	// while it flows
	exportQueue *client.ExportQueue
	allRuns     []client.ExportRun
	runs        []client.ExportRun // what the / filter shows of allRuns
	rowKeeper   keeper[exportRow]
	runKeeper   keeper[client.ExportRun]
	toast       func(string)
	onError     func(string)
	onEdit      func(kind string, yaml []byte)
	onHints     func(string)
	onSelect    func()
}

func NewExports(app *tview.Application, c *client.Client, toast, onError func(string)) *Exports {
	t := newListTable()
	t.SetBorder(true)
	style.ApplyChrome(t.Box)
	style.ApplyTableSelection(t)
	p := &Exports{app: app, client: c, table: t, toast: toast, onError: onError}
	t.SetInputCapture(p.handleKey)
	t.SetSelectionChangedFunc(func(row, col int) {
		if p.onSelect != nil {
			p.onSelect()
		}
		say(p.onHints, p.Hints()) // R is off on an Export on a Workflow entry: the footer follows the cursor
	})
	return p
}

// SetOnEdit is wired by the App: e re-opens the stored manifest in :new.
func (p *Exports) SetOnEdit(fn func(kind string, yaml []byte)) { p.onEdit = fn }

// SetOnHints is wired by the App: Enter changes the gestures the footer must offer.
func (p *Exports) SetOnHints(fn func(string)) { p.onHints = fn }
func (p *Exports) View() tview.Primitive      { return p.table }

func (p *Exports) Hints() string {
	if p.export != "" {
		if p.exportOn != "" {
			return "^R: retry a failed delivery  " + runOff(p.exportOn) + "  d: describe  r: refresh  Esc: back to :exports"
		}
		return "^R: retry a failed run  R: run now  d: describe  r: refresh  Esc: back to :exports"
	}
	if it, ok := p.selectedExport(); ok && it.EntryOn() != "" {
		return "Enter: its runs  " + runOff(it.On) + "  e: edit the stored manifest  d: describe  r: refresh"
	}
	return "Enter: its runs  R: run now  e: edit the stored manifest  d: describe  r: refresh"
}

// runOff is R's hint on an Export on a Workflow entry (#2233): it runs per document, never by hand.
func runOff(on string) string {
	return "R: off — runs when a document enters " + on
}

// Drillable — Enter narrows the page to one export's runs; Esc comes back to the list it still
// holds, at once, and refreshes it behind.
func (p *Exports) FilterActive() bool { return p.export != "" }
func (p *Exports) ClearFilter() {
	p.export, p.exportOn, p.exportQueue, p.allRuns = "", "", nil, nil
	p.render()
	p.Refresh()
}

func (p *Exports) Refresh() {
	p.offLoop.run(p.app, func() func() {
		if name := p.export; name != "" {
			runs, err := p.client.ExportRuns(context.Background(), name, exportRunsLimit)
			// The export's queue may have been paused, suspended or resumed since (#2234): a run's detail carries it,
			// so the newest run's is read. With no run, no queue is held.
			var queue *client.ExportQueue
			var queueErr error
			if err == nil && len(runs) > 0 {
				var detail *client.ExportRun
				if detail, queueErr = p.client.ExportRunGet(context.Background(), name, runs[0].ID); queueErr == nil {
					queue = detail.Queue
				}
			}
			return func() {
				if name != p.export {
					return // Esc landed meanwhile: these runs belong to a page no longer shown
				}
				if queueErr == nil {
					p.exportQueue = queue
				} else {
					say(p.onError, fmt.Sprintf("export %s: %v", name, exportErr(queueErr)))
				}
				if err != nil {
					say(p.onError, fmt.Sprintf("runs of %s: %v", name, exportErr(err)))
					return
				}
				p.runKeeper.hold(p.table, p.runs, exportRunKey)
				p.allRuns = runs
				p.render()
				p.runKeeper.land(p.table, &p.runs, exportRunKey)
			}
		}
		rows, err := p.listWithLastRun()
		return func() {
			if p.export != "" {
				return
			}
			p.rowKeeper.hold(p.table, p.items, exportRowKey)
			p.all, p.listErr = rows, err
			p.render()
			if err == nil {
				p.rowKeeper.land(p.table, &p.items, exportRowKey)
			}
		}
	})
}

// listWithLastRun reads the exports, then each one's newest run: the hub's list says how
// the last ended run ended, never that one is running, so the LAST RUN column costs one runs?limit=1 per export (off the loop), lastRunFanOut
// at a time.
func (p *Exports) listWithLastRun() ([]exportRow, error) {
	list, err := p.client.ExportList()
	if err != nil {
		return nil, err
	}
	rows := make([]exportRow, len(list))
	var wg sync.WaitGroup
	slots := make(chan struct{}, lastRunFanOut)
	for i, s := range list {
		rows[i].ExportSummary = s
		slots <- struct{}{} // taken before go: at most lastRunFanOut goroutines exist, not one per export
		wg.Add(1)
		go func(r *exportRow) {
			defer wg.Done()
			defer func() { <-slots }()
			runs, err := p.client.ExportRuns(context.Background(), r.Name, 1)
			if err != nil {
				r.lastUnknown = true
			} else if len(runs) > 0 {
				r.last = &runs[0]
			}
		}(&rows[i])
	}
	wg.Wait()
	return rows, nil
}

// LetGo lets the next list drop a row that is gone (keeper): the user asked for a fresh page.
func (p *Exports) LetGo() { p.rowKeeper.LetGo(); p.runKeeper.LetGo() }

func exportRowKey(r exportRow) string        { return r.Name }
func exportRunKey(r client.ExportRun) string { return r.ID }

func exportCells(r exportRow) []string {
	return []string{r.Name, r.Source(), exportSchedule(r), r.DestinationKind, exportLastRun(r),
		exportState(r)}
}

// exportState is why an export is not delivering: a unit moved under it (#2485), its queue held (#2234), or its
// subscription unable to fire (#2233); then the documents that failed and never left (#2843), whatever holds it. Empty
// while it delivers: a failed run is LAST RUN's to say.
func exportState(r exportRow) string {
	var why []string
	switch {
	case r.UnitSuspended != "":
		why = append(why, "suspended: "+r.UnitSuspended+" — apply it again")
	case r.Queue != nil:
		why = append(why, r.Queue.State)
	case r.Waiting != "":
		why = append(why, "waiting: "+r.Waiting)
	}
	if r.Undelivered > 0 {
		why = append(why, r.UndeliveredWords())
	}
	return strings.Join(why, "; ")
}

// queueLines is a held queue in a describe (#2234): its state, cause, next attempt and the deliveries waiting.
func queueLines(b *strings.Builder, q *client.ExportQueue) {
	if q == nil {
		return
	}
	esc := tview.Escape
	fmt.Fprintf(b, "\n── queue ──\nqueue:    %s since %s\ncause:    %s\nwaiting:  %d\n",
		esc(q.State), esc(output.HumanTime(&q.Since)), esc(q.Cause), q.Waiting)
	if q.NextAttemptAt != nil {
		fmt.Fprintf(b, "next:     %s\n", esc(output.HumanTime(q.NextAttemptAt)))
	} else {
		fmt.Fprintf(b, "resume:   fix its destination, then lm export resume (or apply it again)\n")
	}
}

func exportSchedule(r exportRow) string {
	switch {
	case r.On != "":
		return r.On
	case r.Schedule == "":
		return "manual"
	}
	return r.Schedule
}

func exportLastRun(r exportRow) string {
	switch {
	case r.lastUnknown:
		return "unknown"
	case r.last != nil:
		return strings.TrimSpace(r.last.Status + " " + runAge(r.last))
	}
	return "never ran"
}

func exportRunCells(r client.ExportRun) []string {
	rows, failure := "", ""
	if r.RowCount != nil {
		rows = fmt.Sprint(*r.RowCount)
	}
	if r.FailureCode != "" {
		failure = r.FailureCode + ": " + r.FailureReason
	}
	return []string{output.ShortID(r.ID), r.Status, r.Trigger, fmt.Sprint(r.Attempt), runAge(&r), rows, failure}
}

// runAge is how long ago the run ended, or started while it has not.
func runAge(r *client.ExportRun) string {
	at := r.EndedAt
	if at == nil {
		at = r.StartedAt
	}
	if at == nil {
		return ""
	}
	return humanizeSince(time.Since(*at))
}

func (p *Exports) render() {
	if p.export != "" {
		p.table.SetTitle(" :exports › " + tview.Escape(p.export) + " runs " + cutNote(len(p.allRuns), exportRunsLimit, p.q))
		headerRow(p.table, []string{"run", "status", "trigger", "attempt", "when", "rows", "failure"})
		p.runs = filterRows(p.allRuns, p.q, exportRunCells)
		switch {
		case p.allRuns == nil: // Enter just landed: the runs are on their way
			p.table.SetCell(1, 0, tview.NewTableCell("Loading the runs…").SetSelectable(false))
		case len(p.allRuns) == 0:
			p.table.SetCell(1, 0, tview.NewTableCell("No run yet — R runs it now.").SetSelectable(false))
		}
		for r, run := range p.runs {
			for c, v := range exportRunCells(run) {
				p.table.SetCell(r+1, c, dataCell(v))
			}
		}
		return
	}
	p.table.SetTitle(" :exports ")
	p.items = filterRows(p.all, p.q, exportCells)
	headerRow(p.table, []string{"name", "source", "on", "destination", "last run", "state"})
	switch {
	case p.listErr != nil:
		p.table.SetCell(1, 0, dataCell(exportErr(p.listErr).Error()).SetSelectable(false))
	case len(p.all) == 0:
		p.table.SetCell(1, 0, tview.NewTableCell("None declared — create one from :new.").SetSelectable(false))
	}
	for r, it := range p.items {
		for c, v := range exportCells(it) {
			p.table.SetCell(r+1, c, dataCell(v))
		}
	}
}

// exportErr says integrator-only for a 403 — the hub's refusal for an lm_user — and passes every
// other answer through.
func exportErr(err error) error {
	var api *client.APIError
	if errors.As(err, &api) && api.Status == 403 {
		return errors.New(exportsIntegratorOnly)
	}
	return err
}

// SetTextFilter narrows the list (or the runs shown) to the rows holding q (#1120).
func (p *Exports) SetTextFilter(q string) { p.q = q; p.render() }

func (p *Exports) selectedExport() (exportRow, bool) {
	row, _ := p.table.GetSelection()
	if p.export != "" || row < 1 || row-1 >= len(p.items) {
		return exportRow{}, false
	}
	return p.items[row-1], true
}

func (p *Exports) selectedRun() (client.ExportRun, bool) {
	row, _ := p.table.GetSelection()
	if p.export == "" || row < 1 || row-1 >= len(p.runs) {
		return client.ExportRun{}, false
	}
	return p.runs[row-1], true
}

func (p *Exports) handleKey(ev *tcell.EventKey) *tcell.EventKey {
	switch {
	case ev.Key() == tcell.KeyEnter:
		if it, ok := p.selectedExport(); ok {
			p.export, p.exportOn, p.exportQueue, p.allRuns = it.Name, it.EntryOn(), it.Queue, nil
			p.render()
			say(p.onHints, p.Hints())
			p.Refresh()
		}
		return nil
	case Typed(ev) == 'R':
		name, on := p.export, p.exportOn
		if it, ok := p.selectedExport(); ok {
			name, on = it.Name, it.EntryOn()
		}
		if on != "" { // an Export on a Workflow entry has no document to run by hand: R is off, and says why
			say(p.onHints, p.Hints())
			say(p.toast, name+" runs when a document enters "+on+" — ^R in its runs redoes a failed delivery")
			return nil
		}
		if name != "" {
			p.start("R", "run "+name, func() (client.ExportStarted, error) {
				return p.client.ExportRunStart(context.Background(), name)
			})
		}
		return nil
	case ev.Key() == tcell.KeyCtrlR:
		run, ok := p.selectedRun()
		if !ok {
			return nil
		}
		if run.Status != client.ExportRunFailed {
			say(p.toast, "only a Failed run can be retried — this one is "+run.Status)
			return nil
		}
		name := p.export
		p.start("^R", "retry "+output.ShortID(run.ID), func() (client.ExportStarted, error) {
			r, err := p.client.ExportRunRetry(context.Background(), name, run.ID)
			return client.ExportStarted{RunID: r.RunID, DeliveryID: r.DeliveryID}, err
		})
		return nil
	case Typed(ev) == 'e':
		if it, ok := p.selectedExport(); ok && p.onEdit != nil {
			p.inFlight.background(p.app, "e", p.toast, func() func() {
				yaml, err := p.client.ExportManifest(it.Name)
				return func() {
					if err != nil {
						say(p.onError, fmt.Sprintf("%s: %v", it.Name, exportErr(err)))
						return
					}
					p.onEdit("Export", yaml)
				}
			})
		}
		return nil
	}
	return ev
}

// start asks the hub for a run (or a retry) off the loop. The hub answers once the run is CLAIMED,
// not delivered: the toast says so, and the runs list shows how it ends. A second press of key is
// dropped while the first is out.
func (p *Exports) start(key, what string, call func() (client.ExportStarted, error)) {
	p.inFlight.background(p.app, key, p.toast, func() func() {
		started, err := call()
		id := started.RunID
		return func() {
			if err != nil {
				if inFlight, busy := client.InFlightExportRun(err); busy && inFlight != "" {
					say(p.onError, fmt.Sprintf("%s: a run is already in flight (%s)", what, output.ShortID(inFlight)))
					return
				}
				say(p.onError, fmt.Sprintf("%s: %v", what, exportErr(err)))
				return
			}
			if started.DeliveryID != "" { // a metric's current result, reserved: the hub's drainer sends it (#2242)
				say(p.toast, fmt.Sprintf("✓ %s: delivery %s waiting — r refreshes", what, output.ShortID(started.DeliveryID)))
			} else if id == "" { // an entry run's delivery went back to the head of its queue (#2233)
				say(p.toast, fmt.Sprintf("✓ %s: the delivery goes next in its queue — r refreshes", what))
			} else {
				say(p.toast, fmt.Sprintf("✓ %s: run %s claimed — r refreshes its status", what, output.ShortID(id)))
			}
			p.Refresh()
		}
	})
}

// Describable — the export as listed, or the run in full (its receipt or its failure).

func (p *Exports) SelectedDescribe() (string, string, bool) {
	esc := tview.Escape
	var b strings.Builder
	if run, ok := p.selectedRun(); ok {
		fmt.Fprintf(&b, "run:      %s\nstatus:   %s\ntrigger:  %s\nattempt:  %d\n",
			esc(run.ID), esc(run.Status), esc(run.Trigger), run.Attempt)
		if run.RetryOf != "" {
			fmt.Fprintf(&b, "retry of: %s\n", esc(run.RetryOf))
		}
		receiptLines(&b, run)
		if run.FailureCode != "" {
			fmt.Fprintf(&b, "\n── failure ──\n%s: %s\n", esc(run.FailureCode), esc(run.FailureReason))
		}
		queueLines(&b, p.exportQueue)
		return run.ID, b.String(), true
	}
	it, ok := p.selectedExport()
	if !ok {
		return "", "", false
	}
	fmt.Fprintf(&b, "name:        %s\nscope:       %s\nsource:      %s\nschedule:    %s\ndestination: %s\nlast run:    %s\n",
		esc(it.Name), esc(it.Scope), esc(it.Source()), esc(exportSchedule(it)), esc(it.DestinationKind),
		esc(exportLastRun(it)))
	queueLines(&b, it.Queue)
	return it.Name, b.String(), true
}

// receiptLines is a run's receipt in a describe: where its file is — or, Unchanged (#2242), the file whose bytes it
// matched, nothing being written — and the file's SHA-256.
func receiptLines(b *strings.Builder, run client.ExportRun) {
	esc := tview.Escape
	switch {
	case run.Location != "":
		fmt.Fprintf(b, "location: %s\nsha256:   %s\n", esc(run.Location), esc(run.Sha256))
	case run.Status == client.ExportRunUnchanged && run.SameAsLocation != "":
		fmt.Fprintf(b, "same as:  %s\nsha256:   %s\n", esc(run.SameAsLocation), esc(run.Sha256))
	}
}

func (p *Exports) OnSelectionChange(cb func()) { p.onSelect = cb }

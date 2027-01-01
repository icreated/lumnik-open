package resources

import (
	"cmp"
	"fmt"
	"slices"
	"strings"
	"time"
	"unicode/utf16"

	"github.com/gdamore/tcell/v2"
	"github.com/icreated/lumnik-open/lm/internal/ask"
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/icreated/lumnik-open/lm/internal/tui/style"
	"github.com/rivo/tview"
)

// Ask is the :ask page — analytic (text-to-SQL) chat over the ingested hub.
// It reuses the k9s gold chrome plus OSC52 yank / CSV export theatre (spec §5).
type Ask struct {
	app      *tview.Application
	client   *client.Client
	flex     *tview.Flex
	input    *tview.InputField
	headline *tview.TextView
	sqlView  *tview.TextView
	table    *tview.Table
	answer   *tview.TextView
	scope    string
	last     *client.AskResult
	previous string      // the question the next one continues (#1406); "" sends it alone
	isFront  func() bool // true when :ask is the front page of a live app; gates the answer's focus
	onError  func(string)
	onToast  func(string)
	onHints  func(string)
}

func NewAsk(app *tview.Application, c *client.Client, isFront func() bool, onError, onToast func(string)) *Ask {
	a := &Ask{app: app, client: c, isFront: isFront, onError: onError, onToast: onToast}

	a.input = tview.NewInputField().SetLabel(" Ask: ").SetFieldWidth(0)
	a.input.SetDoneFunc(func(key tcell.Key) {
		switch key {
		case tcell.KeyEnter:
			a.submit(strings.TrimSpace(a.input.GetText()))
		case tcell.KeyEscape, tcell.KeyTab, tcell.KeyBacktab:
			// Blur the field so the global keys (: ? page-switch) work again —
			// otherwise the cursor is trapped in the input (rehearsal carnet #13).
			a.app.SetFocus(a.table)
		}
	})

	a.headline = tview.NewTextView().SetDynamicColors(true).SetTextAlign(tview.AlignCenter)
	a.sqlView = tview.NewTextView().SetDynamicColors(true).SetWordWrap(true)
	a.answer = tview.NewTextView().SetDynamicColors(true).SetWordWrap(true)
	for p, hints := range map[*tview.TextView]string{
		a.sqlView: "↑↓ PgUp PgDn: scroll the SQL · Tab: the answer · Esc: the rows · y: yank SQL",
		a.answer:  "↑↓ PgUp PgDn: scroll the answer · Tab, Esc: the rows · y: yank SQL",
	} {
		p.SetInputCapture(a.tableKeys)
		p.SetFocusFunc(func() { say(a.onHints, hints) })
		p.SetBlurFunc(func() { say(a.onHints, a.Hints()) })
	}

	a.table = newListTable()
	style.ApplyTableSelection(a.table)
	a.table.SetInputCapture(a.tableKeys)

	a.flex = tview.NewFlex().SetDirection(tview.FlexRow).
		AddItem(a.input, 1, 0, true).
		AddItem(a.headline, 1, 0, false).
		AddItem(a.sqlView, 1, 0, false).
		AddItem(a.table, 0, 1, false).
		AddItem(a.answer, 1, 0, false)
	a.flex.SetDrawFunc(func(screen tcell.Screen, x, y, w, h int) (int, int, int, int) {
		ix, iy, iw, ih := a.flex.GetInnerRect() // the box's own: its layout set the rect just before this Draw
		if more := a.fit(iw, ih-2); more != "" {
			tview.Print(screen, " more below: "+more+" — Tab, then ↑↓ ", x+1, y+h-1, w-2, tview.AlignCenter, tview.Styles.TitleColor)
		}
		return ix, iy, iw, ih
	})
	style.ApplyChrome(a.flex.Box)
	a.flex.SetTitle(" :ask ").SetBorder(true)

	return a
}

func (a *Ask) View() tview.Primitive { return a.flex }

// SetOnHints is wired by the App: the SQL and the answer have the scroll keys while Tab gives them the focus.
func (a *Ask) SetOnHints(fn func(string)) { a.onHints = fn }

func (a *Ask) Hints() string {
	return "Enter: submit · Esc: leave the field · Tab: scroll the SQL, the answer · y: yank SQL · e: export CSV · n: new question · r: clear"
}

// fit shares height lines between the SQL, the rows and the answer: each text gets the lines it needs, the rows keep up
// to a third, and two long texts split the rest. It names the texts still longer than their share, "" for none.
func (a *Ask) fit(width, height int) string {
	lines := func(v *tview.TextView) int { return max(1, len(tview.WordWrap(v.GetText(false), width))) }
	sql, answer := lines(a.sqlView), lines(a.answer)
	texts := max(2, height-min(a.table.GetRowCount(), height/3))
	sqlHeight := min(sql, max(texts/2, texts-answer))
	answerHeight := min(answer, texts-sqlHeight)
	a.flex.ResizeItem(a.sqlView, sqlHeight, 0)
	a.flex.ResizeItem(a.answer, answerHeight, 0)
	var more []string
	if sql > sqlHeight {
		more = append(more, "the SQL")
	}
	if answer > answerHeight {
		more = append(more, "the answer")
	}
	return strings.Join(more, " and ")
}

// SetScope is called by the App when switching to :ask so questions carry the
// current session scope. A question about another scope is not continued.
func (a *Ask) SetScope(scope string) {
	if scope != a.scope {
		a.previous = ""
	}
	a.scope = scope
}

// FocusPrimitive lets the App focus the input field when the page opens.
func (a *Ask) FocusPrimitive() tview.Primitive { return a.input }

// Refresh clears the page (App calls it on `r` and when switching in).
func (a *Ask) Refresh() {
	a.input.SetText("")
	a.headline.SetText("")
	a.sqlView.SetText("")
	a.answer.SetText("")
	a.table.Clear()
	a.last = nil
	a.previous = ""
}

func (a *Ask) submit(question string) {
	if question == "" {
		return
	}
	a.headline.SetText("[yellow]…thinking[white]")
	scope := a.scope // capture on the event loop; SetScope may write a.scope concurrently
	previous := a.previous
	// The answer to a question asked must not be lost: background lands it once an open $EDITOR
	// closes, where QueueUpdate dropped it (#1158).
	background(a.app, func() func() {
		res, err := a.client.RagAsk(question, scope, client.AnswerLang(""), previous)
		return func() {
			if err != nil {
				// Calm, full-page degradation — notably for REST/CSV scopes with no
				// discovered schema, where the backend returns 500/503 today.
				a.renderNotice(friendlyAskError(err, scope))
				return
			}
			if res.SQL != "" {
				a.previous = continued(question, res.UnderstoodAs)
			}
			a.render(res)
		}
	})
}

// maxPrevious is the longest previous the hub accepts (AskPort.MAX_PREVIOUS_CHARS, UTF-16 units).
const maxPrevious = 1000

// continued is the sentence the next question continues, as the PWA's chat keeps it: what the hub
// understood, or the question as asked when it stood alone. Only an answer that ran SQL sets it — a
// refusal or an error leaves it, as the user often retries in other words. One too long to send is
// not held: the hub would refuse every next question.
func continued(question, understoodAs string) string {
	sentence := cmp.Or(understoodAs, question)
	units := 0
	for _, r := range sentence {
		if units += utf16.RuneLen(r); units > maxPrevious {
			return ""
		}
	}
	return sentence
}

// renderNotice shows a calm, full-page message (e.g. no discovered schema for a
// REST/CSV scope) in place of results — never a raw error toast.
func (a *Ask) renderNotice(msg string) {
	a.answer.ScrollToBeginning()
	msg = tview.Escape(msg) // server notice = data, not markup
	a.last = nil
	a.headline.SetText("")
	a.sqlView.SetText("")
	a.table.Clear()
	if style.ColorsEnabled() {
		a.answer.SetText("[yellow]" + msg + "[white]")
	} else {
		a.answer.SetText(msg)
	}
	a.focusIfFront(a.input)
}

// focusIfFront moves the focus for an answer that lands after the question: it always renders,
// but takes the focus only while :ask is the front page of a live app — otherwise the keys went to
// a widget of a page not shown, or of an app :context had retired (#1160). A bare page (no seam)
// is always in front.
func (a *Ask) focusIfFront(p tview.Primitive) {
	if a.isFront == nil || a.isFront() {
		a.app.SetFocus(p)
	}
}

func (a *Ask) render(res *client.AskResult) {
	a.last = res
	a.sqlView.ScrollToBeginning()
	a.answer.ScrollToBeginning()

	// gold headline band
	head := deriveHeadline(res.Answer, res.RowCount)
	if res.UnderstoodAs != "" {
		head += " · understood as: " + res.UnderstoodAs
	}
	head = tview.Escape(head)
	if style.ColorsEnabled() {
		a.headline.SetText("[black:#FFB000] " + head + " [-:-]")
	} else {
		a.headline.SetText(head)
	}

	// generated SQL + transparency badge
	tag, label := sqlBadge(res.Answer)
	a.sqlView.SetText(fmt.Sprintf("[%s]%s[white]\n%s", tag, label, tview.Escape(res.SQL)))

	// result rows
	a.table.Clear()
	for i, col := range res.Columns {
		cell := dataCell(col).SetSelectable(false).SetExpansion(1)
		if style.ColorsEnabled() {
			cell.SetTextColor(tcell.ColorYellow)
		}
		a.table.SetCell(0, i, cell)
	}
	for r, row := range res.Rows {
		for c, val := range row {
			a.table.SetCell(r+1, c, dataCell(val).SetExpansion(1))
		}
	}

	// plain-language answer
	answerText := res.Answer
	if res.DataAsOf != "" {
		answerText += "\n\ndata as of: " + res.DataAsOf + " (" + output.AsOfBasis(res.DataAsOfHeldBy, false) + ")"
	}
	// #2150: the metrics the answer read, under "data as of" as lm ask cites them; a disputed one's page is the
	// conflicts door's, below
	var notes []string
	for _, m := range res.Metrics {
		notes = append(notes, output.MetricLines(m)...)
	}
	if len(notes) > 0 {
		if res.DataAsOf == "" {
			answerText += "\n"
		}
		answerText += "\n" + strings.Join(notes, "\n")
	}
	if disputed := output.DisputedLines(res.Disputed, res.DisputedTruncated, ":conflicts"); len(disputed) > 0 {
		answerText += "\n\n" + strings.Join(disputed, "\n")
	}
	for _, g := range doorGestures(res.OtherDoors) {
		answerText += "\n\n" + g
	}
	a.answer.SetText(tview.Escape(answerText))

	// hand focus to the results so y / e / n work without typing into the input
	a.focusIfFront(a.table)
}

// doorGestures turns the hub's door tokens into THIS surface's gestures.
//
// Deliberately not shared with `lm ask`: the hub sends tokens precisely because the gesture
// differs per surface, and here it is a TUI page, not a command. `conflicts` has one — the
// :conflicts page. `lifecycle` has none: the declared graph is answered by the semantic chat,
// and this atelier has no chat page, so pointing at :observations (the watched-lifecycle ledger,
// a different thing) would be a signpost to a near miss. An unknown token is silence (#515).
func doorGestures(doors []string) []string {
	var out []string
	for _, d := range doors {
		if d == ask.Conflicts {
			out = append(out, "where this scope has source conflicts or lookup ambiguities: :conflicts")
		}
	}
	return out
}

// tableKeys are the keys of the rows, and of the two texts beside them.
func (a *Ask) tableKeys(ev *tcell.EventKey) *tcell.EventKey {
	switch {
	case ev.Key() == tcell.KeyTab:
		a.focusNext(1)
		return nil
	case ev.Key() == tcell.KeyBacktab:
		a.focusNext(-1)
		return nil
	case ev.Key() == tcell.KeyEscape:
		a.app.SetFocus(a.table)
		return nil
	case Typed(ev) == 'e':
		a.exportCSV()
		return nil
	case Typed(ev) == 'n':
		a.previous = "" // a new question, not a follow-up
		a.app.SetFocus(a.input)
		return nil
	case ev.Key() == tcell.KeyEnter:
		a.app.SetFocus(a.input)
		return nil
	}
	return ev
}

// focusNext moves the keys by step around the rows, the SQL and the answer.
func (a *Ask) focusNext(step int) {
	ring := []tview.Primitive{a.table, a.sqlView, a.answer}
	at := slices.IndexFunc(ring, func(p tview.Primitive) bool { return p.HasFocus() })
	a.app.SetFocus(ring[(max(at, 0)+step+len(ring))%len(ring)])
}

func (a *Ask) exportCSV() {
	if a.last == nil || len(a.last.Columns) == 0 {
		return
	}
	name, err := writeExport(".", time.Now(), []byte(rowsToCSV(a.last.Columns, a.last.Rows)))
	if err != nil {
		if a.onError != nil {
			a.onError("export: " + err.Error())
		}
		return
	}
	if a.onToast != nil {
		a.onToast("✓ exported " + name)
	}
}

// SelectedYank implements Yankable: `y` copies the generated SQL (spec §5.1).
func (a *Ask) SelectedYank() (string, bool) {
	if a.last == nil || a.last.SQL == "" {
		return "", false
	}
	return a.last.SQL, true
}

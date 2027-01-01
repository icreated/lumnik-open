package resources

import (
	"cmp"
	"slices"

	"github.com/gdamore/tcell/v2"
	"github.com/icreated/lumnik-open/lm/internal/tui/style"
	"github.com/rivo/tview"
)

// selectedKey is the key of the object under the cursor of a table whose row r+1 shows items[r],
// "" when the cursor is on no item.
func selectedKey[T any](t *tview.Table, items []T, key func(T) string) string {
	row, _ := t.GetSelection()
	if row < 1 || row-1 >= len(items) {
		return ""
	}
	return key(items[row-1])
}

// relist lands a fresh list on a page: items takes list, render redraws the table (sorting first
// if the page sorts), and the cursor stays on the object it was on. An open describe panel hears
// of the new row once: through reselect's Select when the object is still listed, else here.
func relist[T any](t *tview.Table, items *[]T, list []T, key func(T) string, render func(), onSelect func()) {
	prev := selectedKey(t, *items, key)
	*items = list
	render()
	if !reselect(t, *items, key, prev) && onSelect != nil {
		onSelect()
	}
}

// reselect puts the cursor back on the row showing the object keyed prev, after a re-render.
// tview's Table.Clear keeps the selected row NUMBER, so without this a refresh that reorders,
// inserts or removes rows left the cursor on another object — the one Del, R or c then hit
// (#1107). It reports whether the object is still listed; when it is gone the cursor stays on the
// same row number, so a page whose keys act without naming their row first uses keeper instead.
func reselect[T any](t *tview.Table, items []T, key func(T) string, prev string) bool {
	if prev == "" {
		return false
	}
	for i, it := range items {
		if key(it) == prev {
			t.Select(i+1, 0)
			return true
		}
	}
	return false
}

// keeper keeps a page's cursor on the row the user chose across the lists the hub sends, on a page with a key that acts
// without naming that row first. A row the list no longer holds — acked, closed or deleted elsewhere, pushed off the
// page, out of the / filter — stays in its place, grey: with it gone, the cursor was on the next row, which the key
// then hit (#2886). It goes at the first list after the user moved off it or pressed r (LetGo).
//
// A page calls hold before it redraws its table and land after. Everything runs on the event loop.
type keeper[T any] struct {
	key   string // the row under the cursor at hold, "" for none
	row   int
	item  T
	cells []*tview.TableCell

	gone  string // the key of the grey row, "" for none
	letGo string // the key of a row the next list need not keep
}

// LetGo lets the next list drop the grey row: the user asked for a fresh page.
func (k *keeper[T]) LetGo() {
	if k.gone != "" {
		k.letGo = k.gone
	}
}

// drop lets the next list leave out the row the user was on, or was on before an error took the rows off the screen: the
// page is narrowed to something else.
func (k *keeper[T]) drop(t *tview.Table, items []T, key func(T) string) {
	k.letGo = cmp.Or(selectedKey(t, items, key), k.key)
}

// hold remembers the row under the cursor. With none — an error took the rows off the screen — it still holds the last.
func (k *keeper[T]) hold(t *tview.Table, items []T, key func(T) string) {
	name := selectedKey(t, items, key)
	if name == "" {
		return
	}
	k.key = name
	k.row, _ = t.GetSelection()
	k.item, k.cells = items[k.row-1], nil
	for c := range t.GetColumnCount() {
		k.cells = append(k.cells, t.GetCell(k.row, c))
	}
}

// land puts the cursor back on the row held, and the row back when the fresh items no longer hold it. It reports whether
// the cursor is on that row.
func (k *keeper[T]) land(t *tview.Table, items *[]T, key func(T) string) bool {
	was := *k
	*k = keeper[T]{}
	if was.key == "" || reselect(t, *items, key, was.key) {
		return was.key != ""
	}
	if was.key == was.letGo {
		return false
	}
	row := min(was.row, len(*items)+1)
	*items = slices.Insert(slices.Clip(*items), row-1, was.item) // clipped: items may share the page's full list
	t.InsertRow(row)
	for c, cell := range was.cells {
		t.SetCell(row, c, grey(cell))
	}
	k.gone = was.key
	t.Select(row, 0)
	return true
}

// grey dresses a cell of a row that is gone, under the cursor too.
func grey(cell *tview.TableCell) *tview.TableCell {
	if !style.ColorsEnabled() {
		return cell.SetAttributes(tcell.AttrDim)
	}
	return cell.SetTextColor(tcell.ColorGray).
		SetSelectedStyle(tcell.StyleDefault.Background(tcell.ColorGray).Foreground(tcell.ColorBlack))
}

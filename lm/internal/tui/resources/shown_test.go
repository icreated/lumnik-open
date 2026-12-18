package resources

import (
	"encoding/json"
	"reflect"
	"strings"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/rivo/tview"
)

// #2525 (2/2): the TUI shows a figure the tenant's display converts as lm prints it — converted, with the unit shown.

func TestEntityRowsHideTheDisplayAndShowItsFigures(t *testing.T) {
	var rows []client.EntityRow
	if err := json.Unmarshal([]byte(`[{"sku":"A","weight":"12.5","_conflicts":"{}",
		"_display":{"values":{"weight":27.6},"units":{"weight":"lb"}}}]`), &rows); err != nil {
		t.Fatal(err)
	}
	cols := shownColumns(rows)
	if !reflect.DeepEqual(cols, []string{"sku", "weight"}) {
		t.Errorf("columns = %v, want the display and the ledger left out", cols)
	}
	if cells := cellsOf(rows[0], cols); !reflect.DeepEqual(cells, []string{"A", "27.6 lb"}) {
		t.Errorf("cells = %v", cells)
	}
	d := rowDescribe(rows[0])
	if !strings.Contains(d, "27.6 lb") || strings.Contains(d, "_display") {
		t.Errorf("describe = %q, want the figure converted and no display block", d)
	}
}

func TestSearchHitFieldShowsTheTenantsDisplay(t *testing.T) {
	h := client.SearchHit{Fields: map[string]string{"weight": "12.5", "code": "A1"},
		Display: &client.Shown{Values: map[string]any{"weight": float64(27.6)}, Units: map[string]string{"weight": "lb"}}}
	if got := hitFieldValue(h, "weight"); got != "27.6 lb" {
		t.Errorf("weight = %q", got)
	}
	if got := hitFieldValue(h, "code"); got != "A1" {
		t.Errorf("code = %q", got)
	}
}

func TestViewPageShowsTheTenantsDisplay(t *testing.T) {
	v := &ViewPage{list: tview.NewTable()}
	v.fill(&client.ViewResult{Title: "Items",
		Columns: []client.ViewColumn{{Name: "sku", Label: "SKU"}, {Name: "weight", Label: "Poids", Unit: "kg"}},
		Rows:    [][]string{{"A", "12.5"}, {"B", "5"}},
		Display: []*client.Shown{{Values: map[string]any{"weight": json.Number("27.6")}, Units: map[string]string{"weight": "lb"}}, nil}})
	if got := v.list.GetCell(1, 1).Text; got != "27.6 lb" {
		t.Errorf("A's weight = %q", got)
	}
	if got := v.list.GetCell(2, 1).Text; got != "5 kg" {
		t.Errorf("B's weight = %q, want as stored with its unit", got)
	}
}

func TestDetailBodyShowsTheTenantsDisplay(t *testing.T) {
	out := detailBody(client.ViewDetailResult{Title: "Items", Key: "A", Fields: []client.DetailField{
		{Name: "weight", Label: "Poids", Value: "1500", Unit: "kg", Display: &client.DetailShown{Value: float64(3307), Unit: "lb"}},
		{Name: "sku", Label: "SKU", Value: "A"}}})
	if !strings.Contains(out, "3307 lb") {
		t.Errorf("detail = %q", out)
	}
}

package client

import (
	"bytes"
	"encoding/json"
	"regexp"
	"strconv"
	"strings"
)

// #2525: what lm prints of a figure the tenant's display converts (#2523). The hub sends, beside the stored figures,
// a `{values, units}` block — a search hit's `display`, an Entity or view row's `_display`, a metric read's `display`
// — and lm prints the figure as the hub rounded it, with the unit shown. -o json and -o yaml keep the stored ones.

// DisplayKey is where the hub writes a row's display beside its columns: never one of them.
const DisplayKey = "_display"

// Shown is what the tenant's display converts of one row or record: each figure it moves, and the unit it is shown in.
type Shown struct {
	Values map[string]any    `json:"values" yaml:"values"`
	Units  map[string]string `json:"units" yaml:"units"`
}

// Figure is col's figure as the display shows it, with its unit; false when the display moves nothing there.
func (s *Shown) Figure(col string) (string, bool) {
	if s == nil {
		return "", false
	}
	text, ok := figureText(s.Values[col])
	if !ok || s.Units[col] == "" {
		return "", false
	}
	return text + " " + s.Units[col], true
}

// figureText is a figure the hub sent, in its digits: a json.Number as written, a float64 in plain notation; false for
// anything that is no number.
func figureText(v any) (string, bool) {
	switch x := v.(type) {
	case json.Number:
		return string(x), x != ""
	case float64:
		return strconv.FormatFloat(x, 'f', -1, 64), true
	}
	return "", false
}

// shownOf reads a display block as decoded JSON, numbers in their digits; nil when there is none, or it moves nothing.
func shownOf(v any) *Shown {
	if v == nil {
		return nil
	}
	b, err := jsonText(v)
	if err != nil {
		return nil
	}
	return shownOfRaw(b)
}

func shownOfRaw(raw []byte) *Shown {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	var s Shown
	if dec.Decode(&s) != nil || len(s.Values) == 0 {
		return nil
	}
	return &s
}

// Shown is the row's display, nil when the tenant's display moves none of its figures.
func (r EntityRow) Shown() *Shown { return shownOf(r.vals[DisplayKey]) }

// ShownCell is col as a table shows it: its figure in the tenant's display, with the unit shown, else Cell.
func (r EntityRow) ShownCell(col string) string {
	if f, ok := r.Shown().Figure(col); ok {
		return f
	}
	return r.Cell(col)
}

// Converted says the tenant's display moves one of the row's figures.
func (r EntityRow) Converted() bool { return r.Shown() != nil }

// MetricShown is what the tenant's display converts of a metric read: the unit each moved column is shown in, and the
// rows in the read's order, each holding those columns' figures.
type MetricShown struct {
	Units map[string]string `json:"units" yaml:"units"`
	Rows  []map[string]any  `json:"rows" yaml:"rows"`
}

// Row is row r's display; nil past the rows.
func (m *MetricShown) Row(r int) *Shown {
	if m == nil || r < 0 || r >= len(m.Rows) {
		return nil
	}
	return &Shown{Values: m.Rows[r], Units: m.Units}
}

// perRowUnit is a unit read from each row: `{column}` names the column of the row that holds it.
var perRowUnit = regexp.MustCompile(`^\{([^{}\s]+)\}$`)

// PerRowUnit says a column's unit is read from each row.
func PerRowUnit(written string) bool { return perRowUnit.MatchString(written) }

// rowUnit is the unit a value is stored in: as written, or read from the row through cellOf; "" when none.
func rowUnit(written string, cellOf func(string) string) string {
	if m := perRowUnit.FindStringSubmatch(written); m != nil {
		return strings.TrimSpace(cellOf(m[1]))
	}
	return strings.TrimSpace(written)
}

// DetailShown is one record field's figure in the tenant's display, and the unit it is shown in.
type DetailShown struct {
	Value any    `json:"value" yaml:"value"`
	Unit  string `json:"unit" yaml:"unit"`
}

package client

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/config"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// #2525 (2/2): what lm prints of a figure the tenant's display converts (#2523) — the figure as the hub rounded it,
// with the unit shown; the rest as stored.

func TestShownFigure(t *testing.T) {
	s := &Shown{Values: map[string]any{"weight": json.Number("27.6"), "total": float64(4409), "odd": "NaN", "gone": nil},
		Units: map[string]string{"weight": "lb", "total": "lb", "odd": "lb", "gone": "lb", "bare": ""}}
	f, ok := s.Figure("weight")
	assert.True(t, ok)
	assert.Equal(t, "27.6 lb", f)
	f, ok = s.Figure("total")
	assert.True(t, ok)
	assert.Equal(t, "4409 lb", f)
	for _, col := range []string{"odd", "gone", "bare", "code"} {
		_, ok = s.Figure(col)
		assert.False(t, ok, col)
	}
	_, ok = (*Shown)(nil).Figure("weight")
	assert.False(t, ok, "no display moves nothing")
}

func TestEntityRowShownCell(t *testing.T) {
	var rows []EntityRow
	require.NoError(t, json.Unmarshal([]byte(`[{"sku":"A","weight":"12.5","_display":{"values":{"weight":27.6},
		"units":{"weight":"lb"}}},{"sku":"B","weight":"5"}]`), &rows))
	assert.Equal(t, "27.6 lb", rows[0].ShownCell("weight"))
	assert.Equal(t, "A", rows[0].ShownCell("sku"))
	assert.Equal(t, "5", rows[1].ShownCell("weight"), "no display: as stored")
	assert.True(t, rows[0].Converted())
	assert.False(t, rows[1].Converted())
}

func TestMetricShownRow(t *testing.T) {
	m := &MetricShown{Units: map[string]string{"kilos": "lb"}, Rows: []map[string]any{{"kilos": json.Number("4409")}}}
	f, ok := m.Row(0).Figure("kilos")
	assert.True(t, ok)
	assert.Equal(t, "4409 lb", f)
	_, ok = m.Row(3).Figure("kilos")
	assert.False(t, ok, "past the rows")
	_, ok = (*MetricShown)(nil).Row(0).Figure("kilos")
	assert.False(t, ok)
}

func TestViewRender_readsEachRowsDisplayAndTheColumnsUnits(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"title":"Items","columns":[{"name":"sku","label":"SKU","pgType":"text"},
			{"name":"weight","label":"Poids","pgType":"text","unit":"kg"},
			{"name":"chlore","label":"Cl","pgType":"text","unit":"{chlore_unite}"},
			{"name":"chlore_unite","label":"U","pgType":"text"}],
			"rows":[{"sku":"A","weight":"12.5","chlore":"2","chlore_unite":"g/L",
			         "_display":{"values":{"weight":27.6},"units":{"weight":"lb"}}},
			        {"sku":"B","weight":"5","chlore":"3","chlore_unite":"mg/L"}]}`))
	}))
	defer srv.Close()
	res, err := New(config.Context{Server: srv.URL}).ViewRender([]byte("kind: View\n"), nil)
	require.NoError(t, err)
	assert.Equal(t, [][]string{{"A", "12.5", "2", "g/L"}, {"B", "5", "3", "mg/L"}}, res.Rows, "the rows as stored")
	assert.Equal(t, "kg", res.Columns[1].Unit)
	assert.Equal(t, "27.6 lb", res.Cell(0, 1), "converted")
	assert.Equal(t, "2 g/L", res.Cell(0, 2), "its row's unit")
	assert.Equal(t, "5 kg", res.Cell(1, 1), "as stored, with its unit")
	assert.Equal(t, "B", res.Cell(1, 0))
	assert.True(t, res.Converted())
}

func TestDetailFieldShown(t *testing.T) {
	assert.Equal(t, "3307 lb", DetailField{Value: "1500", Unit: "kg", Display: &DetailShown{Value: float64(3307), Unit: "lb"}}.Shown())
	assert.Equal(t, "3 mg/L", DetailField{Value: "3", Unit: "mg/L"}.Shown())
	assert.Equal(t, "A", DetailField{Value: "A"}.Shown())
	assert.Equal(t, "", DetailField{Value: "", Unit: "kg"}.Shown(), "no value, no unit")
}

// #2535 review: a figure the hub rounded is printed digit for digit, whatever door brought it — never through a
// float64, which reads 9007199254740993 as 9007199254740992. And a record's unit and display are read at all.
func TestViewDetail_readsEachFieldsUnitAndDisplayExactly(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"title":"Items","key":"A","fields":[
			{"name":"weight","label":"Poids","value":"1500","unit":"kg","display":{"value":9007199254740993,"unit":"lb"}},
			{"name":"chlore","label":"Cl","value":"3","unit":"mg/L"},
			{"name":"sku","label":"SKU","value":"A"}],"conflictLedger":false,"conflicts":[]}`))
	}))
	defer srv.Close()
	res, err := New(config.Context{Server: srv.URL}).ViewDetail([]byte("kind: View\n"), "A")
	require.NoError(t, err)
	assert.Equal(t, "kg", res.Fields[0].Unit)
	assert.Equal(t, "9007199254740993 lb", res.Fields[0].Shown())
	assert.Equal(t, "3 mg/L", res.Fields[1].Shown())
	assert.Equal(t, "A", res.Fields[2].Shown())
}

func TestSearchQuery_readsADisplayExactly(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"hits":[{"entity":"Item","key":{"sku":"A"},"score":1.5,"fields":{"total":"1"},
			"highlights":{},"canonicalLink":"","display":{"values":{"total":9007199254740993},"units":{"total":"lb"}}}],
			"facets":{},"nextCursor":null,"asOf":null}`))
	}))
	defer srv.Close()
	res, err := New(config.Context{Server: srv.URL}).SearchQuery(SearchQueryParams{Text: "a"})
	require.NoError(t, err)
	f, ok := res.Hits[0].Display.Figure("total")
	assert.True(t, ok)
	assert.Equal(t, "9007199254740993 lb", f)
	assert.Equal(t, 1.5, res.Hits[0].Score)
}

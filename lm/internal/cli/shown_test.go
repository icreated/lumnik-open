package cli

import (
	"bytes"
	"encoding/json"
	"strings"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// #2525 (2/2): a figure the tenant's display converts prints converted, with the unit shown, and a note under the
// table says so; -o json and -o yaml keep the stored ones (settled with Sergey on 2026-12-16).

const weightsBody = `{"name":"weights","title":"Weights","definition":{"measures":[
	{"column":"kilos","unit":"kg","definition":"sum(weight)"},{"column":"n","unit":null,"definition":"count"}]},
	"columns":["kilos","n"],"rows":[{"kilos":2000,"n":2}],"truncated":false,"definitionVersion":1%s}`

func TestMetricGet_showsTheTenantsDisplay(t *testing.T) {
	srv := metricHub(t, 200, strings.Replace(weightsBody, "%s", `,"display":{"units":{"kilos":"lb"},"rows":[{"kilos":4409}]}`, 1), nil)
	out, _, err := runLm(t, srv, "metric", "get", "weights")
	require.NoError(t, err)
	assert.Contains(t, out, "4409 lb")
	assert.NotContains(t, out, "2000", "the stored figure is -o json's")
	assert.Contains(t, out, "  kilos: lb (stored in kg)\n")
	assert.Contains(t, out, "  "+displayNote+"\n")

	out, _, err = runLm(t, srv, "metric", "get", "weights", "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"kilos": 2000`)
	assert.Contains(t, out, `"display"`)

	srv = metricHub(t, 200, strings.Replace(weightsBody, "%s", "", 1), nil)
	out, _, err = runLm(t, srv, "metric", "get", "weights")
	require.NoError(t, err)
	assert.Contains(t, out, "  kilos: kg\n")
	assert.NotContains(t, out, displayNote, "nothing converted, nothing said")
}

func TestEntityGet_showsTheTenantsDisplay(t *testing.T) {
	body := `[{"sku":"A","weight":"12.5","_conflicts":"{}","_display":{"values":{"weight":27.6},"units":{"weight":"lb"}}},` +
		`{"sku":"B","weight":"5","_conflicts":"{}"}]`
	out, errOut, err := runEntityGet(t, serveRows(body), "Item")
	require.NoError(t, err)
	lines := strings.Split(strings.TrimRight(out, "\n"), "\n")
	require.Len(t, lines, 3, out)
	assert.Equal(t, "SKU WEIGHT _CONFLICTS", strings.Join(strings.Fields(lines[0]), " "), "the display is no column")
	assert.Contains(t, lines[1], "27.6 lb")
	assert.NotContains(t, lines[2], "lb")
	assert.Contains(t, errOut, "note: "+displayNote)

	out, _, err = runEntityGet(t, serveRows(body), "Item", "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"_display"`)
	assert.Contains(t, out, `"12.5"`)

	_, errOut, err = runEntityGet(t, serveRows(twoRows), "E")
	require.NoError(t, err)
	assert.NotContains(t, errOut, displayNote)
}

func TestViewRender_showsTheTenantsDisplay(t *testing.T) {
	res := &client.ViewResult{Title: "Items",
		Columns: []client.ViewColumn{{Name: "sku", Label: "SKU"}, {Name: "weight", Label: "Poids", Unit: "kg"}},
		Rows:    [][]string{{"A", "12.5"}, {"B", "5"}},
		Display: []*client.Shown{{Values: map[string]any{"weight": json.Number("27.6")}, Units: map[string]string{"weight": "lb"}}, nil}}
	var b bytes.Buffer
	require.NoError(t, emitList(&b, "table", res, nil))
	assert.Contains(t, b.String(), "27.6 lb")
	assert.Contains(t, b.String(), "5 kg", "as stored, with its unit")
	assert.Contains(t, b.String(), displayNote)

	res.Display = nil
	b.Reset()
	require.NoError(t, emitList(&b, "table", res, nil))
	assert.Contains(t, b.String(), "12.5 kg")
	assert.NotContains(t, b.String(), displayNote)
}

func TestViewDetail_showsTheTenantsDisplay(t *testing.T) {
	var b bytes.Buffer
	formatDetail(&b, &client.ViewDetailResult{Title: "Items", Key: "A", Fields: []client.DetailField{
		{Name: "weight", Label: "Poids", Value: "1500", Unit: "kg", Display: &client.DetailShown{Value: float64(3307), Unit: "lb"}},
		{Name: "chlore", Label: "Chlore", Value: "3", Unit: "mg/L"},
		{Name: "sku", Label: "SKU", Value: "A"}}})
	assert.Contains(t, b.String(), "3307 lb")
	assert.Contains(t, b.String(), "3 mg/L")
	assert.Contains(t, b.String(), displayNote)
}

// #2885: `kg>3000` under figures shown in pounds found nothing and said nothing: the note names the unit compared.
func TestViewRender_saysTheUnitAFilterComparesIn(t *testing.T) {
	lb := &client.Shown{Values: map[string]any{"kg": json.Number("6614")}, Units: map[string]string{"kg": "lb"}}
	columns := []client.ViewColumn{{Name: "sku", Label: "SKU"}, {Name: "kg", Label: "Poids", Unit: "kg"},
		{Name: "len", Label: "Longueur", Unit: "m"}, {Name: "chlore", Label: "Chlore", Unit: "{chlore_unit}"}}
	row := [][]string{{"A", "3000", "2", "3"}}
	const inKg = "\nfilters compare the stored figures: kg in kg\n"
	for _, c := range []struct {
		name    string
		filters []string
		rows    [][]string
		display []*client.Shown
		want    string // "" when nothing is said
	}{
		{"shown in another unit", []string{"kg>3000"}, row, []*client.Shown{lb}, inKg},
		{"no row left to tell", []string{"kg>3000"}, nil, nil, inKg},
		{"a range says it once", []string{"kg>=1", " kg <= 3000 "}, row, []*client.Shown{lb}, inKg},
		{"two columns, one line", []string{"kg>3", "len<9"}, nil, nil, "\nfilters compare the stored figures: kg in kg, len in m\n"},
		{"a unit per row", []string{"chlore>3"}, nil, nil, "\nfilters compare the stored figures: chlore in each row's own unit\n"},
		{"shown as stored", []string{"kg>3000"}, row, nil, ""},
		{"another column is the one converted", []string{"len>1"}, row, []*client.Shown{lb}, ""},
		{"no unit", []string{"sku=A>1"}, nil, nil, ""},
		{"a text looked for", []string{"kg~3"}, row, []*client.Shown{lb}, ""},
		{"no filter", nil, row, []*client.Shown{lb}, ""},
		{"not a filter", []string{"", "   ", "kg"}, nil, nil, ""},
	} {
		t.Run(c.name, func(t *testing.T) {
			res := &client.ViewResult{Columns: columns, Rows: c.rows, Display: c.display}
			var b bytes.Buffer
			require.NoError(t, emitList(&b, "table", res, c.filters))
			if c.want == "" {
				assert.NotContains(t, b.String(), "filters compare")
			} else {
				assert.Contains(t, b.String(), c.want)
			}
			b.Reset()
			require.NoError(t, emitList(&b, "json", res, c.filters))
			assert.NotContains(t, b.String(), "filters compare")
		})
	}
}

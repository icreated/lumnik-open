package cli

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

const metricGetBody = `{"name":"revenue","title":"Revenue","definition":{"measures":[
	{"column":"total","unit":"EUR","definition":"sum(amount) over the Invoice rows"},
	{"column":"n","unit":null,"definition":"count of the Invoice rows"}]},
	"columns":["month","total","n"],"rows":[{"month":"2026-01","total":12.5,"n":3},{"month":"2026-02","total":null,"n":0}],
	"truncated":%t,"dataAsOf":%s,"definitionVersion":2}`

func metricHub(t *testing.T, status int, body string, requests *[]string) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if requests != nil {
			*requests = append(*requests, r.Method+" "+r.URL.RequestURI())
		}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = fmt.Fprint(w, body)
	}))
	t.Cleanup(srv.Close)
	return srv
}

func TestMetricGet_printsUnitsAndDataAsOf(t *testing.T) {
	srv := metricHub(t, 200, fmt.Sprintf(metricGetBody, false, `"2026-11-22T04:00:00Z"`), nil)
	out, _, err := runLm(t, srv, "metric", "get", "revenue")
	require.NoError(t, err)
	assert.Contains(t, out, "MONTH")
	assert.Contains(t, out, "2026-01")
	assert.Contains(t, out, "12.5")
	// the table comes first, then the units, then the data-as-of line
	table, unit, asOf := strings.Index(out, "2026-02"), strings.Index(out, "  total: EUR"), strings.Index(out, "  data as of: 2026-11-22T04:00:00Z (oldest source)")
	assert.True(t, table >= 0 && unit > table && asOf > unit, "order wrong:\n%s", out)
	assert.Contains(t, out, "sum(amount) over the Invoice rows")
	assert.NotContains(t, out, "  n:", "a measure without a unit has no unit line")
	assert.NotContains(t, out, "truncated")
}

func TestMetricGet_structuredOutput(t *testing.T) {
	srv := metricHub(t, 200, fmt.Sprintf(metricGetBody, false, `null`), nil)
	out, _, err := runLm(t, srv, "metric", "get", "revenue", "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"definitionVersion": 2`)
}

func TestMetricList_showsInvalidReason(t *testing.T) {
	srv := metricHub(t, 200, `[{"name":"revenue","title":"Revenue","entity":"Invoice","scope":"sales","status":"valid","invalidReason":null},
		{"name":"old","title":"Old","entity":"Gone","scope":"sales","status":"invalid","invalidReason":"entity Gone was deleted"}]`, nil)
	out, _, err := runLm(t, srv, "metric", "list")
	require.NoError(t, err)
	for _, want := range []string{"NAME", "TITLE", "ENTITY", "SCOPE", "STATUS", "revenue", "Invoice", "invalid", "entity Gone was deleted"} {
		assert.Contains(t, out, want)
	}
}

func TestMetricList_structuredOutput(t *testing.T) {
	srv := metricHub(t, 200, `[{"name":"a","title":"A","entity":"E","scope":"s","status":"valid","materialized":true}]`, nil)
	for _, format := range []string{"json", "yaml"} {
		out, _, err := runLm(t, srv, "metric", "list", "-o", format)
		require.NoError(t, err, format)
		assert.Contains(t, out, "materialized", format)
		assert.NotContains(t, out, "MATERIALIZED", format)
	}
}

func TestMetricApplyAndDelete(t *testing.T) {
	var reqs []string
	srv := metricHub(t, 200, `{"name":"revenue","definitionVersion":4}`, &reqs)
	f := filepath.Join(t.TempDir(), "m.yaml")
	require.NoError(t, os.WriteFile(f, []byte("kind: Metric\n"), 0o600))
	out, _, err := runLm(t, srv, "metric", "apply", "-f", f)
	require.NoError(t, err)
	assert.Equal(t, "Applied metric \"revenue\" (definition version 4)\n", out)

	srv2 := metricHub(t, 204, ``, &reqs)
	out, _, err = runLm(t, srv2, "metric", "delete", "revenue")
	require.NoError(t, err)
	assert.Equal(t, "metric revenue deleted\n", out)
	assert.Equal(t, []string{"POST /api/metrics/apply", "DELETE /api/metrics/revenue"}, reqs)
}

// #2474: a unit the hub reads as a near miss is said on stderr, one warning: line each; the apply is done. Under
// -o json nothing is said twice: the body a script reads carries them.
func TestMetricApply_saysTheHubsWarnings(t *testing.T) {
	var reqs []string
	warning := `spec.measures.weight.unit: unit \"Kg\" is not one the hub knows; did you mean \"kg\"?`
	srv := metricHub(t, 200, `{"name":"stock","definitionVersion":1,"warnings":["`+warning+`"]}`, &reqs)
	f := filepath.Join(t.TempDir(), "m.yaml")
	require.NoError(t, os.WriteFile(f, []byte("kind: Metric\n"), 0o600))

	out, errOut, err := runLm(t, srv, "metric", "apply", "-f", f)
	require.NoError(t, err)
	assert.Equal(t, "Applied metric \"stock\" (definition version 1)\n", out)
	assert.Equal(t, "warning: spec.measures.weight.unit: unit \"Kg\" is not one the hub knows; did you mean \"kg\"?\n", errOut)

	out, errOut, err = runLm(t, srv, "metric", "apply", "-f", f, "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"warnings"`)
	assert.Empty(t, errOut)
}

// #2483: a metric declared in a unit its column does not hold, and the hub cannot convert into (#2507), is stored
// invalid — applied, served by nothing.
func TestMetricApply_saysAMetricStoredInvalid(t *testing.T) {
	var reqs []string
	reason := "spec.measures.w.unit: the measure declares L, and its column weight holds kg — kg is a mass and L a volume: one cannot become the other; the metric waits, invalid, until they agree"
	srv := metricHub(t, 200, `{"name":"stock","definitionVersion":2,"status":"invalid","invalidReason":"`+reason+`"}`, &reqs)
	f := filepath.Join(t.TempDir(), "m.yaml")
	require.NoError(t, os.WriteFile(f, []byte("kind: Metric\n"), 0o600))

	out, _, err := runLm(t, srv, "metric", "apply", "-f", f)
	require.NoError(t, err)
	assert.Equal(t, "Applied metric \"stock\" (definition version 2), stored invalid: "+reason+"\n", out)
}

func TestMetric_refusesBlankOrPaddedArgumentsBeforeAnyRequest(t *testing.T) {
	var reqs []string
	srv := metricHub(t, 200, `{}`, &reqs)
	for _, name := range []string{"", "  ", " x", "x "} {
		for _, verb := range []string{"get", "delete"} {
			_, _, err := runLm(t, srv, "metric", verb, name)
			require.Error(t, err, "%s %q", verb, name)
			assert.Contains(t, err.Error(), "metric name")
		}
	}
	for _, f := range []string{"", "  ", " m.yaml"} {
		_, _, err := runLm(t, srv, "metric", "apply", "-f", f)
		require.Error(t, err, "apply -f %q", f)
		assert.Contains(t, err.Error(), "-f")
	}
	assert.Empty(t, reqs)
}

// The hub's name rule, mirrored: a name it could never store is refused before any request, never echoed raw.
func TestMetric_refusesANameTheHubCouldNeverStoreBeforeAnyRequest(t *testing.T) {
	var reqs []string
	srv := metricHub(t, 204, ``, &reqs)
	for _, name := range []string{"Revenue", strings.Repeat("r", 41), "apply", "re\x1b[2Jvenue"} {
		for _, verb := range []string{"get", "delete"} {
			out, _, err := runLm(t, srv, "metric", verb, name)
			require.Error(t, err, "%s %q", verb, name)
			assert.Contains(t, err.Error(), "metric name")
			assert.NotContains(t, out, "\x1b")
		}
	}
	assert.Empty(t, reqs)
}

func TestMetric_hubRefusalsArePrintedThroughTheErrorPath(t *testing.T) {
	for _, status := range []int{400, 403, 404, 409, 503} {
		srv := metricHub(t, status, `{"error":"the hub says no"}`, nil)
		out, _, err := runLm(t, srv, "metric", "get", "revenue")
		require.Error(t, err)
		assert.Contains(t, err.Error(), strconv.Itoa(status))
		assert.Contains(t, err.Error(), "the hub says no")
		assert.Empty(t, out)
	}
}

func TestMetricGet_hubTextNeverForgesLines(t *testing.T) {
	body := `{"name":"r","title":"Rev\nFORGED title","definition":{"measures":[{"column":"to\ntal","unit":"E\rUR","definition":"d"}]},
		"columns":["to\ntal"],"rows":[{"to\ntal":1}],"truncated":false,"dataAsOf":"2026\nFORGED asof","definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	for _, l := range strings.Split(out, "\n") {
		assert.False(t, strings.HasPrefix(l, "FORGED"), "forged line %q in:\n%s", l, out)
	}
	assert.NotContains(t, out, "\r")
}

func TestMetricGet_printsTheAcrossEntries(t *testing.T) {
	body := `{"name":"products_abc","title":"P","definition":{"measures":[{"column":"order_value","unit":"EUR","definition":"sum(amount) over the Order rows"}],
		"across":[
		{"entry":"weight","definition":"share(order_value) over every group","columns":[{"column":"weight","unit":"%","role":"value","meaning":"share"}]},
		{"entry":"abc_class","definition":"pareto(order_value, bounds [80, 95], labels [A, B, C]) over every group, prior mass, null and \u2264 0 unclassified",
		 "labels":["A","B","C"],"columns":[{"column":"abc_class","unit":null,"role":"label","meaning":"class"},{"column":"abc_class_share","unit":"%","role":"value","meaning":"share"},{"column":"abc_class_count","unit":null,"role":"value","meaning":"n"}]}]},
		"columns":["code","order_value"],"rows":[{"code":"A1","order_value":1}],"truncated":false,"definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "products_abc")
	require.NoError(t, err)
	measure := strings.Index(out, "  order_value = sum(amount) over the Order rows")
	entry := strings.Index(out, "  abc_class = pareto(order_value, bounds [80, 95], labels [A, B, C]) over every group, prior mass, null and \u2264 0 unclassified\n")
	assert.True(t, measure >= 0 && entry > measure, "order wrong:\n%s", out)
	assert.Contains(t, out, "  weight = share(order_value) over every group\n")
	assert.Contains(t, out, "  abc_class_share: %\n")
	assert.NotContains(t, out, "  abc_class_count:")
	assert.NotContains(t, out, "  abc_class:")
}

func TestMetricGet_structuredOutputKeepsEveryAcrossKey(t *testing.T) {
	body := `{"name":"r","title":"R","definition":{"measures":[],"across":[{"entry":"abc_class","definition":"pareto(v)",
		"within":["warehouse"],"labels":["A","B"],"columns":[{"column":"abc_class","unit":null,"role":"label","meaning":"class"}]}]},
		"columns":[],"rows":[],"truncated":false,"definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	for _, format := range []string{"json", "yaml"} {
		out, _, err := runLm(t, srv, "metric", "get", "r", "-o", format)
		require.NoError(t, err)
		for _, key := range []string{"within", "warehouse", "labels", "role", "label", "meaning"} {
			assert.Contains(t, out, key, "-o %s lost %q:\n%s", format, key, out)
		}
	}
}

func TestMetricGet_acrossTextNeverForgesLines(t *testing.T) {
	body := `{"name":"r","title":"R","definition":{"measures":[],"across":[{"entry":"e\nFORGED entry","definition":"d\n  forged",
		"columns":[{"column":"c\nFORGED col","unit":"%\rX"}]}]},"columns":[],"rows":[],"truncated":false,"definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	for _, l := range strings.Split(out, "\n") {
		assert.False(t, strings.HasPrefix(l, "FORGED") || strings.HasPrefix(l, "  forged"), "forged line %q in:\n%s", l, out)
	}
	assert.NotContains(t, out, "\r")
}

func TestMetricGet_overTimePrintsItsWindowAndCoverage(t *testing.T) {
	body := `{"name":"demand","title":"D","definition":{"measures":[{"column":"quantite","unit":"u","definition":"sum(quantite)"}],
		"overTime":[{"entry":"demande","of":"quantite","period":{"unit":"week","column":"ordered_on","zone":"Europe/Paris"},"horizon":12,
		 "definition":"series of quantite by week of ordered_on (Europe/Paris): the 12 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0",
		 "columns":[{"column":"demande_mean","unit":"u","role":"statistic","meaning":"m"},{"column":"demande_stddev","unit":"u","role":"statistic","meaning":"s"},
		  {"column":"demande_period_end","unit":null,"role":"proof","meaning":"e"}]}]},
		"columns":["article","quantite","demande_mean"],"rows":[{"article":"A","quantite":1,"demande_mean":2}],"truncated":false,
		"dataAsOf":"2026-11-25T10:00:00Z","definitionVersion":1,
		"materialization":{"state":"current","computedAt":"2026-11-25T10:05:00Z","coverageAsOf":"2026-11-25T10:00:00Z"}}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "demand")
	require.NoError(t, err)
	measure := strings.Index(out, "  quantite = sum(quantite)\n")
	entry := strings.Index(out, "  demande = series of quantite by week of ordered_on (Europe/Paris): the 12 complete weeks before the sources' coverage, from the group's first week, a week with no row counting 0\n")
	assert.True(t, measure >= 0 && entry > measure, "order wrong:\n%s", out)
	assert.Contains(t, out, "  demande_mean: u\n")
	assert.Contains(t, out, "  demande_stddev: u\n")
	assert.NotContains(t, out, "  demande_period_end:")
	assert.Contains(t, out, "  computed 2026-11-25T10:05:00Z\n  coverage 2026-11-25T10:00:00Z\n")
}

func TestMetricGet_structuredOutputKeepsEveryOverTimeKey(t *testing.T) {
	body := `{"name":"r","title":"R","definition":{"measures":[],"overTime":[{"entry":"xyz","of":"q","labels":["X","Y","Z"],
		"period":{"unit":"week","column":"d","zone":"UTC"},"horizon":12,"definition":"d",
		"columns":[{"column":"xyz","unit":null,"role":"class","meaning":"the regularity"},
		 {"column":"xyz_period_count","unit":null,"role":"proof","meaning":"periods","explainsUnclassified":true}]}]},
		"columns":[],"rows":[],"truncated":false,"definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	for _, format := range []string{"json", "yaml"} {
		out, _, err := runLm(t, srv, "metric", "get", "r", "-o", format)
		require.NoError(t, err)
		for _, key := range []string{"labels", "class", "regularity", "horizon", "zone", "explainsUnclassified"} {
			assert.Contains(t, out, key, "-o %s lost %q:\n%s", format, key, out)
		}
	}
}

// A periods entry comes back whole under -o json and yaml (#2304): its rule's parts, its formulas and each side's
// measure, as the hub sent them.
func TestMetricGet_structuredOutputKeepsEveryPeriodsKey(t *testing.T) {
	periods := `[{"entry":"trimestre","on":"date_piece","period":"quarter","compare":"complete","span":4,"zone":"Europe/Paris",
		"definition":"over date_piece, the last 4 complete quarters against the 4 complete quarters before (Europe/Paris)",
		"formulas":[{"column":"trimestre_croissance","unit":"%","expression":"formula(trimestre_ca_current - trimestre_ca_previous)",
		 "definition":"formula(trimestre_ca_current - trimestre_ca_previous), by famille","reads":["trimestre_ca_current","trimestre_ca_previous"]}],
		"columns":[{"column":"trimestre_ca_current","unit":"EUR","role":"current","of":"ca","meaning":"ca over the current window"},
		 {"column":"trimestre_croissance","unit":"%","role":"formula","meaning":"the entry's formula"},
		 {"column":"trimestre_current_start","role":"bound","meaning":"the first day of the current window"}]}]`
	srv := metricHub(t, 200, `{"name":"r","title":"R","definition":{"measures":[],"periods":`+periods+`},
		"columns":[],"rows":[],"truncated":false,"definitionVersion":1}`, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r", "-o", "json")
	require.NoError(t, err)
	var got struct {
		Definition struct {
			Periods json.RawMessage `json:"periods"`
		} `json:"definition"`
	}
	require.NoError(t, json.Unmarshal([]byte(out), &got))
	assert.JSONEq(t, periods, string(got.Definition.Periods))

	out, _, err = runLm(t, srv, "metric", "get", "r", "-o", "yaml")
	require.NoError(t, err)
	// "on" is quoted: YAML 1.1 reads a bare on as a boolean
	for _, key := range []string{`"on": date_piece`, "period: quarter", "compare: complete", "span: 4", "zone: Europe/Paris",
		"expression: formula(", "reads:", "of: ca"} {
		assert.Contains(t, out, key, "-o yaml lost %q:\n%s", key, out)
	}
}

func TestMetricGet_overTimeTextNeverForgesLines(t *testing.T) {
	body := `{"name":"r","title":"R","definition":{"measures":[],"overTime":[{"entry":"e\nFORGED entry","definition":"d\n  forged",
		"columns":[{"column":"c\nFORGED col","unit":"%\rX"}]}]},"columns":[],"rows":[],"truncated":false,"definitionVersion":1,
		"materialization":{"state":"current","computedAt":"2026-11-25T10:05:00Z","coverageAsOf":"x\nFORGED coverage"}}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	for _, l := range strings.Split(out, "\n") {
		assert.False(t, strings.HasPrefix(l, "FORGED") || strings.HasPrefix(l, "  forged"), "forged line %q in:\n%s", l, out)
	}
	assert.NotContains(t, out, "\r")
}

func periodsBody(rows string) string {
	return `{"name":"rev","title":"R","definition":{"measures":[],"periods":[{"entry":"trimestre","on":"ordered_on","period":"quarter","compare":"to_date","span":1,"zone":"Europe/Paris",
		"definition":"quarter to date against the previous quarter to the same day (Europe/Paris)","formulas":[],"columns":[]}]},
		"columns":["article","trimestre_current_start"],"rows":` + rows + `,"truncated":false,"definitionVersion":1}`
}

func TestMetricGet_periodsPrintsItsWindows(t *testing.T) {
	srv := metricHub(t, 200, periodsBody(`[{"article":"A","trimestre_current_start":"2026-10-01","trimestre_current_end":"2026-12-08",
		"trimestre_previous_start":"2026-07-01","trimestre_previous_end":"2026-09-08","trimestre_days":68},{"article":"B","trimestre_days":9}]`), nil)
	out, _, err := runLm(t, srv, "metric", "get", "rev")
	require.NoError(t, err)
	rule := strings.Index(out, "  trimestre = quarter to date against the previous quarter to the same day (Europe/Paris)\n")
	window := strings.Index(out, "  trimestre: current [2026-10-01, 2026-12-08), previous [2026-07-01, 2026-09-08), 68 complete days\n")
	assert.True(t, rule >= 0 && window > rule, "order wrong:\n%s", out)
}

func TestMetricGet_periodsPrintsItsUnits(t *testing.T) {
	body := `{"name":"rev","title":"R","definition":{"measures":[{"column":"ca","unit":"EUR","definition":"sum(montant)"}],
		"periods":[{"entry":"trimestre","definition":"d","columns":[
		 {"column":"trimestre_ca_current","unit":"EUR","role":"current","meaning":"m"},
		 {"column":"trimestre_ca_previous","unit":"EUR","role":"previous","meaning":"m"},
		 {"column":"trimestre_croissance_ca","unit":"%","role":"formula","meaning":"m"},
		 {"column":"trimestre_days","unit":"days","role":"days","meaning":"m"}]}]},
		"columns":[],"rows":[],"truncated":false,"definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "rev")
	require.NoError(t, err)
	assert.Contains(t, out, "  ca: EUR\n  trimestre_ca_current: EUR\n  trimestre_ca_previous: EUR\n  trimestre_croissance_ca: %\n  trimestre_days: days\n  ca = sum(montant)\n")
}

func TestMetricGet_periodsOneCompleteDay(t *testing.T) {
	srv := metricHub(t, 200, periodsBody(`[{"trimestre_current_start":"2026-12-07","trimestre_current_end":"2026-12-08",
		"trimestre_previous_start":"2026-09-07","trimestre_previous_end":"2026-09-08","trimestre_days":1}]`), nil)
	out, _, err := runLm(t, srv, "metric", "get", "rev")
	require.NoError(t, err)
	assert.Contains(t, out, ", 1 complete day\n")
}

func TestMetricGet_periodsNoWindowWithoutBounds(t *testing.T) {
	for _, rows := range []string{`[]`, `[{"trimestre_current_start":null,"trimestre_current_end":null,"trimestre_previous_start":null,"trimestre_previous_end":null,"trimestre_days":null}]`} {
		srv := metricHub(t, 200, periodsBody(rows), nil)
		out, _, err := runLm(t, srv, "metric", "get", "rev")
		require.NoError(t, err)
		assert.Contains(t, out, "  trimestre = quarter to date")
		assert.NotContains(t, out, "  trimestre: current")
	}
}

func TestMetricGet_periodsTextNeverForgesLines(t *testing.T) {
	body := `{"name":"r","title":"R","definition":{"measures":[],"periods":[{"entry":"e\nFORGED entry","definition":"d\n  forged",
		"columns":[{"column":"c\nFORGED col","unit":"%\rX"}]}]},
		"columns":["e\nFORGED entry_current_start"],"rows":[{"e\nFORGED entry_current_start":"a\nFORGED a","e\nFORGED entry_current_end":"b\rX",
		"e\nFORGED entry_previous_start":"c\nFORGED c","e\nFORGED entry_previous_end":"d\nFORGED d","e\nFORGED entry_days":"3\nFORGED n"}],
		"truncated":false,"definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	for _, l := range strings.Split(out, "\n") {
		assert.False(t, strings.HasPrefix(l, "FORGED") || strings.HasPrefix(l, "  forged"), "forged line %q in:\n%s", l, out)
	}
	assert.NotContains(t, out, "\r")
}

func TestPrintMetricDurations(t *testing.T) {
	rule := "days from promis_le to recu_le (Europe/Paris), an open line counted to the sources' coverage"
	srv := metricHub(t, 200, `{"name":"r","title":"R","definition":{"measures":[{"column":"jours","unit":"days","definition":"sum(retard)"}],
		"durations":[{"name":"retard","from":"promis_le","to":"recu_le","open":"coverage","zone":"Europe/Paris","definition":"`+rule+`"},
		{"name":"delai","from":"commande_le","to":"promis_le","open":"empty","zone":"Europe/Paris","definition":"days from commande_le to promis_le (Europe/Paris), an open line left empty"}]},
		"columns":[],"rows":[],"truncated":false,"definitionVersion":1}`, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	measure, first, second := strings.Index(out, "  jours = sum(retard)"), strings.Index(out, "  retard = "+rule), strings.Index(out, "  delai = days from commande_le")
	assert.True(t, measure >= 0 && first > measure && second > first, "order wrong:\n%s", out)

	out, _, err = runLm(t, srv, "metric", "get", "r", "-o", "json")
	require.NoError(t, err)
	assert.Contains(t, out, `"open": "coverage"`)

	// a name or a rule carrying a line break stays on its one line
	srv = metricHub(t, 200, `{"name":"r","title":"R","definition":{"measures":[],
		"durations":[{"name":"retard\nFORGED name","definition":"days from a to b\r\n  forged = rule"}]},
		"columns":[],"rows":[],"truncated":false,"definitionVersion":1}`, nil)
	out, _, err = runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	for _, l := range strings.Split(out, "\n") {
		assert.False(t, strings.HasPrefix(l, "FORGED") || strings.HasPrefix(l, "  forged"), "forged line %q in:\n%s", l, out)
	}
	assert.NotContains(t, out, "\r")
	assert.Equal(t, 1, strings.Count(out, "  retard"), out)
}

func TestMetricGet_printsNumbersExactly(t *testing.T) {
	body := `{"name":"r","title":"R","definition":{"measures":[]},"columns":["a","b","c"],
		"rows":[{"a":12345678901234567.89,"b":1000000,"c":123456789012345678}],"truncated":false,"definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	assert.Contains(t, out, "12345678901234567.89")
	assert.Contains(t, out, "1000000")
	assert.Contains(t, out, "123456789012345678")
	assert.NotContains(t, out, "e+")
}

func TestMetricGet_noRowsStillPrintsHeadersUnitsAndDataAsOf(t *testing.T) {
	body := `{"name":"r","title":"R","definition":{"measures":[{"column":"total","unit":"EUR","definition":"d"}]},
		"columns":["month","total"],"rows":[],"truncated":false,"dataAsOf":"2026-11-22T04:00:00Z","definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	assert.Contains(t, out, "MONTH  TOTAL\n")
	assert.Contains(t, out, "  total: EUR\n")
	assert.Contains(t, out, "  data as of: 2026-11-22T04:00:00Z (oldest source)\n")
}

func TestMetricGet_truncationTextIsPinned(t *testing.T) {
	srv := metricHub(t, 200, fmt.Sprintf(metricGetBody, true, `null`), nil)
	out, _, err := runLm(t, srv, "metric", "get", "revenue")
	require.NoError(t, err)
	assert.Contains(t, out, "  truncated: first 2 rows shown; more exist\n")
	assert.NotContains(t, out, "data as of")
}

func TestMetricGet_printsAnyOtherValueAsItsJSON(t *testing.T) {
	body := `{"name":"r","title":"R","definition":{"measures":[]},"columns":["a","b"],
		"rows":[{"a":true,"b":{"x":"<&>","n":1.50}}],"truncated":false,"definitionVersion":1}`
	srv := metricHub(t, 200, body, nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	assert.Contains(t, out, `true  {"n":1.50,"x":"<&>"}`)
}

// metricStateBody is a materialised metric's answer: one row, with the given materialization object spliced in.
func metricStateBody(materialization string) string {
	return `{"name":"r","title":"R","definition":{"measures":[]},"columns":["a"],"rows":[{"a":1}],"truncated":false,` +
		`"dataAsOf":"2026-11-22T04:00:00Z","definitionVersion":1,"materialization":` + materialization + `}`
}

func TestMetricGet_saysAMaterialisedMetricsState(t *testing.T) {
	cases := []struct {
		name, materialization string
		want, notWant         []string
	}{
		{"current", `{"state":"current","computedAt":"2026-11-22T04:01:00Z"}`,
			[]string{"  computed 2026-11-22T04:01:00Z\n"}, []string{"refreshing", "last error"}},
		{"refreshing", `{"state":"refreshing","computedAt":"2026-11-22T04:01:00Z","since":"2026-11-23T01:00:00Z"}`,
			[]string{"  computed 2026-11-22T04:01:00Z, refreshing since 2026-11-23T01:00:00Z\n"}, []string{"last error"}},
		{"refreshing with an error", `{"state":"refreshing","computedAt":"c","since":"s","lastError":"view build failed"}`,
			[]string{"  computed c, refreshing since s\n", "  last error: view build failed\n"}, nil},
		{"refreshing without since", `{"state":"refreshing","computedAt":"c"}`,
			[]string{"  computed c, refreshing\n"}, []string{"since"}},
		{"refreshing with an empty since", `{"state":"refreshing","computedAt":"c","since":""}`,
			[]string{"  computed c, refreshing\n"}, []string{"since"}},
		{"refreshing with a blank since", `{"state":"refreshing","computedAt":"c","since":"  "}`,
			[]string{"  computed c, refreshing\n"}, []string{"since"}},
		{"padded dates and error", `{"state":"refreshing","computedAt":" c ","since":" s ","lastError":" e "}`,
			[]string{"  computed c, refreshing since s\n", "  last error: e\n"}, nil},
		{"what the entity left out", `{"state":"current","computedAt":"c","leftOut":[{"table":"connector.t_a","rows":3,"accepted":true},` +
			`{"table":"connector.t_b","rows":1,"accepted":false},{"rows":2,"accepted":false},{"column":"weight","rows":1,"accepted":false}]}`,
			[]string{"  left out: 3 rows of connector.t_a without a key (accepted)\n", "  left out: 1 row of connector.t_b without a key\n",
				"  left out: 2 rows of a source without a key\n", "  left out: 1 row with a unit the hub does not know in weight\n"}, nil},
		{"current with an empty error", `{"state":"current","computedAt":"c","lastError":""}`,
			[]string{"  computed c\n"}, []string{"last error"}},
		{"current with a blank error", `{"state":"current","computedAt":"c","lastError":"  "}`,
			[]string{"  computed c\n"}, []string{"last error"}},
		{"current with a blank computedAt", `{"state":"current","computedAt":"  "}`,
			nil, []string{"  computed", "last error"}},
		{"current without computedAt", `{"state":"current","computedAt":""}`,
			nil, []string{"  computed", "last error"}},
		{"no state at all", `{}`, nil, []string{"  computed", "refreshing", "last error"}},
		{"live metric", `null`, nil, []string{"  computed", "refreshing", "last error"}},
		{"forged lines", `{"state":"current","computedAt":"c\nFORGED","lastError":"e\nFORGED"}`, nil, []string{"\nFORGED"}},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			srv := metricHub(t, 200, metricStateBody(c.materialization), nil)
			out, _, err := runLm(t, srv, "metric", "get", "r")
			require.NoError(t, err)
			for _, w := range c.want {
				assert.Contains(t, out, w)
			}
			for _, w := range c.notWant {
				assert.NotContains(t, out, w)
			}
		})
	}
}

// A live metric's date and a current one's are what the oldest source attests (#2343). A refreshing one's is that date
// as the result it serves holds it (#2156, #2168), which may be older than what the sources attest now.
func TestMetricGetDataAsOfSuffixFollowsTheState(t *testing.T) {
	cases := []struct{ name, materialization, want, notWant string }{
		{"live", `null`, "  data as of: 2026-11-22T04:00:00Z (oldest source)\n", "served"},
		{"current", `{"state":"current","computedAt":"c"}`,
			"  data as of: 2026-11-22T04:00:00Z (oldest source)\n", "served"},
		{"refreshing", `{"state":"refreshing","computedAt":"c","since":"s"}`,
			"  data as of: 2026-11-22T04:00:00Z (oldest source, as served)\n", "(oldest source)"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			srv := metricHub(t, 200, metricStateBody(c.materialization), nil)
			out, _, err := runLm(t, srv, "metric", "get", "r")
			require.NoError(t, err)
			assert.Contains(t, out, c.want)
			assert.NotContains(t, out, c.notWant)
		})
	}
}

// #2400: the source holding the date replaces "oldest source" in the parenthesis when the hub names it, a refreshing
// metric's still said as served.
func TestMetricGetNamesTheSourceHoldingTheDate(t *testing.T) {
	held := `,"dataAsOfHeldBy":{"connector":"product_reference","endpoint":"list"}}`
	cases := []struct{ name, materialization, want string }{
		{"live", `null`, "  data as of: 2026-11-22T04:00:00Z (held by product_reference/list)\n"},
		{"refreshing", `{"state":"refreshing","computedAt":"c","since":"s"}`,
			"  data as of: 2026-11-22T04:00:00Z (held by product_reference/list, as served)\n"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			body := strings.TrimSuffix(metricStateBody(c.materialization), "}") + held
			srv := metricHub(t, 200, body, nil)
			out, _, err := runLm(t, srv, "metric", "get", "r")
			require.NoError(t, err)
			assert.Contains(t, out, c.want)
			assert.NotContains(t, out, "oldest source")
		})
	}
}

func TestMetricGet_computedLineSitsAfterTheDefinition(t *testing.T) {
	srv := metricHub(t, 200, metricStateBody(`{"state":"current","computedAt":"C"}`), nil)
	out, _, err := runLm(t, srv, "metric", "get", "r")
	require.NoError(t, err)
	assert.Less(t, strings.Index(out, "data as of"), strings.Index(out, "  computed C"), out)
}

func TestMetricGet_notComputedYetIsAMessageNotAnAPIError(t *testing.T) {
	cases := []struct{ name, body, want string }{
		{"with since", `{"error":"metric not computed yet","since":"2026-11-23T01:00:00Z"}`,
			"metric r is not computed yet (since 2026-11-23T01:00:00Z) — retry in a moment"},
		{"without since", `{"error":"metric not computed yet"}`, "metric r is not computed yet — retry in a moment"},
		{"empty since", `{"error":"metric not computed yet","since":""}`, "metric r is not computed yet — retry in a moment"},
		{"blank since", `{"error":"metric not computed yet","since":"  "}`, "metric r is not computed yet — retry in a moment"},
		{"forged since", `{"error":"metric not computed yet","since":"a\nFORGED"}`, ""},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			srv := metricHub(t, 503, c.body, nil)
			out, _, err := runLm(t, srv, "metric", "get", "r")
			require.Error(t, err)
			assert.Empty(t, out)
			if c.want != "" {
				assert.Equal(t, c.want, err.Error())
			}
			assert.NotContains(t, err.Error(), "\nFORGED")
		})
	}
}

func TestMetricGet_otherUnavailableBodiesStayAPIErrors(t *testing.T) {
	for _, body := range []string{`{"error":"ask closed"}`, `{"error":""}`, `not json`, ``} {
		srv := metricHub(t, 503, body, nil)
		_, _, err := runLm(t, srv, "metric", "get", "r")
		require.Error(t, err)
		assert.Contains(t, err.Error(), "API error 503")
	}
}

func TestMetricList_materializedColumn(t *testing.T) {
	srv := metricHub(t, 200, `[{"name":"a","title":"A","entity":"E","scope":"s","status":"valid","materialized":true},
		{"name":"b","title":"B","entity":"E","scope":"s","status":"valid","materialized":false},
		{"name":"c","title":"C","entity":"E","scope":"s","status":"","materialized":false}]`, nil)
	out, _, err := runLm(t, srv, "metric", "list")
	require.NoError(t, err)
	lines := strings.Split(strings.TrimRight(out, "\n"), "\n")
	require.Len(t, lines, 4)
	for _, l := range lines {
		assert.Equal(t, strings.TrimRight(l, " "), l, "a line ends in a space")
	}
	col := strings.Index(lines[0], "MATERIALIZED")
	require.GreaterOrEqual(t, col, 0)
	assert.Equal(t, "yes", strings.Fields(lines[1][col:])[0])
	assert.Equal(t, "yes", lines[1][col:col+3])
	assert.NotContains(t, lines[2], "yes")
	assert.True(t, strings.HasSuffix(lines[3], "s"), lines[3])
}

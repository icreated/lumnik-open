package output

import (
	"bytes"
	"strings"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/textsafe"
)

type row struct {
	Name   string
	Status string
}

func TestPrint_Table(t *testing.T) {
	buf := new(bytes.Buffer)
	rows := []row{{"a", "Running"}, {"bb", "Failed"}}
	err := Print(buf, "table", []string{"NAME", "STATUS"}, rows, func(r row) []string {
		return []string{r.Name, r.Status}
	})
	if err != nil {
		t.Fatal(err)
	}
	s := buf.String()
	if !strings.Contains(s, "NAME") || !strings.Contains(s, "Running") {
		t.Errorf("unexpected table output: %s", s)
	}
}

func TestPrint_JSON(t *testing.T) {
	buf := new(bytes.Buffer)
	rows := []row{{"a", "ok"}}
	err := Print(buf, "json", []string{"NAME", "STATUS"}, rows, nil)
	if err != nil {
		t.Fatal(err)
	}
	s := buf.String()
	if !strings.Contains(s, `"Name"`) || !strings.Contains(s, `"a"`) {
		t.Errorf("unexpected json: %s", s)
	}
}

func TestPrint_YAML(t *testing.T) {
	buf := new(bytes.Buffer)
	rows := []row{{"a", "ok"}}
	err := Print(buf, "yaml", []string{"NAME", "STATUS"}, rows, nil)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(buf.String(), "Name: a") {
		t.Errorf("unexpected yaml: %s", buf.String())
	}
}

// -o yaml names a key the way -o json does, in the same order: a struct carries json tags only, and
// yaml would otherwise lower-case the Go field name (cellErrors became cellerrors).
func TestYAML_usesTheJSONKeyNamesAndOrder(t *testing.T) {
	type run struct {
		RecordsIn  int64   `json:"recordsIn"`
		CellErrors int64   `json:"cellErrors"`
		Note       string  `json:"note,omitempty"`
		Flag       string  `json:"flag"`
		Ratio      float64 `json:"ratio"`
		EndedAt    *string `json:"endedAt"`
		SQL        string  `json:"sql"`
	}
	r := run{RecordsIn: 1000000, CellErrors: 2, Flag: "yes", Ratio: 0.5, SQL: "a <> 1\nb"}
	for name, c := range map[string]struct {
		print func(*bytes.Buffer) error
		want  string
	}{
		"Print": {func(b *bytes.Buffer) error { return Print(b, "yaml", nil, []run{r}, nil) },
			"- recordsIn: 1000000\n  cellErrors: 2\n  flag: \"yes\"\n  ratio: 0.5\n  endedAt: null\n  sql: |-\n    a <> 1\n    b\n"},
		"PrintObject": {func(b *bytes.Buffer) error { return PrintObject(b, "yaml", r) },
			"recordsIn: 1000000\ncellErrors: 2\nflag: \"yes\"\nratio: 0.5\nendedAt: null\nsql: |-\n    a <> 1\n    b\n"},
	} {
		buf := new(bytes.Buffer)
		if err := c.print(buf); err != nil {
			t.Fatal(err)
		}
		if got := buf.String(); got != c.want {
			t.Errorf("%s:\n%s\nwant:\n%s", name, got, c.want)
		}
	}
}

func TestPrint_UnknownFormat(t *testing.T) {
	if err := Print(new(bytes.Buffer), "xml", nil, []row{}, nil); err == nil {
		t.Error("expected error for unknown format")
	}
}

func TestPrint_jsonKeepsBidiRaw(t *testing.T) {
	var raw bytes.Buffer
	w := textsafe.NewWriter(&raw)
	rows := []row{{Name: "a" + string(rune(0x202E)) + "b", Status: "ok"}}
	if err := Print(w, "json", nil, rows, nil); err != nil {
		t.Fatal(err)
	}
	// machine contract: the bidi rune must survive byte-exact (NOT escaped)
	if !bytes.ContainsRune(raw.Bytes(), rune(0x202E)) {
		t.Fatalf("json output must stay raw, got %q", raw.String())
	}
}

func TestPrint_tableEscapesBidi(t *testing.T) {
	var raw bytes.Buffer
	w := textsafe.NewWriter(&raw)
	rows := []row{{Name: "a" + string(rune(0x202E)) + "b", Status: "ok"}}
	err := Print(w, "table", []string{"NAME", "STATUS"}, rows, func(r row) []string {
		return []string{r.Name, r.Status}
	})
	if err != nil {
		t.Fatal(err)
	}
	if bytes.ContainsRune(raw.Bytes(), rune(0x202E)) {
		t.Fatalf("table output must escape bidi, got %q", raw.String())
	}
	if !strings.Contains(raw.String(), "202E") {
		t.Fatalf("table output should contain escaped form, got %q", raw.String())
	}
}

// lm's JSON goes to a terminal or a script, never into an HTML page: & < > are written as they are, the way the hub
// sends them, not as &-style escapes (#1105 review). A SQL comparison must read `<>` in `-o json`.
func TestPrint_jsonWritesHTMLCharactersAsTheyAre(t *testing.T) {
	type doc struct {
		SQL string `json:"sql"`
	}
	for name, print := range map[string]func(*bytes.Buffer) error{
		"Print":       func(b *bytes.Buffer) error { return Print(b, "json", nil, []doc{{"a <> 'x' AND b >= 1 & c"}}, nil) },
		"PrintObject": func(b *bytes.Buffer) error { return PrintObject(b, "json", doc{"a <> 'x' AND b >= 1 & c"}) },
	} {
		buf := new(bytes.Buffer)
		if err := print(buf); err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(buf.String(), `"sql": "a <> 'x' AND b >= 1 & c"`) {
			t.Errorf("%s: %s", name, buf.String())
		}
	}
}

// A line break inside a cell is shown, not obeyed: one row stays one line and the columns after it
// stay under their headers (#1889). The machine formats keep the value exact.
func TestPrint_tableShowsALineBreakInACellInsteadOfObeyingIt(t *testing.T) {
	buf := new(bytes.Buffer)
	rows := []row{{"M-1103", "Broche révisée.\nPrévoir 2027.\r\nPince\t3 kN"}, {"M-1104", "ok"}}
	err := Print(buf, "table", []string{"NAME", "STATUS"}, rows, func(r row) []string {
		return []string{r.Name, r.Status}
	})
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSuffix(buf.String(), "\n"), "\n")
	if len(lines) != 3 {
		t.Fatalf("one header and two rows must stay three lines, got %d: %q", len(lines), buf.String())
	}
	if !strings.Contains(lines[1], `Broche révisée.\nPrévoir 2027.\r\nPince\t3 kN`) {
		t.Errorf("the break must be shown as an escape: %q", lines[1])
	}
}

func TestPrint_jsonKeepsALineBreakInACellExact(t *testing.T) {
	buf := new(bytes.Buffer)
	rows := []row{{"a", "x\ny"}}
	if err := Print(buf, "json", nil, rows, nil); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(buf.String(), `x\ny`) || strings.Contains(buf.String(), `x\\ny`) {
		t.Errorf("json must carry the real newline (as the JSON escape \\n): %q", buf.String())
	}
}

// #2150: each measure a metric's answer read is one line, the hub's text escaped as a cell; a disputed metric says so
// on each of its lines. lm ask and the TUI's :ask print these lines as they are.
func TestMetricLines(t *testing.T) {
	eur, blank := "EUR", "   "
	cases := []struct {
		name   string
		metric client.MetricCitation
		want   []string
	}{
		{"one line per measure, the unit when it has one",
			client.MetricCitation{Title: "Commandes en cours", Measures: []client.CitedMeasure{
				{Column: "open_amount", Unit: &eur, Definition: "sum(amount) where status~cours, by segment"},
				{Column: "open_orders", Definition: "count(rows) where status~cours, by segment"}}},
			[]string{"metric: Commandes en cours — sum(amount) where status~cours, by segment (EUR)",
				"metric: Commandes en cours — count(rows) where status~cours, by segment"}},
		{"a blank unit is no unit",
			client.MetricCitation{Title: "Open orders", Measures: []client.CitedMeasure{
				{Column: "total", Unit: &blank, Definition: "sum(amount)"}}},
			[]string{"metric: Open orders — sum(amount)"}},
		{"disputed, on each of its lines",
			client.MetricCitation{Title: "Open orders", Disputed: true, Measures: []client.CitedMeasure{
				{Column: "total", Unit: &eur, Definition: "sum(amount)"}, {Column: "n", Definition: "count(rows)"}}},
			[]string{"metric: Open orders — sum(amount) (EUR) (disputed)", "metric: Open orders — count(rows) (disputed)"}},
		{"read for its groups alone: cited by its title",
			client.MetricCitation{Title: "Open orders", Disputed: true},
			[]string{"metric: Open orders (disputed)"}},
		// #2319: the hub writes the window a periodic figure was cut at into the definition; the line carries it whole
		{"a periodic figure's window and coverage are on its line",
			client.MetricCitation{Title: "Sales", Measures: []client.CitedMeasure{
				{Column: "trimestre_ca_current", Unit: &eur, Definition: "the quarter to date; current [2026-10-01, 2026-11-25), previous [2026-07-01, 2026-08-25), 55 complete days, coverage 2026-11-25T10:00:00Z"}}},
			[]string{"metric: Sales — the quarter to date; current [2026-10-01, 2026-11-25), previous [2026-07-01, 2026-08-25), 55 complete days, coverage 2026-11-25T10:00:00Z (EUR)"}},
		{"a line break in the hub's text is shown, never obeyed",
			client.MetricCitation{Title: "Open\n  data as of: forged", Measures: []client.CitedMeasure{
				{Column: "total", Unit: ptr("E\nUR"), Definition: "sum(a)\r"}}},
			[]string{`metric: Open\n  data as of: forged — sum(a)\r (E\nUR)`}},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			if got := MetricLines(c.metric); strings.Join(got, "|") != strings.Join(c.want, "|") {
				t.Errorf("got %q, want %q", got, c.want)
			}
		})
	}
}

func ptr(s string) *string { return &s }

package output

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"strings"
	"text/tabwriter"

	"gopkg.in/yaml.v3"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/textsafe"
	"github.com/icreated/lumnik-open/lm/internal/types"
)

// RowCount says "1 row", "N rows": lm endpoint purge, the TUI's Del on :endpoints and the :ask
// headline count rows for the same human (#1183).
func RowCount(n int) string {
	if n == 1 {
		return "1 row"
	}
	return fmt.Sprintf("%d rows", n)
}

// ConnectorDeleteTakes says what a connector delete takes, from the hub's dry run: lm connector
// delete and the TUI's Del on :sources ask in the same words (#1218).
func ConnectorDeleteTakes(takes types.DeleteTakes) string {
	parts := make([]string, 0, len(takes.Tables)+2)
	for _, t := range takes.Tables {
		parts = append(parts, RowCount(t.Rows)+" of "+t.Table)
	}
	if takes.Credential != "" {
		parts = append(parts, "credential "+takes.Credential)
	}
	return strings.Join(append(parts, "its run history and RAG chunks"), ", ")
}

// RestConnectorType is the only connector_type the REST engine drives; `graphql` and `soap` are
// per-endpoint request shapes on it, not families of their own.
const RestConnectorType = "rest-generic"

// RequireRestConnector refuses a connector of another family BY NAME rather than by symptom: every
// other family lacks the connection blocks the REST engine composes a request from, so walking on
// would report "Unknown pagination kind: null" once per table and never mention the word jdbc.
// Shared by what reaches a REST source directly — test and probe, in lm and on the TUI's :endpoints.
func RequireRestConnector(typeID, named, gesture string) error {
	if typeID == RestConnectorType {
		return nil
	}
	return fmt.Errorf("%q is not a %s connector (type: %q) — %s", named, RestConnectorType, typeID, gesture)
}

// MetricLines cites each measure a metric's answer read (#2150): "metric: <title> — <definition> (<unit>)", the unit
// left out when it has none or a blank one; a metric read for its groups alone, by its title. A disputed metric says
// so on each of its lines, "(disputed)"; where the records are is the conflicts door's gesture, said once by each
// surface. Every field is the hub's text, escaped as a cell: lm ask and the TUI's :ask say it alike.
func MetricLines(m client.MetricCitation) []string {
	disputed := ""
	if m.Disputed {
		disputed = " (disputed)"
	}
	if len(m.Measures) == 0 {
		return []string{"metric: " + Cell(m.Title) + disputed}
	}
	lines := make([]string, 0, len(m.Measures))
	for _, measure := range m.Measures {
		line := "metric: " + Cell(m.Title) + " — " + Cell(measure.Definition)
		if measure.Unit != nil && strings.TrimSpace(*measure.Unit) != "" { // a blank unit is no unit
			line += " (" + Cell(*measure.Unit) + ")"
		}
		lines = append(lines, line+disputed)
	}
	return lines
}

// DisputedLines names the records an answer filtered on while a source disagrees with another (#874), as lm ask prints
// them and the TUI's :ask shows them; nil when there is none. more is the surface's own gesture, said when the hub cut
// the list.
func DisputedLines(disputed []client.Disputed, truncated bool, more string) []string {
	if len(disputed) == 0 {
		return nil
	}
	lines := []string{"disputed — a source disagrees on a value this answer filtered on:"}
	for _, d := range disputed {
		verdict := "counted"
		if !d.Counted {
			verdict = "not counted"
		}
		var sources []string
		for _, s := range d.Sources {
			sources = append(sources, Cell(s.Src+": "+s.Display()))
		}
		lines = append(lines, fmt.Sprintf("  %s  %s = '%s'  %s  %s", Cell(d.Key), Cell(d.Column), Cell(d.Matched), verdict,
			strings.Join(sources, " · ")))
	}
	if truncated {
		lines = append(lines, "  … and more — "+more)
	}
	return lines
}

// AsOfBasis is what a "data as of" date is, said in the parenthesis after it (#2343, #2400): what the oldest source
// attests — each source's newest file read, or the last time it was queried. The hub names that source to a caller who
// may read it, and then it is said instead of "oldest source". served: a refreshing metric's date, as the result it
// serves holds it, which may be older than what the sources attest now.
func AsOfBasis(held *client.HeldBy, served bool) string {
	basis := "oldest source"
	if h := HeldByText(held); h != "" {
		basis = "held by " + h
	}
	if served {
		basis += ", as served"
	}
	return basis
}

// HeldByText names the source holding a date as the hub named it: connector/endpoint, a connector alone, or
// "metric <name>" for a joined metric; "" when it named none.
func HeldByText(held *client.HeldBy) string {
	switch {
	case held == nil:
		return ""
	case held.Connector != "" && held.Endpoint != "":
		return Cell(held.Connector) + "/" + Cell(held.Endpoint)
	case held.Connector != "":
		return Cell(held.Connector)
	case held.Metric != "":
		return "metric " + Cell(held.Metric)
	}
	return ""
}

// cellEscapes shows a tab or a line break inside a cell instead of obeying it: a raw one cuts the row
// or moves the cell to the next column, and every column after it loses its header (#1889). Only the
// table is concerned; json and yaml keep the value exact.
var cellEscapes = strings.NewReplacer("\t", `\t`, "\n", `\n`, "\r", `\r`)

// Cell is a value ready for one cell of a human table or label list.
func Cell(s string) string { return cellEscapes.Replace(s) }

// Print renders items in the requested format.
//
// format: "table" | "json" | "yaml"
// headers: column titles (only used by "table"; row func MUST return len(headers) cells)
// rows: slice of any type — for table, the row func extracts columns
// toRow: extracts cells from a T for table output; nil for json/yaml
func Print[T any](w io.Writer, format string, headers []string, rows []T, toRow func(T) []string) error {
	switch format {
	case "table":
		if toRow == nil {
			return fmt.Errorf("table format requires a toRow function")
		}
		tw := tabwriter.NewWriter(w, 0, 0, 2, ' ', 0)
		for i, h := range headers {
			if i > 0 {
				_, _ = fmt.Fprint(tw, "\t")
			}
			_, _ = fmt.Fprint(tw, h)
		}
		_, _ = fmt.Fprintln(tw)
		for _, r := range rows {
			cells := toRow(r)
			for i, c := range cells {
				if i > 0 {
					_, _ = fmt.Fprint(tw, "\t")
				}
				_, _ = fmt.Fprint(tw, Cell(c))
			}
			_, _ = fmt.Fprintln(tw)
		}
		return tw.Flush()
	case "json":
		return encodeJSON(w, rows)
	case "yaml":
		return encodeYAML(w, rows)
	default:
		return fmt.Errorf("unknown output format: %s (want table|json|yaml)", format)
	}
}

// PrintObject renders ONE value in a machine format. It exists next to Print because a nested
// document — a schema card, tables inside a scope — is not a row table: flattening it to print it
// would drop exactly what a generator downstream reads.
//
// "table" is refused rather than approximated: the caller owns the human rendering, which is the
// only one that can decide what a page of nested data looks like.
func PrintObject(w io.Writer, format string, v any) error {
	switch format {
	case "json":
		return encodeJSON(w, v)
	case "yaml":
		return encodeYAML(w, v)
	default:
		return fmt.Errorf("unknown output format: %s (want json|yaml)", format)
	}
}

// encodeYAML writes v as YAML under the keys -o json prints, in the same order. The structs lm prints carry json tags
// only, and yaml would name a field after its lower-cased Go name (cellErrors as cellerrors). So v goes through JSON
// first; JSON is YAML, and parsing it as a node keeps the key order and each number's text as it is.
func encodeYAML(w io.Writer, v any) error {
	var buf bytes.Buffer
	enc := json.NewEncoder(&buf)
	enc.SetEscapeHTML(false)
	if err := enc.Encode(v); err != nil {
		return err
	}
	var doc yaml.Node
	if err := yaml.Unmarshal(buf.Bytes(), &doc); err != nil {
		return err
	}
	if err := yamlStyle(&doc); err != nil {
		return err
	}
	return yaml.NewEncoder(textsafe.Unwrap(w)).Encode(&doc)
}

// yamlStyle drops the JSON look the parser recorded (every string quoted, flow braces) and lets yaml style each node
// as it styles a Go value: a string is quoted only when it would read as another type ("true", "yes", "1").
func yamlStyle(n *yaml.Node) error {
	if n.Kind == yaml.ScalarNode && n.Tag == "!!str" {
		return n.Encode(n.Value)
	}
	n.Style = 0
	for _, c := range n.Content {
		if err := yamlStyle(c); err != nil {
			return err
		}
	}
	return nil
}

// encodeJSON writes v indented, byte for byte what it holds: lm's JSON goes to a terminal or a script, never into an
// HTML page, so & < > are not escaped (a `<>` in a SQL stays `<>`).
func encodeJSON(w io.Writer, v any) error {
	enc := json.NewEncoder(textsafe.Unwrap(w))
	enc.SetIndent("", "  ")
	enc.SetEscapeHTML(false)
	return enc.Encode(v)
}

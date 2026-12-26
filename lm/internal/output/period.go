package output

import (
	"bytes"
	"encoding/json"
	"fmt"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
)

// period is a closed period as `lm period get` reads it (#2302): every number kept raw, as the hub wrote it.
type period struct {
	Name   string `json:"name"`
	Scope  string `json:"scope"`
	Source struct {
		Kind string `json:"kind"`
		Name string `json:"name"`
	} `json:"source"`
	Tiers []struct {
		Name    string `json:"name"`
		Process string `json:"process"`
	} `json:"tiers"`
	DefaultTier string `json:"defaultTier"`
	Metrics     []struct {
		Name              string          `json:"name"`
		Title             *string         `json:"title"`
		Generation        json.RawMessage `json:"generation"`
		DefinitionVersion json.RawMessage `json:"definition_version"`
		AsOf              *string         `json:"as_of"`
	} `json:"metrics"`
	Freshness []struct {
		Table          string  `json:"table"`
		LastRunEndedAt *string `json:"last_run_ended_at"`
		RunInProgress  bool    `json:"run_in_progress"`
		CoverageAt     *string `json:"coverage_at"`
	} `json:"freshness"`
	ClosedAt   string  `json:"closedAt"`
	ClosedBy   *int64  `json:"closedBy"`
	Replaces   *string `json:"replaces"`
	ReplacedBy *string `json:"replacedBy"`
	Subjects   []struct {
		Subject    json.RawMessage   `json:"subject"`
		Tier       *string           `json:"tier"`
		Membership map[string]string `json:"membership"`
		Values     []struct {
			Column string          `json:"column"`
			Value  json.RawMessage `json:"value"`
			Unit   *string         `json:"unit"`
		} `json:"values"`
	} `json:"subjects"`
}

// PeriodDetail is a closed period as `lm period get` prints it: one labelled line per fact of the close, then one row
// per subject — its keys, its tier (`unresolved` when an unknown came before any tier it is in), its membership in each
// tier (in, out, ?), and each figure with its unit, `—` for an empty one. Never a float: a figure is printed as the hub
// wrote it.
func PeriodDetail(raw json.RawMessage) (string, error) {
	var p period
	if err := client.ReadAnswer("", raw, &p); err != nil {
		return "", err
	}
	var b strings.Builder
	line := func(label, value string) { fmt.Fprintf(&b, "%-11s%s\n", label, value) }
	line("PERIOD", Cell(p.Name))
	line("SCOPE", Cell(p.Scope))
	line("SOURCE", Cell(p.Source.Kind+" "+p.Source.Name))
	closed := HumanTimeStr(p.ClosedAt)
	if p.ClosedBy != nil {
		closed += fmt.Sprintf(" by %d", *p.ClosedBy)
	}
	line("CLOSED", closed)
	var tiers []string
	for _, t := range p.Tiers {
		tiers = append(tiers, Cell(t.Name+"="+t.Process))
	}
	line("TIERS", strings.Join(append(tiers, Cell(p.DefaultTier)), " > "))
	if p.Replaces != nil {
		line("REPLACES", Cell(*p.Replaces))
	}
	if p.ReplacedBy != nil {
		line("REPLACED", "by "+Cell(*p.ReplacedBy))
	}
	for _, m := range p.Metrics {
		title := m.Name
		if m.Title != nil && *m.Title != "" {
			title = *m.Title
		}
		text := fmt.Sprintf("%s · result %s · definition %s", Cell(title), rawText(m.Generation), rawText(m.DefinitionVersion))
		if m.AsOf != nil {
			text += " · as of " + HumanTimeStr(*m.AsOf)
		}
		line("METRIC", text)
	}
	for i, f := range p.Freshness {
		label := ""
		if i == 0 {
			label = "SOURCES"
		}
		text := Cell(f.Table) + ": "
		if f.LastRunEndedAt != nil {
			text += "last run ended " + HumanTimeStr(*f.LastRunEndedAt)
		} else {
			text += "no run landed"
		}
		if f.RunInProgress {
			text += ", running at the cut"
		}
		if f.CoverageAt != nil {
			text += ", covered to " + HumanTimeStr(*f.CoverageAt)
		}
		line(label, text)
	}
	b.WriteString("\n")
	if len(p.Subjects) == 0 {
		b.WriteString("no subject\n")
		return b.String(), nil
	}
	headers := []string{"SUBJECT", "TIER"}
	for _, t := range p.Tiers {
		headers = append(headers, strings.ToUpper(t.Name))
	}
	var columns []string
	seen := map[string]bool{}
	for _, s := range p.Subjects {
		for _, v := range s.Values {
			if !seen[v.Column] {
				seen[v.Column] = true
				columns = append(columns, v.Column)
			}
		}
	}
	for _, c := range columns {
		headers = append(headers, strings.ToUpper(c))
	}
	var rows [][]string
	for _, s := range p.Subjects {
		tier := "unresolved"
		if s.Tier != nil {
			tier = *s.Tier
		}
		row := []string{subjectText(s.Subject), Cell(tier)}
		for _, t := range p.Tiers {
			row = append(row, membership(s.Membership[t.Name]))
		}
		for _, c := range columns {
			cell := "—"
			for _, v := range s.Values {
				if v.Column == c && rawText(v.Value) != "—" {
					cell = withUnit(rawText(v.Value), v.Unit) // an empty figure is —, never — EUR
				}
			}
			row = append(row, cell)
		}
		rows = append(rows, row)
	}
	if err := Print(&b, "table", headers, rows, func(r []string) []string { return r }); err != nil {
		return "", err
	}
	return b.String(), nil
}

func membership(m string) string {
	switch m {
	case "INSIDE":
		return "in"
	case "OUTSIDE":
		return "out"
	default:
		return "?"
	}
}

// subjectText is a subject's key: its value alone when it has one key, else each key named (`org 7 · customer_code
// C-001`) — the stored subject is jsonb, whose keys come sorted by length, not in the match key's or the by's order, so
// bare values would not say which is which.
func subjectText(raw json.RawMessage) string {
	keys, values, ok := orderedRaw(raw)
	if !ok {
		return Cell(rawText(raw))
	}
	if len(keys) == 1 {
		return Cell(rawText(values[0]))
	}
	parts := make([]string, len(keys))
	for i := range keys {
		parts[i] = Cell(keys[i]) + " " + Cell(rawText(values[i]))
	}
	return strings.Join(parts, " · ")
}

// orderedRaw is an object's keys in the order written, with each value raw; on a member it cannot decode, the keys
// read so far. False when raw is not an object.
func orderedRaw(raw json.RawMessage) (keys []string, values []json.RawMessage, ok bool) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	if t, err := dec.Token(); err != nil || t != json.Delim('{') {
		return nil, nil, false
	}
	for dec.More() {
		k, err := dec.Token()
		name, isString := k.(string)
		var v json.RawMessage
		if err != nil || !isString || dec.Decode(&v) != nil {
			break
		}
		keys, values = append(keys, name), append(values, v)
	}
	return keys, values, true
}

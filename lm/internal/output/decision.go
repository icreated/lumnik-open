package output

import (
	"bytes"
	"encoding/json"
	"fmt"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
)

// DecisionDetail is one decision as `lm inbox get` prints it, and the TUI's :inbox pane (#2222): one labelled line per
// section, every word from the hub's answer. The why and the end come from the hub's reading; the metric, the group,
// the margin, since when and the disputed count from the evidence, each section read on its own — one of an
// unexpected shape is left out and the others are shown. A number is printed as the hub wrote it, never through a
// float.
func DecisionDetail(d client.InboxDetail) string {
	var b strings.Builder
	line := func(label, value string) { fmt.Fprintf(&b, "%-11s%s\n", label, value) }
	status := "open"
	if d.Acked {
		status = "acked"
	}
	line("DECISION", fmt.Sprintf("%d · %s · %s · %s", d.ID, Cell(d.Process), HumanTimeStr(d.OccurredAt), status))
	line("MESSAGE", Cell(d.Message))
	var evidence map[string]json.RawMessage // nil when the evidence is absent or not an object: every section skipped
	_ = json.Unmarshal(d.Evidence, &evidence)
	if m, ok := metricLine(evidence["metric"]); ok {
		line("METRIC", m)
	}
	if s, ok := subjectLine(evidence["subject"], evidence["metric"]); ok {
		line("SUBJECT", s)
	} else if d.EntityKey != "" {
		line("KEY", Cell(d.EntityKey))
	}
	var ends []string
	if d.Reading != nil {
		margin, hasMargin := marginOf(evidence["margin"])
		for i, c := range d.Reading.Conditions {
			label := ""
			if i == 0 {
				label = "WHY"
			}
			why := fmt.Sprintf("%s %s %s: %s", Cell(c.Column), c.Operator, operandText(c.Operand), withUnit(c.Value, c.Unit))
			if hasMargin && margin.Column == c.Column {
				why += ", " + rawText(margin.DistanceInside) + " inside"
			}
			if c.Definition != nil && strings.TrimSpace(*c.Definition) != "" {
				why += "  (" + Cell(*c.Definition) + ")"
			}
			line(label, why)
			ends = append(ends, endText(c))
		}
	}
	if since, ok := sinceLine(evidence["entered_since"]); ok {
		line("SINCE", since)
	}
	if len(ends) > 0 && d.Reading.EndsWhen == "any" { // one condition that stops holding is enough
		line("ENDS WHEN", strings.Join(ends, " or "))
	}
	if n, ok := numberText(evidence["disputed"]); ok {
		line("DISPUTED", n)
	}
	return b.String()
}

func metricLine(raw json.RawMessage) (string, bool) {
	var m struct {
		Name       string          `json:"name"`
		Title      *string         `json:"title"`
		Generation json.RawMessage `json:"generation"`
		AsOf       *string         `json:"as_of"`
	}
	if json.Unmarshal(raw, &m) != nil || !isNumber(m.Generation) {
		return "", false
	}
	name := m.Name
	if m.Title != nil && strings.TrimSpace(*m.Title) != "" {
		name = *m.Title
	}
	text := Cell(name) + " · result " + string(m.Generation)
	if m.AsOf != nil && *m.AsOf != "" {
		text += " · as of " + HumanTimeStr(*m.AsOf)
	}
	return text, true
}

// subjectLine is the group, its keys in the metric's by order (#2225): the stored subject is jsonb, whose keys come
// sorted by length.
func subjectLine(raw, metric json.RawMessage) (string, bool) {
	var row client.EntityRow
	if json.Unmarshal(raw, &row) != nil || len(row.Columns()) == 0 {
		return "", false
	}
	var m struct {
		By json.RawMessage `json:"by"`
	}
	_ = json.Unmarshal(metric, &m) // a metric that is not an object has no by: the order received
	keys := groupOrder(row.Columns(), m.By)
	parts := make([]string, 0, len(keys))
	for _, col := range keys {
		parts = append(parts, Cell(col)+" "+Cell(row.Cell(col)))
	}
	return strings.Join(parts, " · "), true
}

// groupOrder is the group's keys as the metric declares them: by's keys the subject holds, once each, then the
// subject's other keys in the order received. No by, or one that is not a list of strings, keeps the order received:
// an old or partial evidence never loses a key of its group.
func groupOrder(subject []string, by json.RawMessage) []string {
	var items []json.RawMessage
	if json.Unmarshal(by, &items) != nil {
		return subject
	}
	declared := make([]string, 0, len(items))
	for _, item := range items {
		var key string // a JSON string only: Go would read a null as "" without an error, where the PWA refuses it
		if t := bytes.TrimSpace(item); len(t) == 0 || t[0] != '"' || json.Unmarshal(t, &key) != nil {
			return subject
		}
		declared = append(declared, key)
	}
	held := make(map[string]bool, len(subject))
	for _, k := range subject {
		held[k] = true
	}
	ordered := make([]string, 0, len(subject))
	for _, k := range append(declared, subject...) { // declared is this call's own slice
		if held[k] {
			ordered = append(ordered, k)
			delete(held, k) // placed once
		}
	}
	return ordered
}

type margin struct {
	Column         string          `json:"column"`
	DistanceInside json.RawMessage `json:"distance_inside"`
}

func marginOf(raw json.RawMessage) (margin, bool) {
	var m margin
	return m, json.Unmarshal(raw, &m) == nil && isNumber(m.DistanceInside)
}

// sinceLine says the condition was not met there, never "outside": the group may have been absent.
func sinceLine(raw json.RawMessage) (string, bool) {
	var s struct {
		Last json.RawMessage `json:"last_outside_generation"`
	}
	if json.Unmarshal(raw, &s) != nil || !isNumber(s.Last) {
		return "", false
	}
	return "not met at result " + string(s.Last), true
}

func numberText(raw json.RawMessage) (string, bool) {
	if !isNumber(raw) {
		return "", false
	}
	return string(bytes.TrimSpace(raw)), true
}

// isNumber is a JSON number literal — never a string, even one holding digits.
func isNumber(raw json.RawMessage) bool {
	t := bytes.TrimSpace(raw)
	if len(t) == 0 || (t[0] != '-' && (t[0] < '0' || t[0] > '9')) {
		return false
	}
	var n json.Number
	return json.Unmarshal(t, &n) == nil
}

// operandText is a column operand's name, or a literal as the condition holds it.
func operandText(o client.ReadingOperand) string {
	if o.Kind == "column" {
		return Cell(o.Column)
	}
	return rawText(o.Value)
}

func endText(c client.ReadingCondition) string {
	operand := operandText(c.Operand)
	switch c.EndOperator {
	case "not_equal":
		return Cell(c.Column) + " is no longer " + operand
	case "not_contains":
		return Cell(c.Column) + " no longer contains " + operand
	default:
		return Cell(c.Column) + " " + c.EndOperator + " " + operand
	}
}

func withUnit(value json.RawMessage, unit *string) string {
	text := rawText(value)
	if unit != nil && strings.TrimSpace(*unit) != "" {
		text += " " + Cell(*unit)
	}
	return text
}

// rawText is a JSON value as it reads: null (or nothing) as "—", anything else as client.StringifyJSON reads it — a
// string unquoted, a number with the digits the hub wrote.
func rawText(raw json.RawMessage) string {
	if t := bytes.TrimSpace(raw); len(t) == 0 || string(t) == "null" {
		return "—"
	}
	return Cell(client.StringifyJSON(raw))
}

// refusedWords says why the hub's check refused the model's sentence (#2223); an unknown reason is printed as the hub sent it.
var refusedWords = map[string]string{
	"figure":     "a figure the evidence does not hold",
	"identifier": "a name the evidence does not hold",
	"code":       "a code the evidence does not hold",
	"class":      "a class the evidence does not hold",
	"dispute":    "silent on the disputed rows",
	"length":     "too long",
	"empty":      "empty",
	"evidence":   "not a decision its evidence can explain",
}

// DecisionExplanation is the model's sentence as `lm inbox get --explain` prints it below the detail (#2223): one line,
// marked as the model's; a refusal says why, and that the detail above stands alone.
func DecisionExplanation(e client.Explanation) string {
	if e.Refused != "" {
		words, ok := refusedWords[e.Refused]
		if !ok {
			words = e.Refused
		}
		return fmt.Sprintf("%-11srefused (%s): the detail above stands alone\n", "EXPLAINED", words)
	}
	return fmt.Sprintf("%-11s%s\n%-11s(written by the model, from this decision's evidence only)\n",
		"EXPLAINED", strings.Join(strings.Fields(e.Text), " "), "")
}

package output

import (
	"bytes"
	"encoding/json"
	"fmt"
	"maps"
	"math/big"
	"regexp"
	"slices"
	"strings"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/client"
)

// DecisionDetail is one decision as `lm inbox get` prints it, and the TUI's :inbox pane (#2222): one labelled line per
// section, every word from the hub's answer. The why and the end come from the hub's reading; the metric, the group,
// the margin, since when and the disputed count from the evidence, each section read on its own — one of an
// unexpected shape is left out and the others are shown. A number is never read through a float: a condition's value
// and its margin are cut for reading (readable), every other number is printed as the hub wrote it.
func DecisionDetail(d client.InboxDetail) string {
	var b strings.Builder
	line := func(label, value string) { fmt.Fprintf(&b, "%-11s%s\n", label, value) }
	status := "open"
	if d.Acked {
		status = "acked"
	}
	line("DECISION", fmt.Sprintf("%d · %s · %s · %s", d.ID, Cell(d.Process), HumanTimeStr(d.OccurredAt), status))
	line("MESSAGE", Cell(d.Message))
	bandLines(d.Band, line)
	var evidence map[string]json.RawMessage // nil when the evidence is absent or not an object: every section skipped
	_ = json.Unmarshal(d.Evidence, &evidence)
	if m, ok := metricLine(evidence["metric"], d.DataAsOfHeldBy); ok {
		line("METRIC", m)
	}
	if s, ok := subjectLine(evidence["subject"], evidence["metric"]); ok {
		line("SUBJECT", s)
	} else if d.EntityKey != "" {
		line("KEY", Cell(d.EntityKey))
	}
	rowLines(evidence["row"], d.DataAsOfHeldBy, line)
	var ends []string
	if d.Reading != nil {
		margin, hasMargin := marginOf(evidence["margin"])
		for i, c := range d.Reading.Conditions {
			label := ""
			if i == 0 {
				label = "WHY"
			}
			why := fmt.Sprintf("%s %s %s: %s", Cell(c.Column), c.Operator, operandText(c.Operand), withUnit(observed(c), c.Unit))
			if hasMargin && margin.Column == c.Column {
				why += ", " + readable(margin.DistanceInside, c.Unit) + " inside"
			}
			if c.Definition != nil && strings.TrimSpace(*c.Definition) != "" {
				why += "  (" + Cell(*c.Definition) + ")"
			}
			line(label, why)
			ends = append(ends, endText(c))
		}
		// #2305: what the message and emit.fields show, each with its value, unit and definition — a field the message
		// does not name is seen nowhere else
		label := "CITED"
		for _, v := range d.Reading.Cited {
			cited := Cell(v.Column) + ": " + withUnit(readable(v.Value, v.Unit), v.Unit)
			if v.Definition != nil && strings.TrimSpace(*v.Definition) != "" {
				cited += "  (" + Cell(*v.Definition) + ")"
			}
			line(label, cited)
			label = ""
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
	memberLines(evidence["members"], line)
	joinedLines(evidence["metrics"], line)
	composedLines(evidence["formulas"], line)
	freshnessLines(evidence, line)
	workflowLines(evidence, line)
	return b.String()
}

// bandLines says where a band-table Process moved the subject (#2301): the band reached with its move and the lines
// that put it there, the band left with its lines on a descent, and each band's membership on a descent into no band.
// Nothing for a band of an unexpected shape, as every section is.
func bandLines(raw json.RawMessage, line func(label, value string)) {
	var b struct {
		Name       string          `json:"name"`
		From       string          `json:"from"`
		Move       string          `json:"move"`
		Lines      json.RawMessage `json:"lines"`
		Left       json.RawMessage `json:"left"`
		Membership json.RawMessage `json:"membership"`
	}
	if json.Unmarshal(raw, &b) != nil || b.Name == "" || b.From == "" || (b.Move != "rise" && b.Move != "descent") {
		return
	}
	reached, ok := bandReads(b.Lines)
	if !ok {
		return
	}
	line("BAND", Cell(b.Name)+" · "+b.Move+" from "+Cell(b.From))
	for _, l := range reached {
		line("", l)
	}
	if left, ok := bandReads(b.Left); ok && b.Move == "descent" {
		line("LEFT", Cell(b.From))
		for _, l := range left {
			line("", l)
		}
	}
	if parts := bandStates(b.Membership); len(parts) > 0 {
		line("BANDS", strings.Join(parts, " · "))
	}
}

// bandStates is each band's membership as `palier-2 out`, in the order received: the table's. Nothing when the
// membership is not a list of bands, each with its name and its state.
func bandStates(raw json.RawMessage) []string {
	var items []struct {
		Band  string `json:"band"`
		State string `json:"state"`
	}
	if json.Unmarshal(raw, &items) != nil {
		return nil
	}
	parts := make([]string, len(items))
	for i, it := range items {
		if it.Band == "" || it.State == "" {
			return nil
		}
		parts[i] = Cell(it.Band) + " " + membership(it.State)
	}
	return parts
}

// bandReads is each line of a band as `ca>=120000: holds (ca 130000)`: the line as written, holds, fails or unknown,
// then its values, a list in the line's order, each as the hub wrote it. False when the lines are not a list of lines,
// each naming its line: JSON null decodes into an empty slice without error, so it is refused by hand.
func bandReads(raw json.RawMessage) ([]string, bool) {
	var items []struct {
		Line   string          `json:"line"`
		Holds  *bool           `json:"holds"`
		Values json.RawMessage `json:"values"`
	}
	if json.Unmarshal(raw, &items) != nil || items == nil {
		return nil, false
	}
	out := make([]string, 0, len(items))
	for _, it := range items {
		if it.Line == "" {
			return nil, false
		}
		verdict := "unknown"
		if it.Holds != nil && *it.Holds {
			verdict = "holds"
		} else if it.Holds != nil {
			verdict = "fails"
		}
		text := Cell(it.Line) + ": " + verdict
		if shown := lineValues(it.Values); len(shown) > 0 {
			text += " (" + strings.Join(shown, ", ") + ")"
		}
		out = append(out, text)
	}
	return out, true
}

// lineValues is a line's values as `ca 130000`, in the list's order: the line's column, then its {column} operand — a
// list, as jsonb would re-sort an object's keys. Nothing when they are not a list of columns, each with its name.
func lineValues(raw json.RawMessage) []string {
	var items []struct {
		Column string          `json:"column"`
		Value  json.RawMessage `json:"value"`
	}
	if json.Unmarshal(raw, &items) != nil {
		return nil
	}
	shown := make([]string, len(items))
	for i, it := range items {
		if it.Column == "" {
			return nil
		}
		shown[i] = Cell(it.Column) + " " + rawText(it.Value)
	}
	return shown
}

// rowLines says what a decision on a row read (#2411, evidence.row): each value with its unit and the instant it was
// measured, as its Entity's column declares them; then the date of its data and, as the door named it, the source
// holding it (#2400). No date line when a source attests nothing; nothing at all for a row of an unexpected shape.
func rowLines(raw json.RawMessage, held *client.HeldBy, line func(label, value string)) {
	var row struct {
		Values []struct {
			valueRead
			ObservedAt *string `json:"observed_at"`
		} `json:"values"`
		AsOf *string `json:"as_of"`
	}
	if json.Unmarshal(raw, &row) != nil {
		return
	}
	label := "READ"
	for _, v := range row.Values {
		if v.Column == "" {
			continue
		}
		text := v.text()
		if at, ok := instant(v.ObservedAt); ok {
			text += " · observed " + at
		}
		line(label, text)
		label = ""
	}
	if at, ok := instant(row.AsOf); ok {
		line("DATA AS OF", heldBySuffix(at, held))
	}
}

// instant is an RFC 3339 instant as HumanTimeStr shows it; false for none, or for a value that is not one — an
// observed_at may name a text column, and HumanTimeStr would print such a value raw, a line break included.
func instant(iso *string) (string, bool) {
	if iso == nil {
		return "", false
	}
	if _, err := time.Parse(time.RFC3339Nano, *iso); err != nil {
		return "", false
	}
	return HumanTimeStr(*iso), true
}

// heldBySuffix follows a date with the source holding it, as the door named it (#2400); none named, the date alone.
func heldBySuffix(date string, held *client.HeldBy) string {
	if h := HeldByText(held); h != "" {
		return date + " (held by " + h + ")"
	}
	return date
}

// joinedLines says what a decision on a row of an Entity joining a metric read of it (#2288): per metric, the result it
// was read from, then each value with its unit and its definition; a row that read no result says so. Nothing when the
// evidence has no joined metric.
func joinedLines(raw json.RawMessage, line func(label, value string)) {
	var metrics []json.RawMessage
	if json.Unmarshal(raw, &metrics) != nil {
		return
	}
	for _, m := range metrics {
		head, ok := metricLine(m, nil)
		if !ok {
			var named struct {
				Name  string  `json:"name"`
				Title *string `json:"title"`
			}
			if json.Unmarshal(m, &named) != nil || named.Name == "" {
				continue
			}
			name := named.Name
			if named.Title != nil && strings.TrimSpace(*named.Title) != "" {
				name = *named.Title
			}
			line("JOINED", Cell(name)+" · no result read")
			continue
		}
		line("JOINED", head)
		var read struct {
			Values []valueRead `json:"values"`
		}
		_ = json.Unmarshal(m, &read)
		for _, v := range read.Values {
			line("", v.text())
		}
	}
}

// valueRead is one value a decision read: a joined measure's or a composed figure's.
type valueRead struct {
	Column     string          `json:"column"`
	Value      json.RawMessage `json:"value"`
	Unit       *string         `json:"unit"`
	Definition *string         `json:"definition"`
}

// text says the value with its unit, then its definition when it has one.
func (v valueRead) text() string {
	text := Cell(v.Column) + ": " + withUnit(readable(v.Value, v.Unit), v.Unit)
	if v.Definition != nil && strings.TrimSpace(*v.Definition) != "" {
		text += "  (" + Cell(*v.Definition) + ")"
	}
	return text
}

// memberLines says the members of the group a decision named (#2426): how many of those read held its lines, then each
// listed one, its fields as values on one line. Nothing when the evidence names no members, or holds something else.
func memberLines(raw json.RawMessage, line func(label, value string)) {
	var members struct {
		Entity  string        `json:"entity"`
		Read    int           `json:"read"`
		Capped  bool          `json:"capped"`
		Matched int           `json:"matched"`
		Unknown int           `json:"unknown"`
		Unread  string        `json:"unread"`
		Listed  [][]valueRead `json:"listed"`
	}
	if json.Unmarshal(raw, &members) != nil || members.Entity == "" {
		return
	}
	if members.Unread != "" {
		line("MEMBERS", Cell(members.Entity)+": not read — "+Cell(members.Unread))
		return
	}
	head := fmt.Sprintf("%s: %d of the %d read", Cell(members.Entity), members.Matched, members.Read)
	if members.Capped {
		head = fmt.Sprintf("%s: %d of the first %d read", Cell(members.Entity), members.Matched, members.Read)
	}
	if members.Unknown > 0 {
		head += fmt.Sprintf(", %d unknown", members.Unknown)
	}
	if len(members.Listed) < members.Matched {
		head += fmt.Sprintf(", the first %d listed", len(members.Listed))
	}
	line("MEMBERS", head)
	for _, member := range members.Listed {
		var values []string
		for _, v := range member {
			if v.Column != "" {
				values = append(values, v.text())
			}
		}
		line("", strings.Join(values, " · "))
	}
}

// composedLines says the figures a decision read composed on its Entity (#2300): each value with its unit, then the
// formula that produced it. Nothing when the evidence has no formulas, or holds something else.
func composedLines(raw json.RawMessage, line func(label, value string)) {
	var formulas []json.RawMessage
	if json.Unmarshal(raw, &formulas) != nil {
		return
	}
	label := "COMPOSED"
	for _, f := range formulas {
		var v valueRead
		if json.Unmarshal(f, &v) != nil || v.Column == "" {
			continue
		}
		line(label, v.text())
		label = ""
	}
}

// freshnessLines says a missed delivery (decision.freshness, #2274/#2281): what was expected, the deadline, the last
// file read at or before it, and the run that looked. Nothing when the evidence is not a freshness one.
func freshnessLines(evidence map[string]json.RawMessage, line func(label, value string)) {
	var expects struct {
		By   string   `json:"by"`
		Zone string   `json:"zone"`
		On   []string `json:"on"`
	}
	if json.Unmarshal(evidence["expects"], &expects) != nil || expects.By == "" {
		return
	}
	days := strings.Join(expects.On, ", ")
	if len(expects.On) == 7 {
		days = "every day"
	}
	line("EXPECTED", fmt.Sprintf("by %s (%s) · %s", Cell(expects.By), Cell(expects.Zone), Cell(days)))
	// the times in the expectation's zone, named: the message on the same screen speaks in it (#2281 review)
	at := zoned(expects.Zone)
	var occurrence string
	if json.Unmarshal(evidence["occurrence"], &occurrence) == nil {
		if t, ok := at(occurrence); ok {
			line("DEADLINE", t)
		}
	}
	last, ok := evidence["last_file"]
	if !ok {
		last, ok = evidence["last_delivered"] // a decision published before #2281
	}
	var lastText *string
	if ok && json.Unmarshal(last, &lastText) == nil {
		if lastText == nil {
			line("LAST FILE", "none read")
		} else if t, ok := at(*lastText); ok {
			line("LAST FILE", t)
		}
	}
	var proof struct {
		Run            string `json:"run"`
		Started        string `json:"started"`
		FilesUnchanged int64  `json:"files_unchanged"`
	}
	if json.Unmarshal(evidence["proof"], &proof) == nil && proof.Run != "" {
		started, _ := at(proof.Started)
		line("LOOKED", fmt.Sprintf("run %s started %s · %d file(s) unchanged",
			Cell(ShortID(proof.Run)), started, proof.FilesUnchanged))
	}
}

// workflowLines says a Workflow decision (#2283): the state and its declared label, then the deadline that passed
// (due, in the declared zone) or since when the document has not moved (dormancy, in UTC as its message), then each
// carried field. Nothing when the evidence names no state.
func workflowLines(evidence map[string]json.RawMessage, line func(label, value string)) {
	text := func(key string) string { // "" for an absent key or a value that is not a string
		var v string
		_ = json.Unmarshal(evidence[key], &v)
		return v
	}
	state := text("state")
	if state == "" {
		return
	}
	if label := text("state_label"); label != "" {
		state += " · " + label
	}
	line("STATE", Cell(state))
	if due := text("due"); due != "" {
		at, ok := zoned(text("zone"))(text("due_at"))
		switch {
		case !isoDate.MatchString(due): // a timestamp: its instant, in the declared zone
			if ok {
				due = at
			}
		case ok: // a date: due at the end of its day there
			due += " · passed " + at
		}
		line("DUE", Cell(due))
	}
	utc := zoned("")
	if since, ok := utc(text("since")); ok {
		unmoved := "since " + since
		if first, ok := utc(text("first_observed_at")); ok {
			unmoved += " · first observed " + first
		}
		if threshold := text("threshold"); threshold != "" {
			unmoved += " · threshold " + Cell(threshold)
		}
		line("UNMOVED", unmoved)
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(evidence["fields"], &fields) == nil {
		for i, name := range slices.Sorted(maps.Keys(fields)) {
			label := ""
			if i == 0 {
				label = "FIELDS"
			}
			line(label, Cell(name)+": "+rawText(fields[name]))
		}
	}
	sourceLines(evidence["source_health"], line)
}

// sourceVerdicts are the source_health statuses said in one line (#2284); "unhealthy" lists its sources instead.
var sourceVerdicts = map[string]string{
	"healthy": "delivered as expected", "undeclared": "no delivery declared", "unavailable": "could not be checked",
}

// UncheckedMeaning says what an UNCHECKED expected delivery is (#2284, #2359): a deadline has passed, and the run that
// judges it, the first completed one that starts after it, has not ended yet. A decision's sources and `lm connector
// get` say it in the same words.
const UncheckedMeaning = "no completed run has judged it yet"

// sourceLines says the verdict on the sources feeding the decision's table, as frozen when it was decided (#2284):
// one line per source not delivered — a missed one since its first missed deadline, an unchecked one since the first
// deadline no completed run has judged yet, in its expectation's zone; a paused one with why — or the verdict in words. Nothing for a decision of an earlier hub, nor an unknown status.
func sourceLines(raw json.RawMessage, line func(label, value string)) {
	var health struct {
		Status  string `json:"status"`
		Sources []struct {
			Connector string `json:"connector"`
			Endpoint  string `json:"endpoint"`
			State     string `json:"state"`
			Since     string `json:"since"`
			Zone      string `json:"zone"`
			Reason    string `json:"reason"`
		} `json:"sources"`
	}
	if json.Unmarshal(raw, &health) != nil {
		return
	}
	if said, ok := sourceVerdicts[health.Status]; ok {
		line("SOURCES", said)
		return
	}
	if health.Status != "unhealthy" {
		return
	}
	for i, s := range health.Sources {
		label := ""
		if i == 0 {
			label = "SOURCES"
		}
		text := Cell(s.Connector) + "/" + Cell(s.Endpoint) + " " + Cell(s.State)
		if since, ok := zoned(s.Zone)(s.Since); ok {
			text += " since " + since
		}
		if s.State == "UNCHECKED" {
			text += " (" + UncheckedMeaning + ")"
		}
		if s.Reason != "" {
			text += " (" + Cell(s.Reason) + ")"
		}
		line(label, text)
	}
}

// isoDate is a due date column's value as the hub writes it; a timestamp's carries its time.
var isoDate = regexp.MustCompile(`^\d{4}-\d{2}-\d{2}$`)

// zoned formats an RFC 3339 instant in the named zone, the zone said after it; a zone this machine does not know
// reads in UTC, said so. False for a value that is not an instant: its line is left out.
func zoned(zone string) func(string) (string, bool) {
	loc, err := time.LoadLocation(zone)
	label := zone
	if err != nil || zone == "" {
		loc, label = time.UTC, "UTC"
	}
	return func(iso string) (string, bool) {
		t, err := time.Parse(time.RFC3339Nano, iso)
		if err != nil {
			return "", false
		}
		return t.In(loc).Format("2006-01-02 15:04") + " " + Cell(label), true
	}
}

// metricLine is a cited result's head; held, the source holding its date as the door named it (#2400), follows the
// date, nil for none.
func metricLine(raw json.RawMessage, held *client.HeldBy) (string, bool) {
	var m struct {
		Name       string          `json:"name"`
		Title      *string         `json:"title"`
		Generation json.RawMessage `json:"generation"`
		AsOf       *string         `json:"as_of"`
		Coverage   json.RawMessage `json:"coverage_as_of"`
	}
	if json.Unmarshal(raw, &m) != nil || !isNumber(m.Generation) {
		return "", false
	}
	name := m.Name
	if m.Title != nil && strings.TrimSpace(*m.Title) != "" {
		name = *m.Title
	}
	asOf := ""
	if m.AsOf != nil {
		asOf = *m.AsOf
	}
	text := ResultRead(name, string(m.Generation), asOf)
	if asOf != "" {
		text = heldBySuffix(text, held)
	}
	// #2330: the coverage a cited duration counts its open lines to; a value that is no string is left out, never
	// the whole head
	var coverage string
	if json.Unmarshal(m.Coverage, &coverage) == nil && coverage != "" {
		text += ", covered to " + Cell(HumanTimeStr(coverage))
	}
	return text, true
}

// ResultRead is a metric's result as a reader names what it read (#2213, #2288): the metric, the result's number and
// the date of its data, when it has one.
func ResultRead(name, generation, asOf string) string {
	text := Cell(name) + " · result " + generation
	if asOf != "" {
		text += " · as of " + HumanTimeStr(asOf)
	}
	return text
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

// sinceLine says the condition was not met there, never "outside": the group may have been absent. A decision
// entered at the first result of a new period (roll: rearm, #2304) says the period instead: each entry that rolled,
// from its new start, in the order received; an entry that is not a date leaves the line out.
func sinceLine(raw json.RawMessage) (string, bool) {
	var s struct {
		Last    json.RawMessage `json:"last_outside_generation"`
		Started json.RawMessage `json:"period_started"`
	}
	if json.Unmarshal(raw, &s) != nil {
		return "", false
	}
	if s.Started != nil {
		return periodStarted(s.Started)
	}
	if !isNumber(s.Last) {
		return "", false
	}
	return "not met at result " + string(s.Last), true
}

// periodStarted is `a new period: trimestre from 2026-10-01, mois from 2026-11-01`: the array's entries in their
// order, each start an ISO date.
func periodStarted(raw json.RawMessage) (string, bool) {
	var started []struct {
		Entry string `json:"entry"` // a JSON string only: a number fails, a null or an absence stays empty
		Start string `json:"start"`
	}
	if json.Unmarshal(raw, &started) != nil || len(started) == 0 {
		return "", false
	}
	parts := make([]string, 0, len(started))
	for _, s := range started {
		if s.Entry == "" || !isoDate.MatchString(s.Start) {
			return "", false
		}
		parts = append(parts, Cell(s.Entry)+" from "+s.Start)
	}
	return "a new period: " + strings.Join(parts, ", "), true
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

func withUnit(text string, unit *string) string {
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

// readable is a figure as a person reads it (#2269): a number with more decimals than its cap — 2 for a share in %,
// 4 for anything else — is rounded half away from zero on its exact digits (big.Rat, never a float), the cut's digits
// kept; an exponent form is always cut. A number within its cap, one the cut would turn to zero, or anything that is
// not a number reads as rawText. The evidence, -o json and -o yaml keep the hub's digits.
func readable(raw json.RawMessage, unit *string) string {
	exact, ok := ratOf(raw)
	if !ok {
		return rawText(raw)
	}
	text := string(bytes.TrimSpace(raw))
	limit := 4
	if unit != nil && strings.TrimSpace(*unit) == "%" {
		limit = 2
	}
	point := strings.IndexByte(text, '.')
	if !strings.ContainsAny(text, "eE") && (point < 0 || len(text)-point-1 <= limit) {
		return rawText(raw)
	}
	cut := exact.FloatString(limit)
	if c, _ := new(big.Rat).SetString(cut); c.Sign() == 0 && exact.Sign() != 0 {
		return rawText(raw)
	}
	return cut
}

// observed is a condition's value as readable shows it, unless the cut would not meet the condition the hub says the
// value meets (25.004 > 25 cut to 25.00): the line then keeps the hub's digits.
func observed(c client.ReadingCondition) string {
	shown := readable(c.Value, c.Unit)
	exact, ok := ratOf(c.Value)
	operand, isNumber := ratOf(c.Operand.Value)
	cut, isCut := new(big.Rat).SetString(shown)
	if ok && isNumber && isCut && holds(c.Operator, exact, operand) && !holds(c.Operator, cut, operand) {
		return rawText(c.Value)
	}
	return shown
}

// ratOf is a JSON number — or a JSON string holding one, as a numeric operand is written — as an exact rational. A
// literal past maxLiteral bytes, an exponent past two digits, or any form but a plain decimal is refused before big.Rat
// expands it: 1e999999999 would allocate a billion-digit number to print one line.
func ratOf(raw json.RawMessage) (*big.Rat, bool) {
	text, ok := numberText(raw)
	if !ok {
		var s string
		if json.Unmarshal(raw, &s) != nil {
			return nil, false
		}
		text = strings.TrimSpace(s)
	}
	// A plain decimal only, allowed before SetString reads it: no 0x/0b prefix, no p exponent, no a/b fraction.
	if len(text) > maxLiteral || !decimalLiteral.MatchString(text) {
		return nil, false
	}
	return new(big.Rat).SetString(text)
}

// The hub bounds a decision's numbers to 38 digits each side (MetricDecisionEvidence): 100 bytes and a two-digit
// exponent leave room, nothing more.
const maxLiteral = 100

var decimalLiteral = regexp.MustCompile(`^[+-]?([0-9]+(\.[0-9]*)?|\.[0-9]+)([eE][+-]?[0-9]{1,2})?$`)

// holds says whether an ordering condition is met; any other operator is never contradicted by a cut.
func holds(operator string, v, operand *big.Rat) bool {
	switch c := v.Cmp(operand); operator {
	case ">":
		return c > 0
	case ">=":
		return c >= 0
	case "<":
		return c < 0
	case "<=":
		return c <= 0
	case "=":
		return c == 0
	default:
		return true
	}
}

// refusedWords says why the hub's check refused the model's sentence (#2223); an unknown reason is printed as the hub sent it.
var refusedWords = map[string]string{
	"figure":     "a figure the evidence does not hold",
	"condition":  "a threshold, which the detail states",
	"identifier": "a name the evidence does not hold",
	"code":       "a code the evidence does not hold",
	"class":      "a class the evidence does not hold",
	"dispute":    "silent on the disputed rows",
	"length":     "too long",
	"empty":      "empty",
	"evidence":   "not a decision its evidence can explain",
}

// DecisionNotExplainable is what `lm inbox get --explain` prints when the hub says a decision cannot be explained
// (#2327): the model is not asked.
func DecisionNotExplainable() string {
	return fmt.Sprintf("%-11snot asked (%s): the detail above stands alone\n", "EXPLAINED", refusedWords["evidence"])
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

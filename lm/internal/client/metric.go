package client

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strings"
)

// MetricApplied is the hub's answer to a kind:Metric apply: the stored name and the version the apply compiled.
type MetricApplied struct {
	Name              string   `json:"name" yaml:"name"`
	DefinitionVersion int      `json:"definitionVersion" yaml:"definitionVersion"`
	Warnings          []string `json:"warnings,omitempty" yaml:"warnings,omitempty"` // #2474: a unit read as a near miss or two ways
	// #2483: "invalid" when stored but served by nothing — a unit its column's unit does not convert into — and why
	Status        string `json:"status,omitempty" yaml:"status,omitempty"`
	InvalidReason string `json:"invalidReason,omitempty" yaml:"invalidReason,omitempty"`
}

// MetricSummary is one row of GET /api/metrics; InvalidReason is empty while the metric is valid.
type MetricSummary struct {
	Name          string `json:"name" yaml:"name"`
	Title         string `json:"title" yaml:"title"`
	Entity        string `json:"entity" yaml:"entity"`
	Scope         string `json:"scope" yaml:"scope"`
	Status        string `json:"status" yaml:"status"`
	InvalidReason string `json:"invalidReason,omitempty" yaml:"invalidReason,omitempty"`
	// Materialized is true when the manifest asks for a precomputed generation (#2156).
	Materialized bool `json:"materialized" yaml:"materialized"`
}

// MetricMaterialization is a materialised metric's state, absent for a live one: State is "current" or
// "refreshing"; Since and LastError are empty when the hub has none. CoverageAsOf is the coverage an over_time
// metric's generation was cut at (#2248), empty for any other. MetricGet trims ComputedAt, Since, LastError and
// CoverageAsOf: a blank one is empty.
type MetricMaterialization struct {
	State        string `json:"state" yaml:"state"`
	ComputedAt   string `json:"computedAt" yaml:"computedAt"`
	Since        string `json:"since,omitempty" yaml:"since,omitempty"`
	LastError    string `json:"lastError,omitempty" yaml:"lastError,omitempty"`
	CoverageAsOf string `json:"coverageAsOf,omitempty" yaml:"coverageAsOf,omitempty"`
	// LeftOut is what the entity left out of the figures (#2720), empty when nothing.
	LeftOut []MetricLeftOut `json:"leftOut,omitempty" yaml:"leftOut,omitempty"`
}

// MetricLeftOut is one thing the entity left out: Rows rows of Table without their key, Accepted when their source says
// they are ordinary, or Rows rows whose Column is in a unit the hub does not know. Both names are empty for a table the
// caller may not know.
type MetricLeftOut struct {
	Table    string `json:"table,omitempty" yaml:"table,omitempty"`
	Column   string `json:"column,omitempty" yaml:"column,omitempty"`
	Rows     int    `json:"rows" yaml:"rows"`
	Accepted bool   `json:"accepted" yaml:"accepted"`
}

// MetricMeasure is one measure of a metric's definition: its output column, its unit (empty for a count or a
// date) and the definition in words.
type MetricMeasure struct {
	Column     string `json:"column" yaml:"column"`
	Unit       string `json:"unit,omitempty" yaml:"unit,omitempty"`
	Definition string `json:"definition" yaml:"definition"`
}

// MetricColumn is one output column of an across, over_time or periods entry: its unit (empty for none; an over_time
// statistic carries its measure's), its role, the measure a periods side reads (Of, empty for any other column) and
// what it means.
type MetricColumn struct {
	Column  string `json:"column" yaml:"column"`
	Unit    string `json:"unit,omitempty" yaml:"unit,omitempty"`
	Role    string `json:"role,omitempty" yaml:"role,omitempty"`
	Of      string `json:"of,omitempty" yaml:"of,omitempty"`
	Meaning string `json:"meaning,omitempty" yaml:"meaning,omitempty"`
	// ExplainsUnclassified marks an over_time column its preset shows beside an empty class (#2249).
	ExplainsUnclassified bool `json:"explainsUnclassified,omitempty" yaml:"explainsUnclassified,omitempty"`
}

// MetricAcross is one across entry in its expanded form (a preset is already its cut) and the columns it adds.
type MetricAcross struct {
	Entry      string         `json:"entry" yaml:"entry"`
	Definition string         `json:"definition" yaml:"definition"`
	Within     []string       `json:"within,omitempty" yaml:"within,omitempty"`
	Labels     []string       `json:"labels,omitempty" yaml:"labels,omitempty"`
	Columns    []MetricColumn `json:"columns" yaml:"columns"`
}

// MetricOverTimePeriod is the period an over_time series is cut in: its unit, the column it is taken of and the
// entity's zone.
type MetricOverTimePeriod struct {
	Unit   string `json:"unit" yaml:"unit"`
	Column string `json:"column" yaml:"column"`
	Zone   string `json:"zone,omitempty" yaml:"zone,omitempty"`
}

// MetricOverTimeSeason is the months of each year an over_time entry reads (#2333), from and to, both included.
type MetricOverTimeSeason struct {
	From int `json:"from" yaml:"from"`
	To   int `json:"to" yaml:"to"`
}

// MetricOverTime is one over_time entry (#2248): the measure it is a series of, its period and horizon, its season
// (#2333; absent without one), its rule in words, a preset's class labels (#2249; absent without one), and its columns.
type MetricOverTime struct {
	Entry      string                `json:"entry" yaml:"entry"`
	Of         string                `json:"of" yaml:"of"`
	Labels     []string              `json:"labels,omitempty" yaml:"labels,omitempty"`
	Period     MetricOverTimePeriod  `json:"period" yaml:"period"`
	Horizon    int                   `json:"horizon" yaml:"horizon"`
	Season     *MetricOverTimeSeason `json:"season,omitempty" yaml:"season,omitempty"`
	Definition string                `json:"definition" yaml:"definition"`
	Columns    []MetricColumn        `json:"columns" yaml:"columns"`
}

// MetricPeriodsFormula is one formula of a periods entry: its column, its unit, its expression over the entry's
// columns, its definition and the columns it reads, in order.
type MetricPeriodsFormula struct {
	Column     string   `json:"column" yaml:"column"`
	Unit       string   `json:"unit,omitempty" yaml:"unit,omitempty"`
	Expression string   `json:"expression" yaml:"expression"`
	Definition string   `json:"definition" yaml:"definition"`
	Reads      []string `json:"reads,omitempty" yaml:"reads,omitempty"`
}

// MetricPeriods is one periods entry (#2304) as written — its on column, period, comparison and span, in the
// entity's zone — its rule in words (never a date; the windows are each row's own), its formulas and its columns.
type MetricPeriods struct {
	Entry      string                 `json:"entry" yaml:"entry"`
	On         string                 `json:"on" yaml:"on"`
	Period     string                 `json:"period" yaml:"period"`
	Compare    string                 `json:"compare" yaml:"compare"`
	Span       int                    `json:"span" yaml:"span"`
	Zone       string                 `json:"zone,omitempty" yaml:"zone,omitempty"`
	Definition string                 `json:"definition" yaml:"definition"`
	Formulas   []MetricPeriodsFormula `json:"formulas,omitempty" yaml:"formulas,omitempty"`
	Columns    []MetricColumn         `json:"columns,omitempty" yaml:"columns,omitempty"`
}

// MetricDuration is one spec.durations entry (#2330): the two dates it counts the days between, what an open line
// is counted to, the entity's zone and its rule in words.
type MetricDuration struct {
	Name       string `json:"name" yaml:"name"`
	From       string `json:"from" yaml:"from"`
	To         string `json:"to" yaml:"to"`
	Open       string `json:"open" yaml:"open"`
	Zone       string `json:"zone,omitempty" yaml:"zone,omitempty"`
	Definition string `json:"definition" yaml:"definition"`
}

// MetricDefinition is the definition of the compilation the rows were read from; Across, OverTime, Periods and
// Durations are absent for a metric that declares none.
type MetricDefinition struct {
	Measures []MetricMeasure  `json:"measures" yaml:"measures"`
	Across   []MetricAcross   `json:"across,omitempty" yaml:"across,omitempty"`
	OverTime []MetricOverTime `json:"overTime,omitempty" yaml:"overTime,omitempty"`
	Periods  []MetricPeriods  `json:"periods,omitempty" yaml:"periods,omitempty"`
	// Durations are the days a metric counts between two dates (#2330), in declared order.
	Durations []MetricDuration `json:"durations,omitempty" yaml:"durations,omitempty"`
}

// HeldBy is the source holding a "data as of" (#2400), as the hub names it to a caller who may read it: a connector and,
// when one holds the date, its endpoint; or a joined metric. Absent when the hub names none.
type HeldBy struct {
	Connector string `json:"connector,omitempty" yaml:"connector,omitempty"`
	Endpoint  string `json:"endpoint,omitempty" yaml:"endpoint,omitempty"`
	Metric    string `json:"metric,omitempty" yaml:"metric,omitempty"`
}

// MetricResult is GET /api/metrics/{name}: the numbers, the definition they came from and the data's age.
type MetricResult struct {
	Name              string           `json:"name" yaml:"name"`
	Title             string           `json:"title" yaml:"title"`
	Definition        MetricDefinition `json:"definition" yaml:"definition"`
	Columns           []string         `json:"columns" yaml:"columns"`
	Rows              []map[string]any `json:"rows" yaml:"rows"`
	Truncated         bool             `json:"truncated" yaml:"truncated"`
	DataAsOf          string           `json:"dataAsOf,omitempty" yaml:"dataAsOf,omitempty"`
	DataAsOfHeldBy    *HeldBy          `json:"dataAsOfHeldBy,omitempty" yaml:"dataAsOfHeldBy,omitempty"`
	DefinitionVersion int              `json:"definitionVersion" yaml:"definitionVersion"`

	Materialization *MetricMaterialization `json:"materialization,omitempty" yaml:"materialization,omitempty"`
	// Display is what the tenant's display converts of the rows (#2523); absent when it moves nothing.
	Display *MetricShown `json:"display,omitempty" yaml:"display,omitempty"`
}

// ShownCell is row r's col as a table shows it: its figure in the tenant's display, with the unit shown, else Cell.
func (m *MetricResult) ShownCell(r int, col string) string {
	if f, ok := m.Display.Row(r).Figure(col); ok {
		return f
	}
	return m.Cell(r, col)
}

// Cell renders one column of row r for a table as EntityRow.Cell does: null is empty, a string is itself, anything
// else its JSON (a number the exact text the hub sent).
func (m *MetricResult) Cell(r int, col string) string { return cellText(m.Rows[r][col]) }

// MetricApply sends a raw kind:Metric manifest, byte for byte.
func (c *Client) MetricApply(yaml []byte) (*MetricApplied, error) {
	var out MetricApplied
	if err := c.doRawInto("POST", "/api/metrics/apply", "application/yaml", yaml, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// MetricList returns the metrics of the caller's scopes, valid or not.
func (c *Client) MetricList() ([]MetricSummary, error) {
	var out []MetricSummary
	if err := c.GET("/api/metrics", &out); err != nil {
		return nil, err
	}
	return out, nil
}

// MetricGet reads one metric's numbers. A name the hub could never store is refused here, before any request.
func (c *Client) MetricGet(name string) (*MetricResult, error) {
	if err := checkMetricName(name); err != nil {
		return nil, err
	}
	p := "/api/metrics/" + url.PathEscape(name)
	data, err := c.doRaw("GET", p, "", "application/json", nil)
	if err != nil {
		return nil, notComputedYet(err)
	}
	// A cell is a metric value, often money: json.Number keeps the exact text the hub sent, where float64
	// would round a decimal of more than 15 significant digits.
	var out MetricResult
	if err := readAnswerNumbers("GET "+p, data, &out); err != nil {
		return nil, err
	}
	if m := out.Materialization; m != nil {
		m.ComputedAt = strings.TrimSpace(m.ComputedAt)
		m.Since = strings.TrimSpace(m.Since)
		m.LastError = strings.TrimSpace(m.LastError)
		m.CoverageAsOf = strings.TrimSpace(m.CoverageAsOf)
	}
	return &out, nil
}

// MetricNotComputedYet is the hub's 503 for a materialised metric with no generation yet; Since, trimmed, is empty
// when the hub names no pending build. Its text is the APIError's: the caller words it.
type MetricNotComputedYet struct {
	*APIError
	Since string
}

// Unwrap lets errors.As reach the APIError, which embedding alone does not.
func (e *MetricNotComputedYet) Unwrap() error { return e.APIError }

// notComputedYet turns that 503 into a MetricNotComputedYet; any other error is returned as is.
func notComputedYet(err error) error {
	var apiErr *APIError
	if !errors.As(err, &apiErr) || apiErr.Status != 503 {
		return err
	}
	var body struct {
		Err   string `json:"error"`
		Since string `json:"since"`
	}
	if json.Unmarshal([]byte(apiErr.Body), &body) != nil || body.Err != "metric not computed yet" {
		return err
	}
	return &MetricNotComputedYet{APIError: apiErr, Since: strings.TrimSpace(body.Since)}
}

// MetricDelete drops a metric and its view. A name the hub could never store is refused here, before any request.
func (c *Client) MetricDelete(name string) error {
	if err := checkMetricName(name); err != nil {
		return err
	}
	return c.DELETE("/api/metrics/" + url.PathEscape(name))
}

// metricNamePattern is the hub's rule for a metric's name (MetricManifestParser.METRIC_NAME): its view's name stays
// under 63 bytes.
var metricNamePattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,39}$`)

// checkMetricName mirrors the hub's rule for a metric's name, the path's included: the pattern, and never "apply",
// the literal of the apply door under /api/metrics.
func checkMetricName(name string) error {
	if err := CheckName("metric", name); err != nil {
		return err
	}
	if !metricNamePattern.MatchString(name) {
		return fmt.Errorf("metric name %q must be lower-case letters, digits and _, start with a letter, at most 40 characters", name)
	}
	if name == "apply" {
		return fmt.Errorf("metric name %q is reserved", name)
	}
	return nil
}

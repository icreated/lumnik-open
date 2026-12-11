package client

import (
	"encoding/json"
	"net/url"
)

// PeriodSource is what a closed period's tiers watch: an Entity's view or a metric, by name.
type PeriodSource struct {
	Kind string `json:"kind"`
	Name string `json:"name"`
}

// PeriodSummary is one closed period as the list shows it (#2302): its subjects are read by PeriodGet.
type PeriodSummary struct {
	Name         string       `json:"name"`
	Scope        string       `json:"scope"`
	Source       PeriodSource `json:"source"`
	ClosedAt     string       `json:"closedAt"`
	ClosedBy     *int64       `json:"closedBy"`
	Replaces     *string      `json:"replaces"`
	ReplacedBy   *string      `json:"replacedBy"`
	SubjectCount int          `json:"subjectCount"`
}

// PeriodTierRequest is one tier asked: its name and the Process whose condition defines it.
type PeriodTierRequest struct {
	Name    string `json:"name"`
	Process string `json:"process"`
}

// PeriodCloseRequest is what closing a period sends: the tiers in priority order and the default, or the band-table
// Process whose bands are the tiers (#2301), and the close it corrects.
type PeriodCloseRequest struct {
	Name     string              `json:"name"`
	Tiers    []PeriodTierRequest `json:"tiers,omitempty"`
	Default  string              `json:"default,omitempty"`
	Process  string              `json:"process,omitempty"`
	Replaces *string             `json:"replaces,omitempty"`
}

// PeriodList reads this tenant's closed periods in the caller's scopes, newest first; the body is the hub's, untouched
// (a PeriodSummary reads a row of it).
func (c *Client) PeriodList() (json.RawMessage, error) {
	var raw json.RawMessage
	err := c.GET("/api/periods", &raw)
	return raw, err
}

// PeriodGet reads one closed period whole; the body is the hub's, untouched.
func (c *Client) PeriodGet(name string) (json.RawMessage, error) {
	var raw json.RawMessage
	err := c.GET("/api/periods/"+url.PathEscape(name), &raw)
	return raw, err
}

// PeriodClose closes a period. A close reads every subject of its source in one snapshot: the slow client's budget.
func (c *Client) PeriodClose(r PeriodCloseRequest) (json.RawMessage, error) {
	var raw json.RawMessage
	err := c.POSTSlow("/api/periods", r, &raw)
	return raw, err
}

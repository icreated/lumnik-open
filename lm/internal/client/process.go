package client

import (
	"encoding/json"
	"net/url"
)

// ProcessInfo is one declared kind:Process, as listed by the hub. A Process on landed rows names
// its Table, and its baseline's State ("baselining", "observing", #2287) with the Reason when the
// baseline failed or an Entity's apply disabled it (#2304); one on a metric (#2212) names its Metric, and its watch's State ("unknown",
// "observing", "suspended") with the Reason when suspended.
type ProcessInfo struct {
	Name    string `json:"name"`
	Table   string `json:"table,omitempty"`
	Metric  string `json:"metric,omitempty"`
	Emit    string `json:"emit"`
	Enabled bool   `json:"enabled"`
	State   string `json:"state,omitempty"`
	Reason  string `json:"reason,omitempty"`
}

// On is what the Process listens on: its table, or the metric it watches.
func (p ProcessInfo) On() string {
	if p.Metric != "" {
		return "metric " + p.Metric
	}
	return p.Table
}

// StateText is the watch's state, with its reason when there is one: a Process on a metric's watch, or a
// row Process's baseline (baselining, observing; its reason when the baseline failed, #2287, or an Entity's
// apply disabled it, #2304). A disabled Process runs nothing: it reads "disabled", never the phase its watch
// kept, which the hub still sends (#2465).
func (p ProcessInfo) StateText() string {
	state := p.State
	if !p.Enabled {
		state = "disabled"
	}
	if p.Reason != "" {
		return state + ": " + p.Reason
	}
	return state
}

// ProcessApply sends a kind:Process manifest for create-or-update.
func (c *Client) ProcessApply(yaml []byte) (json.RawMessage, error) {
	data, err := c.doRaw("POST", "/api/processes/apply", "application/yaml", "application/json", yaml)
	if err != nil {
		return nil, err
	}
	return json.RawMessage(data), nil
}

// ProcessManifest returns the stored manifest yaml for one process — the edit round-trip.
func (c *Client) ProcessManifest(name string) ([]byte, error) {
	// JSON fallback in Accept: error bodies (401/404) are JSON — a yaml-only Accept could 406 them.
	return c.doRaw("GET", "/api/processes/"+url.PathEscape(name)+"/manifest", "",
		"application/yaml, application/json;q=0.9", nil)
}

// ProcessList returns the tenant's declared processes.
func (c *Client) ProcessList() ([]ProcessInfo, error) {
	var out []ProcessInfo
	if err := c.GET("/api/processes", &out); err != nil {
		return nil, err
	}
	return out, nil
}

// ProcessDelete removes one declared process for good.
func (c *Client) ProcessDelete(name string) error {
	return c.DELETE("/api/processes/" + url.PathEscape(name))
}

// ProcessSetEnabled turns one process on or off — the reversible half of ProcessDelete: the
// manifest stays readable and the hub stops counting it as a subscriber.
func (c *Client) ProcessSetEnabled(name string, enabled bool) (*ProcessEnabled, error) {
	var out ProcessEnabled
	if err := c.PUT("/api/processes/"+url.PathEscape(name)+"/enabled",
		map[string]any{"enabled": enabled}, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// ProcessEnabled is the hub's answer to a ProcessSetEnabled call.
type ProcessEnabled struct {
	Name    string `json:"name"`
	Enabled bool   `json:"enabled"`
}

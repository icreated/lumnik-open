package client

import "net/url"

// ApplyWorkflow sends a kind:Workflow manifest for create-or-update.
func (c *Client) ApplyWorkflow(body []byte) ([]byte, error) {
	return c.doRaw("POST", "/api/workflows/apply", "application/yaml", "application/json", body)
}

// WorkflowInfo is one declared kind:Workflow, as GET /api/workflows lists it — the one decoding
// of that list `lm workflow list` and :workflows share (#1140). Reason says why the hub disabled it: an
// Entity's apply made a column it watches a joined metric column or a formula (#2316).
type WorkflowInfo struct {
	Name    string          `json:"name"`
	Table   string          `json:"table"`
	Column  string          `json:"column"`
	Scope   string          `json:"scope"`
	Enabled bool            `json:"enabled"`
	Entries []WorkflowEntry `json:"entries,omitempty"`
	Reason  string          `json:"reason,omitempty"`
}

// WorkflowEntry is one of a workflow's spec.entries (#2232): its states, and where its epoch stands —
// UNKNOWN until its baseline is taken, OBSERVING, or SUSPENDED with the reason.
type WorkflowEntry struct {
	Name   string   `json:"name"`
	States []string `json:"states,omitempty"`
	State  string   `json:"state"`
	Reason string   `json:"reason,omitempty"`
}

// ListWorkflows returns the tenant's declared kind:Workflow manifests.
func (c *Client) ListWorkflows() ([]WorkflowInfo, error) {
	var out []WorkflowInfo
	if err := c.GET("/api/workflows", &out); err != nil {
		return nil, err
	}
	return out, nil
}

// GetWorkflowManifest fetches one declared workflow's manifest YAML, verbatim. The name is
// URL-escaped: it rides straight into the path segment and is caller-supplied.
func (c *Client) GetWorkflowManifest(name string) ([]byte, error) {
	// JSON fallback in Accept: error bodies (403/404) are JSON — a yaml-only Accept could 406 them.
	return c.doRaw("GET", "/api/workflows/"+url.PathEscape(name)+"/manifest", "",
		"application/yaml, application/json;q=0.9", nil)
}

// DeleteWorkflow removes one declared workflow for good — the delete gesture #487 gave
// kind:Process, missing here (#507).
func (c *Client) DeleteWorkflow(name string) error {
	return c.DELETE("/api/workflows/" + url.PathEscape(name))
}

// WorkflowEnabled is the hub's answer to a SetWorkflowEnabled call.
type WorkflowEnabled struct {
	Name    string `json:"name"`
	Enabled bool   `json:"enabled"`
}

// SetWorkflowEnabled turns one workflow on or off — the reversible half of DeleteWorkflow: the
// manifest stays readable and the hub stops treating it as a live lifecycle.
func (c *Client) SetWorkflowEnabled(name string, enabled bool) (*WorkflowEnabled, error) {
	var out WorkflowEnabled
	if err := c.PUT("/api/workflows/"+url.PathEscape(name)+"/enabled",
		map[string]any{"enabled": enabled}, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

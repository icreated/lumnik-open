package client

import (
	"encoding/json"
	"net/url"
)

// VitalApplied is the hub's answer to applying a kind:Vital manifest.
type VitalApplied struct {
	Name     string   `json:"name" yaml:"name"`
	Revision int64    `json:"revision" yaml:"revision"`
	Warnings []string `json:"warnings,omitempty" yaml:"warnings,omitempty"` // #2476: its unit against the measure's
}

// VitalInvalid is the Status of a vital the hub no longer reads.
const VitalInvalid = "invalid"

// Vital is one applied vital: a watched measure of a metric with its two thresholds, each the hub's exact decimal
// (never rounded through a float). Direction is "above" or "below"; Owner is empty when the manifest names none.
// Status is VitalInvalid when the hub no longer reads the vital: then only Name, Metric, Revision and AppliedAt are
// known, and nothing else is printed.
type Vital struct {
	Name      string      `json:"name" yaml:"name"`
	Metric    string      `json:"metric" yaml:"metric"`
	Measure   string      `json:"measure,omitempty" yaml:"measure,omitempty"`
	Direction string      `json:"direction,omitempty" yaml:"direction,omitempty"`
	Watch     json.Number `json:"watch,omitempty" yaml:"watch,omitempty"`
	Critical  json.Number `json:"critical,omitempty" yaml:"critical,omitempty"`
	Owner     string      `json:"owner,omitempty" yaml:"owner,omitempty"`
	Revision  int64       `json:"revision" yaml:"revision"`
	AppliedAt string      `json:"appliedAt" yaml:"appliedAt"`
	Status    string      `json:"status,omitempty" yaml:"status,omitempty"`
}

// VitalApply sends a raw kind:Vital manifest, byte for byte.
func (c *Client) VitalApply(yaml []byte) (*VitalApplied, error) {
	data, err := c.doRaw("POST", "/api/vitals/apply", "application/yaml", "application/json", yaml)
	if err != nil {
		return nil, err
	}
	var out VitalApplied
	if err := json.Unmarshal(data, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// VitalList returns the vitals of the caller's tenant.
func (c *Client) VitalList() ([]Vital, error) {
	var out []Vital
	if err := c.GET("/api/vitals", &out); err != nil {
		return nil, err
	}
	return out, nil
}

// VitalGet reads one vital. A blank or padded name is refused here, before any request.
func (c *Client) VitalGet(name string) (*Vital, error) {
	if err := CheckName("vital", name); err != nil {
		return nil, err
	}
	var out Vital
	if err := c.GET("/api/vitals/"+url.PathEscape(name), &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// VitalDelete removes a vital. A blank or padded name is refused here, before any request.
func (c *Client) VitalDelete(name string) error {
	if err := CheckName("vital", name); err != nil {
		return err
	}
	return c.DELETE("/api/vitals/" + url.PathEscape(name))
}

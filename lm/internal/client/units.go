package client

import "encoding/json"

// UnitsApplied is the hub's answer to applying a kind:Units manifest.
type UnitsApplied struct {
	Name     string `json:"name" yaml:"name"`
	Revision int64  `json:"revision" yaml:"revision"`
}

// Units is the display the caller's tenant reads (#2522): its own, else the hub's shared one, else the default, which
// has no Name. System is empty when none is chosen: every figure in the unit it is stored in. Units names a unit per
// dimension. Every field is the door's, so -o json and -o yaml print what the hub said.
type Units struct {
	Name      string            `json:"name,omitempty" yaml:"name,omitempty"`
	Locale    string            `json:"locale" yaml:"locale"`
	System    string            `json:"system,omitempty" yaml:"system,omitempty"`
	Units     map[string]string `json:"units" yaml:"units"`
	Shared    *bool             `json:"shared,omitempty" yaml:"shared,omitempty"`
	Revision  int64             `json:"revision,omitempty" yaml:"revision,omitempty"`
	AppliedAt string            `json:"appliedAt,omitempty" yaml:"appliedAt,omitempty"`
}

// UnitsApply sends a raw kind:Units manifest, byte for byte.
func (c *Client) UnitsApply(yaml []byte) (*UnitsApplied, error) {
	data, err := c.doRaw("POST", "/api/units/apply", "application/yaml", "application/json", yaml)
	if err != nil {
		return nil, err
	}
	var out UnitsApplied
	if err := json.Unmarshal(data, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// UnitsGet reads the display the caller's tenant reads.
func (c *Client) UnitsGet() (*Units, error) {
	var out Units
	if err := c.GET("/api/units", &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// UnitsDelete removes the tenant's own display: it reads the shared one again, else the default.
func (c *Client) UnitsDelete() error {
	return c.DELETE("/api/units")
}

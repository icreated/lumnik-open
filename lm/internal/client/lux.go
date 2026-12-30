package client

import "net/url"

// LuxAnswer is Lux's contract (#2336), version "1": per rule, the business verdict and the trust verdict side by
// side. A field the hub may leave out is a pointer or omitempty; a reader ignores fields and reason codes it does not
// know. Times stay the hub's UTC text; the command words them.
type LuxAnswer struct {
	Lux        string     `json:"lux" yaml:"lux"`
	ObservedAt string     `json:"observedAt" yaml:"observedAt"`
	Rules      []LuxRule  `json:"rules" yaml:"rules"`
	Summary    LuxSummary `json:"summary" yaml:"summary"`
}

// LuxRule is one vital's two verdicts; Confirmed is whether the business answer is known and its data attested.
type LuxRule struct {
	ID        string      `json:"id" yaml:"id"`
	Metric    string      `json:"metric" yaml:"metric"`
	Business  LuxBusiness `json:"business" yaml:"business"`
	Trust     LuxTrust    `json:"trust" yaml:"trust"`
	Confirmed bool        `json:"confirmed" yaml:"confirmed"`
}

// LuxBusiness is what the rule concludes; EvaluatedOn is nil when it read no result.
type LuxBusiness struct {
	State       string          `json:"state" yaml:"state"`
	Reason      string          `json:"reason" yaml:"reason"`
	Policy      LuxPolicy       `json:"policy" yaml:"policy"`
	EvaluatedOn *LuxEvaluatedOn `json:"evaluatedOn,omitempty" yaml:"evaluatedOn,omitempty"`
}

// LuxPolicy is the rule as declared.
type LuxPolicy struct {
	Name      string `json:"name" yaml:"name"`
	Revision  int64  `json:"revision" yaml:"revision"`
	AppliedAt string `json:"appliedAt" yaml:"appliedAt"`
	Owner     string `json:"owner,omitempty" yaml:"owner,omitempty"`
}

// LuxEvaluatedOn is the result a verdict judged.
type LuxEvaluatedOn struct {
	Generation        *int64 `json:"generation,omitempty" yaml:"generation,omitempty"`
	DefinitionVersion *int   `json:"definitionVersion,omitempty" yaml:"definitionVersion,omitempty"`
	ComputedAt        string `json:"computedAt,omitempty" yaml:"computedAt,omitempty"`
}

// LuxTrust is how far the result can be trusted. AttestedUntil is empty when nothing attests.
type LuxTrust struct {
	State         string      `json:"state" yaml:"state"`
	AttestedUntil string      `json:"attestedUntil,omitempty" yaml:"attestedUntil,omitempty"`
	Reasons       []LuxReason `json:"reasons" yaml:"reasons"`
	Omitted       int         `json:"omitted" yaml:"omitted"`
	// Accepted is what the entity left out of the figure and its source accepts (#2720): it lowers nothing.
	Accepted []LuxReason `json:"accepted,omitempty" yaml:"accepted,omitempty"`
}

// LuxReason is one trust reason; Component, Zone and JudgedAt are absent when the caller may not know that node.
type LuxReason struct {
	Code      string   `json:"code" yaml:"code"`
	Component string   `json:"component,omitempty" yaml:"component,omitempty"`
	Since     string   `json:"since,omitempty" yaml:"since,omitempty"`
	Zone      string   `json:"zone,omitempty" yaml:"zone,omitempty"`
	JudgedAt  string   `json:"judgedAt,omitempty" yaml:"judgedAt,omitempty"`
	Path      []string `json:"path" yaml:"path"`
	// Column and Count say how many rows the entity left out, and for a value of which column (#2720).
	Column string `json:"column,omitempty" yaml:"column,omitempty"`
	Count  int    `json:"count,omitempty" yaml:"count,omitempty"`
	// Holds and Held are the dates of the older export a source holds and of the newest it held before (#2840).
	Holds string `json:"holds,omitempty" yaml:"holds,omitempty"`
	Held  string `json:"held,omitempty" yaml:"held,omitempty"`
}

// LuxSummary counts the rules in each state of each floor.
type LuxSummary struct {
	Business map[string]int `json:"business" yaml:"business"`
	Trust    map[string]int `json:"trust" yaml:"trust"`
}

// Lux reads every rule of the tenant (GET /api/platform/lux).
func (c *Client) Lux() (*LuxAnswer, error) {
	var out LuxAnswer
	if err := c.GET("/api/platform/lux", &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// LuxRule reads one rule, same shape. A blank or padded name is refused here, before any request.
func (c *Client) LuxRule(name string) (*LuxAnswer, error) {
	if err := CheckName("rule", name); err != nil {
		return nil, err
	}
	var out LuxAnswer
	if err := c.GET("/api/platform/lux/"+url.PathEscape(name), &out); err != nil {
		return nil, err
	}
	return &out, nil
}

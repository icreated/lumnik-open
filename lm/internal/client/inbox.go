package client

import (
	"encoding/json"
	"fmt"
	"net/url"
	"strconv"
)

// InboxEntry is one decision waiting for the human — the fruit of a declared kind:Process rule.
type InboxEntry struct {
	ID         int64  `json:"id"`
	OccurredAt string `json:"occurredAt"`
	Type       string `json:"type"`
	Process    string `json:"process"`
	Message    string `json:"message"`
	Entity     string `json:"entity"`
	EntityKey  string `json:"entityKey"`
	Acked      bool   `json:"acked"`
	// Evidence is what a decision cites, as the hub wrote it: a metric's (#2213), a missed delivery's (#2274), a
	// Workflow's (#2283); absent for any other.
	Evidence json.RawMessage `json:"evidence,omitempty"`
	// Band is where a band-table Process moved the subject (#2301), as the hub wrote it; absent for any other.
	Band json.RawMessage `json:"band,omitempty"`
}

// InboxQuery is what one inbox read asks for. All includes acked decisions; Process and Type,
// when set, narrow the hub's query (#1356) — Process is what a decision shows as its process.
type InboxQuery struct {
	Limit         int
	All           bool
	Process, Type string
}

// InboxList returns the tenant's most recent decision.* events, newest first.
// By default the fold hides acked decisions; All returns everything with the acked flag.
func (c *Client) InboxList(q InboxQuery) ([]InboxEntry, error) {
	v := url.Values{"limit": {strconv.Itoa(q.Limit)}}
	if q.All {
		v.Set("all", "true")
	}
	if q.Process != "" {
		v.Set("process", q.Process)
	}
	if q.Type != "" {
		v.Set("type", q.Type)
	}
	var out []InboxEntry
	if err := c.GET("/api/inbox?"+v.Encode(), &out); err != nil {
		return nil, err
	}
	return out, nil
}

// InboxDetail is one decision as GET /api/inbox/{id} answers it (#2222): the list's entry and the hub's reading of its
// evidence's condition, absent when there is none.
type InboxDetail struct {
	InboxEntry
	Reading *DecisionReading `json:"reading,omitempty"`
	// Explainable is the hub's own rule of whether a model can be asked about the decision (#2327): its condition's
	// reading, or a descent's band. Nil when the hub does not send it (older than #2327): the door is asked, and the hub's
	// own refusal stands.
	Explainable *bool `json:"explainable,omitempty"`
	// DataAsOfHeldBy is the source holding the date of the metric result the decision cites (#2400), read by the hub
	// when the decision is read, for a caller who may read that source; nil otherwise.
	DataAsOfHeldBy *HeldBy `json:"dataAsOfHeldBy,omitempty"`
}

// DecisionReading is the hub's neutral reading of a decision's condition; EndsWhen "any": the group leaves as soon as
// one condition stops holding.
type DecisionReading struct {
	EndsWhen   string             `json:"endsWhen"`
	Conditions []ReadingCondition `json:"conditions"`
	// Cited are the other values the evidence holds — what the message shows (#2305), each with its definition.
	Cited []ReadingValue `json:"cited,omitempty"`
}

// ReadingValue is one value the evidence cites beyond the condition, Value kept raw as the evidence typed it.
type ReadingValue struct {
	Column     string          `json:"column"`
	Value      json.RawMessage `json:"value"`
	Unit       *string         `json:"unit"`
	Definition *string         `json:"definition"`
}

// ReadingCondition is one condition read: Value is the observed value as the evidence typed it, kept raw so its digits
// never pass through a float.
type ReadingCondition struct {
	Column      string          `json:"column"`
	Operator    string          `json:"operator"`
	Value       json.RawMessage `json:"value"`
	Unit        *string         `json:"unit"`
	Definition  *string         `json:"definition"`
	Operand     ReadingOperand  `json:"operand"`
	EndOperator string          `json:"endOperator"`
}

// ReadingOperand is what a condition compares with: a literal (Kind numeric, temporal or text; Value a JSON string as
// the condition holds it) or another column (Kind column, named by Column).
type ReadingOperand struct {
	Kind   string          `json:"kind"`
	Column string          `json:"column,omitempty"`
	Value  json.RawMessage `json:"value"`
}

// InboxGet reads one decision by id; the body is the hub's, untouched. No scope: lm belongs to no app.
func (c *Client) InboxGet(id int64) (json.RawMessage, error) {
	var raw json.RawMessage
	err := c.GET(fmt.Sprintf("/api/inbox/%d", id), &raw)
	return raw, err
}

// Explanation is the hub's answer to an explanation request (#2223): the model's sentence and its language, or the
// reason the hub's check refused it — never both.
type Explanation struct {
	Text    string `json:"text,omitempty"`
	Lang    string `json:"lang,omitempty"`
	Refused string `json:"refused,omitempty"`
}

// InboxExplain asks the model, through the hub, to put one decision into a sentence or two in lang (en or fr); the body
// is the hub's, untouched. A model call: the slow client's budget.
func (c *Client) InboxExplain(id int64, lang string) (json.RawMessage, error) {
	var raw json.RawMessage
	err := c.POSTSlow(fmt.Sprintf("/api/inbox/%d/explanation?lang=%s", id, url.QueryEscape(lang)), map[string]any{}, &raw)
	return raw, err
}

// InboxAck disposes of a decision: emits annotation.decision.acked (idempotent server-side).
func (c *Client) InboxAck(id int64) error {
	return c.POST(fmt.Sprintf("/api/inbox/%d/ack", id), map[string]any{}, nil)
}

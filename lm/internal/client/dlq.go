package client

import (
	"net/url"
	"strconv"

	"github.com/icreated/lumnik-open/lm/internal/types"
)

// DlqSelection names dead-letter entries by full ids: a run's, or a connector's and, within it, an
// endpoint's (#2441). The hub reads run before connector; an empty field selects nothing.
type DlqSelection struct {
	Connector, Endpoint, Run string
}

// Named reports whether s names entries to close: a run, or a connector. An empty selection names the whole
// queue, which no close ever takes (#2441).
func (s DlqSelection) Named() bool { return s.Run != "" || s.Connector != "" }

func (s DlqSelection) query() url.Values {
	q := url.Values{}
	if s.Connector != "" {
		q.Set("connector", s.Connector)
	}
	if s.Endpoint != "" {
		q.Set("endpoint", s.Endpoint)
	}
	if s.Run != "" {
		q.Set("run", s.Run)
	}
	return q
}

// DlqList fetches dead-letter entries via GET /api/platform/dlq, optionally
// filtered by sel; the server clamps limit to 200.
func (c *Client) DlqList(sel DlqSelection, limit int) ([]types.DeadLetter, error) {
	q := sel.query()
	if limit > 0 {
		q.Set("limit", strconv.Itoa(limit)) // forward the requested size; the server clamps it (<=200)
	}
	path := "/api/platform/dlq"
	if len(q) > 0 {
		path += "?" + q.Encode()
	}
	var out []types.DeadLetter
	if err := c.GET(path, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// DlqDiscard marks a dead-letter entry discarded (won't be retried) via
// POST /api/platform/dlq/{id}/discard.
func (c *Client) DlqDiscard(id string) error {
	return c.POST("/api/platform/dlq/"+id+"/discard", map[string]any{}, nil)
}

// DlqReplayed marks an entry replayed by newRunID, the run that carried the row again: the hub
// requires it (#1377).
func (c *Client) DlqReplayed(id, newRunID string) error {
	return c.POST("/api/platform/dlq/"+id+"/replayed?newRunId="+url.QueryEscape(newRunID), map[string]any{}, nil)
}

// DlqDiscardAll discards every waiting entry sel names in one gesture (#2441), via
// POST /api/platform/dlq/discard: how many it closed.
func (c *Client) DlqDiscardAll(sel DlqSelection) (int, error) {
	var out struct {
		Discarded int `json:"discarded"`
	}
	err := c.POST("/api/platform/dlq/discard?"+sel.query().Encode(), map[string]any{}, &out)
	return out.Discarded, err
}

// DlqReplayedAll marks every waiting entry sel names replayed by newRunID (#2441), via
// POST /api/platform/dlq/replayed: how many it closed.
func (c *Client) DlqReplayedAll(sel DlqSelection, newRunID string) (int, error) {
	q := sel.query()
	q.Set("newRunId", newRunID)
	var out struct {
		Replayed int `json:"replayed"`
	}
	err := c.POST("/api/platform/dlq/replayed?"+q.Encode(), map[string]any{}, &out)
	return out.Replayed, err
}

// DlqGet fetches one dead-letter entry by id via GET /api/platform/dlq/{id}.
func (c *Client) DlqGet(id string) (types.DeadLetter, error) {
	var out types.DeadLetter
	if err := c.GET("/api/platform/dlq/"+id, &out); err != nil {
		return types.DeadLetter{}, err
	}
	return out, nil
}

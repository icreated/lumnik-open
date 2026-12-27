package client

import (
	"context"
	"net/url"
	"strconv"
	"strings"
)

// Conflict is one fused-entity row with a source conflict or a lookup ambiguity: which entity,
// which record, which columns, and what each source (or each duplicate lookup row) said for them.
type Conflict struct {
	Entity    string                    `json:"entity"`
	Key       string                    `json:"key"`
	Columns   []string                  `json:"columns"`
	Conflicts map[string][]DetailSource `json:"conflicts"`
}

// SourceNames lists the distinct sources involved in this row's ledger, in the
// order the ledger first mentions them — the table's SOURCES column.
func (c Conflict) SourceNames() []string {
	seen := make(map[string]bool, len(c.Columns))
	var out []string
	for _, col := range c.Columns {
		for _, s := range c.Conflicts[col] {
			if !seen[s.Src] {
				seen[s.Src] = true
				out = append(out, s.Src)
			}
		}
	}
	return out
}

// Ledger shapes the row for the shared ledger renderer, keeping the server's column order.
func (c Conflict) Ledger() []DetailConflict {
	out := make([]DetailConflict, 0, len(c.Columns))
	for _, col := range c.Columns {
		out = append(out, DetailConflict{Column: col, Sources: c.Conflicts[col]})
	}
	return out
}

// ConflictList returns the open fusion conflicts across every entity the caller may
// read; the server silently skips entities outside the caller's scope grants. A non-empty
// entity narrows the list to that entity, the whole limit spent on it; naming one the caller
// may not read is refused (403), not skipped, and an unknown one is a 404.
//
// unread names the entities the hub could not read (#2745): their conflicts are unknown, which is not none. Naming one
// of them alone is a 503, with the reason.
func (c *Client) ConflictList(limit int, entity string) (rows []Conflict, unread []string, err error) {
	q := url.Values{"limit": {strconv.Itoa(limit)}}
	if entity != "" {
		q.Set("entity", entity)
	}
	header, err := c.exchange(context.Background(), c.http, 0, "GET", "/api/entities/conflicts?"+q.Encode(), nil, &rows)
	if err != nil {
		return nil, nil, err
	}
	if names := header.Get("X-Lumnik-Not-Read"); names != "" {
		for _, name := range strings.Split(names, ",") {
			if plain, err := url.QueryUnescape(name); err == nil {
				name = plain
			}
			unread = append(unread, name)
		}
	}
	return rows, unread, nil
}

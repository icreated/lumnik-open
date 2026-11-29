package client

import (
	"net/http"
	"net/url"
	"net/http/httptest"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/config"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// #2222: one decision by id, its body kept as the hub sent it; lm belongs to no app, so no scope is sent.
func TestInboxGet(t *testing.T) {
	body := `{"id":16,"reading":{"conditions":[{"value":5090.00}]}}`
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "/api/inbox/16", r.URL.Path)
		assert.Empty(t, r.URL.RawQuery)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(body))
	}))
	defer srv.Close()

	raw, err := New(config.Context{Server: srv.URL}).InboxGet(16)
	require.NoError(t, err)
	assert.JSONEq(t, body, string(raw))
	assert.Contains(t, string(raw), "5090.00")
}

func TestInboxList_parses(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "/api/inbox", r.URL.Path)
		assert.Equal(t, "25", r.URL.Query().Get("limit"))
		assert.Equal(t, "true", r.URL.Query().Get("all"))
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`[{"id":4212,"occurredAt":"2026-07-05T10:00:00Z","type":"decision.lyon-client-arrive",
			"process":"lyon-client-arrive","message":"Nouveau client à Lyon",
			"entity":"connector.t_cust_csv","entityKey":"e717","acked":false}]`))
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL})
	entries, err := c.InboxList(InboxQuery{Limit: 25, All: true})
	require.NoError(t, err)
	require.Len(t, entries, 1)
	assert.Equal(t, InboxEntry{
		ID: 4212, OccurredAt: "2026-07-05T10:00:00Z", Type: "decision.lyon-client-arrive",
		Process: "lyon-client-arrive", Message: "Nouveau client à Lyon",
		Entity: "connector.t_cust_csv", EntityKey: "e717", Acked: false,
	}, entries[0])
}

// #1356: the filters travel as query parameters, escaped; an empty one is not sent.
func TestInboxList_sendsTheFilters(t *testing.T) {
	var got url.Values
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = r.URL.Query()
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`[]`))
	}))
	defer srv.Close()
	c := New(config.Context{Server: srv.URL})

	_, err := c.InboxList(InboxQuery{Limit: 50, Process: "workflow:orders", Type: "decision.dormant.orders"})
	require.NoError(t, err)
	assert.Equal(t, "workflow:orders", got.Get("process"))
	assert.Equal(t, "decision.dormant.orders", got.Get("type"))
	assert.False(t, got.Has("all"))

	_, err = c.InboxList(InboxQuery{Limit: 50})
	require.NoError(t, err)
	assert.False(t, got.Has("process"))
	assert.False(t, got.Has("type"))
}

func TestInboxAck_postsTheAckPath(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "POST", r.Method)
		assert.Equal(t, "/api/inbox/4212/ack", r.URL.Path)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"acked":true}`))
	}))
	defer srv.Close()
	c := New(config.Context{Server: srv.URL})
	require.NoError(t, c.InboxAck(4212))
}

// #2213: a metric decision's evidence arrives as the hub wrote it, every number with its digits.
func TestInboxList_keepsTheEvidence(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`[{"id":1,"occurredAt":"2026-11-28T10:00:00Z","process":"p","message":"m",
			"entityKey":"k","evidence":{"margin":{"distance_inside":590.00}}}]`))
	}))
	defer srv.Close()

	entries, err := New(config.Context{Server: srv.URL}).InboxList(InboxQuery{Limit: 1})
	require.NoError(t, err)
	require.Len(t, entries, 1)
	assert.Contains(t, string(entries[0].Evidence), `590.00`)
}

package client

import (
	"io"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/config"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

func TestProcessApply_postsYaml(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "/api/processes/apply", r.URL.Path)
		assert.Equal(t, "application/yaml", r.Header.Get("Content-Type"))
		body, _ := io.ReadAll(r.Body)
		assert.Contains(t, string(body), "kind: Process")
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"name":"gold-arrive","table":"connector.t_cust_csv","emit":"decision.gold-arrive"}`))
	}))
	defer srv.Close()
	c := New(config.Context{Server: srv.URL})
	raw, err := c.ProcessApply([]byte("kind: Process\n"))
	require.NoError(t, err)
	assert.Contains(t, string(raw), "gold-arrive")
}

func TestProcessManifest_escapesName(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "/api/processes/gold%20arrive%2Fv2/manifest", r.URL.EscapedPath())
		w.Header().Set("Content-Type", "application/yaml")
		_, _ = w.Write([]byte("kind: Process\n"))
	}))
	defer srv.Close()
	c := New(config.Context{Server: srv.URL})
	raw, err := c.ProcessManifest("gold arrive/v2")
	require.NoError(t, err)
	assert.Contains(t, string(raw), "kind: Process")
}

func TestProcessList_parses(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "/api/processes", r.URL.Path)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`[{"name":"gold-arrive","table":"connector.t_cust_csv","emit":"decision.gold-arrive","enabled":true}]`))
	}))
	defer srv.Close()
	c := New(config.Context{Server: srv.URL})
	ps, err := c.ProcessList()
	require.NoError(t, err)
	require.Len(t, ps, 1)
	assert.Equal(t, ProcessInfo{Name: "gold-arrive", Table: "connector.t_cust_csv",
		Emit: "decision.gold-arrive", Enabled: true}, ps[0])
}

func TestProcessDelete_escapesNameAndSendsDelete(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, http.MethodDelete, r.Method)
		assert.Equal(t, "/api/processes/gold%20arrive%2Fv2", r.URL.EscapedPath())
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()
	c := New(config.Context{Server: srv.URL})
	require.NoError(t, c.ProcessDelete("gold arrive/v2"))
}

func TestProcessSetEnabled_putsTheFlagAndReadsItBack(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, http.MethodPut, r.Method)
		assert.Equal(t, "/api/processes/gold-arrive/enabled", r.URL.EscapedPath())
		body, _ := io.ReadAll(r.Body)
		assert.JSONEq(t, `{"enabled":false}`, string(body))
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"name":"gold-arrive","enabled":false}`))
	}))
	defer srv.Close()
	c := New(config.Context{Server: srv.URL})
	out, err := c.ProcessSetEnabled("gold-arrive", false)
	require.NoError(t, err)
	assert.Equal(t, ProcessEnabled{Name: "gold-arrive", Enabled: false}, *out)
}

// #2465: a disabled Process runs nothing, so its STATE says disabled — with the hub's reason when it gives one —
// never the phase its watch kept (baselining, observing), which the hub still sends and -o json still carries.
func TestProcessInfo_StateText(t *testing.T) {
	cases := []struct {
		name string
		p    ProcessInfo
		want string
	}{
		{"enabled, baselining", ProcessInfo{Enabled: true, State: "baselining"}, "baselining"},
		{"enabled, suspended with its reason", ProcessInfo{Enabled: true, State: "suspended", Reason: "no column x"},
			"suspended: no column x"},
		{"enabled, no state yet", ProcessInfo{Enabled: true}, ""},
		{"disabled, baselining", ProcessInfo{State: "baselining"}, "disabled"},
		{"disabled, observing", ProcessInfo{State: "observing"}, "disabled"},
		{"disabled with the reason an Entity's apply gave", ProcessInfo{State: "baselining",
			Reason: "the Entity's apply changed what it reads"}, "disabled: the Entity's apply changed what it reads"},
		{"disabled, no state", ProcessInfo{}, "disabled"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			assert.Equal(t, c.want, c.p.StateText())
		})
	}
}

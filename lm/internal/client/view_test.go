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

func TestViewRender_parsesTitleColumnsRows(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "/api/views/render", r.URL.Path)
		assert.Equal(t, []string{"segment=GOLD", "name~dup"}, r.URL.Query()["filter"])
		assert.Equal(t, "application/yaml", r.Header.Get("Content-Type"))
		body, _ := io.ReadAll(r.Body)
		assert.Contains(t, string(body), "kind: View")
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"title":"Clients",
			"columns":[{"name":"customer_code","label":"Code","pgType":"text"},
			           {"name":"name","label":"Name","pgType":"text"}],
			"rows":[{"customer_code":"C-1","name":"Alice"},
			        {"customer_code":"C-2","name":"Bob"}]}`))
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL})
	res, err := c.ViewRender([]byte("kind: View\n"), []string{"segment=GOLD", "name~dup"})
	require.NoError(t, err)

	assert.Equal(t, "Clients", res.Title)
	assert.Equal(t, []ViewColumn{{Name: "customer_code", Label: "Code", PgType: "text"}, {Name: "name", Label: "Name", PgType: "text"}}, res.Columns)
	assert.Equal(t, [][]string{{"C-1", "Alice"}, {"C-2", "Bob"}}, res.Rows)
	assert.False(t, res.Truncated)
}

func TestViewRender_carriesTruncated(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"title":"Clients","columns":[],"rows":[],"truncated":true}`))
	}))
	defer srv.Close()

	res, err := New(config.Context{Server: srv.URL}).ViewRender([]byte("kind: View\n"), nil)
	require.NoError(t, err)
	assert.True(t, res.Truncated)
}

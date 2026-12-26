package client

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/brand"
	"github.com/icreated/lumnik-open/lm/internal/config"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// #2663: an answer lm cannot read says which request, why it most likely happened and what to do; Go's decoding
// text (a Go type, a struct field) is the error's cause, never its words.

func hubAnswering(t *testing.T, body string) *Client {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(srv.Close)
	return New(config.Context{Server: srv.URL, Token: "tok"})
}

func otherRelease(request string) string {
	return "the hub's answer to " + request + " could not be read: lm " + brand.Version +
		" may be from another release than this hub — install the lm of the hub's release"
}

func notJSON(request string) string {
	return "the hub's answer to " + request + " is not JSON: is the context's server the hub, " +
		"and not a proxy or a login page answering for it?"
}

func TestAnAnswerLmCannotReadSaysTheRequestAndWhatToDo(t *testing.T) {
	for _, tc := range []struct {
		name, body string
		call       func(*Client) error
		want       string
	}{
		{"a shape lm does not know, its query left out", `{"recordsIn":"12"}`, func(c *Client) error {
			var out struct {
				RecordsIn int64 `json:"recordsIn"`
			}
			return c.GET("/api/platform/runs?connector=erp-7", &out)
		}, otherRelease("GET /api/platform/runs")},
		{"not JSON: another server answered", `<html><body>Sign in</body></html>`, func(c *Client) error {
			var out map[string]any
			return c.GET("/api/connectors", &out)
		}, notJSON("GET /api/connectors")},
		{"an apply's answer", `{"name":7}`, func(c *Client) error {
			_, err := c.MetricApply([]byte("kind: Metric"))
			return err
		}, otherRelease("POST /api/metrics/apply")},
		{"an answer kept as the hub wrote it", `<html>Sign in</html>`, func(c *Client) error {
			_, err := c.ApplyManifest([]byte("kind: Connector"))
			return err
		}, notJSON("POST /api/platform/connectors/apply")},
		{"an empty answer", ``, func(c *Client) error {
			_, err := c.MetricApply([]byte("kind: Metric"))
			return err
		}, "the hub's answer to POST /api/metrics/apply is empty: is the context's server the hub, " +
			"and not a proxy or a login page answering for it?"},
		{"an empty 200 where an answer is expected", ``, func(c *Client) error {
			var out struct {
				Answer string `json:"answer"`
			}
			return c.POST("/api/platform/rag/chat", map[string]any{"question": "q"}, &out)
		}, "the hub's answer to POST /api/platform/rag/chat is empty: is the context's server the hub, " +
			"and not a proxy or a login page answering for it?"},
		{"a search answer that goes on after its first value", `{"hits":[]} {"hits":[]}`, func(c *Client) error {
			_, err := c.SearchQuery(SearchQueryParams{Text: "q"})
			return err
		}, notJSON("GET /api/search")},
		{"a metric answer followed by text", `{"name":"ca"} trailing`, func(c *Client) error {
			_, err := c.MetricGet("ca")
			return err
		}, notJSON("GET /api/metrics/ca")},
		{"a search: the searched words are not the request", `{"hits":"none"}`, func(c *Client) error {
			_, err := c.SearchQuery(SearchQueryParams{Text: "Dupont"})
			return err
		}, otherRelease("GET /api/search")},
	} {
		t.Run(tc.name, func(t *testing.T) {
			err := tc.call(hubAnswering(t, tc.body))

			require.Error(t, err)
			assert.Equal(t, tc.want, err.Error())
			var unreadable *AnswerUnreadable
			require.ErrorAs(t, err, &unreadable)
			assert.Error(t, unreadable.Err, "the decoder's own error is kept")
		})
	}
}

func TestReadAnswerWithNoRequestSaysTheAnswer(t *testing.T) {
	var out struct {
		N int `json:"n"`
	}

	err := ReadAnswer("", []byte(`{"n":"x"}`), &out)

	assert.EqualError(t, err, "the hub's answer could not be read: lm "+brand.Version+
		" may be from another release than this hub — install the lm of the hub's release")
	var shape *json.UnmarshalTypeError
	assert.ErrorAs(t, err, &shape, "errors.As reaches the decoder's error")
}

// A body cut short (a timeout, a reset) is not an answer of another shape or another server's: it fails as itself.
func TestABodyCutShortFailsAsItself(t *testing.T) {
	var out map[string]any

	err := hubCuttingItsBody(t, 200).GET("/api/platform/runs", &out)

	require.Error(t, err)
	var unreadable *AnswerUnreadable
	assert.False(t, errors.As(err, &unreadable), "got %q", err)
}

// a server that announces more body than it sends: the read of the body is cut short
func hubCuttingItsBody(t *testing.T, status int) *Client {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Length", "100")
		w.WriteHeader(status)
		_, _ = w.Write([]byte(`{"error":`))
	}))
	t.Cleanup(srv.Close)
	return New(config.Context{Server: srv.URL, Token: "tok"})
}

// A refusal whose body is cut short is still the refusal: its status reaches the caller (a 401's re-login, a 404's
// absent door), as before #2663.
func TestARefusalCutShortIsStillTheRefusal(t *testing.T) {
	var out map[string]any

	err := hubCuttingItsBody(t, 401).GET("/api/platform/runs", &out)

	var apiErr *APIError
	require.ErrorAs(t, err, &apiErr)
	assert.Equal(t, 401, apiErr.Status)
}

// A call that reads no answer (out == nil) is done when the hub said so: a body cut short while it drains is not a
// failure a script would retry.
func TestACallThatReadsNoAnswerIgnoresABodyCutShort(t *testing.T) {
	assert.NoError(t, hubCuttingItsBody(t, 200).POST("/api/inbox/7/ack", map[string]any{}, nil))
}

// A call that reads no answer, and a 204 (the hub saying itself there is none), stay a success on an empty body.
func TestAnEmptyBodyIsASuccessWhereNoAnswerIsRead(t *testing.T) {
	assert.NoError(t, hubAnswering(t, ``).POST("/api/inbox/7/ack", map[string]any{}, nil))

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	t.Cleanup(srv.Close)
	var out map[string]any
	assert.NoError(t, New(config.Context{Server: srv.URL, Token: "tok"}).GET("/api/units", &out))
}

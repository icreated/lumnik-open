package client

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/config"
	"github.com/stretchr/testify/require"
)

// lm_user is enough to ask and to chat (#2880): a hub that keeps /api/platform/* for integrators, as PlatformApiAuthFilter
// does, still answers, because both calls take the business door.
func TestAskAndChatNeedLmUserOnly(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/api/rag/chat" {
			w.WriteHeader(http.StatusForbidden)
			_, _ = w.Write([]byte("missing role lm_integrator"))
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"answer":"3"}`))
	}))
	t.Cleanup(srv.Close)
	c := New(config.Context{Server: srv.URL, Token: "tok"})

	t.Run("ask", func(t *testing.T) {
		res, err := c.RagAsk("how many?", "desk", "", "")
		require.NoError(t, err)
		require.Equal(t, "3", res.Answer)
	})
	t.Run("chat", func(t *testing.T) {
		res, err := c.RagChatScoped("what is late?", "", "desk", 10)
		require.NoError(t, err)
		require.Equal(t, "3", res.Answer)
	})
}

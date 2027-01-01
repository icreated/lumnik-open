package client

import (
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/config"
)

// Model-bound calls (ask, chat, view generate) must survive a server that thinks
// longer than the fast client's 30s budget: CPU inference legitimately takes
// minutes on a cold model. The test shrinks the fast budget to milliseconds and
// serves slower than it — a call still riding c.http fails here.
func TestModelBoundCallsSurviveSlowServer(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(80 * time.Millisecond)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"answer":"ok","sql":"SELECT 1","rowCount":0,"rows":[]}`))
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL, Token: "static-token"})
	c.http.Timeout = 20 * time.Millisecond // the fast budget, shrunk for the test

	// Control: prove the probe CAN fail — a plain POST on the fast client dies.
	if err := c.POST("/anything", map[string]any{}, nil); err == nil {
		t.Fatal("control: the fast client should have timed out — the probe cannot fail")
	}

	if _, err := c.RagAsk("q", "", "", ""); err != nil {
		t.Errorf("RagAsk must ride the slow client: %v", err)
	}
	if _, err := c.RagChat("q", "", 3); err != nil {
		t.Errorf("RagChat must ride the slow client: %v", err)
	}
	if _, err := c.RagChatScoped("q", "", "achat", 3); err != nil {
		t.Errorf("RagChatScoped must ride the slow client: %v", err)
	}
	if _, err := c.ViewGenerate("achat", "les clients gold"); err != nil {
		t.Errorf("ViewGenerate must ride the slow client: %v", err)
	}
}

// EntityResolve replays a resolution pass synchronously over one entity's WHOLE extent — a bulk
// SQL scan across every source, not an LLM call, but the same reason as the model-bound calls
// above: it can legitimately outrun the fast client's 30s budget on a large entity, and a
// timeout there loses the pass summary even though the hub-side replay keeps running to
// completion regardless. Same shrink-and-prove pattern, its own test: the justification differs
// even though the mechanism is identical.
func TestEntityResolveSurvivesSlowServer(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(80 * time.Millisecond)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"rowsSeen":0,"resolved":0,"ambiguous":0,"unresolvedNoRule":0,
			"unresolvedProvider":0,"newlyMinted":0,"providerCalls":0,"providerFailures":0,"ruleHits":{}}`))
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL, Token: "static-token"})
	c.http.Timeout = 20 * time.Millisecond // the fast budget, shrunk for the test

	if err := c.POST("/anything", map[string]any{}, nil); err == nil {
		t.Fatal("control: the fast client should have timed out — the probe cannot fail")
	}

	if _, err := c.EntityResolve("Customer"); err != nil {
		t.Errorf("EntityResolve must ride the slow client: %v", err)
	}
}

// A CSV load is written while the caller waits: 140,000 rows, inside the documented 10 MB, outran the fast client's 30 s,
// and lm said it had failed while the hub went on loading (#2705). Both calls, the upload and the remote one.
func csvLoads(t *testing.T) map[string]func(*Client) error {
	path := filepath.Join(t.TempDir(), "big.csv")
	if err := os.WriteFile(path, []byte("a\n1\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	return map[string]func(*Client) error{
		"upload": func(c *Client) error {
			f, err := os.Open(path)
			if err != nil {
				return err
			}
			defer f.Close()
			_, err = c.CsvIngest(f, path, CsvIngestOpts{Name: "big"})
			return err
		},
		"remote": func(c *Client) error {
			_, err := c.CsvIngestRemote(map[string]any{"kind": "sftp"}, CsvIngestOpts{Name: "big", Scope: "bigs"})
			return err
		},
	}
}

func slowHub(t *testing.T, answersAfter time.Duration) *Client {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.Copy(io.Discard, r.Body)
		select {
		case <-time.After(answersAfter):
		case <-r.Context().Done():
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"tableName":"ext.big","rowsRead":1,"rowsWritten":1}`))
	}))
	t.Cleanup(srv.Close)
	c := New(config.Context{Server: srv.URL, Token: "static-token"})
	c.http.Timeout = 20 * time.Millisecond // the fast budget, shrunk for the test
	return c
}

func TestCsvIngestSurvivesASlowLoad(t *testing.T) {
	for name, load := range csvLoads(t) {
		t.Run(name, func(t *testing.T) {
			c := slowHub(t, 80*time.Millisecond)
			if err := c.POST("/anything", map[string]any{}, nil); err == nil {
				t.Fatal("control: the fast client should have timed out — the probe cannot fail")
			}
			if err := load(c); err != nil {
				t.Errorf("a CSV load must not ride the fast client: %v", err)
			}
		})
	}
}

// When its own deadline passes, the load may still be going on: said, with where to look and what to do.
func TestCsvIngestPastItsDeadlineSaysTheHubMayStillBeLoading(t *testing.T) {
	budget := csvLoadTimeout
	csvLoadTimeout = 50 * time.Millisecond
	t.Cleanup(func() { csvLoadTimeout = budget })
	for name, load := range csvLoads(t) {
		t.Run(name, func(t *testing.T) {
			err := load(slowHub(t, 5*time.Second))
			if err == nil {
				t.Fatal("the deadline should have passed")
			}
			for _, said := range []string{"no answer within 50ms", "may still be loading", "lm data tables", "Running the same command again is safe"} {
				if !strings.Contains(err.Error(), said) {
					t.Errorf("%q does not say %q", err, said)
				}
			}
			if strings.Contains(err.Error(), "context deadline exceeded") {
				t.Errorf("%q speaks Go", err)
			}
		})
	}
}

// A hub that never takes the request has nothing to load: not « may still be loading » (review of #2705).
func TestCsvIngestNeverTakenSaysNothingWasLoaded(t *testing.T) {
	budget := csvLoadTimeout
	csvLoadTimeout = 50 * time.Millisecond
	t.Cleanup(func() { csvLoadTimeout = budget })
	silent, err := net.Listen("tcp", "127.0.0.1:0") // takes the connection, never the TLS handshake
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()
	for name, load := range csvLoads(t) {
		t.Run(name, func(t *testing.T) {
			err := load(New(config.Context{Server: "https://" + silent.Addr().String(), Token: "static-token"}))
			if err == nil || !strings.Contains(err.Error(), "nothing was loaded") || strings.Contains(err.Error(), "still be loading") {
				t.Errorf("got %v", err)
			}
		})
	}
}

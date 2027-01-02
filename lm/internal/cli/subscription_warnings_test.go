package cli

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// A rule or a target the hub stored with a warning (#2896): said on stderr, the confirmation on stdout, exit 0.
func TestAdd_saysWhatTheHubWarnedOf(t *testing.T) {
	const warning = "no event of this hub matches 'connector.run.fail'"
	for name, c := range map[string]struct {
		args []string
		want string
	}{
		"notify":      {[]string{"notify", "add", "--events", "connector.run.fail", "--to", "adv@client.example"}, "rule 3:"},
		"integration": {[]string{"integration", "add", "typo", "--url", "https://n8n.local/wh", "--events", "connector.run.fail", "--secret-stdin"}, "registered:"},
	} {
		t.Run(name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "application/json")
				w.WriteHeader(201)
				_, _ = w.Write([]byte(`{"id":3,"name":"typo","warnings":["` + warning + `"]}`))
			}))
			defer srv.Close()
			setupCfg(t, srv.URL)

			stdout, stderr, err := runCLI(t, "s3cret\n", c.args...)
			if err != nil {
				t.Fatalf("execute: %v", err)
			}
			if stderr != "warning: "+warning+"\n" {
				t.Errorf("stderr = %q", stderr)
			}
			if !strings.Contains(stdout, c.want) || strings.Contains(stdout, warning) {
				t.Errorf("stdout = %q", stdout)
			}
		})
	}
}

package cli

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// The ages speak English, like the rest of lm (#1336).
func TestHumanizeAge(t *testing.T) {
	now := time.Date(2026, 7, 5, 12, 0, 0, 0, time.UTC)
	assert.Equal(t, "just now", humanizeAge(now.Add(-30*time.Second), now))
	assert.Equal(t, "5min", humanizeAge(now.Add(-5*time.Minute), now))
	assert.Equal(t, "2h", humanizeAge(now.Add(-2*time.Hour), now))
	assert.Equal(t, "yesterday", humanizeAge(now.Add(-30*time.Hour), now))
	assert.Equal(t, "3d", humanizeAge(now.Add(-72*time.Hour), now))
}

func TestQuandOf(t *testing.T) {
	now := time.Date(2026, 7, 5, 12, 0, 0, 0, time.UTC)
	// fractional seconds (Java Instant.toString with sub-second precision) must still humanize
	// (elapsed is 1h59m59.876544s; humanizeAge truncates, so the bucket is "1h", not "2h")
	assert.Equal(t, "1h", quandOf("2026-07-05T10:00:00.123456Z", now))
	// plain RFC3339 (no fraction) also humanizes
	assert.Equal(t, "5min", quandOf("2026-07-05T11:55:00Z", now))
	// unparseable → raw string fallback (never a crash)
	assert.Equal(t, "not-a-time", quandOf("not-a-time", now))
}

func TestInboxRow_ackedMarker(t *testing.T) {
	now := time.Date(2026, 7, 5, 12, 0, 0, 0, time.UTC)
	e := client.InboxEntry{ID: 4212, OccurredAt: "2026-07-05T10:00:00Z",
		Process: "lyon-client-arrive", Message: "Nouveau client à Lyon", EntityKey: "e717", Acked: true}
	row := inboxRow(e, now)
	// columns: ID(0) WHEN(1) PROCESS(2) MESSAGE(3) ENTITY_KEY(4)
	assert.Equal(t, "4212", row[0]) // the ID column
	assert.Equal(t, "Nouveau client à Lyon [acked]", row[3]) // marked with the gesture's own word
	e.Acked = false
	assert.Equal(t, "Nouveau client à Lyon", inboxRow(e, now)[3])
}

// An English header in an English CLI: WHEN, as on :outputs (#1175).
func TestInboxCmd_header(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`[{"id":1,"occurredAt":"2026-07-05T10:00:00Z","process":"p","message":"m","entityKey":"k"}]`))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)
	out := runRoot(t, "inbox")
	assert.Equal(t, []string{"ID", "WHEN", "PROCESS", "MESSAGE", "ENTITY_KEY"}, strings.Fields(strings.SplitN(out, "\n", 2)[0]))
}

// #2222: lm inbox get prints the decision's detail; -o json the hub's body, digits as written.
func TestInboxGetCmd(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "/api/inbox/16", r.URL.Path)
		_, _ = w.Write([]byte(`{"id":16,"occurredAt":"2026-11-28T23:26:09Z","process":"p","message":"m","entityKey":"k",` +
			`"evidence":{"condition":["x > 4500"]},"reading":{"match":"all","endsWhen":"any","conditions":[{"column":"x",` +
			`"operator":">","value":5090.00,"unit":"EUR","definition":null,"operand":{"kind":"numeric","value":"4500"},"endOperator":"<="}]}}`))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)
	out := runRoot(t, "inbox", "get", "16")
	assert.Contains(t, out, "WHY        x > 4500: 5090.00 EUR")
	assert.Contains(t, out, "ENDS WHEN  x <= 4500")
	assert.Contains(t, runRoot(t, "-o", "json", "inbox", "get", "16"), `"value": 5090.00`)
	assert.Contains(t, runRoot(t, "-o", "yaml", "inbox", "get", "16"), `value: 5090.00`)
}

// #2269: the detail rounds a share for reading; -o json and -o yaml keep the hub's digits.
func TestInboxGetCmd_aShareForReading(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"id":10,"occurredAt":"2026-12-03T07:47:00Z","process":"p","message":"m","entityKey":"k",` +
			`"evidence":{},"reading":{"match":"all","endsWhen":"any","conditions":[{"column":"part",` +
			`"operator":">=","value":27.8695857458810666,"unit":"%","definition":null,"operand":{"kind":"numeric","value":"25"},"endOperator":"<"}]}}`))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)
	out := runRoot(t, "inbox", "get", "10")
	assert.Contains(t, out, "WHY        part >= 25: 27.87 %\n")
	assert.Contains(t, runRoot(t, "-o", "json", "inbox", "get", "10"), `"value": 27.8695857458810666`)
	assert.Contains(t, runRoot(t, "-o", "yaml", "inbox", "get", "10"), `value: 27.8695857458810666`)
}

func TestInboxGetCmd_aNumericID(t *testing.T) {
	cmd := newInboxCmd()
	var out bytes.Buffer
	cmd.SetOut(&out)
	cmd.SetErr(&out)
	cmd.SetArgs([]string{"get", "x"})
	err := cmd.Execute()
	require.Error(t, err)
	assert.Equal(t, "ID must be a number (from `lm inbox`): x", err.Error())
}

func TestInboxAckCmd_requiresOneIntArg(t *testing.T) {
	cmd := newInboxCmd()
	var out bytes.Buffer
	cmd.SetOut(&out)
	cmd.SetErr(&out)
	cmd.SetArgs([]string{"ack"}) // missing the ID
	err := cmd.Execute()
	require.Error(t, err)
	assert.Contains(t, err.Error(), "arg")
}

func TestInboxCmd_limitFlagIsWired(t *testing.T) {
	// An empty home: "no context configured" must not depend on the developer's own ~/.lm/config.yaml,
	// or the command reaches their real hub and succeeds.
	t.Setenv("HOME", t.TempDir())
	cmd := newInboxCmd()
	var out bytes.Buffer
	cmd.SetOut(&out)
	cmd.SetErr(&out)
	cmd.SetArgs([]string{"--limit", "10"})
	err := cmd.Execute()

	// no context configured → fails at client resolution, NOT flag parsing
	require.Error(t, err)
	assert.NotContains(t, err.Error(), "unknown flag")
}

// #2213: -o json and -o yaml print a metric decision's evidence, numbers as the hub wrote them; the table stays five
// columns.
func TestInboxCmd_jsonAndYamlKeepTheEvidence(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`[{"id":1,"occurredAt":"2026-11-28T10:00:00Z","process":"p","message":"m","entityKey":"k",` +
			`"evidence":{"margin":{"distance_inside":590.00}}}]`))
	}))
	defer srv.Close()
	setupCfg(t, srv.URL)
	assert.Contains(t, runRoot(t, "-o", "json", "inbox"), `"distance_inside": 590.00`)
	assert.Contains(t, runRoot(t, "-o", "yaml", "inbox"), `distance_inside: 590.00`)
	out := runRoot(t, "inbox")
	assert.Equal(t, []string{"ID", "WHEN", "PROCESS", "MESSAGE", "ENTITY_KEY"}, strings.Fields(strings.SplitN(out, "\n", 2)[0]))
}

// #2223: `inbox get --explain` asks the explanation door after the detail and prints the model's sentence below it.
func explanationHub(t *testing.T, status int, answer string, asked *[]string) {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, "/explanation") {
			*asked = append(*asked, r.Method+" "+r.URL.RequestURI())
			w.WriteHeader(status)
			_, _ = w.Write([]byte(answer))
			return
		}
		_, _ = w.Write([]byte(`{"id":16,"occurredAt":"2026-11-28T23:26:09Z","process":"p","message":"m","entityKey":"k",` +
			`"explainable":true,"evidence":{"condition":["x > 4500"],"margin":{"distance_inside":590.00}}}`))
	}))
	t.Cleanup(srv.Close)
	setupCfg(t, srv.URL)
}

func TestInboxGetCmd_explain(t *testing.T) {
	var asked []string
	explanationHub(t, 200, `{"text":"The order is 590.00 over 4500.","lang":"en"}`, &asked)
	out, errOut, code := runCmd(t, "inbox", "get", "16", "--explain")
	assert.Equal(t, 0, code, errOut)
	assert.Contains(t, out, "MESSAGE    m\n")
	assert.Contains(t, out, "EXPLAINED  The order is 590.00 over 4500.\n           (written by the model")
	assert.Less(t, strings.Index(out, "MESSAGE"), strings.Index(out, "EXPLAINED"), "the detail first")
	assert.Equal(t, []string{"POST /api/inbox/16/explanation?lang=en"}, asked)

	asked = nil
	_, _, code = runCmd(t, "inbox", "get", "16", "--explain", "--lang", "fr")
	assert.Equal(t, 0, code)
	assert.Equal(t, []string{"POST /api/inbox/16/explanation?lang=fr"}, asked)
}

func TestInboxGetCmd_explainRefused(t *testing.T) {
	var asked []string
	explanationHub(t, 200, `{"refused":"dispute"}`, &asked)
	out, _, code := runCmd(t, "inbox", "get", "16", "--explain")
	assert.Equal(t, 0, code)
	assert.Contains(t, out, "EXPLAINED  refused (silent on the disputed rows): the detail above stands alone\n")
}

func TestInboxGetCmd_explainWithoutAModel(t *testing.T) {
	var asked []string
	explanationHub(t, 503, `{"error":"no model"}`, &asked)
	out, errOut, code := runCmd(t, "inbox", "get", "16", "--explain")
	assert.NotEqual(t, 0, code)
	assert.Contains(t, out, "MESSAGE    m\n", "the detail is printed first")
	assert.NotContains(t, out, "EXPLAINED")
	assert.Contains(t, errOut, "no model")
}

func TestInboxGetCmd_explainJSON(t *testing.T) {
	var asked []string
	explanationHub(t, 200, `{"text":"The order is 590.00 over 4500.","lang":"en"}`, &asked)
	out := runRoot(t, "-o", "json", "inbox", "get", "16", "--explain")
	var got map[string]json.RawMessage
	require.NoError(t, json.Unmarshal([]byte(out), &got))
	assert.Contains(t, string(got["evidence"]), "590.00", "the detail's digits as the hub wrote them")
	assert.JSONEq(t, `{"text":"The order is 590.00 over 4500.","lang":"en"}`, string(got["explanation"]))
	assert.Contains(t, got, "id")
}

// #2327: the hub's `explainable` is the one rule. False asks no model: lm says so below the detail, and -o json keeps the
// refusal it always gave. True, or absent (a hub older than the flag), asks the door, whose own answer stands.
func TestInboxGetCmd_explainAsksOnlyWhatTheHubSaysIsExplainable(t *testing.T) {
	cases := []struct {
		name, flag string
		asks       bool
	}{{"false", `"explainable":false,`, false}, {"true", `"explainable":true,`, true},
		{"absent (an old hub)", "", true}}
	for _, c := range cases {
		var asked []string
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if strings.HasSuffix(r.URL.Path, "/explanation") {
				asked = append(asked, r.URL.RequestURI())
				_, _ = w.Write([]byte(`{"refused":"condition"}`))
				return
			}
			_, _ = w.Write([]byte(`{"id":16,"occurredAt":"2026-11-28T23:26:09Z","process":"p","message":"m",` + c.flag +
				`"evidence":{"condition":["x > 4500"]}}`))
		}))
		setupCfg(t, srv.URL)
		out, _, code := runCmd(t, "inbox", "get", "16", "--explain")
		assert.Equal(t, 0, code, c.name)
		assert.Contains(t, out, "MESSAGE    m\n", c.name)
		js := runRoot(t, "-o", "json", "inbox", "get", "16", "--explain")
		var got map[string]json.RawMessage
		require.NoError(t, json.Unmarshal([]byte(js), &got), c.name)
		if c.asks {
			assert.NotContains(t, out, "not asked", c.name)
			assert.Contains(t, out, "refused", c.name)
			assert.JSONEq(t, `{"refused":"condition"}`, string(got["explanation"]), c.name)
			assert.Len(t, asked, 2, c.name)
		} else {
			assert.Contains(t, out,
				"EXPLAINED  not asked (not a decision its evidence can explain): the detail above stands alone\n", c.name)
			assert.JSONEq(t, `{"refused":"evidence"}`, string(got["explanation"]), "the refusal -o json always gave: "+c.name)
			assert.Empty(t, asked, c.name)
		}
		srv.Close()
	}
}

func TestInboxGetCmd_langIsRefusedBeforeAnyCall(t *testing.T) {
	for _, lang := range []string{"", " fr", "fr ", "FR", "de"} {
		var asked []string
		explanationHub(t, 200, `{"text":"x"}`, &asked)
		err := runRootErr(t, "inbox", "get", "16", "--explain", "--lang", lang)
		require.Error(t, err, "%q", lang)
		assert.Equal(t, "--lang must be en or fr", err.Error())
		assert.Empty(t, asked, "%q", lang)
	}
}

func TestInboxGetCmd_withoutExplainNoExplanationIsAsked(t *testing.T) {
	var asked []string
	explanationHub(t, 200, `{"text":"x"}`, &asked)
	out := runRoot(t, "inbox", "get", "16")
	assert.NotContains(t, out, "EXPLAINED")
	assert.Empty(t, asked)
}

// #2223: the model's text and an unknown refusal reason reach the terminal through lm's textsafe writers, as every hub
// text does: a bidi override or an escape sequence written by the model is shown escaped, never obeyed.
func TestInboxGetCmd_explanationIsSanitized(t *testing.T) {
	var asked []string
	explanationHub(t, 200, `{"text":"8 days ‮ left \u001b[2J","lang":"en"}`, &asked)
	out, _, code := runCmd(t, "inbox", "get", "16", "--explain")
	assert.Equal(t, 0, code)
	assertSanitized(t, "the model's text", out)
	assert.NotContains(t, out, "\x1b")

	explanationHub(t, 200, `{"refused":"new‮reason"}`, &asked)
	out, _, code = runCmd(t, "inbox", "get", "16", "--explain")
	assert.Equal(t, 0, code)
	assertSanitized(t, "an unknown refusal reason", out)
}

// #2223 (code review): the explanation joins the hub's detail as written — its members' order, its text unescaped.
func TestInboxGetCmd_explainJSONKeepsTheHubsBody(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, "/explanation") {
			_, _ = w.Write([]byte(`{"text":"R&D < 4500","lang":"en"}`))
			return
		}
		_, _ = w.Write([]byte(`{"id":16,"occurredAt":"2026-11-28T23:26:09Z","process":"p","message":"Pièces R&D < seuil","explainable":true}`))
	}))
	t.Cleanup(srv.Close)
	setupCfg(t, srv.URL)
	out := runRoot(t, "-o", "json", "inbox", "get", "16", "--explain")
	assert.Contains(t, out, `"message": "Pièces R&D < seuil"`)
	assert.Contains(t, out, `"text": "R&D < 4500"`)
	assert.Less(t, strings.Index(out, `"id"`), strings.Index(out, `"occurredAt"`), "the hub's order")
	assert.Less(t, strings.Index(out, `"message"`), strings.Index(out, `"explanation"`), "the explanation last")
}

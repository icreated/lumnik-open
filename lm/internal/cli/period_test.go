package cli

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// A close as the hub answers it (#2302): two tiers, a default, four subjects — one unresolved.
const periodBody = `{"name":"bonus-q3","scope":"desk","source":{"kind":"entity","name":"scenariocommercial"},
 "tiers":[{"name":"gold","process":"bonus-gold","processRevision":3},{"name":"silver","process":"bonus-silver","processRevision":2}],
 "defaultTier":"standard",
 "metrics":[{"name":"bonus_ventes","title":"Ventes du trimestre","definition_version":2,"generation":417,
   "as_of":"2026-09-30T17:55:00Z","computed_at":"2026-09-30T17:56:12.123456Z"}],
 "freshness":[{"table":"connector.t_ventes","last_run":"8c1f","last_run_ended_at":"2026-09-30T17:54:00Z",
   "run_in_progress":true,"coverage_at":"2026-09-30T17:50:00Z"}],
 "closedAt":"2026-09-30T18:00:00.123456Z","closedBy":7,"replaces":null,"replacedBy":null,"subjectCount":4,
 "subjects":[
  {"subject":{"commercial":"V-01"},"tier":"gold","membership":{"gold":"INSIDE","silver":"INSIDE"},
   "values":[{"column":"ca","value":125000.00,"unit":"EUR","definition":"sum(montant_ht), by commercial","metric":"bonus_ventes"}]},
  {"subject":{"commercial":"V-02"},"tier":"silver","membership":{"gold":"OUTSIDE","silver":"INSIDE"},
   "values":[{"column":"ca","value":90000,"unit":"EUR","definition":"sum(montant_ht), by commercial","metric":"bonus_ventes"}]},
  {"subject":{"commercial":"V-03"},"tier":"standard","membership":{"gold":"OUTSIDE","silver":"OUTSIDE"},
   "values":[{"column":"ca","value":40000,"unit":"EUR","definition":"sum(montant_ht), by commercial","metric":"bonus_ventes"}]},
  {"subject":{"commercial":"V-04"},"tier":null,"membership":{"gold":"UNKNOWN","silver":"INSIDE"},
   "values":[{"column":"ca","value":null,"unit":"EUR","definition":"sum(montant_ht), by commercial","metric":"bonus_ventes"}]}]}`

// periodServer answers the period doors and records what lm sent.
func periodServer(t *testing.T, status int, body string, sent *[]string) *httptest.Server {
	t.Helper()
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		in, _ := io.ReadAll(r.Body)
		*sent = append(*sent, r.Method+" "+r.URL.Path+" "+string(in))
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
}

func TestPeriodClose_sendsTheTiersInOrderAndSaysWhatItClosed(t *testing.T) {
	var sent []string
	srv := periodServer(t, 201, periodBody, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)

	out := runRoot(t, "period", "close", "bonus-q3", "--tier", "gold=bonus-gold", "--tier", "silver=bonus-silver",
		"--default", "standard")

	require.Len(t, sent, 1)
	assert.True(t, strings.HasPrefix(sent[0], "POST /api/periods "), sent[0])
	var req map[string]any
	require.NoError(t, json.Unmarshal([]byte(strings.SplitN(sent[0], " ", 3)[2]), &req))
	assert.Equal(t, "bonus-q3", req["name"])
	assert.Equal(t, "standard", req["default"])
	assert.NotContains(t, req, "replaces")
	tiers := req["tiers"].([]any)
	assert.Equal(t, "gold", tiers[0].(map[string]any)["name"])
	assert.Equal(t, "bonus-silver", tiers[1].(map[string]any)["process"])
	assert.Equal(t, "Closed period bonus-q3: 4 subjects — gold 1 · silver 1 · standard 1 · unresolved 1\n", out)
}

func TestPeriodClose_sendsTheCloseItReplaces(t *testing.T) {
	var sent []string
	srv := periodServer(t, 201, periodBody, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	runRoot(t, "period", "close", "bonus-q3-fix", "--tier", "gold=bonus-gold", "--default", "standard",
		"--replaces", "bonus-q3")
	assert.Contains(t, sent[0], `"replaces":"bonus-q3"`)
}

func TestPeriodClose_aMalformedTierIsRefusedBeforeAnyCall(t *testing.T) {
	for _, tier := range [][]string{{"gold"}, {"=bonus-gold"}, {"gold="}, {"gold=a", "gold=b"}} {
		var sent []string
		srv := periodServer(t, 201, periodBody, &sent)
		setupCfg(t, srv.URL)
		args := []string{"period", "close", "q3", "--default", "standard"}
		for _, x := range tier {
			args = append(args, "--tier", x)
		}
		err := runRootErr(t, args...)
		srv.Close()
		assert.Error(t, err, tier)
		assert.Empty(t, sent, "nothing sent for %v", tier)
	}
}

func TestPeriodClose_theHubsRefusalIsSaid(t *testing.T) {
	var sent []string
	srv := periodServer(t, 409, `{"error":"not ready: metric bonus_ventes has no result yet"}`, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	err := runRootErr(t, "period", "close", "q3", "--tier", "gold=bonus-gold", "--default", "standard")
	require.Error(t, err)
	assert.Contains(t, err.Error(), "409")
	assert.Contains(t, err.Error(), "not ready: metric bonus_ventes has no result yet")
}

func TestPeriodList_oneLinePerClose(t *testing.T) {
	var sent []string
	srv := periodServer(t, 200, `[{"name":"bonus-q3-fix","scope":"desk","source":{"kind":"entity","name":"scenariocommercial"},
	  "closedAt":"2026-10-02T09:00:00Z","closedBy":7,"replaces":"bonus-q3","replacedBy":null,"subjectCount":4},
	 {"name":"bonus-q3","scope":"desk","source":{"kind":"entity","name":"scenariocommercial"},
	  "closedAt":"2026-09-30T18:00:00Z","closedBy":7,"replaces":null,"replacedBy":"bonus-q3-fix","subjectCount":4}]`, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	out := runRoot(t, "period", "list")
	lines := strings.Split(strings.TrimSpace(out), "\n")
	assert.Equal(t, []string{"NAME", "CLOSED", "SCOPE", "SOURCE", "SUBJECTS", "REPLACES", "REPLACED", "BY"},
		strings.Fields(lines[0]))
	assert.Contains(t, lines[1], "bonus-q3-fix")
	assert.Contains(t, lines[1], "entity scenariocommercial")
	assert.Contains(t, lines[2], "bonus-q3-fix")
	assert.Equal(t, "GET /api/periods ", sent[0])
}

func TestPeriodGet_theDetail(t *testing.T) {
	var sent []string
	srv := periodServer(t, 200, periodBody, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	out := runRoot(t, "period", "get", "bonus-q3")
	assert.Equal(t, "GET /api/periods/bonus-q3 ", sent[0])
	for _, want := range []string{
		"PERIOD     bonus-q3",
		"SCOPE      desk",
		"SOURCE     entity scenariocommercial",
		"TIERS      gold=bonus-gold > silver=bonus-silver > standard",
		"METRIC     Ventes du trimestre · result 417 · definition 2",
		"SOURCES    connector.t_ventes: last run ended ",
		"running at the cut",
	} {
		assert.Contains(t, out, want)
	}
	rows := strings.Split(out[strings.Index(out, "SUBJECT"):], "\n")
	assert.Equal(t, []string{"SUBJECT", "TIER", "GOLD", "SILVER", "CA"}, strings.Fields(rows[0]))
	assert.Equal(t, []string{"V-01", "gold", "in", "in", "125000.00", "EUR"}, strings.Fields(rows[1]))
	assert.Equal(t, []string{"V-04", "unresolved", "?", "in", "—"}, strings.Fields(rows[4]))
}

func TestPeriodGet_noSubjectAndJsonUntouched(t *testing.T) {
	empty := strings.Replace(strings.Replace(periodBody, `"subjectCount":4`, `"subjectCount":0`, 1),
		periodBody[strings.Index(periodBody, `"subjects":[`):], `"subjects":[]}`, 1)
	var sent []string
	srv := periodServer(t, 200, empty, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	assert.Contains(t, runRoot(t, "period", "get", "bonus-q3"), "no subject")
	assert.Contains(t, runRoot(t, "period", "get", "bonus-q3", "-o", "json"), `"subjectCount": 0`)
}

// A subject of two keys names each, in the order the hub wrote them (jsonb's, not the by's): a bare "7 C-001" would
// not say which is which (review of #2302 PR 3).
func TestPeriodGet_aSubjectOfTwoKeysNamesThem(t *testing.T) {
	body := strings.Replace(periodBody, `{"subject":{"commercial":"V-01"}`, `{"subject":{"org":7,"customer_code":"C-001"}`, 1)
	var sent []string
	srv := periodServer(t, 200, body, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	out := runRoot(t, "period", "get", "bonus-q3")
	assert.Contains(t, out, "org 7 · customer_code C-001")
	assert.Contains(t, out, "\nV-02 ") // one key: its value alone
}

// -o json|yaml prints the hub's list as it wrote it, every field, not lm's summary of it.
func TestPeriodList_jsonIsTheHubsBody(t *testing.T) {
	var sent []string
	srv := periodServer(t, 200, `[`+periodBody+`]`, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	out := runRoot(t, "period", "list", "-o", "json")
	assert.Contains(t, out, `"subjects"`)
	assert.Contains(t, out, `"freshness"`)
	assert.Contains(t, out, `125000.00`)
}

// A blank --replaces or --default is refused before anything is sent: an unset variable never closes an unlinked
// period that nothing can remove. A padded value is sent as given, and the hub's name rule answers.
func TestPeriodClose_blankFlagsAreRefusedPaddedSentAsGiven(t *testing.T) {
	for _, args := range [][]string{
		{"--tier", "gold=bonus-gold", "--default", "standard", "--replaces", ""},
		{"--tier", "gold=bonus-gold", "--default", "standard", "--replaces", "   "},
		{"--tier", "gold=bonus-gold", "--default", "   "},
		{"--tier", "gold=bonus-gold", "--default", ""},
	} {
		var sent []string
		srv := periodServer(t, 201, periodBody, &sent)
		setupCfg(t, srv.URL)
		err := runRootErr(t, append([]string{"period", "close", "q3"}, args...)...)
		srv.Close()
		assert.Error(t, err, args)
		assert.Empty(t, sent, "nothing sent for %v", args)
	}
	var sent []string
	srv := periodServer(t, 201, periodBody, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	runRoot(t, "period", "close", "q3", "--tier", " gold = bonus-gold ", "--default", " standard ", "--replaces", " q2 ")
	assert.Contains(t, sent[0], `{"name":" gold ","process":" bonus-gold "}`)
	assert.Contains(t, sent[0], `"default":" standard "`)
	assert.Contains(t, sent[0], `"replaces":" q2 "`)
}

func TestPeriodClose_byProcessSendsProcessOnly(t *testing.T) {
	var sent []string
	srv := periodServer(t, 201, periodBody, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)
	runRoot(t, "period", "close", "t4", "--process", "bonus-a")
	require.Len(t, sent, 1)
	assert.Equal(t, `POST /api/periods {"name":"t4","process":"bonus-a"}`, sent[0])
}

func TestPeriodClose_processAndTierAreExclusive(t *testing.T) {
	for _, c := range []struct {
		args []string
		want string
	}{
		{[]string{"--process", "a", "--tier", "g=a"}, "--process and --tier are exclusive"},
		{[]string{"--process", "a", "--default", "d"}, "--process and --default are exclusive"},
		{[]string{"--default", "d"}, "one of --tier or --process is required"},
		{[]string{"--process", "  "}, "--process"},
		{[]string{"--process", ""}, "--process"},
	} {
		var sent []string
		srv := periodServer(t, 201, periodBody, &sent)
		setupCfg(t, srv.URL)
		err := runRootErr(t, append([]string{"period", "close", "q3"}, c.args...)...)
		srv.Close()
		require.Error(t, err, c.args)
		assert.Contains(t, err.Error(), c.want)
		assert.Empty(t, sent)
	}
}

// #2663: a period lm cannot read is said in words, once: no Go type, no sentence wrapped around the same sentence.
func TestPeriod_anAnswerOfAnotherShapeIsSaidOnceInWords(t *testing.T) {
	var sent []string
	srv := periodServer(t, 200, `{"name":"bonus-q3","subjects":"none"}`, &sent)
	defer srv.Close()
	setupCfg(t, srv.URL)

	for _, args := range [][]string{
		{"period", "get", "bonus-q3"},
		{"period", "close", "bonus-q3", "--tier", "gold=bonus-gold", "--default", "standard"},
	} {
		err := runRootErr(t, args...)

		require.Error(t, err, args)
		assert.True(t, strings.HasPrefix(err.Error(), "the hub's answer could not be read: lm "), "%v: %q", args, err)
		assert.NotContains(t, err.Error(), "Go struct", args)
	}
}

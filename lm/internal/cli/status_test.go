package cli

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// luxRule builds one rule of the contract; reasons is the JSON array of its trust reasons.
func luxRule(name, business, trust string, confirmed bool, reasons string) string {
	return fmt.Sprintf(`{"id":"vital:%[1]s","metric":"metric:overdue","business":{"state":%[2]q,"reason":"rule.%[2]s",
		"policy":{"name":%[1]q,"revision":3,"appliedAt":"2026-12-09T10:00:00Z","owner":"integrator"},
		"evaluatedOn":{"generation":4,"definitionVersion":2,"computedAt":"2026-12-09T22:30:00Z"}},
		"trust":{"state":%[3]q,"attestedUntil":"2026-12-10T05:00:00Z","reasons":%[5]s,"omitted":0},
		"confirmed":%[4]t}`, name, business, trust, confirmed, reasons)
}

const lateReason = `[{"code":"delivery.missed","component":"endpoint:accounting/default","since":"2026-12-10T06:00:00Z",
	"zone":"UTC","judgedAt":"2026-12-10T08:00:00Z","path":["vital:overdue-share","metric:overdue","table:connector.t_x","endpoint:accounting/default"]}]`

func luxAnswer(rules ...string) string {
	return `{"lux":"1","observedAt":"2026-12-10T08:00:00Z","rules":[` + strings.Join(rules, ",") +
		`],"summary":{"business":{"healthy":1,"watch":0,"critical":0,"unknown":0},"trust":{"attested":0,"unwatched":0,"unknown":0,"late":1,"failed":0}}}`
}

// luxHub serves body with status on every path and records each request line.
func luxHub(t *testing.T, status int, body string) (*httptest.Server, *[]string) {
	t.Helper()
	return pathHub(t, func(string) (int, string) { return status, body })
}

// pathHub serves what answer says of a path, a status and a body, and records each request line.
func pathHub(t *testing.T, answer func(path string) (int, string)) (*httptest.Server, *[]string) {
	t.Helper()
	var mu sync.Mutex
	var requests []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		requests = append(requests, r.Method+" "+r.URL.RequestURI())
		mu.Unlock()
		status, body := answer(r.URL.Path)
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(status)
		_, _ = fmt.Fprint(w, body)
	}))
	t.Cleanup(srv.Close)
	return srv, &requests
}

// runStatus drives the real root through Run, so the exit code is the process's.
func runStatus(t *testing.T, srv *httptest.Server, args ...string) (stdout, stderr string, code int) {
	t.Helper()
	setupCfg(t, srv.URL)
	root := NewRootCmd()
	root.SetArgs(args)
	var out, errOut bytes.Buffer
	code = Run(root, &out, &errOut)
	return out.String(), errOut.String(), code
}

func TestStatusPrintsTheTable(t *testing.T) {
	srv, requests := luxHub(t, 200, luxAnswer(luxRule("overdue-share", "healthy", "late", false, lateReason)))
	out, _, code := runStatus(t, srv, "status")
	assert.Equal(t, 0, code)
	assert.Equal(t, []string{"GET /api/platform/lux", "GET /api/exports", "GET /api/processes"}, *requests)
	assert.Contains(t, out, "RULE")
	assert.Contains(t, out, "BUSINESS")
	assert.Contains(t, out, "TRUST")
	assert.Contains(t, out, "CONFIRMED")
	assert.Contains(t, out, "DATA AS OF")
	assert.Contains(t, out, "REASON")
	start := strings.Index(out, "overdue-share")
	row := strings.Fields(out[start : start+strings.Index(out[start:], "\n")])
	assert.Equal(t, []string{"overdue-share", "healthy", "late", "no"}, row[:4])
	assert.Contains(t, out, "accounting/default: expected by 06:00, not delivered")
	// DATA AS OF is the trust verdict's attestedUntil in local time, never the result's computedAt
	want := time.Date(2026, 12, 10, 5, 0, 0, 0, time.UTC).In(time.Local).Format("2006-01-02 15:04")
	assert.Contains(t, out, want)
	assert.NotContains(t, out, time.Date(2026, 12, 9, 22, 30, 0, 0, time.UTC).In(time.Local).Format("2006-01-02 15:04"))
}

func TestStatusDataAsOfIsDashWithoutAttestation(t *testing.T) {
	rule := strings.Replace(luxRule("r", "healthy", "unknown", false, "[]"), `"attestedUntil":"2026-12-10T05:00:00Z",`, "", 1)
	srv, _ := luxHub(t, 200, luxAnswer(rule))
	out, _, _ := runStatus(t, srv, "status")
	row := strings.Fields(out[strings.Index(out, "\nr "):])
	assert.Equal(t, []string{"r", "healthy", "unknown", "no", "-"}, row[:5])
}

func TestStatusRulePrintsItsPaths(t *testing.T) {
	srv, requests := luxHub(t, 200, luxAnswer(luxRule("overdue-share", "healthy", "late", false, lateReason)))
	out, _, code := runStatus(t, srv, "status", "overdue-share")
	assert.Equal(t, 0, code)
	assert.Equal(t, []string{"GET /api/platform/lux/overdue-share"}, *requests)
	assert.Contains(t, out, "accounting/default: expected by 06:00, not delivered")
	for _, node := range []string{"vital:overdue-share", "metric:overdue", "table:connector.t_x", "endpoint:accounting/default"} {
		assert.Contains(t, out, node)
	}
}

// Each reason's words end its row (REASON is the last column): the whole words, never a prefix of them.
func TestStatusWordsEveryCodeAndHiddenSources(t *testing.T) {
	cases := map[string]string{
		`{"code":"expectation.none","component":"endpoint:a/b","path":[]}`:                                                     "a/b: no expected delivery declared",
		`{"code":"delivery.suspended","component":"endpoint:a/b","path":[]}`:                                                   "a/b: expected delivery suspended",
		`{"code":"delivery.unchecked","component":"endpoint:a/b","path":[]}`:                                                   "a/b: deadline passed, not judged yet",
		`{"code":"attestation.none","component":"endpoint:a/b","path":[]}`:                                                     "a/b: never attested",
		`{"code":"attestation.none","component":"table:connector.t","path":[]}`:                                                "connector.t: never attested",
		`{"code":"attestation.none","component":"metric:m","path":[]}`:                                                         "m: no date for its data",
		`{"code":"result.behind","component":"metric:m","path":[]}`:                                                            "m: result needs recomputing",
		`{"code":"result.behind","component":"table:connector.t","path":[]}`:                                                   "connector.t: result needs recomputing",
		`{"code":"result.behind","component":"entity:E","path":[]}`:                                                            "E: result needs recomputing",
		`{"code":"result.unproven","component":"metric:m","path":[]}`:                                                          "computed by an older hub — wait for the next computation",
		`{"code":"attestation.depth","component":"metric:m","path":[]}`:                                                        "m: joined too deep to follow",
		`{"code":"run.failed","component":"connector:c","path":[]}`:                                                            "c: last run failed",
		`{"code":"run.partial","component":"endpoint:a/b","path":[]}`:                                                          "a/b: last run incomplete",
		`{"code":"run.cancelled","component":"endpoint:a/b","path":[]}`:                                                        "a/b: last run cancelled",
		`{"code":"content.rows-lost","component":"endpoint:a/b","path":[]}`:                                                    "a/b: rows in the dead letters — recover them before marking them replayed, or accept the loss and discard them",
		`{"code":"content.rows-lost","path":[]}`:                                                                               "a source: rows in the dead letters — recover them before marking them replayed, or accept the loss and discard them",
		`{"code":"content.encoding-unproven","component":"endpoint:a/b","path":[]}`:                                            "a/b: encoding guessed — declare it, then read the file again",
		`{"code":"content.cells-lost","component":"endpoint:a/b","path":[]}`:                                                   "a/b: values lost in a run — read the source again whole, or accept the loss",
		`{"code":"content.rows-without-key","component":"table:connector.t_a","count":2,"path":[]}`:                            "connector.t_a: 2 rows without a key, left out",
		`{"code":"content.rows-without-key","path":[]}`:                                                                        "a source: rows without a key, left out",
		`{"code":"content.units-unknown","component":"entity:e","column":"weight","count":1,"path":[]}`:                        "e: 1 row with a unit the hub does not know in weight",
		`{"code":"content.units-unknown","path":[]}`:                                                                           "a source: values in a unit the hub does not know",
		`{"code":"metric.computation-failed","component":"metric:m","path":[]}`:                                                "m: last computation failed",
		`{"code":"evaluation.error","path":[]}`:                                                                                "could not be evaluated",
		`{"code":"brand.new","path":[]}`:                                                                                       "brand.new",
		`{"code":"delivery.missed","since":"2026-12-10T06:00:00Z","path":[]}`:                                                  "a source: expected by 06:00 UTC, not delivered",
		`{"code":"delivery.missed","component":"endpoint:a/b","since":"2026-12-10T06:00:00Z","zone":"Europe/Paris","path":[]}`: "a/b: expected by 07:00, not delivered",
		`{"code":"delivery.missed","component":"endpoint:a/b","since":"2026-12-10T06:00:00Z","zone":"UTC","path":[]}`:          "a/b: expected by 06:00, not delivered",
	}
	for reason, want := range cases {
		srv, _ := luxHub(t, 200, luxAnswer(luxRule("r", "healthy", "late", false, "["+reason+"]")))
		out, _, code := runStatus(t, srv, "status")
		assert.Equal(t, 0, code)
		assert.Contains(t, out, "  "+want+"\n", reason)
	}
}

// A missed delivery the reader is told no zone of (a hidden source) reads in UTC, and says so; with no readable
// deadline it says none, never a dangling "by ,".
func TestStatusWordsAMissedDeliveryWithoutZoneOrDeadline(t *testing.T) {
	cases := map[string]string{
		`{"code":"delivery.missed","since":"2026-12-10T05:00:00Z","path":[]}`:                                         "a source: expected by 05:00 UTC, not delivered",
		`{"code":"delivery.missed","path":[]}`:                                                                        "a source: expected delivery not made",
		`{"code":"delivery.missed","since":"not a time","path":[]}`:                                                   "a source: expected delivery not made",
		`{"code":"delivery.missed","component":"endpoint:a/b","zone":"Europe/Paris","path":[]}`:                       "a/b: expected delivery not made",
		`{"code":"delivery.missed","component":"endpoint:a/b","since":"","zone":"Europe/Paris","path":[]}`:            "a/b: expected delivery not made",
		`{"code":"delivery.missed","component":"endpoint:a/b","since":"2026-12-10T05:00:00Z","zone":"UTC","path":[]}`: "a/b: expected by 05:00, not delivered",
	}
	for reason, want := range cases {
		srv, _ := luxHub(t, 200, luxAnswer(luxRule("r", "healthy", "late", false, "["+reason+"]")))
		out, _, code := runStatus(t, srv, "status")
		assert.Equal(t, 0, code)
		assert.Contains(t, out, "  "+want+"\n", reason)
	}
}

func TestStatusBusinessReasonsInWords(t *testing.T) {
	for reason, want := range map[string]string{
		"result.none": "not computed yet", "value.unknown": "no value", "policy.invalid": "the rule no longer fits its metric",
	} {
		rule := strings.Replace(luxRule("r", "unknown", "unknown", true, "[]"), `"rule.unknown"`, `"`+reason+`"`, 1)
		srv, _ := luxHub(t, 200, luxAnswer(rule))
		out, _, _ := runStatus(t, srv, "status")
		assert.Contains(t, out, want)
	}
}

func TestStatusJSONIsTheContract(t *testing.T) {
	body := luxAnswer(luxRule("overdue-share", "healthy", "late", false, lateReason))
	srv, _ := luxHub(t, 200, body)
	out, _, code := runStatus(t, srv, "status", "-o", "json")
	assert.Equal(t, 0, code)
	assert.JSONEq(t, body, out)
	var back map[string]any
	require.NoError(t, json.Unmarshal([]byte(out), &back))
	assert.Equal(t, "1", back["lux"])
}

func TestCheckCodes(t *testing.T) {
	healthy := luxRule("a", "healthy", "attested", true, "[]")
	cases := []struct {
		name string
		body string
		code int
		line string
		hub  int
	}{
		{"all healthy and confirmed", luxAnswer(healthy, luxRule("b", "healthy", "attested", true, "[]")), 0, "LUX OK - 2 rules healthy and confirmed", 200},
		{"one rule", luxAnswer(healthy), 0, "LUX OK - 1 rule healthy and confirmed", 200},
		{"one watch", luxAnswer(healthy, luxRule("w", "watch", "attested", true, "[]")), 1, "LUX WARNING - 1 rule watch (w)", 200},
		{"one unconfirmed", luxAnswer(luxRule("overdue-share", "healthy", "late", false, lateReason)), 1,
			"LUX WARNING - 1 rule not confirmed (overdue-share: late)", 200},
		{"watch and unconfirmed", luxAnswer(luxRule("w", "watch", "attested", true, "[]"), luxRule("u", "healthy", "late", false, "[]")), 1,
			"LUX WARNING - 2 rules need attention (w: watch, u: late)", 200},
		{"critical and unknown", luxAnswer(luxRule("c", "critical", "attested", true, "[]"), luxRule("u", "unknown", "unknown", true, "[]")), 2,
			"LUX CRITICAL - 1 rule critical (c)", 200},
		{"unknown and watch", luxAnswer(luxRule("w", "watch", "attested", true, "[]"), luxRule("u", "unknown", "unknown", true, "[]")), 3,
			"LUX UNKNOWN - 1 rule unknown (u: rule.unknown)", 200},
		{"hub error", `{"error":"boom"}`, 3, "LUX UNKNOWN - the hub refused the request (500)", 500},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv, _ := luxHub(t, tc.hub, tc.body)
			out, errOut, code := runStatus(t, srv, "status", "--check")
			assert.Equal(t, tc.code, code)
			assert.Equal(t, tc.line+"\n", out)
			assert.NotContains(t, errOut, "Error:")
		})
	}
}

func TestCheckWithNoRuleIsUnknown(t *testing.T) {
	srv, _ := luxHub(t, 200, luxAnswer())
	out, _, code := runStatus(t, srv, "status", "--check")
	assert.Equal(t, 3, code)
	assert.Equal(t, "LUX UNKNOWN - no rule declared\n", out)
}

func TestStatusNameArgumentIsChecked(t *testing.T) {
	for _, name := range []string{"", "   ", " x "} {
		srv, requests := luxHub(t, 200, luxAnswer())
		_, errOut, code := runStatus(t, srv, "status", name)
		assert.Equal(t, 1, code, "%q", name)
		assert.Contains(t, errOut, "Error:")
		assert.Empty(t, *requests, "%q must not reach the hub", name)
	}
}

func TestAnErrorStillExitsOne(t *testing.T) {
	srv, _ := luxHub(t, 500, `{"error":"boom"}`)
	out, errOut, code := runStatus(t, srv, "status")
	assert.Equal(t, 1, code)
	assert.Empty(t, out)
	assert.Contains(t, errOut, "Error:")
}

func TestCheckRefusalsExitThreeWithoutRequest(t *testing.T) {
	cases := []struct {
		args []string
		line string
	}{
		{[]string{"status", "--check", ""}, "LUX UNKNOWN - the rule name must not be blank or padded"},
		{[]string{"status", "--check", "   "}, "LUX UNKNOWN - the rule name must not be blank or padded"},
		{[]string{"status", "--check", " x "}, "LUX UNKNOWN - the rule name must not be blank or padded"},
		{[]string{"status", "--check", "a", "b"}, "LUX UNKNOWN - the command takes at most one rule name"},
		{[]string{"status", "--check", "--nope"}, "LUX UNKNOWN - the command line is not valid"},
	}
	for _, tc := range cases {
		srv, requests := luxHub(t, 200, luxAnswer())
		out, errOut, code := runStatus(t, srv, tc.args...)
		assert.Equal(t, 3, code, "%v", tc.args)
		assert.Equal(t, tc.line+"\n", out, "%v", tc.args)
		assert.NotContains(t, errOut, "Error:")
		assert.Empty(t, *requests, "%v", tc.args)
	}
}

func TestCheckClientFailureExitsThree(t *testing.T) {
	srv, _ := luxHub(t, 200, luxAnswer())
	setupCfg(t, srv.URL)
	t.Setenv("HOME", t.TempDir()) // no config at all
	root := NewRootCmd()
	root.SetArgs([]string{"status", "--check"})
	var out, errOut bytes.Buffer
	code := Run(root, &out, &errOut)
	assert.Equal(t, 3, code)
	assert.Equal(t, "LUX UNKNOWN - no hub to ask: check the lm context and login\n", out.String())
	assert.NotContains(t, errOut.String(), "Error:")
}

func TestCheckHubErrorSaysItsStatusNeverItsBody(t *testing.T) {
	srv, _ := luxHub(t, 403, `{"error":"scope not granted"}`)
	out, _, code := runStatus(t, srv, "status", "--check")
	assert.Equal(t, 3, code)
	assert.Equal(t, "LUX UNKNOWN - the hub refused the request (403)\n", out)
}

func TestCheckHubDownSaysNoAnswer(t *testing.T) {
	srv, _ := luxHub(t, 200, luxAnswer())
	setupCfg(t, srv.URL)
	srv.Close()
	root := NewRootCmd()
	root.SetArgs([]string{"status", "--check"})
	var out, errOut bytes.Buffer
	code := Run(root, &out, &errOut)
	assert.Equal(t, 3, code)
	assert.Equal(t, "LUX UNKNOWN - no answer from the hub\n", out.String())
}

func TestStatusReasonColumnLeadsWithTheBusinessReasonWhenUnknown(t *testing.T) {
	neverAttested := `[{"code":"attestation.none","component":"metric:overdue","path":[]}]`
	unknown := strings.Replace(luxRule("u", "unknown", "unknown", true, neverAttested), `"rule.unknown"`, `"result.none"`, 1)
	srv, _ := luxHub(t, 200, luxAnswer(unknown))
	out, _, _ := runStatus(t, srv, "status")
	assert.Contains(t, out, "not computed yet")
	assert.NotContains(t, out, "no date for its data")

	srv, _ = luxHub(t, 200, luxAnswer(luxRule("h", "healthy", "unknown", false, neverAttested)))
	out, _, _ = runStatus(t, srv, "status")
	assert.Contains(t, out, "overdue: no date for its data")
}

func TestCheckSaysWhyTheHubCouldNotBeAsked(t *testing.T) {
	srv, _ := luxHub(t, 200, `not json at all`)
	out, errOut, code := runStatus(t, srv, "status", "--check")
	assert.Equal(t, 3, code)
	assert.Equal(t, "LUX UNKNOWN - the hub's answer could not be read\n", out)
	assert.NotContains(t, errOut, "Error:")

	srv, _ = luxHub(t, 200, `not json at all`)
	_, errOut, code = runStatus(t, srv, "status")
	assert.Equal(t, 1, code)
	assert.Contains(t, errOut, "Error:")
}

func TestHubFailureWordsAnEndedSession(t *testing.T) {
	ended := fmt.Errorf("%w: %w (run 'lm login')", client.ErrAuth, errors.New("refresh refused"))
	assert.Equal(t, "the session ended, run lm login", hubFailure(ended))
	assert.Equal(t, "the hub refused the request (401)", hubFailure(&client.APIError{Status: 401, Body: "secret"}))
	assert.Equal(t, "no answer from the hub", hubFailure(errors.New("connection refused")))
}

// rulesAndExportsHub answers Lux's door with one confirmed rule, and the exports' with exports.
func rulesAndExportsHub(t *testing.T, exportsStatus int, exports string) (*httptest.Server, *[]string) {
	t.Helper()
	return pathHub(t, func(path string) (int, string) {
		if path == "/api/exports" {
			return exportsStatus, exports
		}
		if path == "/api/processes" {
			return 200, "[]"
		}
		return 200, luxAnswer(luxRule("overdue-share", "healthy", "attested", true, "[]"))
	})
}

func exportJSON(name, rest string) string {
	return fmt.Sprintf(`{"name":%q,"scope":"finance","entityName":"Invoice","destinationKind":"sftp"%s}`, name, rest)
}

func TestStatusShowsTheExportsThatNeedAHand(t *testing.T) {
	srv, _ := rulesAndExportsHub(t, 200, "["+strings.Join([]string{
		exportJSON("fine", `,"lastRun":{"status":"Completed","endedAt":"2026-12-26T05:00:00Z"}`),
		exportJSON("same", `,"lastRun":{"status":"Unchanged","endedAt":"2026-12-26T05:00:00Z"}`),
		exportJSON("never-ran", ``),
		exportJSON("loading-now", `,"waiting":"a run is writing a table of entity Parcel","waitingPasses":true`),
		exportJSON("bank", `,"lastRun":{"status":"Failed","endedAt":"2026-12-26T05:00:00Z","failureCode":"publication"}`),
		exportJSON("carrier", `,"queue":{"state":"suspended","runId":"r","failures":1,"since":"2026-12-26T05:00:00Z","waiting":3},`+
			`"lastRun":{"status":"Failed","endedAt":"2026-12-26T05:00:00Z","failureCode":"publication"}`),
		exportJSON("partner", `,"waiting":"workflow loading is disabled","lastRun":{"status":"Failed","endedAt":"2026-12-26T05:00:00Z","failureCode":"empty"}`),
		exportJSON("weights", `,"unitSuspended":"unit of weight moved"`),
		exportJSON("scales", `,"undelivered":1,"unitSuspended":"unit of weight moved"`),
		// #2843: a document that failed behind the next one's success, one of several, and one behind a held queue
		exportJSON("parcels", `,"undelivered":1,"lastRun":{"status":"Completed","endedAt":"2026-12-26T05:00:00Z"}`),
		exportJSON("pallets", `,"undelivered":3,"lastRun":{"status":"Failed","endedAt":"2026-12-26T05:00:00Z","failureCode":"empty"}`),
		exportJSON("crates", `,"undelivered":1,"lastRun":{"status":"Failed","endedAt":"2026-12-26T05:00:00Z","failureCode":"empty"}`),
		exportJSON("boxes", `,"undelivered":2,"queue":{"state":"suspended","runId":"r","failures":1,"since":"2026-12-26T05:00:00Z","waiting":3}`),
	}, ",")+"]")
	out, errOut, code := runStatus(t, srv, "status")
	assert.Equal(t, 0, code)
	assert.Empty(t, errOut)
	rules, exports, found := strings.Cut(out, "\n\n")
	require.True(t, found, out)
	assert.Contains(t, rules, "attested")
	at := time.Date(2026, 12, 26, 5, 0, 0, 0, time.UTC).In(time.Local).Format("2006-01-02 15:04")
	var shown []string
	for _, line := range strings.Split(strings.TrimSpace(exports), "\n") {
		shown = append(shown, strings.Join(strings.Fields(line), " "))
	}
	assert.Equal(t, []string{
		"EXPORT SOURCE STATE",
		"bank Invoice last run failed " + at + " (publication) — lm export status bank",
		"carrier Invoice suspended: 3 waiting — lm export resume carrier",
		"partner Invoice waiting: workflow loading is disabled; last run failed " + at + " (empty) — lm export status partner",
		"weights Invoice suspended: unit of weight moved — apply it again",
		"scales Invoice suspended: unit of weight moved — apply it again; 1 document failed, not delivered since — lm export runs scales",
		"parcels Invoice 1 document failed, not delivered since — lm export runs parcels",
		"pallets Invoice last run failed " + at + " (empty) — lm export status pallets; 3 documents failed, not delivered since — lm export runs pallets",
		"crates Invoice last run failed " + at + " (empty) — lm export status crates; 1 document failed, not delivered since — lm export runs crates",
		"boxes Invoice suspended: 3 waiting — lm export resume boxes; 2 documents failed, not delivered since — lm export runs boxes",
	}, shown)
}

func TestStatusSaysNothingOfExportsWhenEachIsFine(t *testing.T) {
	for _, exports := range []string{"[]", "[" + exportJSON("fine", ``) + "]"} {
		srv, _ := rulesAndExportsHub(t, 200, exports)
		out, errOut, _ := runStatus(t, srv, "status")
		assert.NotContains(t, out, "EXPORT")
		assert.Equal(t, 2, strings.Count(out, "\n"), "the rules' table and nothing under it: %q", out)
		assert.Empty(t, errOut)
	}
}

func TestStatusKeepsTheRulesWhenTheExportsCannotBeRead(t *testing.T) {
	srv, _ := rulesAndExportsHub(t, 503, `{"error":"no"}`)
	out, errOut, code := runStatus(t, srv, "status")
	assert.Equal(t, 0, code)
	assert.Contains(t, out, "overdue-share")
	assert.Contains(t, errOut, "the exports could not be read")
}

// A failing export is no verdict: a monitoring tool that reads --check or the JSON sees what it saw before (#2697).
func TestExportsReachNeitherTheCheckNorTheJSONNorOneRule(t *testing.T) {
	failing := "[" + exportJSON("bank", `,"lastRun":{"status":"Failed","endedAt":"2026-12-26T05:00:00Z","failureCode":"publication"}`) + "]"
	for _, args := range [][]string{{"status", "--check"}, {"status", "-o", "json"}, {"status", "overdue-share"}} {
		srv, requests := rulesAndExportsHub(t, 200, failing)
		out, errOut, code := runStatus(t, srv, args...)
		assert.Equal(t, 0, code, args)
		assert.NotContains(t, out+errOut, "bank", args)
		assert.Len(t, *requests, 1, args)
	}
}

// What a source accepts lowers nothing and stays said (#2720): in the list, and on the rule's own page.
func TestStatus_saysWhatASourceAccepts(t *testing.T) {
	const trust = `"trust":{"state":"attested","reasons":[],"omitted":0,"accepted":[{"code":"content.rows-without-key",` +
		`"component":"table:connector.t_a","count":3,"path":["vital:v","metric:m","entity:e","table:connector.t_a"]},` +
		`{"code":"content.rows-without-key","count":1,"path":["vital:v","metric:m","entity:e"]}]}`
	var r client.LuxRule
	if err := json.Unmarshal([]byte(`{"id":"vital:v","business":{"state":"healthy","policy":{"name":"v"}},"confirmed":true,`+trust+`}`), &r); err != nil {
		t.Fatal(err)
	}
	if row := statusRow(r); row[3] != "yes" || row[5] != "connector.t_a: 3 rows without a key, accepted" {
		t.Errorf("row = %q", row)
	}
	var out bytes.Buffer
	printPaths(&out, r)
	want := "\nv\n  no trust reason: every source attests this result\n" +
		"  connector.t_a: 3 rows without a key, accepted\n    path: vital:v > metric:m > entity:e > table:connector.t_a\n" +
		"  a source: 1 row without a key, accepted\n    path: vital:v > metric:m > entity:e\n"
	if out.String() != want {
		t.Errorf("got  %q\nwant %q", out.String(), want)
	}
	r.Trust.Reasons = []client.LuxReason{{Code: "run.failed", Component: "endpoint:a/b"}}
	if row := statusRow(r); row[5] != "a/b: last run failed" {
		t.Errorf("a doubt goes first: %q", row[5])
	}
}

// An older export put back (#2840) lowers nothing: the figure and its date are that export's, and the row says so.
func TestStatus_saysAnOlderExportIsBack(t *testing.T) {
	r := client.LuxReason{Code: "delivery.stepped-back", Component: "endpoint:accounting/default",
		Holds: "2026-12-28T05:30:00Z", Held: "2026-12-29T05:30:00Z"}
	want := "accounting/default: an older export is back, of " + output.HumanTimeStr(r.Holds) + " — it held one of " +
		output.HumanTimeStr(r.Held)
	if got := acceptedWords(r); got != want {
		t.Errorf("got %q, want %q", got, want)
	}
	// the hub gives neither its name nor its dates to who may not know the source
	if got, want := acceptedWords(client.LuxReason{Code: r.Code}), "a source: an older export is back"; got != want {
		t.Errorf("got %q, want %q", got, want)
	}
}

// A process that decides nothing is told under the rules (#2870); the ones that work, or that somebody turned off, are not.
// A role that may not list them reads the rules alone.
func TestStatusShowsTheSuspendedProcesses(t *testing.T) {
	const processes = `[{"name":"over-1000","table":"connector.v_cust","emit":"decision.o","enabled":true,"state":"suspended",` +
		`"reason":"metric m_open, joined by its entity, is invalid: Ord has no column 'amt'"},` +
		`{"name":"on-metric","metric":"m_open","emit":"decision.m","enabled":true,"state":"suspended","reason":"m_open is invalid"},` +
		`{"name":"fine","table":"connector.t_a","emit":"decision.f","enabled":true,"state":"observing"},` +
		`{"name":"off","metric":"m_open","emit":"decision.x","enabled":false,"state":"suspended","reason":"m_open is invalid"}]`
	for _, c := range []struct {
		status     int
		body       string
		out, stray string
	}{
		{200, processes, "PROCESS ON STATE\n" +
			"over-1000 connector.v_cust suspended: metric m_open, joined by its entity, is invalid: Ord has no column 'amt'\n" +
			"on-metric metric m_open suspended: m_open is invalid", ""},
		{403, `{"error":"forbidden"}`, "", ""},
		{503, `{"error":"no"}`, "", "the processes could not be read"},
	} {
		srv, _ := pathHub(t, func(path string) (int, string) {
			switch path {
			case "/api/processes":
				return c.status, c.body
			case "/api/exports":
				return 200, "[]"
			}
			return 200, luxAnswer(luxRule("overdue-share", "healthy", "attested", true, "[]"))
		})
		out, errOut, code := runStatus(t, srv, "status")
		assert.Equal(t, 0, code)
		_, below, _ := strings.Cut(out, "\n\n")
		var shown []string
		for _, line := range strings.Split(strings.TrimSpace(below), "\n") {
			shown = append(shown, strings.Join(strings.Fields(line), " "))
		}
		assert.Equal(t, c.out, strings.Join(shown, "\n"))
		if c.stray == "" {
			assert.Empty(t, errOut)
		} else {
			assert.Contains(t, errOut, c.stray)
		}
	}
}

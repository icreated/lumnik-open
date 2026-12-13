package output

import (
	"encoding/json"
	"strings"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// The door's answer for product-over-4500 (docs/apps/processes.md), as GET /api/inbox/{id} serves it.
const productOver4500 = `{"id":16,"occurredAt":"2026-11-28T23:26:09.034713Z","type":"decision.product-over-4500",
 "process":"product-over-4500","message":"P-1003 dépasse 4 500 € commandés — 5090 €",
 "entity":"connector.metric_product_value","entityKey":"{\"code\":\"P-1003\"}","acked":false,
 "evidence":{"scope":"desk",
  "margin":{"value":5090.00,"column":"order_value","operator":">","threshold":4500,"distance_inside":590.00},
  "metric":{"name":"product_value","as_of":"2026-11-28T23:26:02.773354Z","title":"Valeur commandée par produit (suivie)",
   "generation":4,"computed_at":"2026-11-28T23:26:04.047706Z","definition_version":1},
  "values":[{"unit":"EUR","value":5090.00,"column":"order_value","definition":"sum(amount), by code"}],
  "subject":{"code":"P-1003"},"disputed":0,"condition":["order_value > 4500"],
  "entered_since":{"last_outside_generation":2}},
 "reading":{"match":"all","endsWhen":"any","conditions":[{"column":"order_value","operator":">","value":5090.00,
  "unit":"EUR","definition":"sum(amount), by code","operand":{"kind":"numeric","value":"4500"},"endOperator":"<="}]}}`

func detail(t *testing.T, s string) client.InboxDetail {
	t.Helper()
	var d client.InboxDetail
	require.NoError(t, json.Unmarshal([]byte(s), &d))
	return d
}

// one condition, its reading as the door serves it; the evidence holds the subject and nothing else
func withReading(subject, conditions string) string {
	return `{"id":7,"occurredAt":"2026-11-29T07:00:40Z","process":"p","message":"m","entityKey":"k","acked":true,` +
		`"evidence":{"subject":` + subject + `},` +
		`"reading":{"match":"all","endsWhen":"any","conditions":[` + conditions + `]}}`
}

func assertLines(t *testing.T, got string, want ...string) {
	t.Helper()
	for _, w := range want {
		assert.Contains(t, got, w)
	}
}

func TestDecisionDetail_aNumberWithItsMargin(t *testing.T) {
	got := DecisionDetail(detail(t, productOver4500))
	assertLines(t, got,
		"DECISION   16 · product-over-4500 · "+HumanTimeStr("2026-11-28T23:26:09.034713Z")+" · open",
		"MESSAGE    P-1003 dépasse 4 500 € commandés — 5090 €",
		"METRIC     Valeur commandée par produit (suivie) · result 4 · as of "+HumanTimeStr("2026-11-28T23:26:02.773354Z"),
		"SUBJECT    code P-1003",
		"WHY        order_value > 4500: 5090.00 EUR, 590.00 inside  (sum(amount), by code)",
		"SINCE      not met at result 2",
		"ENDS WHEN  order_value <= 4500",
		"DISPUTED   0")
	assert.NotContains(t, got, "KEY ")
}

// #2400: the source holding the result's date, as the door names it beside the evidence, follows the date; none named,
// the line is as before.
func TestDecisionDetail_theSourceHoldingTheResultsDate(t *testing.T) {
	withHeld := func(held string) string {
		return DecisionDetail(detail(t, strings.Replace(productOver4500, `"acked":false,`,
			`"acked":false,"dataAsOfHeldBy":`+held+`,`, 1)))
	}
	asOf := "METRIC     Valeur commandée par produit (suivie) · result 4 · as of " + HumanTimeStr("2026-11-28T23:26:02.773354Z")
	assertLines(t, withHeld(`{"connector":"product_reference","endpoint":"list"}`), asOf+" (held by product_reference/list)\n")
	assertLines(t, withHeld(`{"metric":"overdue"}`), asOf+" (held by metric overdue)\n")
	assertLines(t, DecisionDetail(detail(t, productOver4500)), asOf+"\n")
	hostile := withHeld(`{"connector":"x\nMESSAGE    forged"}`)
	assert.Equal(t, 1, strings.Count(hostile, "\nMESSAGE "), hostile)
}

// #2330: a metric whose cited value counts its open lines to the sources' coverage says that coverage in its head; a
// value the hub did not write as an instant stays on its one line.
func TestDecisionDetail_theCoverageADurationIsCountedTo(t *testing.T) {
	withCoverage := func(coverage string) string {
		return DecisionDetail(detail(t, strings.Replace(productOver4500, `"generation":4,`,
			`"generation":4,"coverage_as_of":`+coverage+`,`, 1)))
	}
	got := withCoverage(`"2026-11-27T22:30:00Z"`)
	assertLines(t, got, "METRIC     Valeur commandée par produit (suivie) · result 4 · as of "+
		HumanTimeStr("2026-11-28T23:26:02.773354Z")+", covered to "+HumanTimeStr("2026-11-27T22:30:00Z")+"\n")
	assert.NotContains(t, DecisionDetail(detail(t, productOver4500)), "covered to")
	hostile := withCoverage(`"x\nMESSAGE    forged\r"`)
	assert.NotContains(t, hostile, "\nMESSAGE    forged")
	assert.NotContains(t, hostile, "\r")
	assert.Equal(t, 1, strings.Count(hostile, "\nMESSAGE "), hostile)
	for _, absent := range []string{`null`, `""`, `4`} {
		assert.NotContains(t, withCoverage(absent), "covered to", absent)
	}
}

func TestDecisionDetail_aClass(t *testing.T) {
	got := DecisionDetail(detail(t, withReading(`{"site":"Nantes"}`,
		`{"column":"nc_quartile","operator":"=","value":"Q4","unit":null,"definition":"quantile of lots_nc, within site",`+
			`"operand":{"kind":"text","value":"Q4"},"endOperator":"not_equal"}`)))
	assertLines(t, got,
		"WHY        nc_quartile = Q4: Q4  (quantile of lots_nc, within site)",
		"ENDS WHEN  nc_quartile is no longer Q4",
		"DECISION   7 · p · "+HumanTimeStr("2026-11-29T07:00:40Z")+" · acked")
}

func TestDecisionDetail_aContains(t *testing.T) {
	got := DecisionDetail(detail(t, withReading(`{}`,
		`{"column":"ref","operator":"~","value":"A-1000-B","unit":null,"definition":null,`+
			`"operand":{"kind":"text","value":"1000"},"endOperator":"not_contains"}`)))
	assertLines(t, got, "WHY        ref ~ 1000: A-1000-B\n", "ENDS WHEN  ref no longer contains 1000")
}

func TestDecisionDetail_aColumnOperand(t *testing.T) {
	got := DecisionDetail(detail(t, withReading(`{}`,
		`{"column":"order_value","operator":">","value":5090.00,"unit":"EUR","definition":null,`+
			`"operand":{"kind":"column","column":"credit_limit","value":5000.00,"unit":"EUR","definition":null},"endOperator":"<="}`)))
	assertLines(t, got, "WHY        order_value > credit_limit: 5090.00 EUR", "ENDS WHEN  order_value <= credit_limit")
}

// #2305: what the message and emit.fields show is cited too, each with its value, unit and definition under the
// conditions: a field the message does not name is seen nowhere else. One with no definition shows its value.
func TestDecisionDetail_whatTheMessageShowsByItsDefinition(t *testing.T) {
	body := strings.Replace(withReading(`{"client":"C-1"}`,
		`{"column":"recent_mean","operator":"<=","value":0,"unit":null,"definition":"series of commandes",`+
			`"operand":{"kind":"numeric","value":"0"},"endOperator":">"}`),
		`]}}`, `],"cited":[{"column":"derniere_commande","value":"2026-10-09","unit":null,`+
			`"definition":"max(date_commande), by client"},{"column":"commandes","value":23,"unit":null,`+
			`"definition":"count(rows), by client"},{"column":"daily_sales","value":5.00,"unit":"u",`+
			`"definition":"avg(daily_out), by client"},{"column":"bare","value":1,"unit":null,"definition":null}]}}`, 1)
	got := DecisionDetail(detail(t, body))
	assertLines(t, got,
		"WHY        recent_mean <= 0: 0  (series of commandes)\n"+
			"CITED      derniere_commande: 2026-10-09  (max(date_commande), by client)\n"+
			"           commandes: 23  (count(rows), by client)\n"+
			"           daily_sales: 5.00 u  (avg(daily_out), by client)\n"+
			"           bare: 1\n")
}

func TestDecisionDetail_severalConditions(t *testing.T) {
	got := DecisionDetail(detail(t, withReading(`{}`,
		`{"column":"a","operator":">","value":2,"unit":null,"definition":null,"operand":{"kind":"numeric","value":"1"},"endOperator":"<="},`+
			`{"column":"b","operator":"<","value":1,"unit":null,"definition":null,"operand":{"kind":"numeric","value":"2"},"endOperator":">="}`)))
	assertLines(t, got, "WHY        a > 1: 2\n", "           b < 2: 1\n", "ENDS WHEN  a <= 1 or b >= 2")
}

func TestDecisionDetail_subjectInTheEvidencesOrder(t *testing.T) {
	got := DecisionDetail(detail(t, withReading(`{"site":"Nantes","instrument":"NTE-MS-01","mise_en_service":2017}`,
		`{"column":"x","operator":">","value":2,"unit":null,"definition":null,"operand":{"kind":"numeric","value":"1"},"endOperator":"<="}`)))
	assertLines(t, got, "SUBJECT    site Nantes · instrument NTE-MS-01 · mise_en_service 2017")
}

func TestDecisionDetail_withoutReading(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":3,"occurredAt":"2026-11-29T07:00:40Z","process":"litige-ouvert",`+
		`"message":"Commande SO-000013 en litige","entityKey":"96357a4a","acked":false}`))
	assertLines(t, got, "MESSAGE    Commande SO-000013 en litige", "KEY        96357a4a")
	assert.NotContains(t, got, "WHY")
	assert.NotContains(t, got, "ENDS WHEN")
}

// spec §7: each evidence section on its own — a malformed one is left out, the others shown, nothing fails.
func TestDecisionDetail_malformedSections(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":5,"occurredAt":"2026-11-29T07:00:40Z","process":"p","message":"m","entityKey":"k",`+
		`"evidence":{"metric":"x","subject":[1],"entered_since":{},"disputed":"x","margin":7},`+
		`"reading":{"match":"all","endsWhen":"any","conditions":[{"column":"x","operator":">","value":2,"unit":null,`+
		`"definition":null,"operand":{"kind":"numeric","value":"1"},"endOperator":"<="}]}}`))
	assertLines(t, got, "MESSAGE    m", "WHY        x > 1: 2\n", "ENDS WHEN  x <= 1")
	for _, absent := range []string{"METRIC", "SUBJECT", "SINCE", "DISPUTED", "inside"} {
		assert.NotContains(t, got, absent)
	}
}

func TestDecisionDetail_digitsAsServed(t *testing.T) {
	got := DecisionDetail(detail(t, withReading(`{}`,
		`{"column":"x","operator":">","value":1250.50,"unit":null,"definition":null,"operand":{"kind":"numeric","value":"1e3"},"endOperator":"<="},`+
			`{"column":"code","operator":"=","value":"0042","unit":null,"definition":null,"operand":{"kind":"text","value":"0042"},"endOperator":"not_equal"}`)))
	assertLines(t, got, "x > 1e3: 1250.50", "code = 0042: 0042", "ENDS WHEN  x <= 1e3 or code is no longer 0042")
	assert.False(t, strings.Contains(got, "1250.5\n") || strings.Contains(got, "1000"), got)
}

// #2269: a figure is read by a person: a share caps at 2 decimals, any other number at 4 (trailing zeros of the cut
// dropped), rounded half away from zero, never through a float; a figure within its cap is printed as served.
func TestDecisionDetail_figuresForReading(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":10,"occurredAt":"2026-12-03T07:47:00Z","process":"client-concentre","message":"m",`+
		`"evidence":{"subject":{"client":"C-104"},`+
		`"margin":{"value":27.8695857458810666,"column":"part","operator":">=","threshold":25,"distance_inside":2.8695857458810666}},`+
		`"reading":{"match":"all","endsWhen":"any","conditions":[`+
		`{"column":"retard","operator":">=","value":22430,"unit":"EUR","definition":null,"operand":{"kind":"numeric","value":"20000"},"endOperator":"<"},`+
		`{"column":"part","operator":">=","value":27.8695857458810666,"unit":"%","definition":null,"operand":{"kind":"numeric","value":"25"},"endOperator":"<"},`+
		`{"column":"mean","operator":">","value":8.0000000000000000,"unit":null,"definition":null,"operand":{"kind":"numeric","value":"7"},"endOperator":"<="},`+
		`{"column":"cv","operator":">","value":1.07774999,"unit":null,"definition":null,"operand":{"kind":"numeric","value":"1"},"endOperator":"<="}]}}`))
	assertLines(t, got,
		"retard >= 20000: 22430 EUR",
		"part >= 25: 27.87 %, 2.87 inside",
		"mean > 7: 8.0000\n",
		"cv > 1: 1.0777\n")
	assert.NotContains(t, got, "27.8695857458810666")
}

// #2269 review: a figure is never rounded across its own condition — when the cut would not meet the condition the
// hub says it meets, or turns a margin to zero, the line keeps the hub's digits.
func TestDecisionDetail_aRoundingNeverContradictsTheCondition(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":11,"occurredAt":"2026-12-03T07:47:00Z","process":"p","message":"m",`+
		`"evidence":{"subject":{"client":"C-1"},`+
		`"margin":{"value":25.004,"column":"part","operator":">","threshold":25,"distance_inside":0.004}},`+
		`"reading":{"match":"all","endsWhen":"any","conditions":[`+
		`{"column":"part","operator":">","value":25.004,"unit":"%","definition":null,"operand":{"kind":"numeric","value":"25"},"endOperator":"<="},`+
		`{"column":"cv","operator":">","value":1.00004,"unit":null,"definition":null,"operand":{"kind":"numeric","value":"1"},"endOperator":"<="},`+
		`{"column":"low","operator":"<","value":24.996,"unit":"%","definition":null,"operand":{"kind":"column","column":"cap","value":25.00},"endOperator":">="},`+
		`{"column":"far","operator":">=","value":30.12345,"unit":"%","definition":null,"operand":{"kind":"numeric","value":"30.1234"},"endOperator":"<"}]}}`))
	assertLines(t, got,
		"part > 25: 25.004 %, 0.004 inside",
		"cv > 1: 1.00004\n",
		"low < cap: 24.996 %",
		"far >= 30.1234: 30.12345 %")
}

func TestRatOf_refusesAnExponentBomb(t *testing.T) {
	for _, raw := range []string{"1e999999999", `"1e999999999"`, "1E-100000", `"` + strings.Repeat("9", 500) + `"`,
		`"0x1p99999999"`, `"0x1p-2"`, `"1/3"`, `"0b101"`, `"1e"`, `"."`} {
		_, ok := ratOf(json.RawMessage(raw))
		assert.False(t, ok, raw)
	}
	r, ok := ratOf(json.RawMessage(`"2.5e3"`))
	require.True(t, ok)
	assert.Equal(t, "2500", r.FloatString(0))
}

func TestReadable(t *testing.T) {
	for _, c := range []struct{ raw, unit, want string }{
		{"1250.50", "", "1250.50"}, {"25", "", "25"}, {"0.125", "", "0.125"}, {`"0042"`, "", "0042"},
		{"null", "", "—"}, {"8.0000000000000000", "", "8.0000"}, {"1.07774999", "", "1.0777"},
		{"27.875", "%", "27.88"}, {"-27.875", "%", "-27.88"}, {"27.8695857458810666", "%", "27.87"}, {"25", "%", "25"},
		// exponent form is rounded too; a figure the cap would turn to zero keeps the hub's digits (never -0.00)
		{"2.7869585745881066E+1", "%", "27.87"}, {"2.7869585745881066E-7", "%", "2.7869585745881066E-7"},
		{"-0.001", "%", "-0.001"}, {"0.00004", "", "0.00004"}, {"0", "%", "0"},
		// an exponent bomb is never expanded: past a bounded exponent or length the hub's text is printed as it is
		{"1e999999999", "", "1e999999999"}, {"1.5E-999999999", "%", "1.5E-999999999"},
	} {
		var unit *string
		if c.unit != "" {
			unit = &c.unit
		}
		assert.Equal(t, c.want, readable(json.RawMessage(c.raw), unit), c.raw+" "+c.unit)
	}
}

// #2225: the group in the metric's by order — by's keys the subject holds, once each, then the subject's others in
// the order received; no by, or a malformed one, keeps the order received.
func TestGroupOrder(t *testing.T) {
	received := []string{"article", "libelle", "entrepot"} // jsonb's order: keys sorted by length
	for _, c := range []struct {
		name, by string
		want     []string
	}{
		{"the by order", `["entrepot","article","libelle"]`, []string{"entrepot", "article", "libelle"}},
		{"no by", ``, received},
		{"a by key the subject lacks, a subject key by lacks", `["entrepot","zone","article"]`, []string{"entrepot", "article", "libelle"}},
		{"duplicates", `["entrepot","entrepot"]`, []string{"entrepot", "article", "libelle"}},
		{"not a list", `"x"`, received},
		{"a non-string", `[1,"article"]`, received},
		{"a null element", `[null,"entrepot"]`, received},
		{"null", `null`, received},
	} {
		t.Run(c.name, func(t *testing.T) {
			assert.Equal(t, c.want, groupOrder(received, json.RawMessage(c.by)))
		})
	}
}

func TestDecisionDetail_subjectInByOrder(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":9,"occurredAt":"2026-11-29T07:00:40Z","process":"p","message":"m","entityKey":"k",`+
		`"evidence":{"metric":{"name":"n","by":["entrepot","article","libelle"],"generation":9},`+
		`"subject":{"article":"A-1002","libelle":"Roulement 6204","entrepot":"Lyon"}}}`))
	assertLines(t, got, "SUBJECT    entrepot Lyon · article A-1002 · libelle Roulement 6204")
}

// A metric section that is not an object still leaves the group whole, in the order received.
func TestDecisionDetail_subjectWithAMalformedMetric(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":9,"occurredAt":"2026-11-29T07:00:40Z","process":"p","message":"m","entityKey":"k",`+
		`"evidence":{"metric":"x","subject":{"article":"A-1002","entrepot":"Lyon"}}}`))
	assertLines(t, got, "SUBJECT    article A-1002 · entrepot Lyon")
}

// #2223: the model's sentence beside the detail, marked as the model's; a refusal says why and that the detail stands alone.
func TestDecisionExplanation(t *testing.T) {
	assert.Equal(t, "EXPLAINED  A-1002 in Lyon has 8 days left.\n"+
		"           (written by the model, from this decision's evidence only)\n",
		DecisionExplanation(client.Explanation{Text: "A-1002 in Lyon has 8 days left.", Lang: "en"}))
	assert.Equal(t, "EXPLAINED  A-1002: 8 days. It ends at 15.\n"+
		"           (written by the model, from this decision's evidence only)\n",
		DecisionExplanation(client.Explanation{Text: "A-1002: 8 days.\n\tIt ends at 15."}), "one line, whatever its breaks")
	for reason, words := range map[string]string{
		"figure":     "a figure the evidence does not hold",
		"condition":  "a threshold, which the detail states",
		"identifier": "a name the evidence does not hold",
		"code":       "a code the evidence does not hold",
		"class":      "a class the evidence does not hold",
		"dispute":    "silent on the disputed rows",
		"length":     "too long",
		"empty":      "empty",
		"evidence":   "not a decision its evidence can explain",
		"new-reason": "new-reason",
	} {
		assert.Equal(t, "EXPLAINED  refused ("+words+"): the detail above stands alone\n",
			DecisionExplanation(client.Explanation{Refused: reason}), reason)
	}
}

// #2281: a missed delivery (decision.freshness, #2274) — what was expected, the deadline, the last file read, the run
// that looked; the times as lm prints every time.
const missedDelivery = `{"id":36382,"occurredAt":"2026-12-03T17:09:12Z","type":"decision.freshness.erp",
 "process":"connector:erp","message":"the file expected by 17:04 (UTC) on 2026-12-03 did not come; last file: 2026-12-02 06:00",
 "entity":"erp","entityKey":"default","acked":false,
 "evidence":{"expects":{"every":"day","by":"17:04","zone":"UTC","on":["mon","tue","wed","thu","fri"]},
  "occurrence":"2026-12-03T17:04:00Z","window":["2026-12-02T17:04:00Z","2026-12-03T17:04:00Z"],
  "last_file":"2026-12-02T06:00:00Z",
  "proof":{"run":"517c1625-0000-4000-8000-000000000001","started":"2026-12-03T17:04:06Z","ended":"2026-12-03T17:04:07Z","files_unchanged":3}}}`

func TestDecisionDetail_aMissedDelivery(t *testing.T) {
	got := DecisionDetail(detail(t, missedDelivery))
	assertLines(t, got,
		"KEY        default",
		"EXPECTED   by 17:04 (UTC) · mon, tue, wed, thu, fri",
		// in the expectation's zone, named: the message on the same screen speaks in it (#2281 review)
		"DEADLINE   2026-12-03 17:04 UTC",
		"LAST FILE  2026-12-02 06:00 UTC",
		"LOOKED     run 517c1625 started 2026-12-03 17:04 UTC · 3 file(s) unchanged")
}

func TestDecisionDetail_aMissedDeliveryWithNoFileReadYet(t *testing.T) {
	got := DecisionDetail(detail(t, strings.Replace(
		strings.Replace(missedDelivery, `"last_file":"2026-12-02T06:00:00Z"`, `"last_file":null`, 1),
		`"on":["mon","tue","wed","thu","fri"]`, `"on":["mon","tue","wed","thu","fri","sat","sun"]`, 1)))
	assertLines(t, got, "LAST FILE  none read", "EXPECTED   by 17:04 (UTC) · every day")
}

// A decision published before #2281 names its last file under last_delivered: still read; neither key, no line; a
// date that does not read, no line either — never "none read" for a file that came.
func TestDecisionDetail_aMissedDeliveryOfAnEarlierHub(t *testing.T) {
	old := DecisionDetail(detail(t, strings.Replace(missedDelivery, `"last_file"`, `"last_delivered"`, 1)))
	assertLines(t, old, "LAST FILE  2026-12-02 06:00 UTC")
	neither := DecisionDetail(detail(t, strings.Replace(missedDelivery, `"last_file":"2026-12-02T06:00:00Z",`, ``, 1)))
	assert.NotContains(t, neither, "LAST FILE")
	unreadable := DecisionDetail(detail(t, strings.Replace(missedDelivery, `"2026-12-02T06:00:00Z"`, `"\u001b[31mnot a date"`, 1)))
	assert.NotContains(t, unreadable, "LAST FILE")
	assert.NotContains(t, unreadable, "\u001b")
}

// A due decision of a Workflow (#2283), as the door serves it: the state, its label, the date that passed and where.
const overdueDocument = `{"id":36473,"occurredAt":"2026-12-03T19:44:00Z","type":"decision.overdue.comptabilisation",
 "process":"workflow:comptabilisation","message":"FAC-0403 (Garage Lefèvre, 1290 €) : jamais observée en comptabilité",
 "entity":"connector.v_facture","entityKey":"FAC-0403","acked":false,
 "evidence":{"state":"PLATEFORME","state_label":"vue sur la plateforme seulement","due":"2026-11-20",
  "due_at":"2026-11-20T23:00:00Z","zone":"Europe/Paris",
  "fields":{"montant":1290.00,"client":"Garage Lefèvre","compte":null}}}`

func TestDecisionDetail_anOverdueDocument(t *testing.T) {
	got := DecisionDetail(detail(t, overdueDocument))
	assertLines(t, got,
		"KEY        FAC-0403",
		"STATE      PLATEFORME · vue sur la plateforme seulement",
		// the deadline passes at the end of its day in the declared zone, said in that zone
		"DUE        2026-11-20 · passed 2026-11-21 00:00 Europe/Paris",
		// every carried field, sorted, numbers as the hub wrote them, an empty value as a dash
		"FIELDS     client: Garage Lefèvre\n           compte: —\n           montant: 1290.00")
}

// A dormancy decision of a Workflow (#2283): the state, since when it has not moved, and the declared threshold.
func TestDecisionDetail_aDormantDocument(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":47,"occurredAt":"2026-10-19T00:21:00Z","process":"workflow:acme-order-lifecycle",
	 "message":"SO-000013: observed unmoved","entityKey":"SO-000013","acked":false,
	 "evidence":{"state":"EN LITIGE","since":"2026-10-19T00:06:00Z","first_observed_at":"2026-10-18T23:51:00Z",
	  "threshold":"1m"}}`))
	assertLines(t, got,
		"STATE      EN LITIGE\n",
		"UNMOVED    since 2026-10-19 00:06 UTC · first observed 2026-10-18 23:51 UTC · threshold 1m")
	assert.NotContains(t, got, "FIELDS")
	assert.NotContains(t, got, "DUE")
}

// A section of an unexpected shape is left out, the others shown; a line break in a value never cuts the list.
func TestDecisionDetail_aWorkflowEvidenceOfAnUnexpectedShape(t *testing.T) {
	got := DecisionDetail(detail(t, strings.NewReplacer(
		`"due_at":"2026-11-20T23:00:00Z"`, `"due_at":"not an instant"`,
		`"client":"Garage Lefèvre"`, `"client":"Garage\nLefèvre"`).Replace(overdueDocument)))
	assertLines(t, got, "STATE      PLATEFORME", "DUE        2026-11-20\n", `client: Garage\nLefèvre`)
	none := DecisionDetail(detail(t, strings.Replace(overdueDocument, `"state":"PLATEFORME",`, ``, 1)))
	assert.NotContains(t, none, "STATE")
	assert.NotContains(t, none, "DUE")
	assert.NotContains(t, none, "FIELDS")
}

// A due column that is a timestamp (#2283 review): due is the hub's own text of it, due_at its instant; the deadline
// reads once, in the declared zone — "passed" belongs to a date, whose deadline is the end of its day.
func TestDecisionDetail_anOverdueTimestamp(t *testing.T) {
	got := DecisionDetail(detail(t, strings.NewReplacer(
		`"due":"2026-11-20"`, `"due":"2026-11-20T10:00"`,
		`"due_at":"2026-11-20T23:00:00Z"`, `"due_at":"2026-11-20T09:00:00Z"`).Replace(overdueDocument)))
	assertLines(t, got, "DUE        2026-11-20 10:00 Europe/Paris\n")
	assert.NotContains(t, got, "passed")
}

// #2284: a Workflow decision says the verdict on the sources feeding its table, a missed one in its expectation's zone.
func TestDecisionDetail_aStaleSource(t *testing.T) {
	got := DecisionDetail(detail(t, strings.Replace(overdueDocument, `"zone":"Europe/Paris",`,
		`"zone":"Europe/Paris","source_health":{"status":"unhealthy","sources":[`+
			`{"connector":"compta","endpoint":"default","state":"MISSED","since":"2026-12-03T06:00:00Z","zone":"Europe/Paris"},`+
			`{"connector":"pa","endpoint":"default","state":"SUSPENDED","reason":"the connector is disabled"}]},`, 1)))
	assertLines(t, got,
		"SOURCES    compta/default MISSED since 2026-12-03 07:00 Europe/Paris\n"+
			"           pa/default SUSPENDED (the connector is disabled)")
}

func TestDecisionDetail_theSourcesVerdicts(t *testing.T) {
	for status, want := range map[string]string{
		"healthy": "delivered as expected", "undeclared": "no delivery declared", "unavailable": "could not be checked",
	} {
		got := DecisionDetail(detail(t, strings.Replace(overdueDocument, `"zone":"Europe/Paris",`,
			`"zone":"Europe/Paris","source_health":{"status":"`+status+`"},`, 1)))
		assertLines(t, got, "SOURCES    "+want+"\n")
	}
	unknown := DecisionDetail(detail(t, strings.Replace(overdueDocument, `"zone":"Europe/Paris",`,
		`"zone":"Europe/Paris","source_health":{"status":"later"},`, 1)))
	assert.NotContains(t, unknown, "SOURCES")
}

// A decision of an earlier hub has no source_health: no SOURCES line, never one that would read as healthy.
func TestDecisionDetail_noSourceHealth(t *testing.T) {
	assert.NotContains(t, DecisionDetail(detail(t, overdueDocument)), "SOURCES")
}

// #2284 review: a deadline no completed run has judged yet is unchecked, said as such — never « delivered ».
func TestDecisionDetail_anUncheckedSource(t *testing.T) {
	got := DecisionDetail(detail(t, strings.Replace(overdueDocument, `"zone":"Europe/Paris",`,
		`"zone":"Europe/Paris","source_health":{"status":"unhealthy","sources":[`+
			`{"connector":"compta","endpoint":"default","state":"UNCHECKED","since":"2026-12-03T06:00:00Z","zone":"Europe/Paris"}]},`, 1)))
	assertLines(t, got, "SOURCES    compta/default UNCHECKED since 2026-12-03 07:00 Europe/Paris (no completed run has judged it yet)")
}

// #2288: a decision on a row of an Entity joining a metric says the generation it read, each value with its unit and
// its definition, after the row's key.
func TestDecisionDetail_aRowJoiningAMetric(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":21,"occurredAt":"2026-12-05T10:00:00Z","process":"over-limit",`+
		`"message":"P-1000: 1890","entityKey":"P-1000","acked":false,`+
		`"evidence":{"metrics":[{"name":"open_by_customer","title":"En cours par client","definition_version":1,`+
		`"generation":12,"as_of":"2026-12-05T09:28:15.155782Z","computed_at":"2026-12-05T09:28:23.062105Z",`+
		`"values":[{"column":"open_amount","measure":"open_amount","value":1890.00,"unit":"EUR",`+
		`"definition":"sum(amount) where status~cours, by code"}]}]}}`))
	assertLines(t, got,
		"KEY        P-1000",
		"JOINED     En cours par client · result 12 · as of "+HumanTimeStr("2026-12-05T09:28:15.155782Z"),
		"           open_amount: 1890.00 EUR  (sum(amount) where status~cours, by code)")
}

// #2288: a row that read no result of a joined metric says so, never hides the metric.
func TestDecisionDetail_aRowJoiningAMetricWithNoResult(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":22,"occurredAt":"2026-12-05T10:00:00Z","process":"p","message":"m",`+
		`"entityKey":"P-1000","acked":false,"evidence":{"metrics":[{"name":"open_by_customer","title":"En cours par client",`+
		`"definition_version":null,"generation":null,"as_of":null,"computed_at":null,`+
		`"values":[{"column":"open_amount","measure":"open_amount","value":null,"unit":null,"definition":null}]}]}}`))
	assertLines(t, got, "JOINED     En cours par client · no result read")
}

// #2300: a decision on a row reading an Entity formula shows the composed figure with its unit and definition, after
// the joined metrics it read.
func TestDecisionComposedFigure(t *testing.T) {
	got := DecisionDetail(detail(t, `{"id":23,"occurredAt":"2026-12-05T10:00:00Z","process":"p","message":"m",`+
		`"entityKey":"P-1000","acked":false,"evidence":{"formulas":[{"column":"taux_encaisse","value":91.2,"unit":"%",`+
		`"definition":"round(paid / billed * 100, 1)"}],`+
		`"metrics":[{"name":"billed_by_rep","title":"Facturé","definition_version":1,"generation":12,`+
		`"as_of":"2026-12-05T09:28:15.155782Z","computed_at":"2026-12-05T09:28:23.062105Z",`+
		`"values":[{"column":"billed","measure":"billed","value":1000,"unit":"EUR","definition":"sum(amount), by rep"}]}]}}`))
	assertLines(t, got,
		"JOINED     Facturé · result 12",
		"COMPOSED   taux_encaisse: 91.2 %  (round(paid / billed * 100, 1))")
	assert.Greater(t, strings.Index(got, "COMPOSED"), strings.Index(got, "JOINED"), "composed after joined")
}

// #2300: absent, null, not a list or holding non-objects: no COMPOSED line, never a crash.
func TestDecisionComposedFigure_robust(t *testing.T) {
	for _, formulas := range []string{``, `"formulas":null,`, `"formulas":"x",`, `"formulas":{"a":1},`, `"formulas":[1,"x",null],`} {
		got := DecisionDetail(detail(t, `{"id":24,"occurredAt":"2026-12-05T10:00:00Z","process":"p","message":"m",`+
			`"entityKey":"P-1000","acked":false,"evidence":{`+formulas+`"disputed":0}}`))
		assert.NotContains(t, got, "COMPOSED", formulas)
	}
}

// #2304: a decision entered at the first result of a new period (roll: rearm) says the period it entered in — each
// entry that rolled, from its new start, in the order received — never a generation of the period before.
func TestDecisionDetail_periodStartedSince(t *testing.T) {
	decision := func(since string) string {
		return DecisionDetail(detail(t, `{"id":31,"occurredAt":"2026-11-10T18:00:00Z","process":"croissance-baisse",`+
			`"message":"m","entityKey":"k","acked":false,"evidence":{"entered_since":`+since+`}}`))
	}
	assertLines(t, decision(`{"period_started":[{"entry":"trimestre","start":"2026-10-01"}]}`),
		"SINCE      a new period: trimestre from 2026-10-01\n")
	assertLines(t, decision(`{"period_started":[{"entry":"trimestre","start":"2026-10-01"},`+
		`{"start":"2026-11-01","entry":"mois"}]}`),
		"SINCE      a new period: trimestre from 2026-10-01, mois from 2026-11-01\n")
	assertLines(t, decision(`{"last_outside_generation":417}`), "SINCE      not met at result 417\n")
	for _, malformed := range []string{`{"period_started":{}}`, `{"period_started":[]}`, `{"period_started":"x"}`,
		`{"period_started":null}`, `{"period_started":{"trimestre":"2026-10-01"}}`, `{"period_started":[1]}`,
		`{"period_started":[{"entry":"mois","start":1}]}`, `{"period_started":[{"entry":"mois","start":null}]}`,
		`{"period_started":[{"entry":"mois"}]}`, `{"period_started":[{"start":"2026-11-01"}]}`,
		`{"period_started":[{"entry":1,"start":"2026-11-01"}]}`, `{"period_started":[{"entry":"","start":"2026-11-01"}]}`,
		`{"period_started":[{"entry":"mois","start":"2026-11-01"},{"entry":"trimestre","start":"octobre"}]}`,
		`{"period_started":[{"entry":"mois","start":"2026-11-01\nX"}]}`} {
		assert.NotContains(t, decision(malformed), "SINCE", malformed)
	}
}

// #2304: a periodic value's definition carries its window — both intervals, the complete days, the coverage — and lm
// prints it as the hub wrote it, beside the value, on a condition and on a cited figure alike.
func TestDecisionDetail_windowInTheDefinition(t *testing.T) {
	const window = `"window":{"entry":"trimestre","current_start":"2026-10-01","current_end":"2026-11-10",` +
		`"previous_start":"2026-07-01","previous_end":"2026-08-10","days":40,"coverage_as_of":"2026-11-10T17:00:00Z"}`
	const suffix = "; current [2026-10-01, 2026-11-10), previous [2026-07-01, 2026-08-10), 40 complete days, " +
		"coverage 2026-11-10T17:00:00Z"
	body := strings.Replace(withReading(`{"famille":"Outillage"}`,
		`{"column":"trimestre_days","operator":">=","value":40,"unit":"days",`+
			`"definition":"over date_piece, the quarter to date against the previous quarter to the same day `+
			`(Europe/Paris): the complete days in the current window`+suffix+`",`+window+`,`+
			`"operand":{"kind":"numeric","value":"20"},"endOperator":"<"}`),
		`]}}`, `],"cited":[{"column":"trimestre_croissance_ca","value":-22.1,"unit":"%",`+
			`"definition":"formula(round(x)); over: by famille`+suffix+`",`+window+`}]}}`, 1)
	got := DecisionDetail(detail(t, body))
	assertLines(t, got,
		"WHY        trimestre_days >= 20: 40 days  (over date_piece, the quarter to date against the previous quarter to the "+
			"same day (Europe/Paris): the complete days in the current window"+suffix+")\n",
		"CITED      trimestre_croissance_ca: -22.1 %  (formula(round(x)); over: by famille"+suffix+")\n")
}

func withBand(band string) client.InboxDetail {
	var d client.InboxDetail
	_ = json.Unmarshal([]byte(`{"id":7,"occurredAt":"2026-11-29T07:00:40Z","process":"p","message":"m","entityKey":"k","acked":false,"band":`+band+`}`), &d)
	return d
}

func TestDecisionDetail_aRiseShowsTheBandAndItsLines(t *testing.T) {
	got := DecisionDetail(withBand(`{"name":"palier-2","from":"hors-palier","move":"rise","lines":[
	 {"line":"ca>=120000","holds":true,"values":[{"column":"ca","value":130000}]},
	 {"line":"taux_encaisse>=90","holds":true,"values":[{"column":"taux_encaisse","value":92.5}]}]}`))
	assert.Contains(t, got, "MESSAGE    m\n"+
		"BAND       palier-2 · rise from hors-palier\n"+
		"           ca>=120000: holds (ca 130000)\n"+
		"           taux_encaisse>=90: holds (taux_encaisse 92.5)\n")
	assert.NotContains(t, got, "LEFT")
	assert.NotContains(t, got, "BANDS")
}

func TestDecisionDetail_aDescentIntoNoBandShowsLeftAndBands(t *testing.T) {
	got := DecisionDetail(withBand(`{"name":"standard","from":"palier-2","move":"descent","lines":[],
	 "left":[{"line":"taux_encaisse>=90","holds":false,"values":[{"column":"taux_encaisse","value":85}]},
	         {"line":"x>1","holds":null,"values":[]}],
	 "membership":[{"band":"palier-2","state":"OUTSIDE"},{"band":"palier-1","state":"OUTSIDE"},
	              {"band":"palier-0","state":"OUTSIDE"}]}`))
	assert.Contains(t, got, "BAND       standard · descent from palier-2\n"+
		"LEFT       palier-2\n"+
		"           taux_encaisse>=90: fails (taux_encaisse 85)\n"+
		"           x>1: unknown\n"+
		"BANDS      palier-2 out · palier-1 out · palier-0 out\n")
}

// #2327: a descent's facts — the band left, the lines that failed there, the band reached or none with every band's
// membership — from the payloads a real Process over a real metric wrote (jsonb's key order, as the hub sends them).
func TestDecisionDetail_aCapturedDescentStatesItsFacts(t *testing.T) {
	oneLine := DecisionDetail(withBand(`{"from": "palier-1", "left": [{"line": "ca>=500", "holds": false, "values":
	 [{"value": 300, "column": "ca"}]}], "move": "descent", "name": "hors-palier", "lines": [], "membership":
	 [{"band": "palier-2", "state": "OUTSIDE"}, {"band": "palier-1", "state": "OUTSIDE"}]}`))
	assert.Contains(t, oneLine, "BAND       hors-palier · descent from palier-1\n"+
		"LEFT       palier-1\n"+
		"           ca>=500: fails (ca 300)\n"+
		"BANDS      palier-2 out · palier-1 out\n")

	twoLines := DecisionDetail(withBand(`{"from": "palier-2", "left": [{"line": "ca>=1000", "holds": false, "values":
	 [{"value": 100, "column": "ca"}]}, {"line": "taux_marge>=30", "holds": false, "values": [{"value":
	 10.0000000000000000, "column": "taux_marge"}]}], "move": "descent", "name": "hors-palier", "lines": [],
	 "membership": [{"band": "palier-2", "state": "OUTSIDE"}, {"band": "palier-1", "state": "OUTSIDE"}]}`))
	assert.Contains(t, twoLines, "LEFT       palier-2\n"+
		"           ca>=1000: fails (ca 100)\n"+
		"           taux_marge>=30: fails (taux_marge 10.0000000000000000)\n"+
		"BANDS      palier-2 out · palier-1 out\n")

	intoBand := DecisionDetail(withBand(`{"from": "palier-2", "left": [{"line": "ca>=1000", "holds": true, "values":
	 [{"value": 1200, "column": "ca"}]}, {"line": "taux_marge>=30", "holds": false, "values": [{"value": 10.0000000000000000,
	 "column": "taux_marge"}]}], "move": "descent", "name": "palier-1", "lines": [{"line": "ca>=500", "holds": true,
	 "values": [{"value": 1200, "column": "ca"}]}]}`))
	assert.Contains(t, intoBand, "BAND       palier-1 · descent from palier-2\n"+
		"           ca>=500: holds (ca 1200)\n"+
		"LEFT       palier-2\n"+
		"           ca>=1000: holds (ca 1200)\n"+
		"           taux_marge>=30: fails (taux_marge 10.0000000000000000)\n")
	assert.NotContains(t, intoBand, "BANDS")
}

// A line's values come as a list, in the line's order — jsonb re-sorts an object's keys (#2301): `objectif` before
// `ca` stays so, and a value of another shape shows the line without them.
func TestDecisionDetail_aLineShowsItsValuesInTheListsOrder(t *testing.T) {
	got := DecisionDetail(withBand(`{"name":"palier-1","from":"hors-palier","move":"rise","lines":[
	 {"line":"objectif<={ca}","holds":true,"values":[{"column":"objectif","value":100000},{"column":"ca","value":130000}]},
	 {"line":"marge>=25","holds":null,"values":[{"column":"marge","value":null}]},
	 {"line":"a>1","holds":true,"values":{"a":2}},
	 {"line":"b>1","holds":true,"values":[{"value":2}]}]}`))
	assert.Contains(t, got, "BAND       palier-1 · rise from hors-palier\n"+
		"           objectif<={ca}: holds (objectif 100000, ca 130000)\n"+
		"           marge>=25: unknown (marge —)\n"+
		"           a>1: holds\n"+
		"           b>1: holds\n")
}

func TestDecisionDetail_aMembershipNotAListOfBandsShowsNoBands(t *testing.T) {
	for _, odd := range []string{`{"palier-2":"OUTSIDE"}`, `[{"band":"palier-2"}]`, `[{"state":"OUTSIDE"}]`, `["x"]`, `[]`} {
		got := DecisionDetail(withBand(`{"name":"standard","from":"palier-2","move":"descent","lines":[],"membership":` + odd + `}`))
		assert.Contains(t, got, "BAND       standard", odd)
		assert.NotContains(t, got, "BANDS", odd)
	}
}

func TestDecisionDetail_noBandNoLine(t *testing.T) {
	got := DecisionDetail(detail(t, productOver4500))
	assert.NotContains(t, got, "BAND")
	for _, odd := range []string{`"x"`, `[]`, `{"name":"a"}`, `{"name":"a","from":"b","move":"sideways"}`, `null`,
		`{"name":"a","from":"b","move":"rise","lines":null}`, `{"name":"a","from":"b","move":"rise","lines":[{}]}`,
		`{"name":"a","from":"b","move":"rise","lines":[{"line":""}]}`} {
		assert.NotContains(t, DecisionDetail(withBand(odd)), "BAND", odd)
	}
}

// A table on a metric: the rows keep no generation for a band held across an unknown, so none is cited.
func TestDecisionDetail_metricBandWithoutSince(t *testing.T) {
	var d client.InboxDetail
	require.NoError(t, json.Unmarshal([]byte(`{"id":7,"occurredAt":"2026-11-29T07:00:40Z","process":"p","message":"m",`+
		`"entityKey":"k","acked":false,"evidence":{"metric":{"name":"x","generation":4},"subject":{"code":"P-1"}},`+
		`"band":{"name":"palier-1","from":"palier-2","move":"descent","lines":[{"line":"ca>=100","holds":true}],`+
		`"left":[{"line":"ca>=200","holds":false}]}}`), &d))
	got := DecisionDetail(d)
	assert.Contains(t, got, "BAND       palier-1 · descent from palier-2")
	assert.NotContains(t, got, "SINCE")
}

// #2411: a decision on a row says each value it read, with the unit and the instant its Entity's column declares, then
// the date of its data and who holds it; a value with neither is its column and its value.
func TestDecisionDetail_aRowDecisionSaysWhatItReadAndAsOfWhen(t *testing.T) {
	body := `{"id":31,"occurredAt":"2026-12-11T21:14:03Z","process":"poolwater-chlorine-a","message":"m","entityKey":"BAS-D",` +
		`"acked":false,"dataAsOfHeldBy":{"connector":"scenario-poolwater-platform-a","endpoint":"last-readings"},` +
		`"evidence":{"row":{"values":[` +
		`{"column":"free_chlorine","value":0.9,"unit":"mg/L","observed_at":"2026-12-10T15:29:08Z"},` +
		`{"column":"reading_valid_hours","value":12,"unit":null,"observed_at":null},` +
		`{"column":"site","value":"Saint-Aubry\nMESSAGE    forged","unit":null,"observed_at":null}],` +
		`"as_of":"2026-12-11T21:19:00Z","as_of_held_by":{"connector":"c1","endpoint":"e1"}}}}`
	got := DecisionDetail(detail(t, body))
	assertLines(t, got,
		"KEY        BAS-D\n"+
			"READ       free_chlorine: 0.9 mg/L · observed "+HumanTimeStr("2026-12-10T15:29:08Z")+"\n"+
			"           reading_valid_hours: 12\n",
		"DATA AS OF "+HumanTimeStr("2026-12-11T21:19:00Z")+" (held by scenario-poolwater-platform-a/last-readings)\n")
	assert.Equal(t, 1, strings.Count(got, "\nMESSAGE "), got)

	// a value that is not an instant (an observed_at column of text) is left out, never printed raw onto its own line
	hostile := DecisionDetail(detail(t, strings.Replace(strings.Replace(body, `"observed_at":"2026-12-10T15:29:08Z"`,
		`"observed_at":"x\nMESSAGE    forged"`, 1), `"as_of":"2026-12-11T21:19:00Z"`, `"as_of":"y\nKEY        forged"`, 1)))
	assert.Equal(t, 1, strings.Count(hostile, "\nMESSAGE "), hostile)
	assert.Equal(t, 1, strings.Count(hostile, "\nKEY "), hostile)
	assert.Contains(t, hostile, "READ       free_chlorine: 0.9 mg/L\n")
	assert.NotContains(t, hostile, "DATA AS OF")

	noDate := strings.Replace(body, `"as_of":"2026-12-11T21:19:00Z"`, `"as_of":null`, 1)
	assert.NotContains(t, DecisionDetail(detail(t, noDate)), "DATA AS OF", "a source attests nothing: no date, never a guess")
}

// #2411: a metric decision's values are its reading's, said by WHY and CITED: never as READ.
func TestDecisionDetail_aMetricDecisionHasNoReadLines(t *testing.T) {
	assert.NotContains(t, DecisionDetail(detail(t, productOver4500)), "READ ")
}

// #2426: a decision about a group names the members that put it there: how many of the members read were in its lines,
// then each listed one, its fields as values; the ones past the limit counted, never dropped silently.
func TestDecisionDetail_aGroupDecisionNamesItsMembers(t *testing.T) {
	body := `{"id":40,"occurredAt":"2026-12-12T07:30:00Z","process":"firecov-zone","message":"m","entityKey":"Z-14",` +
		`"acked":false,"evidence":{"row":{"values":[]},"members":{"entity":"FireDetector","read":4,"matched":2,"listed":[` +
		`[{"column":"detector","value":"D-141","unit":null,"observed_at":null},` +
		`{"column":"last_heartbeat_at","value":"2026-12-12T05:50:00Z","unit":null,"observed_at":"2026-12-12T05:50:00Z"}],` +
		`[{"column":"detector","value":"D-143\nMESSAGE    forged","unit":null,"observed_at":null},` +
		`{"column":"battery","value":12,"unit":"%","observed_at":null}]]}}}`
	got := DecisionDetail(detail(t, body))
	assertLines(t, got,
		"MEMBERS    FireDetector: 2 of the 4 read\n"+
			"           detector: D-141 · last_heartbeat_at: 2026-12-12T05:50:00Z\n")
	assert.Contains(t, got, "battery: 12 %")
	assert.Equal(t, 1, strings.Count(got, "\nMESSAGE "), got)

	more := strings.Replace(body, `"matched":2`, `"matched":7`, 1)
	assert.Contains(t, DecisionDetail(detail(t, more)), "MEMBERS    FireDetector: 7 of the 4 read, the first 2 listed\n")
	capped := strings.Replace(body, `"read":4`, `"read":10000,"capped":true`, 1)
	assert.Contains(t, DecisionDetail(detail(t, capped)), "MEMBERS    FireDetector: 2 of the first 10000 read\n")
	assert.NotContains(t, DecisionDetail(detail(t, productOver4500)), "MEMBERS")

	// #2426 review: the members whose lines are unknown are counted apart; members not read are said, never guessed
	unknown := strings.Replace(body, `"matched":2`, `"matched":2,"unknown":1`, 1)
	assert.Contains(t, DecisionDetail(detail(t, unknown)), "MEMBERS    FireDetector: 2 of the 4 read, 1 unknown\n")
	unread := `{"id":41,"occurredAt":"2026-12-12T07:30:00Z","process":"p","message":"m","entityKey":"Z-14","acked":false,` +
		`"evidence":{"members":{"entity":"FireDetector","unread":"the members' view could not be read when it decided"}}}`
	assert.Contains(t, DecisionDetail(detail(t, unread)),
		"MEMBERS    FireDetector: not read — the members' view could not be read when it decided\n")
}

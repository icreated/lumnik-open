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

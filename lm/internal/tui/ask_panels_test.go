package tui

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gdamore/tcell/v2"
	"github.com/rivo/tview"
)

// askPage opens :ask on a w×h screen, over a hub that answers with body, and asks a question.
func askPage(t *testing.T, w, h int, body map[string]any) (*App, tcell.SimulationScreen) {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/platform/rag/chat" && r.Method != http.MethodPost {
			_, _ = rw.Write([]byte("[]"))
			return
		}
		rw.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(rw).Encode(body)
	}))
	t.Cleanup(srv.Close)
	a, sim := runningAppOn(t, srv.URL)
	waitOnLoop(t, a, ":ask", func() bool {
		sim.SetSize(w, h)
		a.switchTo("ask")
		a.askPage.FocusPrimitive().(*tview.InputField).SetText("which GOLD customers are in Lyon?")
		return true
	})
	a.tv.QueueEvent(tcell.NewEventKey(tcell.KeyEnter, 0, tcell.ModNone))
	if !waitScreen(a, sim, "SELECT-only", true, 5*time.Second) {
		t.Fatal("the answer never landed")
	}
	return a, sim
}

func pressKey(a *App, k tcell.Key) { a.tv.QueueEvent(tcell.NewEventKey(k, 0, tcell.ModNone)) }

var goldInLyon = map[string]any{
	"answer": "Two GOLD customers are in Lyon: P-1007 and P-1009.",
	"sql": "SELECT \"code\", \"name\"\nFROM (SELECT \"code\", \"name\", \"city\", \"segment\" FROM connector.v_acmecustomer) AS \"v_acmecustomer\"\n" +
		"WHERE \"segment\" = 'GOLD' AND \"city\" = 'Lyon'\nORDER BY \"code\"\nLIMIT 200",
	"rowCount": 2, "rows": []map[string]any{{"code": "P-1007", "name": "Martin"}, {"code": "P-1009", "name": "Druon"}},
	"dataAsOf": "2026-12-29T09:00:00Z",
	"disputed": []map[string]any{{"key": "P-1008", "column": "city", "label": "Ville", "matched": "Lyon", "retained": "Porto",
		"counted": false, "sources": []map[string]any{{"src": "erp", "value": "Lyon"}, {"src": "crm", "value": nil}}}},
	"disputedTruncated": true,
	"otherDoors":        []string{"conflicts"},
}

// #2886: the SQL panel was 3 lines, so the WHERE — what was really asked — was never seen; the answer panel was 4, so
// neither was the data's date; the disputed record was named nowhere. An ordinary answer shows it all, on any terminal.
func TestAsk_theScreenShowsTheWholeAnswer(t *testing.T) {
	for _, size := range [][2]int{{80, 24}, {130, 26}, {200, 50}} {
		t.Run(fmt.Sprintf("%dx%d", size[0], size[1]), func(t *testing.T) {
			a, sim := askPage(t, size[0], size[1], goldInLyon)
			for _, want := range []string{
				`WHERE "segment" = 'GOLD' AND "city" = 'Lyon'`, "LIMIT 200",
				"Martin", "Druon",
				"Two GOLD customers", "data as of: 2026-12-29T09:00:00Z",
				"disputed — a source disagrees on a value this answer filtered on:",
				"P-1008  city = 'Lyon'  not counted  erp: Lyon · crm: (empty)",
			} {
				seen := waitScreen(a, sim, want, true, time.Second)
				if !seen { // on the small screen the end of the answer is one Tab away, and the page says so
					if !screenHas(a, sim, "more below") {
						t.Errorf("%q is not on the screen, and nothing says there is more", want)
					}
					pressKey(a, tcell.KeyTab)
					pressKey(a, tcell.KeyTab)
					for range 10 {
						pressKey(a, tcell.KeyDown)
					}
					if !waitScreen(a, sim, want, true, time.Second) {
						t.Errorf("%q is out of reach", want)
					}
					pressKey(a, tcell.KeyEscape)
				}
			}
		})
	}
}

// The hub's SQL can be one long line, with brackets in it: the panel's height counts the lines it wraps to.
func TestAsk_aOneLineSQLIsShownToItsEnd(t *testing.T) {
	sql := `SELECT "code", "name", "city" FROM (SELECT "code", "name", "city", "segment", "tags" FROM connector.v_acmecustomer) ` +
		`AS "v" WHERE "segment" = ANY (ARRAY['GOLD','SILVER']) AND "tags"[red] = 'x' AND "tags"[1] = 'loyal' AND "city" = 'Lyon' LIMIT 200`
	a, sim := askPage(t, 80, 24, map[string]any{"answer": "None.", "sql": sql, "rowCount": 0})
	if !waitScreen(a, sim, "LIMIT 200", true, time.Second) || screenHas(a, sim, "more below") {
		t.Error("the end of the SQL is not on the screen")
	}
}

// A text longer than its share of the screen says there is more, and Tab gives its panel the keys: ↑↓ scroll it, Tab
// goes to the next, Esc comes back to the rows. The rows keep their place whatever the texts' length.
func TestAsk_TabScrollsTheSQLThenTheAnswer(t *testing.T) {
	lines := func(what string) string {
		var b strings.Builder
		for i := range 60 {
			fmt.Fprintf(&b, "%s-%02d\n", what, i)
		}
		return strings.TrimSpace(b.String())
	}
	for _, size := range [][2]int{{80, 24}, {130, 26}, {200, 50}} {
		t.Run(fmt.Sprintf("%dx%d", size[0], size[1]), func(t *testing.T) {
			a, sim := askPage(t, size[0], size[1], map[string]any{"answer": lines("answer"), "sql": lines("sql"),
				"rowCount": 1, "rows": []map[string]any{{"code": "P-1007"}}})
			see := func(text string) {
				t.Helper()
				if !waitScreen(a, sim, text, true, 2*time.Second) {
					t.Errorf("%q is not on the screen", text)
				}
			}
			see("sql-00")
			see("answer-00")
			see("code")
			see("P-1007")
			see("more below: the SQL and the answer — Tab, then ↑↓")

			pressKey(a, tcell.KeyTab)
			see("scroll the SQL")
			pressKey(a, tcell.KeyEnd)
			see("sql-59")
			see("answer-00")
			pressKey(a, tcell.KeyTab)
			see("scroll the answer")
			pressKey(a, tcell.KeyEnd)
			see("answer-59")
			pressKey(a, tcell.KeyEscape)
			see("Tab: scroll the SQL, the answer")

			// a new answer is read from its top
			typeKeys(a, "n")
			waitOnLoop(t, a, "the field", func() bool { return a.tv.GetFocus() == a.askPage.FocusPrimitive() })
			pressKey(a, tcell.KeyEnter)
			see("sql-00")
			see("answer-00")
		})
	}
}

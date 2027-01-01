package tui

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gdamore/tcell/v2"
	"github.com/rivo/tview"
)

// #2886: a JDBC source's endpoints are tables. T sent them through the REST pre-flight ("Unknown pagination kind:
// null"), and METHOD and PATH showed the GET and /odd no one ever calls. T and P are REST's: offered there only, and
// pressed anyway they say so as lm source rest test does.
func TestEndpoints_showOnlyWhatIsTrueOfTheSourcesType(t *testing.T) {
	for typeID, rest := range map[string]bool{"jdbc-generic": false, "rest-generic": true} {
		t.Run(typeID, func(t *testing.T) {
			tested := make(chan string, 4)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch {
				case r.Method == http.MethodPost:
					tested <- r.URL.Path
					_, _ = w.Write([]byte(`{"ok":true,"status":200,"items":3}`))
				case r.URL.Path == "/api/platform/connectors":
					_, _ = fmt.Fprintf(w, `[{"id":"c1","tenantId":1,"name":"src","typeId":%q,"enabled":true}]`, typeID)
				case r.URL.Path == "/api/platform/connectors/c1/endpoints":
					_, _ = w.Write([]byte(`[{"id":"e1","connectorId":"c1","name":"orders","method":"GET","path":"/odd","schedule":"0 * * * *","enabled":true,"lastRunStatus":"Failed"}]`))
				default:
					_, _ = w.Write([]byte(`[]`))
				}
			}))
			t.Cleanup(srv.Close)
			a, sim := runningAppOn(t, srv.URL)
			sources := a.sourcesPage.View().(*tview.Table)
			onLoop(a, 2*time.Second, func() { a.switchTo("sources") })
			waitOnLoop(t, a, "the sources", func() bool { return sources.GetRowCount() > 1 })
			a.tv.QueueEvent(tcell.NewEventKey(tcell.KeyDown, 0, tcell.ModNone))
			a.tv.QueueEvent(tcell.NewEventKey(tcell.KeyEnter, 0, tcell.ModNone))
			if !waitScreen(a, sim, "0 * * * *", true, 2*time.Second) {
				t.Fatal("Enter on the source did not list its endpoints")
			}

			for _, shown := range []string{"METHOD", "PATH", "/odd", "T: test", "P: probe"} {
				if screenHas(a, sim, shown) != rest {
					t.Errorf("%q on the screen: %t, want %t", shown, !rest, rest)
				}
			}
			typeKeys(a, "d") // the same in the describe panel
			if !waitScreen(a, sim, "last_run_status: Failed", true, 2*time.Second) {
				t.Fatal("d did not describe the endpoint")
			}
			if screenHas(a, sim, "method:") != rest || screenHas(a, sim, "path:") != rest {
				t.Errorf("describe says a method and a path: %t, want %t", !rest, rest)
			}
			typeKeys(a, "d")
			var yanked string
			onLoop(a, time.Second, func() { yanked, _ = a.endpointsPage.SelectedYank() })
			if strings.Contains(yanked, "method:") != rest || !strings.Contains(yanked, "schedule: 0 * * * *") {
				t.Errorf("y copies %q", yanked)
			}

			typeKeys(a, "T")
			if rest {
				select {
				case <-tested:
				case <-time.After(2 * time.Second):
					t.Error("T never reached the hub")
				}
				return
			}
			for _, r := range []rune{'T', 'P'} {
				typeKeys(a, string(r))
				want := `ERROR: "src" is not a rest-generic connector (type: "jdbc-generic") — ` + string(r)
				if !waitScreen(a, sim, want, true, 2*time.Second) {
					t.Errorf("%c does not say %s", r, want)
				}
			}
			select {
			case path := <-tested:
				t.Errorf("a key sent %s", path)
			default:
			}
		})
	}
}

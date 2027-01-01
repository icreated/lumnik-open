package tui

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gdamore/tcell/v2"
	"github.com/rivo/tview"
)

// inboxHub is a hub whose inbox holds open; an ack is recorded and takes its decision off the list.
type inboxHub struct {
	mu    sync.Mutex
	open  []int
	acked []string
	lists int
}

func (h *inboxHub) serve(t *testing.T) string {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h.mu.Lock()
		defer h.mu.Unlock()
		if id, ok := strings.CutSuffix(strings.TrimPrefix(r.URL.Path, "/api/inbox/"), "/ack"); ok {
			h.acked = append(h.acked, id)
			h.open = slices.DeleteFunc(h.open, func(o int) bool { return fmt.Sprint(o) == id })
			_, _ = w.Write([]byte(`{"acked":true}`))
			return
		}
		list := []map[string]any{}
		if r.URL.Path == "/api/inbox" {
			h.lists++
			for _, id := range h.open {
				list = append(list, map[string]any{"id": id, "message": fmt.Sprintf("decision-%d", id)})
			}
		}
		_ = json.NewEncoder(w).Encode(list)
	}))
	t.Cleanup(srv.Close)
	return srv.URL
}

func (h *inboxHub) ackedElsewhere(id int) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.open = slices.DeleteFunc(h.open, func(o int) bool { return o == id })
}

func (h *inboxHub) acks() []string { h.mu.Lock(); defer h.mu.Unlock(); return slices.Clone(h.acked) }
func (h *inboxHub) listed() int    { h.mu.Lock(); defer h.mu.Unlock(); return h.lists }

// inboxAt opens :inbox on the hub with the cursor on row.
func inboxAt(t *testing.T, h *inboxHub, row int) (*App, tcell.SimulationScreen) {
	t.Helper()
	a, sim := runningAppOn(t, h.serve(t))
	want := len(h.open) + 1
	table := a.inboxPage.View().(*tview.Table)
	onLoop(a, 2*time.Second, func() { a.switchTo("inbox") })
	waitOnLoop(t, a, "the inbox", func() bool { return table.GetRowCount() == want })
	onLoop(a, time.Second, func() { table.Select(row, 0) })
	return a, sim
}

// tick is the live refresh, waited until its list has been drawn.
func (h *inboxHub) tick(t *testing.T, a *App) {
	t.Helper()
	before := h.listed()
	a.refreshIfActive("inbox")
	waitOnLoop(t, a, "the tick's list", func() bool { return h.listed() > before })
	time.Sleep(50 * time.Millisecond) // the render is queued behind the answer
	waitOnLoop(t, a, "the loop to drain", func() bool { return true })
}

// settled waits long enough for a key's hub call, then says what was acked.
func (h *inboxHub) settled(t *testing.T, a *App) []string {
	t.Helper()
	time.Sleep(150 * time.Millisecond)
	waitOnLoop(t, a, "the loop to drain", func() bool { return true })
	return h.acks()
}

// #2886: a decision acked elsewhere left the list and the cursor slid onto the next one: a then acked a decision nobody
// had read. The row stays under the cursor until r, wherever it was in the list, and a sends nothing more for it.
func TestInbox_aNeverAcksTheDecisionThatTookTheGoneOnesPlace(t *testing.T) {
	for name, tc := range map[string]struct {
		open []int
		row  int
		gone int
	}{
		"in the middle": {[]int{271, 270, 269}, 2, 270},
		"the first":     {[]int{271, 270, 269}, 1, 271},
		"the last":      {[]int{271, 270, 269}, 3, 269},
		"the only one":  {[]int{270}, 1, 270},
	} {
		t.Run(name, func(t *testing.T) {
			h := &inboxHub{open: tc.open}
			a, sim := inboxAt(t, h, tc.row)
			h.ackedElsewhere(tc.gone)
			message := fmt.Sprintf("decision-%d", tc.gone)

			h.tick(t, a)
			if !waitScreen(a, sim, message, true, time.Second) {
				t.Errorf("%s was on the screen, under the cursor: it must stay", message)
			}
			typeKeys(a, "a")
			if got := h.settled(t, a); len(got) != 0 {
				t.Fatalf("a acked %v: the user was on %d", got, tc.gone)
			}
			h.tick(t, a) // it stays through every tick
			if !waitScreen(a, sim, message, true, time.Second) {
				t.Errorf("the second tick took %s away", message)
			}
			typeKeys(a, "r")
			if !waitScreen(a, sim, message, false, 2*time.Second) {
				t.Errorf("r left %s on the screen", message)
			}
		})
	}
}

// A second a, however late, is the same decision's: only a move chooses another one.
func TestInbox_aTwiceAcksOneDecision(t *testing.T) {
	h := &inboxHub{open: []int{271, 270, 269}}
	a, sim := inboxAt(t, h, 2)

	typeKeys(a, "a")
	typeKeys(a, "a") // the first may still be out
	if !waitScreen(a, sim, "decision-270 [acked]", true, 2*time.Second) {
		t.Error("the acked decision does not say so")
	}
	h.tick(t, a)
	typeKeys(a, "a") // the list has landed without it
	if got := h.settled(t, a); !slices.Equal(got, []string{"270"}) {
		t.Fatalf("acked %v, want 270 once", got)
	}

	a.tv.QueueEvent(tcell.NewEventKey(tcell.KeyDown, 0, tcell.ModNone))
	typeKeys(a, "a")
	if got := h.settled(t, a); !slices.Equal(got, []string{"270", "269"}) {
		t.Fatalf("acked %v, want 270 then the one the user moved to, 269", got)
	}
}

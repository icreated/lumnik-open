package resources

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gdamore/tcell/v2"
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/config"
)

func TestInboxWhen(t *testing.T) {
	now := time.Date(2026, 7, 6, 12, 0, 0, 0, time.UTC)
	cases := []struct{ in, want string }{
		{"", ""},
		{"not-a-time", "not-a-time"},
		{"2026-07-06T11:58:00Z", "2m"},
		{"2026-07-06T11:58:00.123456Z", "1m"}, // Java Instant fractional seconds parse; age truncates
		{"2026-07-06T12:02:00Z", "0m"},        // clock skew: never a negative age
		{"2026-07-06T09:00:00Z", "3h"},
		{"2026-07-04T12:00:00Z", "2d"},
	}
	for _, c := range cases {
		if got := inboxWhen(c.in, now); got != c.want {
			t.Errorf("inboxWhen(%q) = %q, want %q", c.in, got, c.want)
		}
	}
}

func TestInboxCells(t *testing.T) {
	now := time.Date(2026, 7, 6, 12, 0, 0, 0, time.UTC)
	e := client.InboxEntry{ID: 42, OccurredAt: "2026-07-06T11:58:00Z",
		Process: "lyon-client-arrive", Message: "Nouveau client Claire à Lyon", EntityKey: "e717"}
	got := inboxCells(e, now)
	want := []string{"42", "2m", "lyon-client-arrive", "Nouveau client Claire à Lyon", "e717"}
	for i := range want {
		if got[i] != want[i] {
			t.Errorf("cell %d = %q, want %q", i, got[i], want[i])
		}
	}
	e.Acked = true
	if got := inboxCells(e, now); got[3] != "Nouveau client Claire à Lyon [acked]" {
		t.Errorf("acked message = %q, want ' [acked]' suffix (#1336)", got[3])
	}
}

// The inbox speaks the UI's language in its header — WHEN, as on :outputs, not QUAND — and wears
// the title every page wears (#1175); :scopes' title, likewise.
func TestInbox_headerAndTitle(t *testing.T) {
	i := NewInbox(nil, nil, nil, nil)
	i.renderList([]client.InboxEntry{{ID: 1, Message: "x"}}, nil)
	var header []string
	for c := 0; c < i.table.GetColumnCount(); c++ {
		header = append(header, i.table.GetCell(0, c).Text)
	}
	if got := strings.Join(header, "|"); got != "ID|WHEN|PROCESS|MESSAGE|ENTITY_KEY" {
		t.Errorf("header = %q", got)
	}
	if got := i.table.GetTitle(); got != " :inbox " {
		t.Errorf(":inbox title = %q", got)
	}
	if got := NewScopes(nil, nil).table.GetTitle(); got != " :scopes " {
		t.Errorf(":scopes title = %q", got)
	}
}

func TestInboxToggleAllAndEmptyDescribe(t *testing.T) {
	i := &Inbox{items: []client.InboxEntry{{ID: 1, Message: "x"}}}
	if i.showAll.Load() {
		t.Fatal("showAll must default to false (open decisions only)")
	}
	i.toggleAll()
	if !i.showAll.Load() {
		t.Fatal("toggleAll must flip to true")
	}
	empty := &Inbox{}
	if _, _, ok := empty.SelectedDescribe(); ok {
		t.Error("no selection on an uninitialized page")
	}
}

// #2222: the pane shows the decision's detail, fetched from GET /api/inbox/{id}, once per decision and ack.
func inboxDetailHub(t *testing.T, gets *atomic.Int32) *client.Client {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/api/inbox/16":
			gets.Add(1)
			_, _ = w.Write([]byte(`{"id":16,"occurredAt":"2026-11-28T23:26:09Z","process":"p","message":"m","entityKey":"k",` +
				`"reading":{"match":"all","endsWhen":"any","conditions":[{"column":"x","operator":">","value":5090.00,` +
				`"unit":"EUR","definition":null,"operand":{"kind":"numeric","value":"4500"},"endOperator":"<="}]}}`))
		case r.Method == http.MethodGet && r.URL.Path == "/api/inbox":
			_, _ = w.Write([]byte(`[{"id":16,"occurredAt":"2026-11-28T23:26:09Z","process":"p","message":"m","entityKey":"k"}]`))
		case r.Method == http.MethodPost && r.URL.Path == "/api/inbox/16/ack":
			_, _ = w.Write([]byte(`{"acked":true}`))
		default:
			t.Errorf("unexpected %s %s", r.Method, r.URL.Path)
		}
	}))
	t.Cleanup(srv.Close)
	return client.New(config.Context{Server: srv.URL})
}

func selectedDecision(t *testing.T, c *client.Client) *Inbox {
	t.Helper()
	i := NewInbox(nil, c, nil, nil)
	i.renderList([]client.InboxEntry{{ID: 16, OccurredAt: "2026-11-28T23:26:09Z", Process: "p", Message: "m", EntityKey: "k"}}, nil)
	i.table.Select(1, 0)
	return i
}

func TestInboxDescribe_showsTheDecisionDetail(t *testing.T) {
	var gets atomic.Int32
	i := selectedDecision(t, inboxDetailHub(t, &gets))
	title, body, ok := i.SelectedDescribe()
	if !ok || title != "decision 16" {
		t.Fatalf("describe = %q, %v", title, ok)
	}
	for _, want := range []string{"WHY        x > 4500: 5090.00 EUR", "ENDS WHEN  x <= 4500"} {
		if !strings.Contains(body, want) {
			t.Errorf("missing %q in\n%s", want, body)
		}
	}
}

// Until the detail lands, the pane shows the row's fields and says it is fetching.
func TestInboxDescribe_beforeTheDetailLands(t *testing.T) {
	var gets atomic.Int32
	i := selectedDecision(t, inboxDetailHub(t, &gets))
	i.detail.entries = map[string]*lazyEntry{"16:false": {}} // asked, not landed
	_, body, _ := i.SelectedDescribe()
	if !strings.Contains(body, "message:    m") || !strings.Contains(body, "fetching the decision…") {
		t.Errorf("body before the landing:\n%s", body)
	}
}

// A decision acked anywhere — here, then the list shows it acked — is fetched again: its detail changed.
func TestInboxDescribe_anAckedDecisionIsFetchedAgain(t *testing.T) {
	var gets atomic.Int32
	i := selectedDecision(t, inboxDetailHub(t, &gets))
	i.SelectedDescribe()
	i.SelectedDescribe()
	if gets.Load() != 1 {
		t.Fatalf("one fetch per decision, got %d", gets.Load())
	}
	i.handleKey(tcell.NewEventKey(tcell.KeyRune, 'a', tcell.ModNone))
	i.renderList([]client.InboxEntry{{ID: 16, OccurredAt: "2026-11-28T23:26:09Z", Process: "p", Message: "m", EntityKey: "k", Acked: true}}, nil)
	i.table.Select(1, 0)
	i.SelectedDescribe()
	if gets.Load() != 2 {
		t.Errorf("an acked decision is fetched again, got %d fetches", gets.Load())
	}
}

// A detail that fails (an older hub, a 404, the hub down) keeps the row's fields, the error after them.
func TestInboxDescribe_aFailedDetailKeepsTheRow(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusNotFound)
		_, _ = w.Write([]byte(`{"error":"no decision 16 in your inbox"}`))
	}))
	defer srv.Close()
	i := selectedDecision(t, client.New(config.Context{Server: srv.URL}))
	_, body, _ := i.SelectedDescribe()
	for _, want := range []string{"message:    m", "no decision 16 in your inbox"} {
		if !strings.Contains(body, want) {
			t.Errorf("missing %q in\n%s", want, body)
		}
	}
}

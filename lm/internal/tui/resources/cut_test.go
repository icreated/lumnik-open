package resources

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/config"
)

// #2886: a page the hub cut passed for the whole list, and a / filter that found nothing for "there is none". A full
// page says so in its title, and says what the filter read. One row less says nothing.
func TestListPages_aFullPageSaysThereMayBeMore(t *testing.T) {
	type page struct {
		refresh func()
		title   func() string
		filter  func(string)
	}
	for name, tc := range map[string]struct {
		path, row string
		full      int
		open      func(c *client.Client) page
	}{
		"inbox": {"/api/inbox", `{"id":1,"message":"late order"}`, 200, func(c *client.Client) page {
			p := NewInbox(nil, c, nil, nil)
			return page{p.Refresh, p.table.GetTitle, p.SetTextFilter}
		}},
		"runs": {"/api/platform/runs", `{"id":"r"}`, 200, func(c *client.Client) page {
			p := NewRuns(nil, c, nil)
			return page{p.Refresh, p.table.GetTitle, p.SetTextFilter}
		}},
		"dlq": {"/api/platform/dlq", `{"id":"d"}`, 200, func(c *client.Client) page {
			p := NewDLQ(nil, c, nil)
			return page{p.Refresh, p.table.GetTitle, p.SetTextFilter}
		}},
		"conflicts": {"/api/entities/conflicts", `{"entity":"Customer","key":"k"}`, 200, func(c *client.Client) page {
			p := NewConflicts(nil, c, nil)
			return page{p.Refresh, p.table.GetTitle, nil}
		}},
		"observations": {"/api/platform/workflows/observations", `{"workflow":"w"}`, 200, func(c *client.Client) page {
			p := NewObservations(nil, c, nil)
			return page{p.Refresh, p.table.GetTitle, nil}
		}},
		"outputs": {"/api/platform/deliveries", `{"id":1}`, 200, func(c *client.Client) page {
			p := NewOutputs(nil, c, nil, nil)
			return page{p.Refresh, p.table.GetTitle, nil}
		}},
		"ambiguous": {"/api/entities/Customer/resolution/ambiguous", `{"identityRef":"i"}`, 200, func(c *client.Client) page {
			p := NewAmbiguous(nil, c, nil, nil)
			p.spawn, p.enqueue = func(f func()) { f() }, func(f func()) { f() }
			p.active.entity = "Customer"
			return page{p.Refresh, p.flex.GetTitle, nil}
		}},
		"exports runs": {"/api/exports/monthly/runs", `{"id":"r"}`, 50, func(c *client.Client) page {
			p := NewExports(nil, c, nil, nil)
			p.export = "monthly"
			return page{p.Refresh, p.table.GetTitle, p.SetTextFilter}
		}},
	} {
		t.Run(name, func(t *testing.T) {
			rows := tc.full
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case tc.path:
					_, _ = w.Write([]byte("[" + strings.TrimSuffix(strings.Repeat(tc.row+",", rows), ",") + "]"))
				case "/api/platform/workflows/observations/stats":
					_, _ = w.Write([]byte(`[]`))
				default:
					_, _ = w.Write([]byte(`{}`))
				}
			}))
			t.Cleanup(srv.Close)
			p := tc.open(client.New(config.Context{Server: srv.URL}))
			more := map[int]string{200: "200+", 50: "50+"}[tc.full]

			p.refresh()
			if !strings.Contains(p.title(), more) {
				t.Errorf("a full page: title %q, want %s in it", p.title(), more)
			}
			if p.filter != nil {
				p.filter("nothing holds this")
				if want := "/ searched only these " + strings.TrimSuffix(more, "+"); !strings.Contains(p.title(), want) {
					t.Errorf("filtered: title %q, want %q in it", p.title(), want)
				}
				p.filter("")
			}
			rows--
			p.refresh()
			if strings.Contains(p.title(), "+") {
				t.Errorf("one row under the limit: title %q", p.title())
			}
		})
	}
}

// :inbox asks for the most the hub serves in one page (InboxResource clamps limit to 200).
func TestInbox_asksForAFullPage(t *testing.T) {
	var asked string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		asked = r.URL.Query().Get("limit")
		_, _ = w.Write([]byte(`[]`))
	}))
	defer srv.Close()
	NewInbox(nil, client.New(config.Context{Server: srv.URL}), nil, nil).Refresh()
	if asked != "200" {
		t.Errorf("limit = %q, want 200", asked)
	}
}

// The hub cuts a view at 1,000 rows and says so (truncated); :view showed them as the whole view.
func TestViewPage_saysWhenTheHubCutTheRows(t *testing.T) {
	v := NewViewPage(nil, nil, nil, nil, nil, nil, nil, nil)
	res := &client.ViewResult{Title: "Items", Columns: []client.ViewColumn{{Name: "sku", Label: "SKU"}},
		Rows: make([][]string, 1000), Truncated: true}
	v.filters = []string{"kg>3"}
	v.fill(res)
	if got := v.list.GetTitle(); got != " Items · kg>3 · 1000+ " {
		t.Errorf("title = %q", got)
	}
	res.Truncated = false
	v.fill(res)
	if got := v.list.GetTitle(); got != " Items · kg>3 " {
		t.Errorf("not cut: title = %q", got)
	}
}

// :search shows the hub's first page of hits: with a next one, the title says there are more.
func TestSearch_saysWhenThereAreMoreHits(t *testing.T) {
	next := `"abc"`
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/api/search":
			_, _ = w.Write([]byte(`{"hits":[{"entity":"Part","key":{"sku":"A"}},{"entity":"Part","key":{"sku":"B"}}],"nextCursor":` + next + `}`))
		case "/api/search/capability":
			_, _ = w.Write([]byte(`{"state":"available"}`))
		default:
			_, _ = w.Write([]byte(`[]`))
		}
	}))
	defer srv.Close()
	p := NewSearch(nil, client.New(config.Context{Server: srv.URL}), nil, nil, func(m string) { t.Error(errors.New(m)) })
	p.SetTextFilter("part")
	if got := p.view.GetTitle(); got != " :search · 2+ " {
		t.Errorf("title = %q", got)
	}
	next = "null"
	p.SetTextFilter("other")
	if got := p.view.GetTitle(); got != " :search " {
		t.Errorf("the last page: title = %q", got)
	}
	next = `"abc"`
	p.SetTextFilter("part")
	p.SetTextFilter("")
	if got := p.view.GetTitle(); got != " :search " {
		t.Errorf("back on the indexes: title = %q", got)
	}
}

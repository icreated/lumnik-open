package client

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/config"
)

func TestSSE_StreamsEvents(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.Header().Set("Cache-Control", "no-cache")
		flusher, _ := w.(http.Flusher)
		fmt.Fprintf(w, "data: {\"topic\":\"connector.run.started\",\"runId\":\"r1\"}\n\n")
		flusher.Flush()
		fmt.Fprintf(w, "data: {\"topic\":\"connector.run.completed\",\"runId\":\"r1\"}\n\n")
		flusher.Flush()
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL, Token: "x"})
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()

	events := make(chan SSEEvent, 10)
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		_ = c.SSEStream(ctx, "/api/platform/events/stream", []string{"connector.run.*"}, events)
	}()

	count := 0
loop:
	for count < 2 {
		select {
		case ev := <-events:
			if len(ev.Data) == 0 {
				continue
			}
			count++
		case <-ctx.Done():
			break loop
		}
	}
	cancel()
	wg.Wait()
	if count < 2 {
		t.Errorf("expected at least 2 events, got %d", count)
	}
}

func TestSSE_SurvivesJSONClientTimeout(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.Header().Set("Cache-Control", "no-cache")
		flusher, _ := w.(http.Flusher)
		fmt.Fprintf(w, "data: {\"seq\":1}\n\n")
		flusher.Flush()
		time.Sleep(1 * time.Second) // longer than the json client's shortened timeout below
		fmt.Fprintf(w, "data: {\"seq\":2}\n\n")
		flusher.Flush()
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL, Token: "x"})
	// Shorten the JSON client's Timeout well below the server's pause. SSEStream
	// must NOT die at this mark — a long-lived stream is bounded by the caller's
	// ctx, not by the request/response timeout meant for regular JSON calls.
	c.http.Timeout = 500 * time.Millisecond

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()

	events := make(chan SSEEvent, 10)
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		_ = c.SSEStream(ctx, "/api/platform/events/stream", nil, events)
	}()

	count := 0
loop:
	for count < 2 {
		select {
		case ev := <-events:
			if len(ev.Data) == 0 {
				continue
			}
			count++
		case <-ctx.Done():
			break loop
		}
	}
	cancel()
	wg.Wait()
	if count < 2 {
		t.Errorf("expected 2 events (stream must survive past the json client's 500ms timeout), got %d", count)
	}
}

func TestSSE_StreamWithReconnect_RetriesOnEOF(t *testing.T) {
	attempts := 0
	var mu sync.Mutex
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		attempts++
		current := attempts
		mu.Unlock()
		w.Header().Set("Content-Type", "text/event-stream")
		flusher, _ := w.(http.Flusher)
		fmt.Fprintf(w, "data: {\"attempt\":%d}\n\n", current)
		flusher.Flush()
		// close immediately to force reconnect
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL})
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	events := make(chan SSEEvent, 10)

	go c.SSEStreamWithReconnect(ctx, "/api/platform/events/stream", []string{"x"}, events, 50*time.Millisecond, nil)

	seen := 0
loop:
	for {
		select {
		case <-events:
			seen++
			if seen >= 2 {
				break loop
			}
		case <-ctx.Done():
			break loop
		}
	}
	cancel()
	if seen < 2 {
		t.Errorf("expected at least 2 events from reconnect attempts, got %d", seen)
	}
}

// The reconnect loop reports what the CONNECTION does — open on the 200, the error when it ends —
// so the TUI badge stops inferring liveness from traffic (#1108).
func TestSSEReconnect_reportsOpenAndRefusal(t *testing.T) {
	var refuse atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if refuse.Load() {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		w.(http.Flusher).Flush()
		refuse.Store(true) // the next attempt is refused
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL})
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	statuses := make(chan error, 16)
	go c.SSEStreamWithReconnect(ctx, "/s", nil, make(chan SSEEvent, 1), 10*time.Millisecond,
		func(err error) { statuses <- err })

	if err := <-statuses; err != nil {
		t.Fatalf("first status = %v, want nil (open)", err)
	}
	for {
		select {
		case err := <-statuses:
			if err != nil && strings.Contains(err.Error(), "403") {
				return
			}
		case <-ctx.Done():
			t.Fatal("the 403 was never reported")
		}
	}
}

// #2736: the hub ends a stream with its token. The next one carries on from the last id seen, an event's or the one sent
// alone, at once, and the end of a stream that lived is not said as a fault.
func TestSSEReconnect_carriesOnAfterTheHubEndsAStream(t *testing.T) {
	var asked []string
	var mu sync.Mutex
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		asked = append(asked, r.Header.Get("Last-Event-ID"))
		n := len(asked)
		mu.Unlock()
		w.Header().Set("Content-Type", "text/event-stream")
		switch n {
		case 1:
			fmt.Fprint(w, "id: 7-0\n\n")
		case 2:
			fmt.Fprint(w, "id: 9-3\ndata: {}\n\n")
		}
		w.(http.Flusher).Flush()
		if n < 3 {
			time.Sleep(60 * time.Millisecond)
			return
		}
		<-r.Context().Done()
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL})
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	statuses := make(chan error, 16)
	events := make(chan SSEEvent, 4)
	started := time.Now()
	go c.SSEStreamWithReconnect(ctx, "/s", nil, events, 50*time.Millisecond, func(err error) { statuses <- err })

	for i := 0; i < 3; i++ {
		select {
		case err := <-statuses:
			if err != nil {
				t.Fatalf("status %d = %v, want nil: the end of a stream that lived is no fault", i, err)
			}
		case <-ctx.Done():
			t.Fatal("the third stream never opened")
		}
	}
	if d := time.Since(started); d > time.Second {
		t.Errorf("three streams took %s", d)
	}
	mu.Lock()
	defer mu.Unlock()
	if got := strings.Join(asked, "|"); got != "|7-0|9-3" {
		t.Errorf("Last-Event-ID = %q, want none, then 7-0, then 9-3", got)
	}
	if len(events) != 1 {
		t.Errorf("%d events, want the one with data: an id alone is no event", len(events))
	}
}

// A hub that ends every stream at once is a fault: said, and waited for.
func TestSSEReconnect_aStreamThatEndsAtOnceIsSaidAndWaitedFor(t *testing.T) {
	var n atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n.Add(1)
		w.Header().Set("Content-Type", "text/event-stream")
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL})
	ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
	defer cancel()
	var said atomic.Int32
	c.SSEStreamWithReconnect(ctx, "/s", nil, make(chan SSEEvent, 1), 200*time.Millisecond, func(err error) {
		if err != nil {
			said.Add(1)
		}
	})
	if n.Load() > 4 || said.Load() == 0 {
		t.Errorf("%d streams, %d faults said, want a wait of 200ms between them and each said", n.Load(), said.Load())
	}
}

// #2769 review: an event past the limit is left out, said, and never asked again: the ordinary one after it arrives, in the
// same stream and across a reconnection. Its id may come before its data or after.
func TestSSEReconnect_anEventPastTheLimitDoesNotHoldTheOnesAfterIt(t *testing.T) {
	huge := strings.Repeat("x", maxSSEData+10)
	var asked []string
	var mu sync.Mutex
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		asked = append(asked, r.Header.Get("Last-Event-ID"))
		n := len(asked)
		mu.Unlock()
		w.Header().Set("Content-Type", "text/event-stream")
		switch n {
		case 1:
			fmt.Fprintf(w, "id: 5-1\ndata: %s\n\nid: 5-2\ndata: after\n\ndata: %s\nid: 5-3\n\n", huge, huge)
			w.(http.Flusher).Flush()
			time.Sleep(60 * time.Millisecond)
		case 2:
			fmt.Fprint(w, "id: 5-4\ndata: next stream\n\n")
			w.(http.Flusher).Flush()
			<-r.Context().Done()
		}
	}))
	defer srv.Close()

	c := New(config.Context{Server: srv.URL})
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	events := make(chan SSEEvent, 8)
	go c.SSEStreamWithReconnect(ctx, "/s", nil, events, 50*time.Millisecond, nil)

	want := []SSEEvent{{ID: "5-1", TooLarge: true}, {ID: "5-2", Data: "after"}, {ID: "5-3", TooLarge: true}, {ID: "5-4", Data: "next stream"}}
	for i, w := range want {
		select {
		case got := <-events:
			if got != w {
				t.Fatalf("event %d = {id %q, %d bytes, too large %v}, want %+v", i, got.ID, len(got.Data), got.TooLarge, w)
			}
		case <-ctx.Done():
			t.Fatalf("event %d never came: the one past the limit holds the stream", i)
		}
	}
	mu.Lock()
	defer mu.Unlock()
	if asked[1] != "5-3" {
		t.Errorf("second Last-Event-ID = %q, want 5-3", asked[1])
	}
}

// The limit is the event's, whatever its lines; one that is just within it is whole.
func TestSSE_theLimitIsTheEventsWhateverItsLines(t *testing.T) {
	half := strings.Repeat("y", maxSSEData/2)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprintf(w, "data: %s\ndata: %s\ndata: %s\n\n", half, half, half)
		fmt.Fprintf(w, "data: %s\n\n", strings.Repeat("z", maxSSEData))
	}))
	defer srv.Close()

	events := make(chan SSEEvent, 4)
	if err := New(config.Context{Server: srv.URL}).SSEStream(context.Background(), "/s", nil, events); err != nil {
		t.Fatal(err)
	}
	if ev := <-events; !ev.TooLarge || ev.Data != "" {
		t.Errorf("three halves: %d bytes, too large %v", len(ev.Data), ev.TooLarge)
	}
	if ev := <-events; ev.TooLarge || len(ev.Data) != maxSSEData {
		t.Errorf("at the limit: %d bytes, too large %v", len(ev.Data), ev.TooLarge)
	}
}

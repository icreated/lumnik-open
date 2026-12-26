package client

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// SSEEvent is one parsed Server-Sent Event.
type SSEEvent struct {
	Event string
	Data  string
	ID    string
	// TooLarge: its data passed maxSSEData and was left out.
	TooLarge bool
}

// maxSSEData is the most data one event holds here, 1 MiB: the hub sends none larger (EventStreamResource.PAYLOAD keeps
// each under it). One that is, from another hub, is handed over without its data, never an end of the stream.
const maxSSEData = 1024 * 1024

// SSEStream connects to an SSE endpoint and pushes events to ch until ctx is done
// or the connection fails.
func (c *Client) SSEStream(ctx context.Context, path string, topics []string, ch chan<- SSEEvent) error {
	var last string
	return c.sseStream(ctx, path, topics, ch, &last, nil)
}

// sseStream is SSEStream, calling onStatus(nil) (when set) once the hub has accepted the stream. It asks to carry on after
// *last when there is one, and keeps there the last id it read, one that came with no event too.
func (c *Client) sseStream(ctx context.Context, path string, topics []string, ch chan<- SSEEvent, last *string, onStatus func(error)) error {
	u := strings.TrimRight(c.ctx.Server, "/") + path
	if len(topics) > 0 {
		params := url.Values{}
		for _, t := range topics {
			params.Add("topic", t)
		}
		sep := "?"
		if strings.Contains(u, "?") {
			sep = "&"
		}
		u = u + sep + params.Encode()
	}
	req, err := http.NewRequestWithContext(ctx, "GET", u, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept", "text/event-stream")
	if *last != "" {
		req.Header.Set("Last-Event-ID", *last)
	}
	if err := c.authorize(req); err != nil {
		return err
	}
	// c.stream, not c.http: the json client's 30s Timeout bounds the whole
	// round trip including body reads and would silently kill this long-lived
	// connection. The caller's ctx (already on the request) owns the lifetime.
	resp, err := c.stream.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode >= 400 {
		return fmt.Errorf("SSE upstream status %d", resp.StatusCode)
	}
	if onStatus != nil {
		onStatus(nil)
	}

	r := bufio.NewReaderSize(resp.Body, 64*1024)
	var cur SSEEvent
	for {
		line, whole, err := readSSELine(r)
		if err == io.EOF {
			return nil // an event cut short by the end is none: its id was not kept, it is asked again
		}
		if err != nil {
			return err
		}
		if line == "" {
			if cur.Data != "" || cur.Event != "" || cur.TooLarge {
				select {
				case <-ctx.Done():
					return ctx.Err()
				case ch <- cur:
				}
			}
			if cur.ID != "" {
				*last = cur.ID // once its event is handed over: an event cut short is asked again
			}
			cur = SSEEvent{}
			continue
		}
		switch {
		case strings.HasPrefix(line, "data:"):
			val := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
			if cur.Data != "" {
				val = cur.Data + "\n" + val
			}
			if cur.TooLarge || !whole || len(val) > maxSSEData {
				cur.Data, cur.TooLarge = "", true
			} else {
				cur.Data = val
			}
		case !whole:
			// no field of ours is that long
		case strings.HasPrefix(line, "event:"):
			cur.Event = strings.TrimSpace(strings.TrimPrefix(line, "event:"))
		case strings.HasPrefix(line, "id:"):
			cur.ID = strings.TrimSpace(strings.TrimPrefix(line, "id:"))
		case strings.HasPrefix(line, ":"):
			// comment
		}
	}
}

// readSSELine reads one line, without its end. Past the limit it keeps the start, which names the field, reads the rest
// away and says the line is not whole: an error here would end the stream before the event's id, and the next one would
// ask for the same event for ever.
func readSSELine(r *bufio.Reader) (line string, whole bool, err error) {
	var b []byte
	whole = true
	for {
		part, more, err := r.ReadLine()
		if err != nil {
			return "", false, err
		}
		if whole && len(b)+len(part) > maxSSEData+len("data: ") {
			whole = false
			if len(b) == 0 {
				b = append(b, part[:min(len(part), 64)]...)
			}
		}
		if whole {
			b = append(b, part...)
		}
		if !more {
			return string(b), whole, nil
		}
	}
}

// SSEStreamWithReconnect keeps reconnecting to the SSE endpoint, until ctx is done, each stream carrying on where the last
// ended. onStatus (when set) hears the connection itself: nil once the hub accepts a stream, then the reason one ends — a
// 401/403 or a hub that is down used to vanish here, behind a badge that kept reading healthy (#1108) — and the next waits
// for backoff. Except the hub's own end, with the token (#2736): a stream that lived longer than backoff and ended without
// an error is asked again at once, and not reported.
func (c *Client) SSEStreamWithReconnect(ctx context.Context, path string, topics []string, ch chan<- SSEEvent, backoff time.Duration, onStatus func(error)) {
	var last string
	for {
		opened := time.Now()
		err := c.sseStream(ctx, path, topics, ch, &last, onStatus)
		if ctx.Err() != nil {
			return
		}
		if err == nil && time.Since(opened) > backoff {
			continue
		}
		if onStatus != nil {
			if err == nil {
				err = errors.New("event stream closed by the hub")
			}
			onStatus(err)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(backoff):
		}
	}
}

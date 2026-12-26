package client

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/brand"
)

// AnswerUnreadable is an answer of the hub lm could not read (#2663). Its words name the request, say why it most
// likely happened and what to do; the decoder's own text names Go types and struct fields, so it is Err, which
// errors.As reaches and `lm -v` prints.
type AnswerUnreadable struct {
	request string // "GET /api/platform/runs", its query left out; empty when the reader does not know it
	isJSON  bool   // the answer is JSON of a shape lm does not know; not JSON at all otherwise
	empty   bool   // no answer at all: not JSON either
	Err     error
}

func (e *AnswerUnreadable) Error() string {
	answer := "the hub's answer"
	if e.request != "" {
		answer += " to " + e.request
	}
	if !e.isJSON {
		what := " is not JSON"
		if e.empty {
			what = " is empty"
		}
		return answer + what + ": is the context's server the hub, and not a proxy or a login page answering for it?"
	}
	return answer + " could not be read: lm " + brand.Version +
		" may be from another release than this hub — install the lm of the hub's release"
}

func (e *AnswerUnreadable) Unwrap() error { return e.Err }

// ReadAnswer decodes the hub's answer to request ("GET /api/x"; "" when the reader does not know it) into out.
func ReadAnswer(request string, data []byte, out any) error {
	return unreadable(request, data, json.Unmarshal(data, out))
}

// readAnswerNumbers is ReadAnswer keeping every number the hub sent as its exact text (json.Number), never a float64.
func readAnswerNumbers(request string, data []byte, out any) error {
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	err := dec.Decode(out)
	if err == nil {
		// one value, as json.Unmarshal reads: whatever follows it is not this answer
		if _, next := dec.Token(); next != io.EOF {
			err = errAfterTheValue
			if next != nil {
				err = next
			}
		}
	}
	return unreadable(request, data, err)
}

var errAfterTheValue = errors.New("the answer goes on after its first value")

func unreadable(request string, data []byte, err error) error {
	if err == nil {
		return nil
	}
	request, _, _ = strings.Cut(request, "?") // a query carries the caller's words (a searched name), not the request
	return &AnswerUnreadable{request: request, isJSON: json.Valid(data), empty: len(bytes.TrimSpace(data)) == 0, Err: err}
}

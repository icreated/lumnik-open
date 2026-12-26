package client

import (
	"strings"
	"testing"
)

func TestAPIErrorRendersJSONErrorBody(t *testing.T) {
	e := &APIError{Status: 400, Body: `{"error":"metadata.name must be a URL-safe slug"}`}
	got := e.Error()
	if want := "API error 400: metadata.name must be a URL-safe slug"; got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
}

func TestAPIErrorScopeRefusal(t *testing.T) {
	e := &APIError{Status: 403, Body: `{"error":"scope not granted"}`}
	if got, want := e.Error(), "access refused (403): scope not granted"; got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
}

func TestAPIErrorRateLimited(t *testing.T) {
	e := &APIError{Status: 429, Body: `{"error":"rate limit exceeded"}`, RetryAfter: "37"}
	if got, want := e.Error(), "rate limited (429): rate limit exceeded, retry in 37s"; got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
	e2 := &APIError{Status: 429, Body: `{"error":"rate limit exceeded"}`}
	if got, want := e2.Error(), "rate limited (429): rate limit exceeded"; got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
}

func TestAPIErrorNonJSONBodyUnchanged(t *testing.T) {
	e := &APIError{Status: 500, Body: "boom"}
	if got := e.Error(); !strings.Contains(got, "API error 500: boom") {
		t.Fatalf("got %q", got)
	}
}

func TestAPIErrorEmptyBodyHintsUnchanged(t *testing.T) {
	e := &APIError{Status: 403}
	if got := e.Error(); !strings.Contains(got, "your account may lack the required role") {
		t.Fatalf("got %q", got)
	}
}

func TestAPIErrorBodilessTooLargeNamesTheLimit(t *testing.T) {
	e := &APIError{Status: 413}
	want := "API error 413 (request too large): the hub accepts a request body up to 10 MB"
	if got := e.Error(); got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
}

// #1610: the 401 a dev-bypass hub answers to a context without tenant/user says how to give it one.
func TestAPIErrorNoTenantSaysHowToSetTheIdentity(t *testing.T) {
	e := &APIError{Status: 401, Body: `{"error":"no tenant in security context"}`}
	want := "API error 401: no tenant in security context — if this hub runs dev-bypass (make k8s-up), " +
		"give the context an identity: lm config set-context NAME --tenant ID --user ID"
	if got := e.Error(); got != want {
		t.Errorf("got  %q\nwant %q", got, want)
	}
}

// #2674: the hub's hint beside a refusal is the operator's gesture; lm says it on a line of its own.
func TestAPIErrorSaysTheHubsHint(t *testing.T) {
	for _, tc := range []struct {
		status int
		body   string
		want   string
	}{
		{503, `{"error":"the model runtime failed or is unreachable (ollama-analytic)","hint":"is the model runtime (Ollama) running?"}`,
			"API error 503: the model runtime failed or is unreachable (ollama-analytic)\n  hint: is the model runtime (Ollama) running?"},
		{409, `{"error":"no schema discovered for scope 'nowhere' — apply an entity or run discovery first","hint":"lm entity apply registers a schema for the scope; ask again after it lands"}`,
			"API error 409: no schema discovered for scope 'nowhere' — apply an entity or run discovery first\n  hint: lm entity apply registers a schema for the scope; ask again after it lands"},
		{429, `{"error":"rate limit exceeded","hint":"slow down"}`, "rate limited (429): rate limit exceeded\n  hint: slow down"},
		{503, `{"error":"model unavailable","hint":"  "}`, "API error 503: model unavailable"},
	} {
		if got := (&APIError{Status: tc.status, Body: tc.body}).Error(); got != tc.want {
			t.Errorf("status %d: got %q, want %q", tc.status, got, tc.want)
		}
	}
}

// #2674: a hint that is not a string is ignored, never costing the hub's message.
func TestAPIErrorKeepsTheMessageBesideAHintThatIsNotAString(t *testing.T) {
	e := &APIError{Status: 503, Body: `{"error":"model unavailable","hint":{"doc":"x"}}`}
	if got := e.Error(); got != "API error 503: model unavailable" {
		t.Errorf("Error() = %q, want the message alone", got)
	}
}

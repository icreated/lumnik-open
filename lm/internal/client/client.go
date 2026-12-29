package client

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/config"
)

// ErrAuth marks a request that never left because the session could not be renewed; its text is "auth", so the message
// reads as before: "auth: <cause> (run 'lm login')". Test it with errors.Is.
var ErrAuth = errors.New("auth")

// APIError is a non-2xx response from the hub API, carrying enough of the
// response to render a useful message and to drive rate-limit handling.
type APIError struct {
	Status     int
	Body       string
	RetryAfter string // seconds, from the Retry-After header (rate limiting); "" if absent
}

// noTenant is the hub's refusal when no tenant could be resolved for a request. A dev-bypass hub answers it to a
// context without tenant/user, whatever bearer it carries — the hub never reads one (#1610).
const noTenant = "no tenant in security context"

// isNoTenant reports whether body is the hub's no-tenant refusal.
func isNoTenant(body []byte) bool {
	msg, _ := (&APIError{Body: string(body)}).Said()
	return msg == noTenant
}

// Error renders a human-readable message for the API failure: it surfaces the
// hub's uniform {"error": …} body when present, with the hint the hub gives beside it on an indented line of its own
// (the operator's gesture, #2674), and falls back to guidance for the common bodyless 401/403 responses Quarkus
// returns.
func (e *APIError) Error() string {
	if body := strings.TrimSpace(e.Body); body != "" {
		// The hub's refusals are uniform {"error": …} — surface the message, not raw JSON.
		if msg, hint := e.Said(); msg != "" {
			if hint != "" {
				return e.refusal(msg) + "\n  hint: " + hint
			}
			return e.refusal(msg)
		}
		return fmt.Sprintf("API error %d: %s", e.Status, body)
	}
	// Quarkus often returns 401/403 with no body — don't surface a blank "API error 401: ".
	switch e.Status {
	case 401:
		return "API error 401 (unauthorized): no details from the server — your token may be missing or expired (try 'lm login')"
	case 403:
		return "API error 403 (forbidden): no details from the server — your account may lack the required role"
	case 413:
		// Vert.x refuses a body over quarkus.http.limits.max-body-size before any resource runs.
		return "API error 413 (request too large): the hub accepts a request body up to 10 MB"
	default:
		return fmt.Sprintf("API error %d (no details from the server)", e.Status)
	}
}

// Said is the hub's uniform {"error": …, "hint": …}: its message, "" when the body is not one, and the hint the hub
// gave beside it, trimmed, "" when none or not a string — a hint never costs the message (#2674).
func (e *APIError) Said() (msg, hint string) {
	var m struct {
		Err  string          `json:"error"`
		Hint json.RawMessage `json:"hint"`
	}
	if json.Unmarshal([]byte(e.Body), &m) != nil || m.Err == "" {
		return "", ""
	}
	if json.Unmarshal(m.Hint, &hint) != nil {
		hint = ""
	}
	return m.Err, strings.TrimSpace(hint)
}

// refusal is the hub's message said for its status.
func (e *APIError) refusal(msg string) string {
	switch e.Status {
	case 403:
		return fmt.Sprintf("access refused (403): %s", msg)
	case 429:
		if e.RetryAfter != "" {
			return fmt.Sprintf("rate limited (429): %s, retry in %ss", msg, e.RetryAfter)
		}
		return fmt.Sprintf("rate limited (429): %s", msg)
	default:
		if e.Status == 401 && msg == noTenant {
			return fmt.Sprintf("API error 401: %s — if this hub runs dev-bypass (make k8s-up), "+
				"give the context an identity: lm config set-context NAME --tenant ID --user ID", msg)
		}
		return fmt.Sprintf("API error %d: %s", e.Status, msg)
	}
}

// Client is an authenticated HTTP client bound to one config context (server +
// credentials); every API-calling method in this package hangs off it.
type Client struct {
	ctx  config.Context
	name string // the config context name this client represents (for token persistence)
	http *http.Client
	// stream is a second client sharing http's Transport but with Timeout 0:
	// http.Client.Timeout bounds the WHOLE round trip including body reads, so
	// it would silently kill a long-lived SSE connection at 30s. Long-lived
	// streams are instead bounded by the caller's context (already threaded
	// via http.NewRequestWithContext) — that context owns the lifetime.
	stream     *http.Client
	mu         sync.Mutex // guards the refresh+persist path in authorize
	onAuthLost func()
	lostFired  atomic.Bool
	// staticToken pins ctx.Token as the bearer and takes the refresh path out of
	// play entirely. Set only by PinStaticToken, i.e. only for an explicit --token.
	staticToken bool
	// withheld is set once tokenLocked has kept the context's stored session from a foreign server (#2004): the
	// stderr line is said once, and a 401 repeats it.
	withheld bool
}

// PinStaticToken makes this client send ctx.Token and never refresh — what an
// explicit `--token` on the command line means.
//
// The ordinary policy is the opposite, and stays: a static token read from the
// config FILE loses to a live `lm login` access token, so a stale value someone
// left behind cannot shadow a working session. A token typed on the command line
// is not a leftover. It was still losing, so `lm --token "$TOK" …` against an
// expired context ran the refresh first and died on it before the override was
// ever reached (#491).
//
// Pinned on the client rather than by blanking ctx.Access, because ReloadContext
// re-reads the auth fields from disk after a re-login and would put the stored
// access token straight back in front of the override — the same defect, one
// method further along.
func (c *Client) PinStaticToken() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.staticToken = true
}

// SetAuthLost arms the single callback the client fires when the session is dead
// (refresh failed past the reload-retry, or a 401 on an authenticated request).
func (c *Client) SetAuthLost(cb func()) { c.onAuthLost = cb }

// RearmAuthLost clears the debounce so the next failing request re-fires the
// signal — used when the human dismisses the modal but keeps hitting a dead session.
func (c *Client) RearmAuthLost() { c.lostFired.Store(false) }

// signalAuthLost fires the auth-lost callback at most once (debounced) until a
// later successful auth resets it, so N concurrent failing requests raise ONE modal.
func (c *Client) signalAuthLost() {
	if c.onAuthLost == nil {
		return
	}
	if c.lostFired.CompareAndSwap(false, true) {
		c.onAuthLost()
	}
}

// New builds a Client for ctx, persisting any refreshed OIDC token back to the
// on-disk current-context (see NewForContext for the named-context variant).
func New(ctx config.Context) *Client {
	return NewForContext("", ctx)
}

// NewForContext builds a client bound to a named config context. Refreshed OIDC
// tokens are persisted back to THAT context (not blindly to current-context), so
// a --context override never overwrites another context's tokens. An empty name
// falls back to current-context at persist time.
func NewForContext(name string, ctx config.Context) *Client {
	// Reaching the hub is bounded on its own: a call on stream may wait minutes for its answer, never for a connection.
	tr := &http.Transport{
		DialContext:         (&net.Dialer{Timeout: connectTimeout}).DialContext,
		TLSHandshakeTimeout: connectTimeout,
	}
	if tlsCfg, err := TLSConfigFor(ctx); err != nil {
		// Keep NewForContext's no-error signature: warn once and fall back to
		// system trust rather than failing every call built from this context.
		fmt.Fprintf(os.Stderr, "lm: %v — falling back to system trust\n", err)
	} else if tlsCfg != nil {
		tr.TLSClientConfig = tlsCfg
	}
	WarnInsecure(name, ctx)
	return &Client{
		ctx:  ctx,
		name: name,
		http: &http.Client{Timeout: 30 * time.Second, Transport: tr, CheckRedirect: SameOriginRedirect},
		// Same Transport, zero Timeout — see the stream field doc comment.
		stream: &http.Client{Transport: tr, CheckRedirect: SameOriginRedirect},
	}
}

// ReloadContext re-reads this client's context from disk (fresh tokens after a
// re-login) and resets the auth-lost debounce.
func (c *Client) ReloadContext() {
	path, err := config.DefaultPath()
	if err != nil {
		return
	}
	cfg, err := config.LoadFromFile(path)
	if err != nil {
		return
	}
	name := c.name
	if name == "" {
		name = cfg.CurrentContext
	}
	if ctx, ok := cfg.Contexts[name]; ok {
		c.mu.Lock()
		// Only the auth fields — preserve the effective Server/Token/tenant/user
		// this client was built with (--server/--token flags, env overrides).
		c.ctx.Access = ctx.Access
		c.ctx.Refresh = ctx.Refresh
		c.ctx.ExpiresAt = ctx.ExpiresAt
		c.ctx.OidcTokenEndpoint = ctx.OidcTokenEndpoint
		c.ctx.OidcClientID = ctx.OidcClientID
		c.mu.Unlock()
		c.lostFired.Store(false)
	}
}

// ContextName exposes the config context name the re-login modal needs to
// look up the full context (TLS trust settings included) from disk.
func (c *Client) ContextName() string { return c.name }

// Server is the hub URL this client talks to.
func (c *Client) Server() string { return c.ctx.Server }

// CloseIdleConnections drops the pooled keep-alive connections to the hub — for a client lm ui
// leaves behind on :context; its transport has no idle timeout, so they would stay open.
func (c *Client) CloseIdleConnections() {
	c.http.CloseIdleConnections()
	c.stream.CloseIdleConnections()
}

// GET issues an authenticated GET to path and decodes the JSON response into out.
func (c *Client) GET(path string, out any) error {
	return c.do("GET", path, nil, out)
}

// POST issues an authenticated POST to path, marshalling body as the JSON
// request payload and decoding the JSON response into out.
func (c *Client) POST(path string, body, out any) error {
	return c.do("POST", path, body, out)
}

// connectTimeout bounds the connection and the TLS handshake, each: what the whole of an ordinary call may take.
const connectTimeout = 30 * time.Second

// modelCallTimeout bounds the calls that can legitimately run past the 30s c.http budget: the
// model-bound ones (ask, chat, view generate — CPU inference takes minutes on a cold model) and
// EntityResolve (a synchronous bulk SQL scan over one entity's whole extent) — while still
// guaranteeing the call cannot hang forever.
const modelCallTimeout = 5 * time.Minute

// POSTSlow is POST for slow endpoints (model-bound, or a synchronous bulk operation): the same
// request pipeline, but on the stream client (Timeout 0) bounded by modelCallTimeout through the
// request context — the same pattern the SSE paths already use.
func (c *Client) POSTSlow(path string, body, out any) error {
	return c.doOn(c.stream, modelCallTimeout, "POST", path, body, out)
}

// deliveryTimeout: the hub waits up to 30 s for the turn of a test or a replay, then its POST takes up to 25 (#2742).
// Giving up sooner would call failed one that is still being sent.
const deliveryTimeout = 90 * time.Second

func (c *Client) postDelivery(path string, body, out any) error {
	return c.doOn(c.stream, deliveryTimeout, "POST", path, body, out)
}

// PUT issues an authenticated PUT to path, marshalling body as the JSON request
// payload and decoding the JSON response into out.
func (c *Client) PUT(path string, body, out any) error {
	return c.do("PUT", path, body, out)
}

// DELETE issues an authenticated DELETE to path and discards any response body.
func (c *Client) DELETE(path string) error {
	return c.do("DELETE", path, nil, nil)
}

func (c *Client) do(method, path string, body, out any) error {
	return c.doOn(c.http, 0, method, path, body, out)
}

// doOn is do() with an explicit http client and an optional per-request deadline
// (0 = rely on hc's own Timeout). The deadline rides the request context, so it
// bounds the whole round trip even on the Timeout-0 stream client.
func (c *Client) doOn(hc *http.Client, timeout time.Duration, method, path string, body, out any) error {
	return c.doOnCtx(context.Background(), hc, timeout, method, path, body, out)
}

// doOnCtx is doOn under a caller's context: cancelling it (an interrupted command that waits)
// aborts the round trip instead of leaving it to run out its own timeout.
func (c *Client) doOnCtx(ctx context.Context, hc *http.Client, timeout time.Duration, method, path string, body, out any) error {
	_, err := c.exchange(ctx, hc, timeout, method, path, body, out)
	return err
}

// exchange is doOnCtx, and the headers of the answer: what the hub says beside its body.
func (c *Client) exchange(ctx context.Context, hc *http.Client, timeout time.Duration, method, path string, body, out any) (http.Header, error) {
	var reader io.Reader
	if body != nil {
		buf, err := json.Marshal(body)
		if err != nil {
			return nil, err
		}
		reader = bytes.NewReader(buf)
	}
	url := strings.TrimRight(c.ctx.Server, "/") + path
	if timeout > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, timeout)
		defer cancel()
	}
	req, err := http.NewRequestWithContext(ctx, method, url, reader)
	if err != nil {
		return nil, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if err := c.authorize(req); err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	resp, err := hc.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	data, readErr := io.ReadAll(resp.Body) // a refusal reads what arrived; only an answer to decode needs it whole
	// Snapshot auth state under the mutex: authorize()/ReloadContext() write ctx.Access
	// under c.mu on other goroutines — reading it here unguarded is a data race.
	//
	// `Access != ""` alone used to be an accurate stand-in for "this request carried an OIDC
	// session", because a context holding a stored access token ALWAYS took the OIDC path.
	// That was the accidental confinement #491 removed: with an explicit --token the credential
	// on the wire is static while ctx.Access is still set, so the flag and the request disagreed
	// and a 401 raised a modal offering to re-login a session that was never in play. The state
	// is not what is wrong — clearing ctx.Access here would be undone by the next
	// ReloadContext — the PREDICATE was, so it now says what it means.
	c.mu.Lock()
	oidcSession := !c.staticToken && c.ctx.Access != ""
	c.mu.Unlock()
	if resp.StatusCode == 401 && oidcSession && !isNoTenant(data) {
		// OIDC session rejected by the server — re-login can fix it. A static-token
		// 401 is NOT signalled (device-flow login can't help it), nor a "no tenant" one: a
		// dev-bypass hub ignored the bearer, and only the context's tenant/user fix that (#1610).
		c.signalAuthLost()
	}
	if resp.StatusCode < 400 && oidcSession {
		c.lostFired.Store(false) // a confirmed-good authenticated request resets the debounce
	}
	if resp.StatusCode >= 400 {
		apiErr := &APIError{Status: resp.StatusCode, Body: string(data), RetryAfter: resp.Header.Get("Retry-After")}
		c.mu.Lock()
		withheld := c.withheld
		c.mu.Unlock()
		if resp.StatusCode == 401 && withheld {
			return nil, fmt.Errorf("%w (%s)", apiErr, withheldMessage(c.name, c.ctx))
		}
		return nil, apiErr
	}
	if out == nil || resp.StatusCode == http.StatusNoContent {
		return resp.Header, nil // no answer is read, or the hub says itself there is none
	}
	if readErr != nil {
		return nil, readErr // a body cut short (a timeout, a reset) fails as itself, never as an unreadable answer (#2663)
	}
	return resp.Header, ReadAnswer(method+" "+path, data, out) // an empty 200 where an answer is expected is not a zero answer
}

// Token is the access token a request would send now: the `lm login` session's, renewed (and the renewal kept) when
// it is about to expire, else the static one. `lm token` prints it (#1997), so a script needs no password grant.
//
// fresh renews a still-valid session token first, so the one printed lives its whole lifespan: a run that holds it
// for minutes (a load test) does not start on a token about to expire.
func (c *Client) Token(fresh bool) (string, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if fresh && !c.staticToken && c.ctx.Access != "" {
		c.ctx.ExpiresAt = 0 // due now: tokenLocked renews it, and keeps the renewal
	}
	return c.tokenLocked()
}

// tokenLocked resolves the token; c.mu is held.
func (c *Client) tokenLocked() (string, error) {
	// An explicit --token pins the static path: no refresh, so nothing to persist and
	// no auth-lost signal to raise — there is no session to have lost. Decided HERE,
	// in the one function that resolves a credential, and then falling through to the
	// shared tail: a second path would have to re-write the Authorization header and
	// the tenant/user headers, and would silently miss whatever bearerToken grows next.
	tok, r, err := c.ctx.Token, (*refreshed)(nil), error(nil)
	if !c.staticToken && c.ctx.Foreign() {
		// --server or LUMNIK_URL points at another hub than the context's: its stored session (token, access,
		// refresh) is not sent there, not refreshed at its identity provider, and nothing is persisted (#2004).
		if !c.withheld {
			c.withheld = true
			fmt.Fprintf(WarnOut, "lm: %s\n", withheldMessage(c.name, c.ctx))
		}
		return "", nil
	}
	if !c.staticToken {
		tok, r, err = bearerToken(c.http, c.ctx.OidcTokenEndpoint, c.ctx, time.Now())
	}
	if ct := (*config.ClearTextError)(nil); errors.As(err, &ct) {
		// Not a failed refresh but a refused one: no retry from disk, and the context's name in the gesture (#2004).
		return "", config.CheckClearText(c.ctx, c.name, "your refresh token", c.ctx.OidcTokenEndpoint)
	}
	if err != nil {
		// Refresh failed. A neighbor may have rotated a fresh token to disk — try it once.
		load := func() (config.Context, bool) {
			path, e := config.DefaultPath()
			if e != nil {
				return config.Context{}, false
			}
			cfg, e := config.LoadFromFile(path)
			if e != nil {
				return config.Context{}, false
			}
			name := c.name
			if name == "" {
				name = cfg.CurrentContext
			}
			ctx, ok := cfg.Contexts[name]
			return ctx, ok
		}
		var ok bool
		tok, r, ok = reloadAndRetry(c.http, load, c.ctx, time.Now())
		if !ok {
			c.signalAuthLost()
			return "", fmt.Errorf("%w: %w (run 'lm login')", ErrAuth, err)
		}
		// r is applied onto our OWN context below — runtime overrides preserved.
	}
	if r != nil {
		// Reuse the fresh token on subsequent requests instead of refreshing every call.
		c.ctx.Access, c.ctx.Refresh, c.ctx.ExpiresAt = r.Access, r.Refresh, r.ExpiresAt
		c.persistRefresh(r)
	}
	return tok, nil
}

// authorize attaches the Authorization + tenant/user headers to a request. It is used by
// do() and by every hand-built request method (apply, entity, validate, describe, csv, …),
// so they all resolve the token the same way: the fresh `lm login` Access token (refreshed
// if needed) when present, else the static ctx.Token — a stale/expired static token can
// never shadow a valid login token.
func (c *Client) authorize(req *http.Request) error {
	// Serialize refresh+persist so two TUI goroutines never both POST a refresh.
	c.mu.Lock()
	defer c.mu.Unlock()

	tok, err := c.tokenLocked()
	if err != nil {
		return err
	}
	if tok != "" {
		if err := config.CheckClearText(c.ctx, c.name, "your token", req.URL.String()); err != nil {
			return err
		}
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	// The dev-bypass identity never leaves for a remote https hub, whatever path built this client (#1610): the
	// factories refuse such a context, and this is the one place the headers are set.
	if _, remote := config.RemoteHTTPS(c.ctx.Server); !remote {
		if c.ctx.Tenant != "" {
			req.Header.Set("X-Tenant-ID", c.ctx.Tenant)
		}
		if c.ctx.User != "" {
			req.Header.Set("X-User-ID", c.ctx.User)
		}
	}
	return nil
}

func (c *Client) persistRefresh(r *refreshed) {
	path, err := config.DefaultPath()
	if err != nil {
		return
	}
	cfg, err := config.LoadFromFile(path)
	if err != nil {
		return
	}
	name := c.name
	if name == "" {
		name = cfg.CurrentContext
	}
	if applyRefresh(cfg, name, r) {
		_ = cfg.Save(path)
	}
}

// applyRefresh writes the refreshed token fields onto the named context, leaving
// its other fields untouched. It returns false (and writes nothing) when the
// context does not exist, so a corrupt config / stale current-context never
// creates a ghost entry holding only tokens.
func applyRefresh(cfg *config.Config, name string, r *refreshed) bool {
	ctx, ok := cfg.Contexts[name]
	if !ok {
		return false
	}
	ctx.Access, ctx.Refresh, ctx.ExpiresAt = r.Access, r.Refresh, r.ExpiresAt
	cfg.Contexts[name] = ctx
	return true
}

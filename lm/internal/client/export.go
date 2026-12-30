package client

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"strconv"
	"strings"
	"time"
)

// ExportRunsPageCap mirrors ExportRunResource.list, which clamps ?limit to 1..200.
const ExportRunsPageCap = 200

// ExportApplied is the hub's answer to a kind:Export apply: the stored name (lower-cased), its
// scope, and the entity's canonical spelling — the one `list` and `get` show afterwards.
type ExportApplied struct {
	Name   string `json:"name" yaml:"name"`
	Scope  string `json:"scope" yaml:"scope"`
	Entity string `json:"entity,omitempty" yaml:"entity,omitempty"`
	// Metric is the metric an Export of a metric's newest result reads (#2242); empty for an Export of an entity.
	Metric string `json:"metric,omitempty" yaml:"metric,omitempty"`
	// Processes are the Processes an Export of a scope's open decisions reads (#2294); empty for any other.
	Processes []string `json:"processes,omitempty" yaml:"processes,omitempty"`
	// Waiting is how many deliveries of an Export on a Workflow entry wait, and will take this definition (#2233);
	// absent for any other Export.
	Waiting *int `json:"waiting,omitempty" yaml:"waiting,omitempty"`
	// Failing is how many waiting deliveries were reserved under another subscription, and will fail at their turn.
	Failing *int `json:"failing,omitempty" yaml:"failing,omitempty"`
	// Resumed is what the apply released, "paused" or "suspended" (#2234); empty when the queue was not held.
	Resumed string `json:"resumed,omitempty" yaml:"resumed,omitempty"`
	// UnitSuspension is why a unit had moved under the Export (#2485), lifted by this apply; empty when it was not.
	UnitSuspension string `json:"unitSuspension,omitempty" yaml:"unitSuspension,omitempty"`
}

// ExportQueue is an Export's held queue of entry deliveries (#2234): paused — tried again at NextAttemptAt — while
// its destination cannot be reached, or suspended — until a re-apply or lm export resume — while it refuses the
// configuration. Cause is the reason of the attempt RunID that held it; Waiting how many deliveries wait.
type ExportQueue struct {
	State         string     `json:"state" yaml:"state"`
	RunID         string     `json:"runId" yaml:"runId"`
	Cause         string     `json:"cause,omitempty" yaml:"cause,omitempty"`
	Failures      int        `json:"failures" yaml:"failures"`
	NextAttemptAt *time.Time `json:"nextAttemptAt,omitempty" yaml:"nextAttemptAt,omitempty"`
	Since         time.Time  `json:"since" yaml:"since"`
	Waiting       int        `json:"waiting" yaml:"waiting"`
}

// ExportSummary is one row of GET /api/exports (ExportRegistryResource.Listed). On is the Workflow entry an Export
// delivers on ("loading/ready-to-ship"), and Waiting why that subscription cannot fire now (#2233).
type ExportSummary struct {
	Name   string `json:"name" yaml:"name"`
	Scope  string `json:"scope" yaml:"scope"`
	Entity string `json:"entityName" yaml:"entityName"`
	Metric string `json:"metric,omitempty" yaml:"metric,omitempty"` // an Export of a metric (#2242)
	// Processes are the Processes of an Export of a scope's open decisions (#2294).
	Processes       []string `json:"processes,omitempty" yaml:"processes,omitempty"`
	DestinationKind string   `json:"destinationKind" yaml:"destinationKind"`
	Schedule        string   `json:"schedule,omitempty" yaml:"schedule,omitempty"`
	On              string   `json:"on,omitempty" yaml:"on,omitempty"`
	Waiting         string   `json:"waiting,omitempty" yaml:"waiting,omitempty"`
	// WaitingPasses says that wait ends on its own (#2697): a run writing, a first result still to come.
	WaitingPasses bool `json:"waitingPasses,omitempty" yaml:"waitingPasses,omitempty"`
	// Queue is the Export's held queue (#2234); nil while it flows.
	Queue *ExportQueue `json:"queue,omitempty" yaml:"queue,omitempty"`
	// UnitSuspended is why a unit moved under the Export (#2485): nothing runs it until it is applied again.
	UnitSuspended string `json:"unitSuspended,omitempty" yaml:"unitSuspended,omitempty"`
	// LastRun is how its last run ended (#2697); nil when none has, or from a hub that does not say.
	LastRun *ExportLastRun `json:"lastRun,omitempty" yaml:"lastRun,omitempty"`
	// Undelivered is how many documents failed and were not delivered since (#2843), of an Export on a Workflow entry.
	Undelivered int `json:"undelivered,omitempty" yaml:"undelivered,omitempty"`
}

// ExportLastRun is the end of an Export's newest ended run; FailureCode is set on a Failed one only.
type ExportLastRun struct {
	Status      string     `json:"status" yaml:"status"`
	EndedAt     *time.Time `json:"endedAt,omitempty" yaml:"endedAt,omitempty"`
	FailureCode string     `json:"failureCode,omitempty" yaml:"failureCode,omitempty"`
}

// Source is what an Export reads, as the CLI and the TUI show it: its entity, or "metric <name>" (#2242).
func (e ExportSummary) Source() string {
	if e.Metric != "" {
		return "metric " + e.Metric
	}
	if len(e.Processes) > 0 {
		return "decisions: " + strings.Join(e.Processes, ", ")
	}
	return e.Entity
}

// UndeliveredWords says how many documents failed and were not delivered since, as the CLI and the TUI show it (#2843).
func (e ExportSummary) UndeliveredWords() string {
	documents := "documents"
	if e.Undelivered == 1 {
		documents = "document"
	}
	return fmt.Sprintf("%d %s failed, not delivered since", e.Undelivered, documents)
}

// EntryOn is the Workflow entry the Export delivers on (#2233); "" for any other, an Export of a metric on its
// publication included (#2243): that one has a current result to send by hand.
func (e ExportSummary) EntryOn() string {
	if e.Metric != "" {
		return ""
	}
	return e.On
}

// ExportRun is one connector.export_run ledger row (ExportRunView). The receipt fields are set
// only on a Completed run, failureCode/failureReason only on a Failed one.
type ExportRun struct {
	ID              string     `json:"id" yaml:"id"`
	Export          string     `json:"export" yaml:"export"`
	Scope           string     `json:"scope" yaml:"scope"`
	Entity          string     `json:"entity,omitempty" yaml:"entity,omitempty"` // empty for a metric run (#2242)
	DestinationKind string     `json:"destinationKind" yaml:"destinationKind"`
	Trigger         string     `json:"trigger" yaml:"trigger"`
	TriggeredBy     *int64     `json:"triggeredBy,omitempty" yaml:"triggeredBy,omitempty"`
	Occurrence      *time.Time `json:"occurrence,omitempty" yaml:"occurrence,omitempty"`
	Attempt         int        `json:"attempt" yaml:"attempt"`
	RetryOf         string     `json:"retryOf,omitempty" yaml:"retryOf,omitempty"`
	Status          string     `json:"status" yaml:"status"`
	StartedAt       *time.Time `json:"startedAt,omitempty" yaml:"startedAt,omitempty"`
	EndedAt         *time.Time `json:"endedAt,omitempty" yaml:"endedAt,omitempty"`
	RowCount        *int64     `json:"rowCount,omitempty" yaml:"rowCount,omitempty"`
	ByteCount       *int64     `json:"byteCount,omitempty" yaml:"byteCount,omitempty"`
	Sha256          string     `json:"sha256,omitempty" yaml:"sha256,omitempty"`
	Location        string     `json:"location,omitempty" yaml:"location,omitempty"`
	VersionID       string     `json:"versionId,omitempty" yaml:"versionId,omitempty"`
	ETag            string     `json:"etag,omitempty" yaml:"etag,omitempty"`
	FailureCode     string     `json:"failureCode,omitempty" yaml:"failureCode,omitempty"`
	FailureReason   string     `json:"failureReason,omitempty" yaml:"failureReason,omitempty"`
	// An entry run's fact and document (#2233): the key as the ERP wrote it, and its entry_seq.
	EventID  *int64 `json:"eventId,omitempty" yaml:"eventId,omitempty"`
	DocKey   string `json:"docKey,omitempty" yaml:"docKey,omitempty"`
	EntrySeq *int64 `json:"entrySeq,omitempty" yaml:"entrySeq,omitempty"`
	// A metric run's metric and the result it read (#2242); an Unchanged run's file had the same bytes as SameAsRun's,
	// at SameAsLocation, and nothing was written.
	Metric string `json:"metric,omitempty" yaml:"metric,omitempty"`
	// Decisions is a run of a scope's open decisions (#2294): no entity, no metric.
	Decisions      bool   `json:"decisions,omitempty" yaml:"decisions,omitempty"`
	Generation     *int64 `json:"generation,omitempty" yaml:"generation,omitempty"`
	SameAsRun      string `json:"sameAsRun,omitempty" yaml:"sameAsRun,omitempty"`
	SameAsLocation string `json:"sameAsLocation,omitempty" yaml:"sameAsLocation,omitempty"`
	// An entity run's joined metrics (#2288): the result of each its rows were read from; empty when it read none.
	MetricsRead []ExportMetricRead `json:"metricsRead,omitempty" yaml:"metricsRead,omitempty"`
	// Queue is the run's Export's held queue, in a run's detail only (#2234); nil while it flows, and in a list row.
	Queue *ExportQueue `json:"queue,omitempty" yaml:"queue,omitempty"`
}

// ExportMetricRead is one result of a joined metric an entity run's rows were read from (#2288).
type ExportMetricRead struct {
	Metric            string `json:"metric" yaml:"metric"`
	Generation        int64  `json:"generation" yaml:"generation"`
	DefinitionVersion int    `json:"definitionVersion" yaml:"definitionVersion"`
	AsOf              string `json:"asOf,omitempty" yaml:"asOf,omitempty"`
}

// ExportPendingDelivery is a delivery of an Export on a Workflow entry that waits for its turn (#2233).
type ExportPendingDelivery struct {
	EventID    int64     `json:"eventId" yaml:"eventId"`
	DocKey     string    `json:"docKey" yaml:"docKey"`
	EntrySeq   int64     `json:"entrySeq" yaml:"entrySeq"`
	ObservedAt time.Time `json:"observedAt" yaml:"observedAt"`
	// Metric names the metric whose newest result a waiting delivery sends (#2242); it has no document.
	Metric string `json:"metric,omitempty" yaml:"metric,omitempty"`
}

// The statuses the ledger's CHECK constraint allows (ExportRunStatus). Unchanged (#2242) ended without writing: a
// metric's file had the same bytes as the last one delivered to the same address.
const (
	ExportRunQueued    = "Queued"
	ExportRunRunning   = "Running"
	ExportRunCompleted = "Completed"
	ExportRunUnchanged = "Unchanged"
	ExportRunFailed    = "Failed"
)

// ExportApply sends a raw kind:Export manifest, byte for byte. The hub refuses inline credentials
// with a message naming the field only, so a refusal never echoes the value back.
func (c *Client) ExportApply(yaml []byte) (*ExportApplied, error) {
	var out ExportApplied
	if err := c.doRawInto("POST", "/api/exports/apply", "application/yaml", yaml, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// ExportList returns the exports the caller's scopes can see.
func (c *Client) ExportList() ([]ExportSummary, error) {
	var out []ExportSummary
	if err := c.GET("/api/exports", &out); err != nil {
		return nil, err
	}
	return out, nil
}

// ExportManifest fetches one export's stored manifest YAML, verbatim.
func (c *Client) ExportManifest(name string) ([]byte, error) {
	if err := CheckName("export", name); err != nil {
		return nil, err
	}
	// JSON fallback in Accept: error bodies (403/404) are JSON — a yaml-only Accept could 406 them.
	return c.doRaw("GET", "/api/exports/"+url.PathEscape(name), "",
		"application/yaml, application/json;q=0.9", nil)
}

// ExportStarted is the hub's answer to a manual run: the run it claimed, or — for an Export of a metric (#2242) — the
// delivery of the metric's current result it reserved, which the hub's drainer takes. Exactly one is set.
type ExportStarted struct {
	RunID      string `json:"runId,omitempty" yaml:"runId,omitempty"`
	DeliveryID string `json:"deliveryId,omitempty" yaml:"deliveryId,omitempty"`
}

// ExportRunStart asks the hub for a manual run. The hub answers 202 once the run is CLAIMED, not delivered: the run
// id names a row the hub has accepted (Queued or Running; read it back with ExportRunGet), and a delivery id one it
// reserved (follow it with ExportDelivery).
func (c *Client) ExportRunStart(ctx context.Context, name string) (ExportStarted, error) {
	if err := CheckName("export", name); err != nil {
		return ExportStarted{}, err
	}
	var out ExportStarted
	if err := c.doOnCtx(ctx, c.http, 0, "POST", exportRunsPath(name), nil, &out); err != nil {
		return ExportStarted{}, err
	}
	if out.RunID == "" && out.DeliveryID == "" {
		return ExportStarted{}, errors.New("the hub accepted the run but named no runId")
	}
	return out, nil
}

// ExportDeliveryState is a delivery of an Export of a metric (#2242): Pending while it waits, Taken by RunID, or
// Closed — its result already handled at its address by RunID.
type ExportDeliveryState struct {
	ID     string `json:"id" yaml:"id"`
	Status string `json:"status" yaml:"status"`
	RunID  string `json:"runId,omitempty" yaml:"runId,omitempty"`
}

// ExportDelivery reads one delivery of an Export of a metric.
func (c *Client) ExportDelivery(ctx context.Context, name, id string) (ExportDeliveryState, error) {
	if err := CheckName("export", name); err != nil {
		return ExportDeliveryState{}, err
	}
	var out ExportDeliveryState
	path := "/api/exports/" + url.PathEscape(name) + "/deliveries/" + url.PathEscape(id)
	if err := c.doOnCtx(ctx, c.http, 0, "GET", path, nil, &out); err != nil {
		return ExportDeliveryState{}, err
	}
	return out, nil
}

// ExportRetried is the hub's answer to a retry: the new run, or — for an entry run (#2233) — no run yet: the
// delivery went back to the head of its Export's queue, and its next attempt will be a retry of RetryOf.
type ExportRetried struct {
	RunID   string `json:"runId" yaml:"runId"`
	Status  string `json:"status" yaml:"status"`
	RetryOf string `json:"retryOf" yaml:"retryOf"`
	// DeliveryID is the delivery a metric run's retry reserved (#2242): follow it with ExportDelivery.
	DeliveryID string `json:"deliveryId,omitempty" yaml:"deliveryId,omitempty"`
}

// ExportRunRetry starts a new attempt of a Failed run, or puts an entry run's delivery back in its queue.
func (c *Client) ExportRunRetry(ctx context.Context, name, runID string) (ExportRetried, error) {
	if err := CheckName("export", name); err != nil {
		return ExportRetried{}, err
	}
	var out ExportRetried
	path := exportRunsPath(name) + "/" + url.PathEscape(runID) + "/retry"
	if err := c.doOnCtx(ctx, c.http, 0, "POST", path, nil, &out); err != nil {
		return ExportRetried{}, err
	}
	if out.RunID == "" && (out.Status != "Pending" || out.RetryOf == "") {
		return ExportRetried{}, errors.New("the hub accepted the retry but named no runId")
	}
	return out, nil
}

// ExportPending lists the deliveries of an Export on a Workflow entry still waiting, in the order they will leave;
// none for any other Export (#2233).
func (c *Client) ExportPending(ctx context.Context, name string) ([]ExportPendingDelivery, error) {
	if err := CheckName("export", name); err != nil {
		return nil, err
	}
	var out []ExportPendingDelivery
	if err := c.doOnCtx(ctx, c.http, 0, "GET", exportRunsPath(name)+"/pending", nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// ExportRuns lists an export's runs, newest first. The hub clamps limit to ExportRunsPageCap.
func (c *Client) ExportRuns(ctx context.Context, name string, limit int) ([]ExportRun, error) {
	if err := CheckName("export", name); err != nil {
		return nil, err
	}
	var out []ExportRun
	path := exportRunsPath(name) + "?limit=" + strconv.Itoa(limit)
	if err := c.doOnCtx(ctx, c.http, 0, "GET", path, nil, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// ExportRunGet reads one run of an export.
func (c *Client) ExportRunGet(ctx context.Context, name, runID string) (*ExportRun, error) {
	if err := CheckName("export", name); err != nil {
		return nil, err
	}
	var out ExportRun
	path := exportRunsPath(name) + "/" + url.PathEscape(runID)
	if err := c.doOnCtx(ctx, c.http, 0, "GET", path, nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// ExportDelete removes an export (#2394): its definition, its schedule or subscription, and its deliveries still
// waiting. Its runs stay on the hub, served by no door. Like every export method here, a blank or padded name is
// refused before any request: no export is stored under one.
func (c *Client) ExportDelete(name string) error {
	if err := CheckName("export", name); err != nil {
		return err
	}
	return c.DELETE("/api/exports/" + url.PathEscape(name))
}

// ExportResumed is the hub's answer to lm export resume (#2234): what it released, and how many deliveries wait.
type ExportResumed struct {
	Resumed string `json:"resumed" yaml:"resumed"`
	Waiting int    `json:"waiting" yaml:"waiting"`
}

// ExportResume releases an Export's paused or suspended queue; its oldest delivery leaves at once.
func (c *Client) ExportResume(ctx context.Context, name string) (*ExportResumed, error) {
	if err := CheckName("export", name); err != nil {
		return nil, err
	}
	var out ExportResumed
	if err := c.doOnCtx(ctx, c.http, 0, "POST", "/api/exports/"+url.PathEscape(name)+"/resume", nil, &out); err != nil {
		return nil, err
	}
	return &out, nil
}

// InFlightExportRun reports the run a 409 "already has a run in flight" named, if it named one.
// The hub omits runId when only the run lock answered, so ok with an empty id is possible.
func InFlightExportRun(err error) (runID string, inFlight bool) {
	var apiErr *APIError
	if !errors.As(err, &apiErr) || apiErr.Status != 409 {
		return "", false
	}
	var body struct {
		Error string `json:"error" yaml:"error"`
		RunID string `json:"runId" yaml:"runId"`
	}
	if json.Unmarshal([]byte(apiErr.Body), &body) != nil || body.Error == "" {
		return "", false
	}
	// "already delivered" and "only a Failed run can be retried" are 409s too, without a run in
	// flight: only the in-flight refusal carries the runId key, or says so.
	if body.RunID == "" && !strings.Contains(body.Error, "run in flight") {
		return "", false
	}
	return body.RunID, true
}

func exportRunsPath(name string) string {
	return "/api/exports/" + url.PathEscape(name) + "/runs"
}

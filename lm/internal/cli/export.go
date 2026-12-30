package cli

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

// lm export — the integrator's surface over declared, managed kind:Export manifests: apply a
// definition, read it back, start a run and follow it through the ledger. Every door is
// lm_integrator-only on the hub; the CLI adds no rule of its own and passes refusals through
// (the scope refusal included) as the hub worded them.
//
// The one thing the CLI must never do is claim more than the hub said. A 202 from `run` means a
// row was ACCEPTED, not that a file was delivered — only a Completed ledger row says that,
// which is what --wait waits for.

func newExportCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "export",
		Short: "Manage kind:Export manifests and their managed runs",
	}
	cmd.AddCommand(newExportApplyCmd(), newExportListCmd(), newExportGetCmd(),
		newExportRunCmd(), newExportRetryCmd(), newExportRunsCmd(), newExportStatusCmd(), newExportResumeCmd(),
		newExportRmCmd())
	return cmd
}

// newExportRmCmd removes an export as lm process rm removes a process (#2394): no prompt, one line. Its runs and their
// receipts stay on the hub; a run in flight refuses it.
func newExportRmCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "rm NAME",
		Short: "Delete a declared export for good: its schedule or trigger and its waiting deliveries go, its runs stay",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			if err := c.ExportDelete(args[0]); err != nil {
				return err
			}
			fmt.Fprintf(cmd.OutOrStdout(), "export %s deleted\n", args[0])
			return nil
		},
	}
}

func newExportApplyCmd() *cobra.Command {
	var file string
	cmd := &cobra.Command{
		Use:   "apply",
		Short: "Apply a kind:Export manifest (YAML) — validate, then create or update",
		RunE: func(cmd *cobra.Command, _ []string) error {
			body, err := readManifest(cmd, file)
			if err != nil {
				return err
			}
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			applied, err := c.ExportApply(body)
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, applied)
			}
			if applied.Metric != "" {
				fmt.Fprintf(cmd.OutOrStdout(), "Applied export %q → metric %s, scope %s\n",
					applied.Name, applied.Metric, applied.Scope)
			} else if len(applied.Processes) > 0 {
				fmt.Fprintf(cmd.OutOrStdout(), "Applied export %q → decisions: %s, scope %s\n",
					applied.Name, strings.Join(applied.Processes, ", "), applied.Scope)
			} else {
				fmt.Fprintf(cmd.OutOrStdout(), "Applied export %q → entity %s, scope %s\n",
					applied.Name, applied.Entity, applied.Scope)
			}
			// An Export on a Workflow entry: the deliveries still waiting take this definition (#2233).
			if w := applied.Waiting; w != nil && *w > 0 {
				fmt.Fprintf(cmd.OutOrStdout(), "%d waiting %s will use this definition.\n", *w, deliveries(*w))
			}
			if f := applied.Failing; f != nil && *f > 0 {
				fmt.Fprintf(cmd.OutOrStdout(), "%d waiting %s reserved under the old subscription will fail.\n",
					*f, deliveries(*f))
			}
			// The apply released a held queue (#2234): its head leaves now, under this definition.
			if applied.Resumed != "" {
				fmt.Fprintf(cmd.OutOrStdout(), "The queue was %s: it resumes with this definition.\n", applied.Resumed)
			}
			// #2485: the apply acknowledged the unit that moved under it
			if applied.UnitSuspension != "" {
				fmt.Fprintf(cmd.OutOrStdout(), "It was suspended: %s. It runs again with this definition.\n",
					applied.UnitSuspension)
			}
			return nil
		},
	}
	cmd.Flags().StringVarP(&file, "file", "f", "", "kind:Export YAML manifest, or - for stdin (required)")
	_ = cmd.MarkFlagRequired("file")
	return cmd
}

func newExportListCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "list",
		Short: "List the declared exports your scopes can see",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			exports, err := c.ExportList()
			if err != nil {
				return err
			}
			return output.Print(cmd.OutOrStdout(), outputFormat(cmd),
				[]string{"NAME", "SOURCE", "SCOPE", "DESTINATION", "ON", "STATE"}, exports,
				func(e client.ExportSummary) []string {
					on := e.Schedule
					if e.On != "" {
						on = e.On
					}
					return []string{e.Name, e.Source(), e.Scope, e.DestinationKind, on, exportState(e)}
				})
		},
	}
}

func newExportGetCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "get NAME",
		Short: "Print a declared export's stored manifest (YAML)",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			yaml, err := c.ExportManifest(args[0])
			if err != nil {
				return err
			}
			fmt.Fprint(cmd.OutOrStdout(), redactURLCredentials(string(yaml)))
			return nil
		},
	}
}

// urlCredentials matches the userinfo of a URL (`https://user:secret@host`). The hub refuses
// inline credential FIELDS, but a destination endpoint is free text and can still carry them.
var urlCredentials = regexp.MustCompile(`([A-Za-z][A-Za-z0-9+.\-]*://)[^/\s@'"]+@`)

// redactURLCredentials masks URL userinfo before a stored manifest reaches the terminal. It
// changes the printed text on purpose: a manifest piped back into `apply` with `***` in it fails
// loudly at the destination, which beats a secret sitting in a scrollback or a CI log.
func redactURLCredentials(s string) string {
	return urlCredentials.ReplaceAllString(s, "${1}***@")
}

// waitFlags are the options shared by the two commands that start a run.
type waitFlags struct {
	wait     bool
	timeout  time.Duration
	interval time.Duration
}

// register declares --wait/--timeout/--interval; ends is what --wait waits for, in the caller's words.
func (w *waitFlags) register(cmd *cobra.Command, ends string) { w.registerAs(cmd, "wait", ends) }

// registerAs is register under another name for the wait flag (lm run get --wait-evaluated).
func (w *waitFlags) registerAs(cmd *cobra.Command, flag, ends string) {
	cmd.Flags().BoolVar(&w.wait, flag, false, "wait until "+ends)
	cmd.Flags().DurationVar(&w.timeout, "timeout", 30*time.Minute,
		"with --"+flag+": stop waiting after this long, 0 = no limit (the run itself continues on the hub)")
	cmd.Flags().DurationVar(&w.interval, "interval", 2*time.Second, "with --"+flag+": how often to poll the ledger")
}

// deadline builds the poll interval (defaulted to 2s) and the --timeout-bounded context both
// waitForExportRun and waitForSearchRebuild derive from a caller's ctx (code review finding: this
// ceremony was duplicated verbatim in each). The domain-specific polling loop and its "why did the
// wait end" wording stay with each caller — only this construction is identical between them.
func (w *waitFlags) deadline(ctx context.Context) (waitCtx context.Context, cancel context.CancelFunc, interval time.Duration) {
	interval = w.interval
	if interval <= 0 {
		interval = 2 * time.Second
	}
	waitCtx, cancel = ctx, func() {}
	if w.timeout > 0 {
		waitCtx, cancel = context.WithTimeout(ctx, w.timeout)
	}
	return waitCtx, cancel, interval
}

func newExportRunCmd() *cobra.Command {
	var w waitFlags
	cmd := &cobra.Command{
		Use:   "run NAME",
		Short: "Start a managed run of an export (answers once the hub has claimed it)",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			name := args[0]
			return startExportRun(cmd, name, w, func(ctx context.Context, c *client.Client) (client.ExportStarted, error) {
				return c.ExportRunStart(ctx, name)
			}, nil)
		},
	}
	w.register(cmd, "the hub records the run Completed, Unchanged or Failed (exit 1 if it failed)")
	return cmd
}

func newExportRetryCmd() *cobra.Command {
	var w waitFlags
	cmd := &cobra.Command{
		Use:   "retry NAME RUN_ID",
		Short: "Start a new attempt of a Failed run (same artifact name, regenerated from scratch)",
		Args:  cobra.ExactArgs(2),
		RunE: func(cmd *cobra.Command, args []string) error {
			name := args[0]
			var after string // an entry run's delivery: the run its next attempt will retry
			return startExportRun(cmd, name, w, func(ctx context.Context, c *client.Client) (client.ExportStarted, error) {
				id, err := resolveExportRunID(ctx, c, name, args[1])
				if err != nil {
					return client.ExportStarted{}, err
				}
				r, err := c.ExportRunRetry(ctx, name, id)
				after = r.RetryOf
				return client.ExportStarted{RunID: r.RunID, DeliveryID: r.DeliveryID}, err
			}, func(ctx context.Context, c *client.Client) error {
				return followDelivery(cmd, ctx, c, name, after, w)
			})
		},
	}
	w.register(cmd, "the hub records the run Completed, Unchanged or Failed (exit 1 if it failed)")
	return cmd
}

// startExportRun is the body `run` and `retry` share: start, report what the hub said, and with
// --wait follow the ledger to a terminal status. A start that names no run put a delivery of an Export on a
// Workflow entry back in its queue (#2233): delivery follows it. One that names a delivery reserved a metric's current
// result (#2242): followMetricDelivery follows it to the run that takes it.
func startExportRun(cmd *cobra.Command, name string, w waitFlags,
	start func(context.Context, *client.Client) (client.ExportStarted, error),
	delivery func(context.Context, *client.Client) error) error {
	c, err := ClientFromCmd(cmd)
	if err != nil {
		return err
	}
	ctx, stop := interruptible(cmd.Context())
	defer stop()

	started, err := start(ctx, c)
	runID := started.RunID
	if err != nil {
		if ctx.Err() != nil {
			// The request may have reached the hub before the interrupt: say neither yes nor no.
			return fmt.Errorf("interrupted before the hub answered — the run may or may not have started; check: lm export runs %s", name)
		}
		if inFlight, ok := client.InFlightExportRun(err); ok {
			if inFlight != "" {
				return fmt.Errorf("%w — follow it with: lm export status %s %s", err, name, inFlight)
			}
			return fmt.Errorf("%w — see: lm export runs %s", err, name)
		}
		return err
	}
	if started.DeliveryID != "" {
		return followMetricDelivery(cmd, ctx, c, name, started.DeliveryID, w)
	}
	if runID == "" && delivery != nil {
		return delivery(ctx, c)
	}

	if !w.wait {
		if format := outputFormat(cmd); format != "table" {
			return output.PrintObject(cmd.OutOrStdout(), format,
				map[string]string{"runId": runID, "status": "accepted"})
		}
		fmt.Fprintf(cmd.OutOrStdout(), "export run %s accepted\n", runID)
		fmt.Fprintf(cmd.ErrOrStderr(), "• the hub accepted the run; delivery is not confirmed yet — follow it with: lm export status %s %s\n",
			name, runID)
		return nil
	}

	fmt.Fprintf(cmd.ErrOrStderr(), "• export run %s accepted — waiting for the hub to record its outcome\n", runID)
	return followRun(cmd, ctx, c, name, runID, w)
}

// followRun waits for a run's outcome and prints it; a Failed run is the command's error.
func followRun(cmd *cobra.Command, ctx context.Context, c *client.Client, name, runID string, w waitFlags) error {
	run, err := waitForExportRun(ctx, c, name, runID, w)
	if err != nil {
		return err
	}
	if err := printExportRun(cmd, run); err != nil {
		return err
	}
	if run.Status == client.ExportRunFailed {
		return exportRunFailure(run)
	}
	return nil
}

// waitForExportRun polls the ledger until the run leaves Queued and Running. It never reports an outcome the
// hub has not recorded: a timeout, an interrupt or a lost poll all come back as errors that say
// the run continues on the hub.
func waitForExportRun(ctx context.Context, c *client.Client, name, runID string, w waitFlags) (*client.ExportRun, error) {
	follow := fmt.Sprintf("follow it with: lm export status %s %s", name, runID)
	// --timeout is a real deadline on the whole wait, polls included: a blocked read cannot
	// outlive it, and a timeout shorter than the interval still waits out the timeout.
	waitCtx, cancel, interval := w.deadline(ctx)
	defer cancel()
	// Which of the two ended the wait: an interrupt (the caller's ctx) or the --timeout.
	ended := func() error {
		if ctx.Err() != nil {
			return fmt.Errorf("stopped waiting — run %s continues on the hub (interrupting lm does not cancel it); %s",
				runID, follow)
		}
		return fmt.Errorf("gave up waiting after %s — run %s is still in flight on the hub; %s",
			w.timeout, runID, follow)
	}
	timer := time.NewTimer(interval)
	defer timer.Stop()
	for {
		run, err := c.ExportRunGet(waitCtx, name, runID)
		if waitCtx.Err() != nil {
			return nil, ended()
		}
		if err != nil {
			return nil, fmt.Errorf("lost track of run %s: %w — it may still be running; %s", runID, err, follow)
		}
		if run.Status != client.ExportRunRunning && run.Status != client.ExportRunQueued {
			return run, nil
		}
		timer.Reset(interval)
		select {
		case <-waitCtx.Done():
			return nil, ended()
		case <-timer.C:
		}
	}
}

// followDelivery reports a retried entry run (#2233): its delivery went back to the head of the Export's queue, and
// the drainer — not lm — starts its next attempt, a retry of after. With --wait it waits for that attempt, then
// follows it to its outcome.
func followDelivery(cmd *cobra.Command, ctx context.Context, c *client.Client, name, after string, w waitFlags) error {
	if !w.wait {
		if format := outputFormat(cmd); format != "table" {
			return output.PrintObject(cmd.OutOrStdout(), format, map[string]string{"retryOf": after, "status": "Pending"})
		}
		fmt.Fprintf(cmd.OutOrStdout(), "delivery of run %s waiting\n", output.ShortID(after))
		fmt.Fprintf(cmd.ErrOrStderr(), "• the delivery goes next in its queue — follow it with: lm export runs %s\n", name)
		return nil
	}
	fmt.Fprintf(cmd.ErrOrStderr(), "• the delivery goes next in its queue — waiting for its next attempt\n")
	waitCtx, cancel, interval := w.deadline(ctx)
	defer cancel()
	stopped := fmt.Errorf("stopped waiting — the delivery stays in its queue on the hub; see: lm export runs %s", name)
	timer := time.NewTimer(interval)
	defer timer.Stop()
	for {
		runs, err := c.ExportRuns(waitCtx, name, 20)
		if waitCtx.Err() != nil {
			return stopped
		}
		if err != nil {
			return fmt.Errorf("lost track of the delivery: %w — see: lm export runs %s", err, name)
		}
		for _, r := range runs {
			if r.RetryOf == after {
				// --timeout bounds the whole wait: the run gets what the delivery's turn left of it
				rest := w
				if deadline, ok := waitCtx.Deadline(); ok {
					if rest.timeout = time.Until(deadline); rest.timeout <= 0 {
						return stopped
					}
				}
				return followRun(cmd, ctx, c, name, r.ID, rest)
			}
		}
		timer.Reset(interval)
		select {
		case <-waitCtx.Done():
			return stopped
		case <-timer.C:
		}
	}
}

// followMetricDelivery reports a delivery of a metric's current result (#2242): the hub's drainer — not lm — takes it.
// With --wait it follows the delivery to the run that took it, then that run to its outcome; a Closed delivery names
// the run that had already handled its result at its address, which it prints.
func followMetricDelivery(cmd *cobra.Command, ctx context.Context, c *client.Client, name, id string, w waitFlags) error {
	if !w.wait {
		if format := outputFormat(cmd); format != "table" {
			return output.PrintObject(cmd.OutOrStdout(), format, map[string]string{"deliveryId": id, "status": "Pending"})
		}
		fmt.Fprintf(cmd.OutOrStdout(), "delivery %s of export %s waiting\n", output.ShortID(id), name)
		fmt.Fprintf(cmd.ErrOrStderr(), "• the hub sends the metric's current result — follow it with: lm export runs %s\n", name)
		return nil
	}
	fmt.Fprintf(cmd.ErrOrStderr(), "• delivery %s accepted — waiting for the run that takes it\n", output.ShortID(id))
	waitCtx, cancel, interval := w.deadline(ctx)
	defer cancel()
	stopped := fmt.Errorf("stopped waiting — the delivery stays on the hub; see: lm export runs %s", name)
	timer := time.NewTimer(interval)
	defer timer.Stop()
	for {
		d, err := c.ExportDelivery(waitCtx, name, id)
		if waitCtx.Err() != nil {
			return stopped
		}
		if err != nil {
			return fmt.Errorf("lost track of delivery %s: %w — see: lm export runs %s", output.ShortID(id), err, name)
		}
		if d.RunID != "" {
			if d.Status == "Closed" {
				fmt.Fprintf(cmd.ErrOrStderr(), "• its result was already handled at this address, by run %s\n",
					output.ShortID(d.RunID))
			}
			rest := w
			if deadline, ok := waitCtx.Deadline(); ok {
				if rest.timeout = time.Until(deadline); rest.timeout <= 0 {
					return stopped
				}
			}
			return followRun(cmd, ctx, c, name, d.RunID, rest)
		}
		timer.Reset(interval)
		select {
		case <-waitCtx.Done():
			return stopped
		case <-timer.C:
		}
	}
}

func deliveries(n int) string {
	if n == 1 {
		return "delivery"
	}
	return "deliveries"
}

func exportRunFailure(run *client.ExportRun) error {
	if run.FailureCode == "" {
		return fmt.Errorf("export run %s failed", run.ID)
	}
	return fmt.Errorf("export run %s failed (%s): %s", run.ID, run.FailureCode, run.FailureReason)
}

func newExportRunsCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "runs NAME",
		Short: "List an export's runs, newest first",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			ctx, stop := interruptible(cmd.Context())
			defer stop()
			runs, err := c.ExportRuns(ctx, args[0], pageLimit(cmd))
			if err != nil {
				return err
			}
			rows := runs
			if outputFormat(cmd) == "table" {
				// the deliveries of an Export on a Workflow entry still waiting leave first, so they come first (#2233)
				pending, err := c.ExportPending(ctx, args[0])
				// a hub before #2233 has no such door: its {id} door refuses "pending" (400), or nothing answers (404)
				var api *client.APIError
				if err != nil && !(errors.As(err, &api) &&
					(api.Status == http.StatusNotFound || api.Status == http.StatusBadRequest)) {
					return err
				}
				rows = append(pendingRows(pending), runs...)
			}
			if err := output.Print(cmd.OutOrStdout(), outputFormat(cmd), exportRunHeaders, rows, exportRunRow); err != nil {
				return err
			}
			noteLimit(cmd, len(runs)) // the runs page, the waiting deliveries aside
			return nil
		},
	}
	addPageLimitFlag(cmd, 20, client.ExportRunsPageCap, "max runs to list")
	return cmd
}

var exportRunHeaders = []string{"ID", "STATUS", "TRIGGER", "DOCUMENT", "ATTEMPT", "ROWS", "BYTES", "STARTED", "ENDED",
	"FAILURE"}

// pendingRows shows each waiting delivery as a row of the runs table: no run yet, status Pending.
func pendingRows(pending []client.ExportPendingDelivery) []client.ExportRun {
	rows := make([]client.ExportRun, 0, len(pending))
	for _, d := range pending {
		if d.Metric != "" { // a metric's delivery: its newest result, no document (#2242)
			rows = append(rows, client.ExportRun{Status: "Pending", Trigger: "metric", Metric: d.Metric})
			continue
		}
		seq, event := d.EntrySeq, d.EventID
		rows = append(rows, client.ExportRun{Status: "Pending", Trigger: "entry", DocKey: d.DocKey, EntrySeq: &seq,
			EventID: &event})
	}
	return rows
}

// exportDocument is an entry run's document — its key as the ERP wrote it, then its entry_seq — and "" for any other
// run. The table shows a cell's line breaks escaped (output.Cell), the terminal any other control character.
func exportDocument(r client.ExportRun) string {
	if r.Generation != nil { // a metric run: the result it read (#2242)
		return fmt.Sprintf("#%d", *r.Generation)
	}
	if r.DocKey == "" || r.EntrySeq == nil {
		return r.DocKey
	}
	return fmt.Sprintf("%s #%d", r.DocKey, *r.EntrySeq)
}

func exportRunRow(r client.ExportRun) []string {
	id, attempt := output.ShortID(r.ID), strconv.Itoa(r.Attempt)
	if id == "" { // a waiting delivery: no run, no attempt yet
		id, attempt = "-", ""
	}
	return []string{
		id, r.Status, r.Trigger, exportDocument(r), attempt,
		optInt(r.RowCount), optInt(r.ByteCount),
		output.HumanTime(r.StartedAt), output.HumanTime(r.EndedAt), exportOutcome(r),
	}
}

// exportOutcome is a run's last cell: why it failed, or — Unchanged (#2242) — the file whose bytes it matched.
func exportOutcome(r client.ExportRun) string {
	if r.Status == client.ExportRunUnchanged && r.SameAsLocation != "" {
		return "same bytes as " + r.SameAsLocation
	}
	return r.FailureCode
}

func newExportStatusCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "status NAME [RUN_ID]",
		Short: "Show one run of an export — its latest when no id is given",
		Args:  cobra.RangeArgs(1, 2),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			ctx, stop := interruptible(cmd.Context())
			defer stop()
			name := args[0]
			var id string
			if len(args) == 1 {
				runs, err := c.ExportRuns(ctx, name, 1)
				if err != nil {
					return err
				}
				if len(runs) == 0 {
					return fmt.Errorf("export %q has no runs yet — start one with: lm export run %s", name, name)
				}
				id = runs[0].ID
			} else if id, err = resolveExportRunID(ctx, c, name, args[1]); err != nil {
				return err
			}
			// The hub's detail, never a list row: it carries the Export's held queue (#2234), in every format.
			run, err := c.ExportRunGet(ctx, name, id)
			if err != nil {
				return err
			}
			if err := printExportRun(cmd, run); err != nil {
				return err
			}
			// Inspecting a failed run succeeded, so the exit stays 0; the reason goes to stderr,
			// the same contract as `lm run get`. A held queue refuses a retry: resume is the gesture.
			if run.Status == client.ExportRunFailed && outputFormat(cmd) == "table" {
				next := fmt.Sprintf("retry with: lm export retry %s %s", name, output.ShortID(run.ID))
				if run.Queue != nil {
					next = fmt.Sprintf("its queue is %s: lm export resume %s", run.Queue.State, name)
				}
				fmt.Fprintf(cmd.ErrOrStderr(), "✖ %v — %s\n", exportRunFailure(run), next)
			}
			return nil
		},
	}
}

// printExportRun renders one run: the whole object for -o json|yaml, a key/value block for a
// human — a receipt (sha256, location) does not fit a table row.
func printExportRun(cmd *cobra.Command, run *client.ExportRun) error {
	if format := outputFormat(cmd); format != "table" {
		return output.PrintObject(cmd.OutOrStdout(), format, run)
	}
	p := newPadWriter()
	line := func(k, v string) {
		if v != "" {
			p.line(k, v)
		}
	}
	line("Run", run.ID)
	line("Export", run.Export)
	line("Entity", run.Entity)
	line("Metric", run.Metric)
	if run.Decisions {
		line("Source", "open decisions")
	}
	line("Scope", run.Scope)
	line("Destination", run.DestinationKind)
	line("Status", run.Status)
	line("Trigger", run.Trigger)
	if run.Generation == nil { // a metric run's result is its Generation, below (#2242)
		line("Document", exportDocument(*run))
	}
	line("Attempt", strconv.Itoa(run.Attempt))
	line("Retry of", run.RetryOf)
	line("Occurrence", output.HumanTimeSeconds(run.Occurrence))
	line("Started", output.HumanTimeSeconds(run.StartedAt))
	line("Ended", output.HumanTimeSeconds(run.EndedAt))
	line("Rows", optInt(run.RowCount))
	line("Bytes", optInt(run.ByteCount))
	line("SHA-256", run.Sha256)
	line("Location", run.Location)
	if run.Generation != nil {
		line("Generation", strconv.FormatInt(*run.Generation, 10))
	}
	for _, r := range run.MetricsRead { // what an entity run's joined columns were read from (#2288)
		line("Read", output.ResultRead(r.Metric, strconv.FormatInt(r.Generation, 10), r.AsOf))
	}
	line("Same as", run.SameAsLocation)
	line("Version", run.VersionID)
	line("ETag", run.ETag)
	line("Failure", run.FailureCode)
	line("Reason", run.FailureReason)
	if q := run.Queue; q != nil { // the Export's held queue (#2234)
		line("Queue", q.State+" since "+output.HumanTimeSeconds(&q.Since))
		if q.RunID != run.ID { // the run that held the queue already gives its reason above
			line("Cause", q.Cause)
		}
		line("Waiting", fmt.Sprintf("%d %s", q.Waiting, deliveries(q.Waiting)))
		line("Next attempt", output.HumanTimeSeconds(q.NextAttemptAt))
		line("Resume", "lm export resume "+run.Export)
	}
	p.flush(cmd.OutOrStdout())
	return nil
}

// exportState is why an export needs a hand, in one cell — lm export list's STATE, lm status's (#2697); "" when it does
// not. A held queue already names the failure that held it; a subscription that cannot fire does not.
func exportState(e client.ExportSummary) string {
	var why []string
	switch {
	case e.UnitSuspended != "": // #2485: applying it again releases it, never resume
		why = append(why, "suspended: "+e.UnitSuspended+" — apply it again")
	case e.Queue != nil:
		why = append(why, queueState(e.Name, e.Queue))
	default:
		if e.Waiting != "" {
			why = append(why, "waiting: "+e.Waiting)
		}
		if r := e.LastRun; r != nil && r.Status == client.ExportRunFailed {
			why = append(why, fmt.Sprintf("last run failed %s (%s) — lm export status %s", output.HumanTime(r.EndedAt),
				r.FailureCode, e.Name))
		}
	}
	if e.Undelivered > 0 { // #2843: the last run hides a document that failed before it
		why = append(why, e.UndeliveredWords()+" — lm export runs "+e.Name)
	}
	return strings.Join(why, "; ")
}

// queueState is a held queue in one cell (#2234): its state, how many deliveries wait, and when it tries again —
// or the gesture that releases it. The cause is a sentence: lm export status and -o yaml carry it.
func queueState(name string, q *client.ExportQueue) string {
	if q.NextAttemptAt != nil {
		return fmt.Sprintf("%s: %d waiting, next attempt %s", q.State, q.Waiting, output.HumanTime(q.NextAttemptAt))
	}
	return fmt.Sprintf("%s: %d waiting — lm export resume %s", q.State, q.Waiting, name)
}

func newExportResumeCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "resume NAME",
		Short: "Resume a paused or suspended export: its waiting deliveries leave, the oldest first",
		Long: "An export that delivers on its own (on a Workflow entry, or on each publication of a metric) pauses\n" +
			"while its destination cannot be reached, and is suspended while the destination refuses its\n" +
			"configuration (a host key, credentials, a directory). Fix the cause\n" +
			"(lm secret set, or apply the export again), then resume: the oldest waiting delivery leaves now.\n" +
			"An export a unit moved under (lm export list says why) is released by applying it again only.",
		Args: cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			ctx, stop := interruptible(cmd.Context())
			defer stop()
			resumed, err := c.ExportResume(ctx, args[0])
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, resumed)
			}
			fmt.Fprintf(cmd.OutOrStdout(), "export %s resumes: %d %s waiting, the oldest goes now.\n",
				args[0], resumed.Waiting, deliveries(resumed.Waiting))
			return nil
		},
	}
}

// resolveExportRunID turns an abbreviated run id (what `lm export runs` shows) back into the full
// one, against that export's own runs.
func resolveExportRunID(ctx context.Context, c *client.Client, name, arg string) (string, error) {
	if err := refuseBlankID("export run", arg); err != nil {
		return "", err
	}
	if len(arg) == uuidLen {
		return arg, nil
	}
	run, err := findExportRun(ctx, c, name, arg)
	if err != nil {
		return "", err
	}
	return run.ID, nil
}

// findExportRun reads one run by full or abbreviated id. A prefix resolves against the listed
// page, which already holds the whole row — no second read for it.
func findExportRun(ctx context.Context, c *client.Client, name, arg string) (*client.ExportRun, error) {
	if err := refuseBlankID("export run", arg); err != nil {
		return nil, err
	}
	if len(arg) == uuidLen {
		return c.ExportRunGet(ctx, name, arg)
	}
	runs, err := c.ExportRuns(ctx, name, client.ExportRunsPageCap)
	if err != nil {
		return nil, err
	}
	ids := make([]string, 0, len(runs))
	for _, r := range runs {
		ids = append(ids, r.ID)
	}
	id, err := resolveIDPrefix("export run", "lm export runs "+name, ids, arg)
	if err != nil {
		return nil, err
	}
	for i := range runs {
		if runs[i].ID == id {
			return &runs[i], nil
		}
	}
	return nil, fmt.Errorf("no export run matches %q", arg)
}

package cli

import (
	"context"
	"fmt"
	"slices"
	"strings"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/icreated/lumnik-open/lm/internal/types"
	"github.com/spf13/cobra"
)

// cellErrorsWarning is the stderr line for a run that counted cell errors; the shapes it covers are listed
// where it is called, in the run get handler.
func cellErrorsWarning(n int64) string {
	return fmt.Sprintf("⚠ %d cell(s) not delivered as declared (a hook, or a promoted value of the wrong type) — the rows were still written", n)
}

func runRow(r types.Run) []string {
	return []string{
		output.ShortID(r.ID), r.ConnectorLabel(), r.EndpointLabel(), r.StatusLabel(),
		fmt.Sprintf("%d", r.RecordsIn), fmt.Sprintf("%d", r.RecordsOut),
		fmt.Sprintf("%d", r.RecordsSkipped), fmt.Sprintf("%d", r.DeadLetterCount),
		output.HumanTime(r.StartedAt), output.HumanTime(r.EndedAt), output.Coverage(r),
	}
}

// ENDPOINT sits next to CONNECTOR because it is the second half of the same address: a connector
// writes one run row per endpoint (`lm endpoint reset-cursor <connector>/<endpoint>` addresses the
// pair), so without it a two-table connector's rows read identically.
//
// COVERAGE is the newest file the run read to its end (#2274): empty when it read nothing new. An older export put back
// says what it replaced (#2840).
var runHeaders = []string{"ID", "CONNECTOR", "ENDPOINT", "STATUS", "IN", "OUT", "SKIPPED", "DEAD-LETTERS", "STARTED", "ENDED", "COVERAGE"}

// runColumns adds EVALUATED (#1351) only when the hub answered for some run — see types.AnyEvaluated.
func runColumns(runs []types.Run) ([]string, func(types.Run) []string) {
	if !types.AnyEvaluated(runs) {
		return runHeaders, runRow
	}
	return append(slices.Clone(runHeaders), "EVALUATED"), func(r types.Run) []string {
		return append(runRow(r), r.EvaluatedLabel())
	}
}

func newRunCmd() *cobra.Command {
	r := &cobra.Command{Use: "run", Short: "Inspect connector runs"}

	list := &cobra.Command{
		Use:   "list",
		Short: "List recent runs",
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			conn, err := selectorFlag(cmd, "connector")
			if err != nil {
				return err
			}
			connectorID, err := resolveConnectorFilter(c, conn)
			if err != nil {
				return err
			}
			runs, err := c.RunList(connectorID, "", pageLimit(cmd))
			if err != nil {
				return err
			}
			headers, row := runColumns(runs)
			return printPage(cmd, headers, runs, row)
		},
	}
	list.Flags().String("connector", "", "filter by connector name or id")
	addPageLimitFlag(list, 50, client.RunsPageCap, "max runs to list")
	r.AddCommand(list)

	var wait waitFlags
	get := &cobra.Command{
		Use:   "get ID",
		Short: "Show one run",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			id, err := resolveRunID(c, args[0])
			if err != nil {
				return err
			}
			run, err := c.RunGet(id)
			if err != nil {
				return err
			}
			if wait.wait {
				ctx, stop := interruptible(cmd.Context())
				defer stop()
				if run, err = waitForEvaluated(ctx, c, run, wait); err != nil {
					return err
				}
			}
			format, _ := cmd.Flags().GetString("output")
			// Single-element slice so json/yaml/table render uniformly; OTK parses [0].
			runs := []types.Run{run}
			headers, row := runColumns(runs)
			if err := output.Print(cmd.OutOrStdout(), format, headers, runs, row); err != nil {
				return err
			}
			// Human-facing warning goes to STDERR so it never pollutes stdout for -o json/yaml
			// (machine consumers, incl. the OTK, parse stdout; a stderr note is safe for all formats).
			if run.DeadLetterCount > 0 {
				if _, err := fmt.Fprintf(cmd.ErrOrStderr(),
					"⚠ %d rows quarantined — see: lm dlq list --run %s\n",
					run.DeadLetterCount, run.ID); err != nil {
					return err
				}
			}
			// cell_errors counts CELLS not delivered as declared, from two origins. A HOOK, in FIVE shapes: EMPTIED
			// (a parse hook could not read the value), LEFT AS IT ARRIVED (fix-mojibake declined to
			// repair it; split left it in place with some `into` columns unfilled), or REPLACED by
			// a value the source never sent (to-uuid on-invalid: generate), or OVERWRITTEN by a value
			// it did send from another column (map-columns renaming onto a name the row already had
			// - the only shape produced outside the cell tier), or DECLARED UNREADABLE by an
			// operator's Kotlin script (`unreadable`, #1432), the cells as the script left them.
			// And a PROMOTED VALUE that did not read as its declared type (rest #1398, kafka #1777), emptied:
			// a connector with no hook at all counts these.
			// The row was written in every shape, so this is a lead, not a quarantine - and the wording
			// must not claim any one shape for all of them. A PR that adds a counting
			// site extends this list and the one in docs/connectors/transformers.md.
			if run.CellErrors > 0 {
				if _, err := fmt.Fprintln(cmd.ErrOrStderr(), cellErrorsWarning(run.CellErrors)); err != nil {
					return err
				}
			}
			// #2470: a person accepted those cells lost — the alert stays, the values were never delivered as declared
			if run.LossAcceptedAt != nil {
				by := ""
				if run.LossAcceptedBy != nil {
					by = fmt.Sprintf(" by user %d", *run.LossAcceptedBy)
				}
				if _, err := fmt.Fprintf(cmd.ErrOrStderr(), "• loss accepted %s%s — the cells stay as written\n",
					output.HumanTime(run.LossAcceptedAt), by); err != nil {
					return err
				}
			}
			// A table that shrank must say why: rows a csv file no longer holds, removed by a run that
			// read the whole file (#1195), or the older versions of a key, removed by a jdbc table's
			// first keyed run (#1196). Outside the IN/OUT/SKIPPED identity, so a note.
			if run.RecordsRemoved > 0 {
				if _, err := fmt.Fprintf(cmd.ErrOrStderr(),
					"• %d row(s) removed — the source no longer holds them\n",
					run.RecordsRemoved); err != nil {
					return err
				}
			}
			if run.WaitsTurnSince != nil {
				if _, err := fmt.Fprintf(cmd.ErrOrStderr(),
					"• waits its turn since %s — the hub is reading other large answers; lm run cancel ends the wait\n",
					output.HumanTimeSeconds(run.WaitsTurnSince)); err != nil {
					return err
				}
			}
			// IN 0 because the file had not changed is not IN 0 because it was empty (#1371).
			if run.FilesUnchanged > 0 {
				if _, err := fmt.Fprintf(cmd.ErrOrStderr(),
					"• %d file(s) unchanged since they were last read — not read again\n",
					run.FilesUnchanged); err != nil {
					return err
				}
			}
			// A drop folder that is not being emptied must not be a WARN in the hub's log only (#1382).
			if run.FilesNotArchived > 0 {
				if _, err := fmt.Fprintf(cmd.ErrOrStderr(),
					"• %d file(s) read but not archived — still in the source folder (after_process failed; see the hub log)\n",
					run.FilesNotArchived); err != nil {
					return err
				}
			}
			// Which version of an operator's script produced these rows (#1430): the fingerprint `lm hook
			// scripts` shows, one line per version — two when the script was replaced mid-run.
			for _, s := range run.Scripts {
				if _, err := fmt.Fprintf(cmd.ErrOrStderr(), "• script %s  sha256 %s\n", s.Name, s.SHA256); err != nil {
					return err
				}
			}
			// A terminal run's reason must reach the human — a mute Failed was one of
			// the first real test's silences. Same stderr contract as the alert above.
			// The label follows the STATUS: Cancelled runs carry a message too
			// ("cancelled by user"), and calling them failed would lie.
			if run.ErrorMessage != "" {
				note := "✖ run failed"
				if run.Status != "Failed" {
					note = "• run " + strings.ToLower(run.Status)
				}
				if _, err := fmt.Fprintf(cmd.ErrOrStderr(),
					"%s: %s\n", note, run.ErrorMessage); err != nil {
					return err
				}
			}
			return nil
		},
	}
	wait.registerAs(get, "wait-evaluated",
		"kind:Process has evaluated the rows the run wrote (exit 1 if the hub cannot say)")
	r.AddCommand(get)

	r.AddCommand(newRunAcceptLossCmd())

	r.AddCommand(&cobra.Command{
		Use:   "cancel ID",
		Short: "Request cancellation of an in-flight run",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			id, err := resolveRunID(c, args[0])
			if err != nil {
				return err
			}
			status, err := c.RunCancel(id)
			if err != nil {
				return err
			}
			if status == "cancelled" {
				// A queued run was ended on the spot: there is no chunk to wait for.
				_, err = fmt.Fprintf(cmd.ErrOrStderr(),
					"• cancelled — the run never started; re-read with: lm run get %s\n", id)
				return err
			}
			// The 202 is a request recorded, not a run stopped — one that is writing
			// ends after its batch. This is not a query result, so — same stdout/
			// stderr contract as the alerts above — it goes to stderr, keeping stdout clean
			// for every output format and machine consumer (incl. the OTK).
			_, err = fmt.Fprintf(cmd.ErrOrStderr(),
				"• cancellation requested — the run ends at once, or after the batch it is writing; re-read with: lm run get %s\n", id)
			return err
		},
	})
	return r
}

// waitForEvaluated polls the run until the hub says kind:Process has evaluated its rows (#1353). A
// null answer ends the wait with an error rather than exit 0: it is the hub saying it cannot tell —
// no enabled Process reads the run's table, one that does changed since the run started (#2391), a
// run from before it recorded it — and a script reading exit 0 as "evaluated" would read an empty
// inbox as "no decision". Asking again about the same run never answers otherwise.
func waitForEvaluated(ctx context.Context, c *client.Client, run types.Run, w waitFlags) (types.Run, error) {
	waitCtx, cancel, interval := w.deadline(ctx)
	defer cancel()
	timer := time.NewTimer(interval)
	defer timer.Stop()
	for {
		switch {
		case run.Evaluated == nil:
			return run, fmt.Errorf("the hub cannot say whether kind:Process evaluated run %s: no enabled Process "+
				"reads its table, one that does changed since the run started, or the run predates the hub recording it "+
				"— the decisions it made are in the inbox (lm inbox), and the connector's next run can be waited for", run.ID)
		case *run.Evaluated:
			return run, nil
		}
		timer.Reset(interval)
		select {
		case <-waitCtx.Done():
			if ctx.Err() != nil {
				return run, fmt.Errorf("stopped waiting — run %s is not evaluated yet", run.ID)
			}
			return run, fmt.Errorf("gave up waiting after %s — kind:Process has not evaluated run %s yet", w.timeout, run.ID)
		case <-timer.C:
		}
		next, err := c.RunGetCtx(waitCtx, run.ID)
		if waitCtx.Err() != nil {
			continue // the select above says which of the two ended the wait
		}
		if err != nil {
			return run, fmt.Errorf("lost track of run %s: %w", run.ID, err)
		}
		run = next
	}
}

// newRunAcceptLossCmd is `lm run accept-loss` (#2470): a person accepts that values a run emptied are missing, so Lux
// stops counting the run against its source. The debt was born in the run; --connector and --endpoint only select runs.
func newRunAcceptLossCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "accept-loss [ID]",
		Short: "Accept as missing the values a run emptied; without ID, those of every run of --connector (--endpoint)",
		Long: `A run that did not deliver cells as declared left those values missing or altered in the hub: most often a
value a hook could not read, emptied with on-error: soft (lm run get counts them). Lux does not confirm
the metrics over the source until it is read again whole from its first row with every cell delivered,
or a person accepts the loss here.

accept-loss records that you accept those values as lost, with who and when. It does not deliver or correct them, and
the run keeps its cell count. Only ended runs that still owe values count: one accepted already, or whose source was
read again whole since, is left as it is.`,
		Example: `  lm run accept-loss 3f2a
  lm run accept-loss --connector accounting
  lm run accept-loss --connector accounting --endpoint invoices`,
		Args: cobra.MaximumNArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			connector, err := selectorFlag(cmd, "connector")
			if err != nil {
				return err
			}
			endpoint, err := selectorFlag(cmd, "endpoint")
			if err != nil {
				return err
			}
			if endpoint != "" && connector == "" {
				return fmt.Errorf("--endpoint names an endpoint of --connector: name the connector too")
			}
			if len(args) == 1 && connector != "" {
				return fmt.Errorf("name the run or --connector, not both: an acceptance never guesses which you meant")
			}
			if len(args) == 0 && connector == "" {
				return fmt.Errorf("name the runs whose emptied values to accept: an ID, or --connector NAME (and --endpoint NAME)")
			}
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			var n int
			if len(args) == 1 {
				id, err := resolveRunID(c, args[0])
				if err != nil {
					return err
				}
				if n, err = c.RunAcceptLoss(id); err != nil {
					return err
				}
			} else {
				cid, err := resolveConnectorFilter(c, connector)
				if err != nil {
					return err
				}
				eid := ""
				if endpoint != "" {
					if eid, err = resolveEndpointID(c, cid, endpoint); err != nil {
						return err
					}
				}
				if n, err = c.RunAcceptLossAll(cid, eid); err != nil {
					return err
				}
			}
			_, err = fmt.Fprintf(cmd.OutOrStdout(), "accepted: %d run(s) with emptied cells\n", n)
			return err
		},
	}
	cmd.Flags().String("connector", "", "the connector (name or id) whose runs to accept")
	cmd.Flags().String("endpoint", "", "only the runs of this endpoint of --connector (name or id)")
	return cmd
}

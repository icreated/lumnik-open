package cli

import (
	"fmt"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/icreated/lumnik-open/lm/internal/types"
	"github.com/spf13/cobra"
)

// resolveDlqFilters reads --connector/--endpoint/--run and turns a name or abbreviated id into the full id the
// hub's UUID-typed filters require, so `dlq list --run <8 chars>` and `--connector NAME` work like
// their run/connector siblings instead of failing "invalid UUID". Empty flags stay empty (no filter).
// --endpoint names an endpoint of --connector: the stream Lux names (#2441).
func resolveDlqFilters(c *client.Client, cmd *cobra.Command) (sel client.DlqSelection, err error) {
	connectorID, _ := cmd.Flags().GetString("connector")
	endpoint, _ := cmd.Flags().GetString("endpoint")
	runID, _ := cmd.Flags().GetString("run")
	if endpoint != "" && connectorID == "" {
		return sel, fmt.Errorf("--endpoint names an endpoint of --connector: name the connector too")
	}
	// A well-formed UUID passes through unchanged: it keeps a full id filtering even when it names a
	// since-deleted connector whose dead-letters outlive it, and skips a needless connector list.
	// Validate the SHAPE, not just the length — connector names carry no pattern constraint, so a
	// 36-character name must still resolve rather than be mistaken for an id and forwarded raw.
	if sel.Connector, err = resolveConnectorFilter(c, connectorID); err != nil {
		return sel, err
	}
	if endpoint != "" {
		if sel.Endpoint, err = resolveEndpointID(c, sel.Connector, endpoint); err != nil {
			return sel, err
		}
	}
	if runID != "" {
		if sel.Run, err = resolveRunID(c, runID); err != nil {
			return sel, err
		}
	}
	return sel, nil
}

// requireSelection refuses a discard or replayed with no ID unless it names what to close: a run's waiting entries,
// or a connector's (an endpoint's) — never every entry of the tenant, never a guess between the two (#2441).
func requireSelection(sel client.DlqSelection) error {
	if !sel.Named() {
		return fmt.Errorf("name the entries to close: an ID, --run RUN, or --connector NAME (and --endpoint NAME)")
	}
	if sel.Run != "" && sel.Connector != "" {
		return fmt.Errorf("name --run or --connector, not both: a close never guesses which you meant")
	}
	return nil
}

func newDlqCmd() *cobra.Command {
	d := &cobra.Command{Use: "dlq", Short: "Dead letter queue operations"}

	listCmd := &cobra.Command{
		Use:   "list",
		Short: "List dead letter entries",
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			sel, err := resolveDlqFilters(c, cmd)
			if err != nil {
				return err
			}
			items, err := c.DlqList(sel, pageLimit(cmd))
			if err != nil {
				return err
			}
			return printPage(cmd,
				[]string{"ID", "CONNECTOR", "RUN", "REASON", "ATTEMPTS", "RESOLUTION", "MESSAGE"}, items,
				func(d types.DeadLetter) []string {
					return []string{
						output.ShortID(d.ID), d.ConnectorLabel(), output.ShortID(d.RunID),
						d.SkipReason, fmt.Sprintf("%d", d.Attempts), d.Resolution,
						output.Truncate(d.ErrorMessage, output.DlqMessageWidth),
					}
				})
		},
	}
	addPageLimitFlag(listCmd, 100, client.DlqPageCap, "Maximum number of entries to return")
	d.AddCommand(listCmd)

	d.AddCommand(&cobra.Command{
		Use:   "discard [ID]",
		Short: "Mark a dead-letter entry handled without replaying it; without ID, every waiting entry of --run or --connector (--endpoint)",
		Args:  cobra.MaximumNArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			sel, err := resolveDlqFilters(c, cmd)
			if err != nil {
				return err
			}
			if len(args) == 0 {
				if err := requireSelection(sel); err != nil {
					return err
				}
				n, err := c.DlqDiscardAll(sel)
				if err != nil {
					return err
				}
				fmt.Fprintf(cmd.OutOrStdout(), "discarded: %d dead letter(s)\n", n)
				return nil
			}
			id, err := resolveDlqID(c, sel, args[0])
			if err != nil {
				return err
			}
			if err := c.DlqDiscard(id); err != nil {
				return err
			}
			fmt.Fprintln(cmd.OutOrStdout(), "discarded:", id)
			return nil
		},
	})

	var newRunID string
	replayed := &cobra.Command{
		Use:   "replayed [ID]",
		Short: "Mark a dead-letter entry replayed by the run that carried it (--new-run-id); without ID, every waiting entry of --run or --connector (--endpoint)",
		Args:  cobra.MaximumNArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			sel, err := resolveDlqFilters(c, cmd)
			if err != nil {
				return err
			}
			if len(args) == 0 {
				if err := requireSelection(sel); err != nil {
					return err
				}
				replayedBy, err := resolveRunID(c, newRunID)
				if err != nil {
					return err
				}
				n, err := c.DlqReplayedAll(sel, replayedBy)
				if err != nil {
					return err
				}
				fmt.Fprintf(cmd.OutOrStdout(), "marked replayed: %d dead letter(s)\n", n)
				return nil
			}
			id, err := resolveDlqID(c, sel, args[0])
			if err != nil {
				return err
			}
			replayedBy, err := resolveRunID(c, newRunID)
			if err != nil {
				return err
			}
			if err := c.DlqReplayed(id, replayedBy); err != nil {
				return err
			}
			fmt.Fprintln(cmd.OutOrStdout(), "marked replayed:", id)
			return nil
		},
	}
	replayed.Flags().StringVar(&newRunID, "new-run-id", "",
		"run that carried the row again (required: an entry no run carried is closed with discard)")
	_ = replayed.MarkFlagRequired("new-run-id")
	d.AddCommand(replayed)

	d.AddCommand(&cobra.Command{
		Use:   "get ID",
		Short: "Show one dead-letter entry (reason, detail, offending row)",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			sel, err := resolveDlqFilters(c, cmd)
			if err != nil {
				return err
			}
			id, err := resolveDlqID(c, sel, args[0])
			if err != nil {
				return err
			}
			dl, err := c.DlqGet(id)
			if err != nil {
				return err
			}
			w := cmd.OutOrStdout()
			if format, _ := cmd.Flags().GetString("output"); format != "table" {
				return output.PrintObject(w, format, dl)
			}
			fmt.Fprintf(w, "ID:        %s\n", dl.ID)
			fmt.Fprintf(w, "Connector: %s\n", dl.ConnectorNameAndID())
			fmt.Fprintf(w, "Run:       %s\n", dl.RunID)
			fmt.Fprintf(w, "Reason:    %s\n", dl.SkipReason)
			fmt.Fprintf(w, "Attempts:  %d\n", dl.Attempts)
			fmt.Fprintf(w, "Message:   %s\n", dl.ErrorMessage)
			fmt.Fprintf(w, "Detail:    %s\n", dl.SkipDetail)
			fmt.Fprintf(w, "Payload:   %s\n", dl.Payload)
			fmt.Fprintf(w, "Resolution: %s\n", resolutionLine(dl))
			return nil
		},
	})

	d.PersistentFlags().String("connector", "", "Filter by connector name or ID")
	d.PersistentFlags().String("run", "", "Filter by run ID")
	d.PersistentFlags().String("endpoint", "", "Filter by endpoint name or ID, within --connector")
	return d
}

// resolutionLine says how a letter was closed — by which run and when — or that it is still open (#1375).
func resolutionLine(dl types.DeadLetter) string {
	if dl.Resolution == "" {
		return "open"
	}
	line := dl.Resolution
	if dl.ResolvedRunID != "" {
		line += " by run " + dl.ResolvedRunID
	}
	if dl.ResolvedAt != nil { // absent on hubs older than #1375
		line += ", " + output.HumanTime(dl.ResolvedAt)
	}
	return line
}

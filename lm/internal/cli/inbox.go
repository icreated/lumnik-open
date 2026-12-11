package cli

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

func newInboxCmd() *cobra.Command {
	var all bool
	var process, typ string
	cmd := &cobra.Command{
		Use:   "inbox",
		Short: "What needs you — the tenant's recent decision.* events, newest first",
		RunE: func(cmd *cobra.Command, _ []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			entries, err := c.InboxList(client.InboxQuery{Limit: pageLimit(cmd), All: all, Process: process, Type: typ})
			if err != nil {
				return err
			}
			now := time.Now()
			return printPage(cmd,
				[]string{"ID", "WHEN", "PROCESS", "MESSAGE", "ENTITY_KEY"}, entries,
				func(e client.InboxEntry) []string { return inboxRow(e, now) })
		},
	}
	addPageLimitFlag(cmd, 50, client.InboxPageCap, "How many recent decisions to list (1-200)")
	cmd.Flags().BoolVar(&all, "all", false, "Include disposed (acked) decisions, marked [acked]")
	cmd.Flags().StringVar(&process, "process", "", "Only this process's decisions (as PROCESS shows it: a name, workflow:NAME or connector:NAME)")
	cmd.Flags().StringVar(&typ, "type", "", "Only decisions of this type (decision.…)")

	ack := &cobra.Command{
		Use:   "ack ID",
		Short: "Dispose of a decision — emits annotation.decision.acked (idempotent)",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			id, err := decisionID(args[0])
			if err != nil {
				return err
			}
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			if err := c.InboxAck(id); err != nil {
				return err
			}
			fmt.Fprintln(cmd.OutOrStdout(), "acked.")
			return nil
		},
	}
	var explain bool
	var lang string
	get := &cobra.Command{
		Use:   "get ID",
		Short: "Show one decision — why it was opened and what would end it, from its evidence",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			id, err := decisionID(args[0])
			if err != nil {
				return err
			}
			if lang != "en" && lang != "fr" {
				return fmt.Errorf("--lang must be en or fr")
			}
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			raw, err := c.InboxGet(id)
			if err != nil {
				return err
			}
			format := outputFormat(cmd)
			if format != "table" && !explain {
				return output.PrintObject(cmd.OutOrStdout(), format, raw) // the hub's body, its digits as written
			}
			var d client.InboxDetail
			if err := json.Unmarshal(raw, &d); err != nil {
				return fmt.Errorf("the hub's answer for decision %d is not a decision: %w", id, err)
			}
			// the hub's rule, not a guess of ours: false asks no model; absent (a hub before #2327), the door decides
			asked := d.Explainable == nil || *d.Explainable
			if format != "table" {
				explanation := json.RawMessage(`{"refused":"evidence"}`)
				if asked {
					if explanation, err = c.InboxExplain(id, lang); err != nil {
						if perr := output.PrintObject(cmd.OutOrStdout(), format, raw); perr != nil {
							return perr
						}
						return err
					}
				}
				merged, err := withExplanation(raw, explanation)
				if err != nil {
					return fmt.Errorf("the hub's answer for decision %d is not a decision: %w", id, err)
				}
				return output.PrintObject(cmd.OutOrStdout(), format, merged)
			}
			fmt.Fprint(cmd.OutOrStdout(), output.DecisionDetail(d))
			if !explain {
				return nil
			}
			if !asked {
				fmt.Fprint(cmd.OutOrStdout(), output.DecisionNotExplainable())
				return nil
			}
			// The detail is printed first: a hub with no model, or one that fails, still leaves it on screen.
			body, err := c.InboxExplain(id, lang)
			if err != nil {
				return err
			}
			var e client.Explanation
			if err := json.Unmarshal(body, &e); err != nil {
				return fmt.Errorf("the hub's explanation of decision %d is not one: %w", id, err)
			}
			fmt.Fprint(cmd.OutOrStdout(), output.DecisionExplanation(e))
			return nil
		},
	}
	get.Flags().BoolVar(&explain, "explain", false, "Ask the model for a sentence or two about the decision, from its evidence only (#2223)")
	get.Flags().StringVar(&lang, "lang", "en", "The explanation's language: en or fr")
	cmd.AddCommand(ack, get)
	return cmd
}

// withExplanation is the detail's JSON with the hub's explanation as one more, last member: both bodies byte for byte as
// the hub wrote them — the detail's order, its digits, its text unescaped.
func withExplanation(detail, explanation json.RawMessage) (json.RawMessage, error) {
	d, e := bytes.TrimSpace(detail), bytes.TrimSpace(explanation)
	if len(d) < 2 || d[0] != '{' || !json.Valid(d) || !json.Valid(e) {
		return nil, errors.New("not a JSON object")
	}
	inner := bytes.TrimSpace(d[1 : len(d)-1])
	var b bytes.Buffer
	b.WriteByte('{')
	b.Write(inner)
	if len(inner) > 0 {
		b.WriteByte(',')
	}
	b.WriteString(`"explanation":`)
	b.Write(e)
	b.WriteByte('}')
	return b.Bytes(), nil
}

// decisionID reads a decision's ID as `lm inbox` lists it.
func decisionID(arg string) (int64, error) {
	id, err := strconv.ParseInt(arg, 10, 64)
	if err != nil {
		return 0, fmt.Errorf("ID must be a number (from `lm inbox`): %s", arg)
	}
	return id, nil
}

// inboxRow maps one entry to the table row: ID first, MESSAGE suffixed [acked] when disposed.
func inboxRow(e client.InboxEntry, now time.Time) []string {
	msg := e.Message
	if e.Acked {
		msg += " [acked]"
	}
	return []string{strconv.FormatInt(e.ID, 10), quandOf(e.OccurredAt, now), e.Process, msg, e.EntityKey}
}

// quandOf renders the WHEN column: the humanized age of a decision's RFC3339 timestamp.
// RFC3339Nano is used because Java Instant.toString() includes fractional seconds when non-zero
// (Postgres NOW() has microsecond precision); it parses both "…Z" and "….123Z". An unparseable
// value falls back to the raw string.
func quandOf(occurredAt string, now time.Time) string {
	if ts, err := time.Parse(time.RFC3339Nano, occurredAt); err == nil {
		return humanizeAge(ts, now)
	}
	return occurredAt
}

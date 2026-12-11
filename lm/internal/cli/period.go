package cli

import (
	"encoding/json"
	"fmt"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

// newPeriodCmd is `lm period` (#2302): close a period — the attested state of every subject at a cut, its figures and
// its tier — and read it back, months later, as it was closed.
func newPeriodCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "period",
		Short: "Close a period and read it back: each subject's figures and tier, as they stood at the cut",
	}

	var tiers []string
	var defaultTier, replaces, process string
	closeCmd := &cobra.Command{
		Use:   "close NAME (--tier NAME=PROCESS... --default NAME | --process NAME)",
		Short: "Close a period: every subject of the tiers' source, each tier's condition evaluated at the cut",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			var req client.PeriodCloseRequest
			if cmd.Flags().Changed("process") {
				switch {
				case len(tiers) > 0:
					return fmt.Errorf("--process and --tier are exclusive")
				case cmd.Flags().Changed("default"):
					return fmt.Errorf("--process and --default are exclusive")
				case strings.TrimSpace(process) == "":
					return fmt.Errorf("--process names the band-table Process whose bands are the tiers")
				}
				req = client.PeriodCloseRequest{Name: args[0], Process: process}
			} else {
				if len(tiers) == 0 {
					return fmt.Errorf("one of --tier or --process is required")
				}
				asked, err := tierRequests(tiers)
				if err != nil {
					return err
				}
				if strings.TrimSpace(defaultTier) == "" {
					return fmt.Errorf("--default names the tier of a subject in no tier")
				}
				req = client.PeriodCloseRequest{Name: args[0], Tiers: asked, Default: defaultTier}
			}
			if cmd.Flags().Changed("replaces") {
				// a blank one is refused, never dropped: an unset variable would close a period linked to nothing,
				// which nothing can remove; a padded one is sent as given, for the hub's name rule
				if strings.TrimSpace(replaces) == "" {
					return fmt.Errorf("--replaces names the closed period this one corrects")
				}
				req.Replaces = &replaces
			}
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			raw, err := c.PeriodClose(req)
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, raw)
			}
			summary, err := closeSummary(raw)
			if err != nil {
				return fmt.Errorf("the hub's answer is not a closed period: %w", err)
			}
			fmt.Fprintln(cmd.OutOrStdout(), summary)
			return nil
		},
	}
	closeCmd.Flags().StringArrayVar(&tiers, "tier", nil, "A tier as NAME=PROCESS, repeated in priority order: the first whose condition holds wins")
	closeCmd.Flags().StringVar(&defaultTier, "default", "", "The tier of a subject every tier leaves out")
	closeCmd.Flags().StringVar(&process, "process", "", "A band-table Process: its bands, highest first, are the tiers and its default the default tier (exclusive with --tier, --default)")
	closeCmd.Flags().StringVar(&replaces, "replaces", "", "The closed period this one corrects (it stays readable)")

	list := &cobra.Command{
		Use:   "list",
		Short: "The closed periods you may read, newest first",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			raw, err := c.PeriodList()
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, raw) // the hub's body, every field
			}
			var periods []client.PeriodSummary
			if err := json.Unmarshal(raw, &periods); err != nil {
				return fmt.Errorf("the hub's answer is not a list of closed periods: %w", err)
			}
			return output.Print(cmd.OutOrStdout(), "table",
				[]string{"NAME", "CLOSED", "SCOPE", "SOURCE", "SUBJECTS", "REPLACES", "REPLACED BY"}, periods,
				func(p client.PeriodSummary) []string {
					return []string{output.Cell(p.Name), output.HumanTimeStr(p.ClosedAt), output.Cell(p.Scope),
						output.Cell(p.Source.Kind + " " + p.Source.Name), fmt.Sprint(p.SubjectCount),
						orDash(output.Cell(optStr(p.Replaces))), orDash(output.Cell(optStr(p.ReplacedBy)))}
				})
		},
	}

	get := &cobra.Command{
		Use:   "get NAME",
		Short: "One closed period: its tiers, its metrics' results, its sources at the cut, and every subject",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			raw, err := c.PeriodGet(args[0])
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, raw) // the hub's body, its digits as written
			}
			detail, err := output.PeriodDetail(raw)
			if err != nil {
				return fmt.Errorf("the hub's answer for period %s is not one: %w", args[0], err)
			}
			fmt.Fprint(cmd.OutOrStdout(), detail)
			return nil
		},
	}
	cmd.AddCommand(closeCmd, list, get)
	return cmd
}

// tierRequests reads each --tier NAME=PROCESS, in order; a value without both sides, or a tier named twice, is refused
// before anything is sent.
func tierRequests(values []string) ([]client.PeriodTierRequest, error) {
	if len(values) == 0 {
		return nil, fmt.Errorf("--tier NAME=PROCESS is required, at least once")
	}
	var out []client.PeriodTierRequest
	seen := map[string]bool{}
	for _, v := range values {
		name, process, ok := strings.Cut(v, "=")
		if !ok || strings.TrimSpace(name) == "" || strings.TrimSpace(process) == "" {
			return nil, fmt.Errorf("--tier %q: NAME=PROCESS is expected", v)
		}
		if seen[name] {
			return nil, fmt.Errorf("--tier %q: tier %s is named twice", v, name)
		}
		seen[name] = true
		out = append(out, client.PeriodTierRequest{Name: name, Process: process})
	}
	return out, nil
}

// closeSummary says what was closed: how many subjects, and how many in each tier, the default, and unresolved.
func closeSummary(raw json.RawMessage) (string, error) {
	var p struct {
		Name  string `json:"name"`
		Tiers []struct {
			Name string `json:"name"`
		} `json:"tiers"`
		DefaultTier string `json:"defaultTier"`
		Subjects    []struct {
			Tier *string `json:"tier"`
		} `json:"subjects"`
	}
	if err := json.Unmarshal(raw, &p); err != nil {
		return "", err
	}
	count := map[string]int{}
	unresolved := 0
	for _, s := range p.Subjects {
		if s.Tier == nil {
			unresolved++
		} else {
			count[*s.Tier]++
		}
	}
	var parts []string
	for _, t := range p.Tiers {
		parts = append(parts, fmt.Sprintf("%s %d", t.Name, count[t.Name]))
	}
	parts = append(parts, fmt.Sprintf("%s %d", p.DefaultTier, count[p.DefaultTier]))
	if unresolved > 0 {
		parts = append(parts, fmt.Sprintf("unresolved %d", unresolved))
	}
	return fmt.Sprintf("Closed period %s: %d subjects — %s", output.Cell(p.Name), len(p.Subjects),
		strings.Join(parts, " · ")), nil
}

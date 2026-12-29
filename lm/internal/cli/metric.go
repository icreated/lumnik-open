package cli

import (
	"errors"
	"fmt"
	"io"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

// lm metric — the integrator's surface over kind:Metric manifests: apply one, list the metrics
// of your scopes, read one's numbers, delete one. The hub decides every refusal; the CLI passes
// them through as it words them and adds one rule of its own: a blank or padded NAME or file
// path is refused before any request.

func newMetricCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "metric",
		Short: "Manage kind:Metric manifests and read their numbers",
	}
	cmd.AddCommand(newMetricApplyCmd(), newMetricListCmd(), newMetricGetCmd(), newMetricDeleteCmd())
	return cmd
}

func newMetricApplyCmd() *cobra.Command {
	var file string
	cmd := &cobra.Command{
		Use:   "apply",
		Short: "Apply a kind:Metric manifest (YAML) — validate, then create or update",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			if err := checkManifestFile(file); err != nil {
				return err
			}
			body, err := readManifest(cmd, file)
			if err != nil {
				return err
			}
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			applied, err := c.MetricApply(body)
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, applied)
			}
			if applied.Status == "invalid" { // #2483: applied, waiting until its column's unit converts into its own
				fmt.Fprintf(cmd.OutOrStdout(), "Applied metric %q (definition version %d), stored invalid: %s\n",
					applied.Name, applied.DefinitionVersion, applied.InvalidReason)
			} else {
				fmt.Fprintf(cmd.OutOrStdout(), "Applied metric %q (definition version %d)\n", applied.Name, applied.DefinitionVersion)
			}
			for _, w := range applied.Warnings { // #2474: applied, so the exit stays 0
				fmt.Fprintf(cmd.ErrOrStderr(), "warning: %s\n", w)
			}
			return nil
		},
	}
	cmd.Flags().StringVarP(&file, "file", "f", "", "kind:Metric YAML manifest, or - for stdin (required)")
	_ = cmd.MarkFlagRequired("file")
	return cmd
}

func newMetricListCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "list",
		Short: "List the metrics your scopes can see, with the reason of an invalid one",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			metrics, err := c.MetricList()
			if err != nil {
				return err
			}
			headers := []string{"NAME", "TITLE", "ENTITY", "SCOPE", "STATUS", "MATERIALIZED", "REASON"}
			toRow := func(m client.MetricSummary) []string {
				materialized := ""
				if m.Materialized {
					materialized = "yes"
				}
				return []string{m.Name, m.Title, m.Entity, m.Scope, m.Status, materialized, m.InvalidReason}
			}
			if format := outputFormat(cmd); format != "table" {
				return output.Print(cmd.OutOrStdout(), format, headers, metrics, toRow)
			}
			// printTable, not output.Print: it trims the padding an empty last cell leaves behind.
			rows := make([][]string, len(metrics))
			for i, m := range metrics {
				rows[i] = toRow(m)
			}
			printTable(cmd.OutOrStdout(), "", headers, rows)
			return nil
		},
	}
}

func newMetricGetCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "get NAME",
		Short: "Read a metric's numbers, with its units, definition and the age of the data",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			res, err := c.MetricGet(args[0])
			var notYet *client.MetricNotComputedYet
			if errors.As(err, &notYet) {
				since := ""
				if notYet.Since != "" {
					since = " (since " + output.Cell(notYet.Since) + ")"
				}
				return fmt.Errorf("metric %s is not computed yet%s — retry in a moment", output.Cell(args[0]), since)
			}
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, res)
			}
			printMetric(cmd.OutOrStdout(), res)
			return nil
		},
	}
}

// printUnits prints each column that has a unit as `column: unit` — `column: shown (stored in unit)` when the
// tenant's display moves it (#2525).
func printUnits(out io.Writer, columns []client.MetricColumn, display *client.MetricShown) {
	for _, c := range columns {
		printUnit(out, c.Column, c.Unit, display)
	}
}

func printUnit(out io.Writer, column, unit string, display *client.MetricShown) {
	if unit == "" {
		return
	}
	if display != nil && display.Units[column] != "" {
		fmt.Fprintf(out, "  %s: %s (stored in %s)\n", output.Cell(column), output.Cell(display.Units[column]), output.Cell(unit))
		return
	}
	fmt.Fprintf(out, "  %s: %s\n", output.Cell(column), output.Cell(unit))
}

// printMetric renders the rows, then what qualifies them: each measure's unit and definition, the age of the data
// (worded as `lm ask` words it) and a truncation note.
func printMetric(out io.Writer, res *client.MetricResult) {
	if res.Title != "" {
		fmt.Fprintf(out, "%s\n\n", output.Cell(res.Title))
	}
	rows := make([][]string, len(res.Rows))
	for r := range res.Rows {
		rows[r] = make([]string, len(res.Columns))
		for i, col := range res.Columns {
			rows[r][i] = res.ShownCell(r, col)   // #2525: in the tenant's display, with the unit shown
		}
	}
	printTable(out, "", res.Columns, rows)
	fmt.Fprintln(out)
	for _, m := range res.Definition.Measures {
		printUnit(out, m.Column, m.Unit, res.Display)
	}
	for _, a := range res.Definition.Across {
		printUnits(out, a.Columns, res.Display)
	}
	for _, o := range res.Definition.OverTime {
		printUnits(out, o.Columns, res.Display)
	}
	for _, p := range res.Definition.Periods {
		printUnits(out, p.Columns, res.Display)
	}
	if res.Display != nil && len(res.Display.Units) > 0 {
		fmt.Fprintf(out, "  %s\n", displayNote)
	}
	for _, m := range res.Definition.Measures {
		fmt.Fprintf(out, "  %s = %s\n", output.Cell(m.Column), output.Cell(m.Definition))
	}
	for _, d := range res.Definition.Durations {
		fmt.Fprintf(out, "  %s = %s\n", output.Cell(d.Name), output.Cell(d.Definition))
	}
	for _, a := range res.Definition.Across {
		fmt.Fprintf(out, "  %s = %s\n", output.Cell(a.Entry), output.Cell(a.Definition))
	}
	for _, o := range res.Definition.OverTime {
		fmt.Fprintf(out, "  %s = %s\n", output.Cell(o.Entry), output.Cell(o.Definition))
	}
	for _, p := range res.Definition.Periods {
		fmt.Fprintf(out, "  %s = %s\n", output.Cell(p.Entry), output.Cell(p.Definition))
		printPeriodsWindow(out, res, p.Entry)
	}
	served := res.Materialization != nil && res.Materialization.State == "refreshing"
	printDataAsOf(out, output.Cell(res.DataAsOf), output.AsOfBasis(res.DataAsOfHeldBy, served))
	printMaterialization(out, res.Materialization)
	if res.Truncated {
		fmt.Fprintf(out, "  truncated: first %d rows shown; more exist\n", len(res.Rows))
	}
}

// printPeriodsWindow states a periods entry's two windows, read from the first row (#2304): every row of a result
// holds the same bounds, and each is an interval [start, end). No row, or a bound that is null (no coverage yet),
// states none.
func printPeriodsWindow(out io.Writer, res *client.MetricResult, entry string) {
	if len(res.Rows) == 0 {
		return
	}
	var b [5]string
	for i, suffix := range []string{"current_start", "current_end", "previous_start", "previous_end", "days"} {
		b[i] = res.Cell(0, entry+"_"+suffix)
		if b[i] == "" {
			return
		}
	}
	days := fmt.Sprintf("%s complete days", output.Cell(b[4]))
	if b[4] == "1" {
		days = "1 complete day"
	}
	fmt.Fprintf(out, "  %s: current [%s, %s), previous [%s, %s), %s\n", output.Cell(entry),
		output.Cell(b[0]), output.Cell(b[1]), output.Cell(b[2]), output.Cell(b[3]), days)
}

// printMaterialization says when a materialised metric's generation was computed, the coverage an over_time one was
// cut at (#2248), whether it is being rebuilt and the last build's error (#2156). A live metric, or a state without a
// computedAt, prints nothing.
func printMaterialization(out io.Writer, m *client.MetricMaterialization) {
	if m == nil || m.ComputedAt == "" {
		return
	}
	line := "computed " + output.Cell(m.ComputedAt)
	if m.State == "refreshing" {
		line += ", refreshing"
		if m.Since != "" {
			line += " since " + output.Cell(m.Since)
		}
	}
	fmt.Fprintf(out, "  %s\n", line)
	if m.CoverageAsOf != "" {
		fmt.Fprintf(out, "  coverage %s\n", output.Cell(m.CoverageAsOf))
	}
	for _, l := range m.LeftOut {
		fmt.Fprintf(out, "  left out: %s\n", leftOutWords(l))
	}
	if m.LastError != "" {
		fmt.Fprintf(out, "  last error: %s\n", output.Cell(m.LastError))
	}
}

// leftOutWords says one thing the entity left out of the figures (#2720).
func leftOutWords(l client.MetricLeftOut) string {
	if l.Column != "" {
		return fmt.Sprintf("%s with a unit the hub does not know in %s", output.RowCount(l.Rows), output.Cell(l.Column))
	}
	table := "a source"
	if l.Table != "" {
		table = output.Cell(l.Table)
	}
	words := fmt.Sprintf("%s of %s without a key", output.RowCount(l.Rows), table)
	if l.Accepted {
		words += " (accepted)"
	}
	return words
}

func newMetricDeleteCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "delete NAME",
		Short: "Delete a metric and its view",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			if err := c.MetricDelete(args[0]); err != nil {
				return err
			}
			fmt.Fprintf(cmd.OutOrStdout(), "metric %s deleted\n", output.Cell(args[0]))
			return nil
		},
	}
}

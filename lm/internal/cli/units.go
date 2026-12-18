package cli

import (
	"fmt"
	"sort"
	"strconv"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

// lm units — the integrator's surface over the tenant's display, kind:Units (#2522, #2525): apply one, read the one
// the tenant reads, remove its own. The hub decides every refusal; the CLI adds one rule of its own: a blank or padded
// file path is refused before any request.

func newUnitsCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "units",
		Short: "Manage your tenant's display (kind:Units): the locale and the units its figures are read in",
	}
	cmd.AddCommand(newUnitsApplyCmd(), newUnitsGetCmd(), newUnitsRmCmd())
	return cmd
}

func newUnitsApplyCmd() *cobra.Command {
	var file string
	cmd := &cobra.Command{
		Use:   "apply",
		Short: "Apply a kind:Units manifest (YAML) — your tenant's display, replacing its own",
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
			applied, err := c.UnitsApply(body)
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, applied)
			}
			fmt.Fprintf(cmd.OutOrStdout(), "Applied units %q (revision %d)\n", applied.Name, applied.Revision)
			return nil
		},
	}
	cmd.Flags().StringVarP(&file, "file", "f", "", "kind:Units YAML manifest, or - for stdin (required)")
	_ = cmd.MarkFlagRequired("file")
	return cmd
}

var unitsHeaders = []string{"NAME", "LOCALE", "SYSTEM", "UNITS", "SOURCE", "REVISION"}

// unitsRow is the display as a table row. No system chosen reads "as stored": every figure in the unit it is stored
// in. The units are each dimension with its unit, by dimension. SOURCE says whose display it is: the tenant's own,
// the hub's shared one, or the default, which has no name.
func unitsRow(u client.Units) []string {
	system := u.System
	if system == "" {
		system = "as stored"
	}
	dimensions := make([]string, 0, len(u.Units))
	for d := range u.Units {
		dimensions = append(dimensions, d)
	}
	sort.Strings(dimensions)
	named := make([]string, len(dimensions))
	for i, d := range dimensions {
		named[i] = d + "=" + u.Units[d]
	}
	source, revision := "default", ""
	if u.Name != "" {
		source, revision = "own", strconv.FormatInt(u.Revision, 10)
		if u.Shared != nil && *u.Shared {
			source = "shared"
		}
	}
	return []string{u.Name, u.Locale, system, strings.Join(named, ", "), source, revision}
}

func newUnitsGetCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "get",
		Short: "Read the display your tenant reads: its own, else the shared one, else the default",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			u, err := c.UnitsGet()
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, u)
			}
			printTable(cmd.OutOrStdout(), "", unitsHeaders, [][]string{unitsRow(*u)})
			return nil
		},
	}
}

func newUnitsRmCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "rm",
		Short: "Remove your tenant's own display: it reads the shared one again, else the default",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			if err := c.UnitsDelete(); err != nil {
				return err
			}
			fmt.Fprintln(cmd.OutOrStdout(), "units removed: your tenant reads the shared display again, else the default")
			return nil
		},
	}
}

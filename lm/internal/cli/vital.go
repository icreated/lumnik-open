package cli

import (
	"encoding/json"
	"fmt"
	"io"
	"strconv"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

// lm vital — the integrator's surface over kind:Vital manifests: apply one, list them, read one, remove one. The hub
// decides every refusal; the CLI adds one rule of its own: a blank or padded NAME or file path is refused before any
// request.

func newVitalCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "vital",
		Short: "Manage kind:Vital manifests",
	}
	cmd.AddCommand(newVitalApplyCmd(), newVitalListCmd(), newVitalGetCmd(), newVitalRmCmd())
	return cmd
}

func newVitalApplyCmd() *cobra.Command {
	var file string
	cmd := &cobra.Command{
		Use:   "apply",
		Short: "Apply a kind:Vital manifest (YAML) — validate, then create or update",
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
			applied, err := c.VitalApply(body)
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, applied)
			}
			fmt.Fprintf(cmd.OutOrStdout(), "Applied vital %q (revision %d)\n", applied.Name, applied.Revision)
			for _, w := range applied.Warnings { // #2476: applied, so the exit stays 0
				fmt.Fprintf(cmd.ErrOrStderr(), "warning: %s\n", w)
			}
			return nil
		},
	}
	cmd.Flags().StringVarP(&file, "file", "f", "", "kind:Vital YAML manifest, or - for stdin (required)")
	_ = cmd.MarkFlagRequired("file")
	return cmd
}

var vitalHeaders = []string{"NAME", "METRIC", "MEASURE", "DIRECTION", "WATCH", "CRITICAL", "OWNER", "REVISION"}

// vitalRow is one vital as a table row; a threshold prints as its exact decimal, in plain notation.
func vitalRow(v client.Vital) []string {
	return []string{v.Name, v.Metric, v.Measure, v.Direction, plainDecimal(v.Watch), plainDecimal(v.Critical),
		v.Owner, strconv.FormatInt(v.Revision, 10)}
}

// plainDigits bounds the zeros plainDecimal writes: an exponent bomb (#1090) is never expanded.
const plainDigits = 64

// plainDecimal is a JSON number in plain decimal notation, digit for digit: the hub writes 0.00000015 as 1.5E-7, and
// may write 150 as 1.5E+2. A number with no exponent is printed as it is, and so is one whose exponent or zeros pass
// plainDigits: checked before any arithmetic, so no exponent overflows.
func plainDecimal(n json.Number) string {
	s := string(n)
	mantissa, exponent, scientific := strings.Cut(strings.ToUpper(s), "E")
	shift, err := strconv.Atoi(exponent)
	if !scientific || err != nil || shift > plainDigits || shift < -plainDigits {
		return s
	}
	sign := ""
	if rest, negative := strings.CutPrefix(mantissa, "-"); negative {
		sign, mantissa = "-", rest
	}
	whole, fraction, _ := strings.Cut(mantissa, ".")
	digits, point := whole+fraction, len(whole)+shift
	for len(digits) > 1 && digits[0] == '0' { // a leading zero moves the point, never a digit
		digits, point = digits[1:], point-1
	}
	if -point > plainDigits || point-len(digits) > plainDigits {
		return s
	}
	switch {
	case point <= 0:
		return sign + "0." + strings.Repeat("0", -point) + digits
	case digits == "0":
		return sign + "0"
	case point >= len(digits):
		return sign + digits + strings.Repeat("0", point-len(digits))
	}
	return sign + digits[:point] + "." + digits[point:]
}

// printInvalidVitals says, under the table, each vital the hub no longer reads, and what to do.
func printInvalidVitals(out io.Writer, vitals []client.Vital) {
	sep := "\n"
	for _, v := range vitals {
		if v.Status == client.VitalInvalid {
			fmt.Fprintf(out, "%s%s: no longer valid on this hub — apply it again, or remove it\n", sep, output.Cell(v.Name))
			sep = ""
		}
	}
}

func newVitalListCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "list",
		Short: "List the vitals of your tenant",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			vitals, err := c.VitalList()
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.Print(cmd.OutOrStdout(), format, vitalHeaders, vitals, vitalRow)
			}
			rows := make([][]string, len(vitals))
			for i, v := range vitals {
				rows[i] = vitalRow(v)
			}
			printTable(cmd.OutOrStdout(), "", vitalHeaders, rows)
			printInvalidVitals(cmd.OutOrStdout(), vitals)
			return nil
		},
	}
}

func newVitalGetCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "get NAME",
		Short: "Read one vital",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			v, err := c.VitalGet(args[0])
			if err != nil {
				return err
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, v)
			}
			printTable(cmd.OutOrStdout(), "", vitalHeaders, [][]string{vitalRow(*v)})
			printInvalidVitals(cmd.OutOrStdout(), []client.Vital{*v})
			return nil
		},
	}
}

func newVitalRmCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "rm NAME",
		Short: "Remove a vital",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			if err := c.VitalDelete(args[0]); err != nil {
				return err
			}
			fmt.Fprintf(cmd.OutOrStdout(), "vital %s removed\n", output.Cell(args[0]))
			return nil
		},
	}
}

package cli

import (
	"errors"
	"fmt"
	"io"
	"strings"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

// lm status — Lux's answer (#2336): per rule, the business verdict and the trust verdict side by side. With --check
// it speaks the monitoring plugins' exit codes: 0 OK, 1 WARNING, 2 CRITICAL, 3 UNKNOWN, one line on stdout.

// VerdictExit is the error a --check run ends with: Run prints Line (no "Error:" prefix) and exits with Code.
type VerdictExit struct {
	Code int
	Line string
}

func (v *VerdictExit) Error() string { return v.Line }

var statusHeaders = []string{"RULE", "BUSINESS", "TRUST", "CONFIRMED", "DATA AS OF", "REASON"}

const (
	checkOK       = 0
	checkWarning  = 1
	checkCritical = 2
	checkUnknown  = 3
)

func newStatusCmd() *cobra.Command {
	var check bool
	cmd := &cobra.Command{
		Use:   "status [RULE]",
		Short: "Show what each declared rule concludes, and how far its data is attested",
		Long: "Show the business verdict and the trust verdict of each rule, side by side. With RULE, show that rule and the " +
			"path from it down to each source that lowers its trust. Without RULE, the exports that need a hand and the " +
			"suspended processes come below: they change no verdict.\n\n" +
			"With --check, print one line and exit with the monitoring plugins' codes: 0 OK, 1 WARNING (a watch, or a " +
			"verdict not confirmed), 2 CRITICAL, 3 UNKNOWN: a rule is unknown, no rule is declared, or the hub could not be asked.",
		Args: underCheck(func(cmd *cobra.Command, args []string) error {
			return because(cobra.MaximumNArgs(1)(cmd, args), "the command takes at most one rule name")
		}),
		RunE: underCheck(func(cmd *cobra.Command, args []string) error {
			if len(args) == 1 {
				if err := client.CheckName("rule", args[0]); err != nil {
					return because(err, "the rule name must not be blank or padded")
				}
			}
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return because(err, "no hub to ask: check the lm context and login")
			}
			var answer *client.LuxAnswer
			if len(args) == 1 {
				answer, err = c.LuxRule(args[0])
			} else {
				answer, err = c.Lux()
			}
			if err != nil {
				return err
			}
			if check {
				return printVerdict(cmd, answer)
			}
			if format := outputFormat(cmd); format != "table" {
				return output.PrintObject(cmd.OutOrStdout(), format, answer)
			}
			out := cmd.OutOrStdout()
			rows := make([][]string, len(answer.Rules))
			for i, r := range answer.Rules {
				rows[i] = statusRow(r)
			}
			printTable(out, "", statusHeaders, rows)
			if len(args) == 1 {
				for _, r := range answer.Rules {
					printPaths(out, r)
				}
			} else {
				printExportsToSee(cmd, c)
				printProcessesToSee(cmd, c)
			}
			return nil
		}),
	}
	cmd.SetFlagErrorFunc(func(cmd *cobra.Command, err error) error {
		return checked(cmd, because(err, "the command line is not valid"))
	})
	cmd.Flags().BoolVar(&check, "check", false, "print one line and exit 0 OK, 1 WARNING, 2 CRITICAL, 3 UNKNOWN (monitoring plugins)")
	return cmd
}

// printVerdict ends a --check run: its line, and its code through a VerdictExit unless it is 0.
func printVerdict(cmd *cobra.Command, answer *client.LuxAnswer) error {
	code, line := checkVerdict(answer)
	if code == checkOK {
		fmt.Fprintln(cmd.OutOrStdout(), line)
		return nil
	}
	return &VerdictExit{Code: code, Line: line}
}

// hubFailure says what happened to the request, never what the hub answered.
func hubFailure(err error) string {
	var api *client.APIError
	if errors.As(err, &api) {
		return fmt.Sprintf("the hub refused the request (%d)", api.Status)
	}
	if errors.Is(err, client.ErrAuth) {
		return "the session ended, run lm login"
	}
	var unreadable *client.AnswerUnreadable
	if errors.As(err, &unreadable) {
		return "the hub's answer could not be read"
	}
	return "no answer from the hub"
}

// checkFailure is a failure of the status command with the words its --check line says of it (because).
type checkFailure struct {
	err   error
	words string
}

func (f *checkFailure) Error() string { return f.err.Error() }

// because gives a failure the words its --check line says; nil stays nil.
func because(err error, words string) error {
	if err == nil {
		return nil
	}
	return &checkFailure{err: err, words: words}
}

// underCheck decorates a step of the status command — its Args, its RunE — with checked.
func underCheck(step func(*cobra.Command, []string) error) func(*cobra.Command, []string) error {
	return func(cmd *cobra.Command, args []string) error { return checked(cmd, step(cmd, args)) }
}

// checked turns any failure into the UNKNOWN verdict (exit 3, one line, no "Error:") when --check is set: in its words
// (because), or else what happened to the request (hubFailure); a verdict passes as it is. Without --check, the failure
// itself. A flag error that arrives before --check was parsed cannot be told apart and stays an error.
func checked(cmd *cobra.Command, err error) error {
	var verdict *VerdictExit
	if err == nil || errors.As(err, &verdict) {
		return err
	}
	f, worded := err.(*checkFailure)
	if on, _ := cmd.Flags().GetBool("check"); !on {
		if worded {
			return f.err
		}
		return err
	}
	words := hubFailure(err)
	if worded {
		words = f.words
	}
	return &VerdictExit{Code: checkUnknown, Line: "LUX UNKNOWN - " + words}
}

// printExportsToSee prints, under the rules, the exports that need a hand (#2697), and nothing when none does. An export
// takes a figure out, it does not make it: it changes no verdict, so --check never comes here, and exports that cannot
// be read are said on stderr with the rules already shown.
func printExportsToSee(cmd *cobra.Command, c *client.Client) {
	exports, err := c.ExportList()
	if err != nil {
		fmt.Fprintf(cmd.ErrOrStderr(), "! the exports could not be read: %v\n", err)
		return
	}
	var rows [][]string
	for _, e := range exports {
		if e.WaitingPasses {
			e.Waiting = "" // no hand is needed: lm export list still says it
		}
		if state := exportState(e); state != "" {
			rows = append(rows, []string{e.Name, e.Source(), state})
		}
	}
	if len(rows) > 0 {
		fmt.Fprintln(cmd.OutOrStdout())
		printTable(cmd.OutOrStdout(), "", []string{"EXPORT", "SOURCE", "STATE"}, rows)
	}
}

// printProcessesToSee prints, under the exports, the processes that decide nothing until somebody acts (#2870), and nothing
// when there is none. Listing them takes a role that reading the rules does not: refused, nothing is said.
func printProcessesToSee(cmd *cobra.Command, c *client.Client) {
	processes, err := c.ProcessList()
	if err != nil {
		if !client.Forbidden(err) {
			fmt.Fprintf(cmd.ErrOrStderr(), "! the processes could not be read: %v\n", err)
		}
		return
	}
	var rows [][]string
	for _, p := range processes {
		if p.Enabled && p.State == "suspended" {
			rows = append(rows, []string{p.Name, p.On(), p.StateText()})
		}
	}
	if len(rows) > 0 {
		fmt.Fprintln(cmd.OutOrStdout())
		printTable(cmd.OutOrStdout(), "", []string{"PROCESS", "ON", "STATE"}, rows)
	}
}

func ruleName(r client.LuxRule) string {
	if r.Business.Policy.Name != "" {
		return r.Business.Policy.Name
	}
	return shortComponent(r.ID)
}

// ruleCode is one rule's exit code: critical 2, unknown 3, watch or not confirmed 1, else 0.
func ruleCode(r client.LuxRule) int {
	switch {
	case r.Business.State == "critical":
		return checkCritical
	case r.Business.State == "unknown":
		return checkUnknown
	case r.Business.State == "watch" || !r.Confirmed:
		return checkWarning
	}
	return checkOK
}

// checkVerdict folds the rules into one code and one line; the most severe wins, in the order 2, 3, 1, 0. No rule is 3.
func checkVerdict(a *client.LuxAnswer) (code int, line string) {
	if a == nil || len(a.Rules) == 0 {
		return checkUnknown, "LUX UNKNOWN - no rule declared"
	}
	byCode := map[int][]client.LuxRule{}
	for _, r := range a.Rules {
		rc := ruleCode(r)
		byCode[rc] = append(byCode[rc], r)
	}
	switch {
	case len(byCode[checkCritical]) > 0:
		rules := byCode[checkCritical]
		return checkCritical, fmt.Sprintf("LUX CRITICAL - %s critical (%s)", count(len(rules)), joinNames(rules, ruleName))
	case len(byCode[checkUnknown]) > 0:
		rules := byCode[checkUnknown]
		return checkUnknown, fmt.Sprintf("LUX UNKNOWN - %s unknown (%s)", count(len(rules)),
			joinNames(rules, func(r client.LuxRule) string { return ruleName(r) + ": " + businessWords(r.Business.Reason) }))
	case len(byCode[checkWarning]) > 0:
		rules := byCode[checkWarning]
		allWatch, noneWatch := true, true
		for _, r := range rules {
			if r.Business.State == "watch" {
				noneWatch = false
			} else {
				allWatch = false
			}
		}
		n := count(len(rules))
		switch {
		case noneWatch:
			return checkWarning, fmt.Sprintf("LUX WARNING - %s not confirmed (%s)", n,
				joinNames(rules, func(r client.LuxRule) string { return ruleName(r) + ": " + r.Trust.State }))
		case allWatch:
			return checkWarning, fmt.Sprintf("LUX WARNING - %s watch (%s)", n, joinNames(rules, ruleName))
		}
		return checkWarning, fmt.Sprintf("LUX WARNING - %s need attention (%s)", n, joinNames(rules, func(r client.LuxRule) string {
			if r.Business.State == "watch" {
				return ruleName(r) + ": watch"
			}
			return ruleName(r) + ": " + r.Trust.State
		}))
	}
	return checkOK, fmt.Sprintf("LUX OK - %s healthy and confirmed", count(len(a.Rules)))
}

func count(n int) string {
	if n == 1 {
		return "1 rule"
	}
	return fmt.Sprintf("%d rules", n)
}

func joinNames(rules []client.LuxRule, f func(client.LuxRule) string) string {
	parts := make([]string, len(rules))
	for i, r := range rules {
		parts[i] = f(r)
	}
	return strings.Join(parts, ", ")
}

func statusRow(r client.LuxRule) []string {
	confirmed := "no"
	if r.Confirmed {
		confirmed = "yes"
	}
	asOf, reason := output.HumanTimeStrOr(r.Trust.AttestedUntil, "-"), ""
	switch {
	case r.Business.State == "unknown":
		reason = businessWords(r.Business.Reason)
	case len(r.Trust.Reasons) > 0:
		reason = reasonWords(r.Trust.Reasons[0])
	case len(r.Trust.Accepted) > 0:
		reason = acceptedWords(r.Trust.Accepted[0])
	}
	return []string{ruleName(r), r.Business.State, r.Trust.State, confirmed, asOf, reason}
}

// printPaths lists, for one rule, every shown trust reason and the path from the rule down to its source, then what its
// sources accept.
func printPaths(out io.Writer, r client.LuxRule) {
	fmt.Fprintf(out, "\n%s\n", ruleName(r))
	if len(r.Trust.Reasons) == 0 {
		fmt.Fprintln(out, "  no trust reason: every source attests this result")
	}
	for _, reason := range r.Trust.Reasons {
		printPath(out, reasonWords(reason), reason.Path)
	}
	if r.Trust.Omitted > 0 {
		fmt.Fprintf(out, "  and %d more not shown\n", r.Trust.Omitted)
	}
	for _, accepted := range r.Trust.Accepted {
		printPath(out, acceptedWords(accepted), accepted.Path)
	}
}

func printPath(out io.Writer, words string, path []string) {
	fmt.Fprintf(out, "  %s\n", words)
	if len(path) > 0 {
		fmt.Fprintf(out, "    path: %s\n", strings.Join(path, " > "))
	}
}

// acceptedWords says what lowers nothing and is told: an older export put back (#2840), or the rows without a key a
// source accepts (#2720), left out of the figure.
func acceptedWords(r client.LuxReason) string {
	if r.Code == "delivery.stepped-back" {
		words := reasonComponent(r) + ": an older export is back"
		if r.Holds == "" || r.Held == "" { // a source the caller may not know keeps its dates
			return words
		}
		return fmt.Sprintf("%s, of %s — it held one of %s", words, output.HumanTimeStr(r.Holds), output.HumanTimeStr(r.Held))
	}
	return reasonComponent(r) + ": " + output.RowCount(r.Count) + " without a key, accepted"
}

// reasonComponent names what a reason is about: "a source" when the caller may not know it.
func reasonComponent(r client.LuxReason) string {
	if r.Component == "" {
		return "a source"
	}
	return shortComponent(r.Component)
}

// shortComponent is a component id without its prefix: endpoint:accounting/default is accounting/default.
func shortComponent(id string) string {
	if _, rest, ok := strings.Cut(id, ":"); ok {
		return rest
	}
	return id
}

// businessWords is a business reason code in words; a code this client does not know prints itself.
func businessWords(code string) string {
	switch code {
	case "result.none":
		return "not computed yet"
	case "value.unknown":
		return "no value"
	case "policy.invalid":
		return "the rule no longer fits its metric"
	case "evaluation.error":
		return "could not be evaluated"
	}
	return code
}

// reasonWords is a trust reason in words: what happened, then the gesture where only a hand ends it. A reason whose source the caller may not know has no component: "a source".
func reasonWords(r client.LuxReason) string {
	c := reasonComponent(r)
	switch r.Code {
	case "delivery.missed":
		t, err := time.Parse(time.RFC3339, r.Since)
		if err != nil {
			return c + ": expected delivery not made"
		}
		if r.Zone == "" {
			// a source the reader may not know carries no zone: its hour in UTC, and said so
			return c + ": expected by " + t.UTC().Format("15:04") + " UTC, not delivered"
		}
		loc := time.Local
		if z, err := time.LoadLocation(r.Zone); err == nil {
			loc = z
		}
		return c + ": expected by " + t.In(loc).Format("15:04") + ", not delivered"
	case "expectation.none":
		return c + ": no expected delivery declared"
	case "delivery.suspended":
		return c + ": expected delivery suspended"
	case "delivery.unchecked":
		return c + ": deadline passed, not judged yet"
	case "attestation.none":
		// on a metric, its result has no date: not computed, a rule that no longer fits it, or nothing beneath attested
		if strings.HasPrefix(r.Component, "metric:") {
			return c + ": no date for its data"
		}
		return c + ": never attested"
	case "result.behind":
		// any change beneath the result (data, a coverage, a joined metric or its definition): the words name none
		return c + ": result needs recomputing"
	case "result.unproven":
		return "computed by an older hub — wait for the next computation"
	case "attestation.depth":
		return c + ": joined too deep to follow"
	case "run.failed":
		return c + ": last run failed"
	case "run.partial":
		return c + ": last run incomplete"
	case "run.cancelled":
		return c + ": last run cancelled"
	case "content.rows-lost":
		return c + ": rows in the dead letters — recover them before marking them replayed, or accept the loss and discard them"
	case "content.encoding-unproven":
		return c + ": encoding guessed — declare it, then read the file again"
	case "content.cells-lost":
		return c + ": values lost in a run — read the source again whole, or accept the loss"
	case "content.rows-without-key":
		if r.Count > 0 {
			return c + ": " + output.RowCount(r.Count) + " without a key, left out"
		}
		return c + ": rows without a key, left out"
	case "content.units-unknown":
		if r.Column != "" && r.Count > 0 {
			return c + ": " + output.RowCount(r.Count) + " with a unit the hub does not know in " + output.Cell(r.Column)
		}
		return c + ": values in a unit the hub does not know"
	case "metric.computation-failed":
		// raised whether or not an older result is served: the first computation may have failed too
		return c + ": last computation failed"
	case "evaluation.error":
		return "could not be evaluated"
	}
	return r.Code
}

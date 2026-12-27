package cli

import (
	"fmt"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/spf13/cobra"
)

// The list views abbreviate ids to 8 characters through shortID — and unlike truncate, which
// appends "…", shortID leaves no mark that anything was cut. So an operator copies what the ID
// column showed and hands it back to `get`/`discard`/`replayed`, where the hub binds
// @PathParam("id") UUID and cannot parse it. What the tool displays has to be what it accepts.
//
// An exact id always wins, so a full UUID never pays for a lookup that could go stale.
func resolveIDPrefix(kind, listCmd string, ids []string, arg string) (string, error) {
	var hits []string
	for _, id := range ids {
		if id == arg {
			return id, nil
		}
		if strings.HasPrefix(id, arg) {
			hits = append(hits, id)
		}
	}
	switch len(hits) {
	case 1:
		return hits[0], nil
	case 0:
		return "", fmt.Errorf("no %s matches %q — `%s -o yaml` shows the ids in full", kind, arg, listCmd)
	default:
		return "", fmt.Errorf("%q matches %d %ss — use more characters", arg, len(hits), kind)
	}
}

// refuseBlankID refuses an id that is empty or only spaces, most often a shell variable that is not set, before any
// call: "" begins every id, so it named the one entry of a list of one (#2707).
func refuseBlankID(kind, arg string) error {
	if strings.TrimSpace(arg) == "" {
		return fmt.Errorf("the %s ID is blank: is a shell variable not set?", kind)
	}
	return nil
}

// selectorFlag reads a flag that narrows what a command reads or changes. Given blank, it is refused: read as absent,
// it would widen the command to everything it was meant to leave out (#2707).
func selectorFlag(cmd *cobra.Command, name string) (string, error) {
	value, _ := cmd.Flags().GetString(name)
	if cmd.Flags().Changed(name) && strings.TrimSpace(value) == "" {
		return "", fmt.Errorf("--%s is blank: name one, or leave the flag out (is a shell variable not set?)", name)
	}
	return value, nil
}

// resolveDlqID turns an abbreviated dead-letter id back into the one the API needs.
//
// The filters matter: an operator copies from `lm dlq list --run X`, so resolution has to run
// against the list they actually saw. Against the unfiltered set the same 8 characters could be
// ambiguous — or worse, unique but a DIFFERENT entry.
func resolveDlqID(c *client.Client, sel client.DlqSelection, arg string) (string, error) {
	if err := refuseBlankID("dead letter", arg); err != nil {
		return "", err
	}
	if len(arg) == uuidLen {
		return arg, nil
	}
	items, err := c.DlqList(sel, client.DlqPageCap)
	if err != nil {
		return "", err
	}
	ids := make([]string, 0, len(items))
	for _, d := range items {
		ids = append(ids, d.ID)
	}
	return resolveIDPrefix("dead letter", "lm dlq list", ids, arg)
}

// resolveRunID turns an abbreviated run id back into the one the API needs.
func resolveRunID(c *client.Client, arg string) (string, error) {
	if err := refuseBlankID("run", arg); err != nil {
		return "", err
	}
	if len(arg) == uuidLen {
		return arg, nil
	}
	runs, err := c.RunList("", "", client.RunsPageCap)
	if err != nil {
		return "", err
	}
	ids := make([]string, 0, len(runs))
	for _, r := range runs {
		ids = append(ids, r.ID)
	}
	return resolveIDPrefix("run", "lm run list", ids, arg)
}

const (
	uuidLen = 36
)

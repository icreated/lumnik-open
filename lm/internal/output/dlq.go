package output

import (
	"fmt"

	"github.com/icreated/lumnik-open/lm/internal/types"
)

// DlqResolution says how a dead letter was closed — by which run, when and by whom — or that it is still open: one line
// for `lm dlq get` and the TUI's :dlq describe (#1375, #2570). The person is named in the words an accepted loss uses.
func DlqResolution(dl types.DeadLetter) string {
	if dl.Resolution == "" {
		return "open"
	}
	line := dl.Resolution
	if dl.ResolvedRunID != "" {
		line += " by run " + dl.ResolvedRunID
	}
	if dl.ResolvedAt != nil { // absent on hubs older than #1375
		line += ", " + HumanTime(dl.ResolvedAt)
	}
	if dl.ResolvedBy != nil { // absent on hubs older than #2570
		line += fmt.Sprintf(" by user %d", *dl.ResolvedBy)
	}
	return line
}

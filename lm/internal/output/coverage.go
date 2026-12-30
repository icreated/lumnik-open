package output

import "github.com/icreated/lumnik-open/lm/internal/types"

// Coverage is how far a run's source is known: the date of the newest file it read to its end, empty when it read
// nothing new. An older export put back names the date it took the table back from (#2840).
func Coverage(r types.Run) string {
	covered := HumanTime(r.SourceCoverageAt)
	if r.CoverageStepBackFrom == nil {
		return covered
	}
	return covered + " (back from " + HumanTime(r.CoverageStepBackFrom) + ")"
}

package output

import (
	"testing"
	"time"

	"github.com/icreated/lumnik-open/lm/internal/types"
)

func TestCoverage(t *testing.T) {
	old := time.Date(2026, 12, 28, 5, 30, 0, 0, time.Local)
	today := time.Date(2026, 12, 29, 5, 30, 0, 0, time.Local)
	for want, run := range map[string]types.Run{
		"":                 {},
		"2026-12-29 05:30": {SourceCoverageAt: &today},
		"2026-12-28 05:30 (back from 2026-12-29 05:30)": {SourceCoverageAt: &old, CoverageStepBackFrom: &today},
	} {
		if got := Coverage(run); got != want {
			t.Errorf("Coverage = %q, want %q", got, want)
		}
	}
}

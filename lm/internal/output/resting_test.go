package output

import (
	"testing"
	"time"
)

func TestWaiting(t *testing.T) {
	since := time.Date(2026, 10, 1, 14, 2, 0, 0, time.Local)
	dropped := since.AddDate(0, 0, 90)
	none, some := int64(0), int64(12)
	for _, c := range []struct {
		n              *int64
		since, dropped *time.Time
		want           string
	}{
		{nil, nil, nil, "—"},
		{&none, nil, nil, "0"},
		{&some, &since, nil, "12 since 2026-10-01 14:02"},
		{&some, &since, &dropped, "12 since 2026-10-01 14:02, dropped from 2026-12-30 14:02"},
	} {
		if got := Waiting(c.n, c.since, c.dropped); got != c.want {
			t.Errorf("got %q, want %q", got, c.want)
		}
	}
}

package output

import (
	"strconv"
	"time"
)

// Resting is what an integration's « enabled » is followed by while its target rests (#2742): it did not answer several
// times in a row, and nothing is sent to it before that time. Empty when it does not rest.
func Resting(until *time.Time) string {
	if until == nil {
		return ""
	}
	return ", resting until " + until.Local().Format("15:04:05")
}

// Waiting is an integration's queue (#2742): how many deliveries wait, since when the oldest, and when it is dropped
// unsent, so that switching on an integration that slept for weeks surprises nobody. « — » from an older hub.
func Waiting(n *int64, since, droppedAt *time.Time) string {
	switch {
	case n == nil:
		return "—"
	case *n == 0:
		return "0"
	case droppedAt == nil:
		return strconv.FormatInt(*n, 10) + " since " + HumanTime(since)
	}
	return strconv.FormatInt(*n, 10) + " since " + HumanTime(since) + ", dropped from " + HumanTime(droppedAt)
}

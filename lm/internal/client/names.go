package client

import (
	"errors"
	"fmt"
	"strings"
)

// CheckName refuses a name no manifest of that kind is ever stored under — empty, blank, or starting or ending with
// whitespace — before any request. kind names it in the refusal ("export", "metric"). Exported for a command that must
// refuse a name before it has a client (lm status --check).
func CheckName(kind, name string) error {
	if strings.TrimSpace(name) == "" {
		return errors.New(kind + " name must not be empty or blank")
	}
	if name != strings.TrimSpace(name) {
		return fmt.Errorf("%s name %q must not start or end with whitespace", kind, name)
	}
	return nil
}

package resources

import (
	"testing"

	"github.com/gdamore/tcell/v2"
)

// tcell makes a key of its own of Ctrl+letter alone: with Shift or Alt too, the event stays a rune (#2851).
func TestTyped(t *testing.T) {
	for _, c := range []struct {
		name string
		key  tcell.Key
		ch   rune
		mod  tcell.ModMask
		want rune
	}{
		{"a letter", tcell.KeyRune, 'r', tcell.ModNone, 'r'},
		{"a capital", tcell.KeyRune, 'R', tcell.ModShift, 'R'},
		{"a letter after Esc, read as Alt", tcell.KeyRune, 'r', tcell.ModAlt, 'r'},
		{"Ctrl", tcell.KeyCtrlR, 0, tcell.ModCtrl, 0},
		{"Ctrl, given as a rune", tcell.KeyRune, 'r', tcell.ModCtrl, 0},
		{"Ctrl+Shift", tcell.KeyRune, 'R', tcell.ModCtrl | tcell.ModShift, 0},
		{"Ctrl+Shift, the letter small", tcell.KeyRune, 'r', tcell.ModCtrl | tcell.ModShift, 0},
		{"Ctrl on a sign", tcell.KeyRune, '/', tcell.ModCtrl, 0},
		{"another key", tcell.KeyEnter, 0, tcell.ModNone, 0},
	} {
		if got := Typed(tcell.NewEventKey(c.key, c.ch, c.mod)); got != c.want {
			t.Errorf("%s: %q, want %q", c.name, got, c.want)
		}
	}
}

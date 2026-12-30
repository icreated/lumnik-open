package resources

import "github.com/gdamore/tcell/v2"

// Typed is the character ev types, 0 for any other key. tcell gives a Ctrl+letter its letter as a rune (since 2.13), and
// ^R is not r (#2851): every key handler reads the character here, never ev.Rune(). Ctrl+Shift+R even stays a KeyRune,
// so the modifier is read too; AltGr, which Windows sends as Ctrl+Alt, reaches us with no modifier.
func Typed(ev *tcell.EventKey) rune {
	if ev.Key() != tcell.KeyRune || ev.Modifiers()&tcell.ModCtrl != 0 {
		return 0
	}
	return ev.Rune()
}

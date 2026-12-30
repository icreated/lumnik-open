package tui

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/gdamore/tcell/v2"
	"github.com/rivo/tview"
)

// tcell gives a Ctrl+letter the letter as its rune (since 2.13): ^R is not r, ^D is not d (#2851). The global
// keys took both before the page, whose gestures they are.
func TestGlobalKeys_leaveCtrlLettersToThePage(t *testing.T) {
	a := runningApp(t, "http://127.0.0.1:0")
	for _, key := range []tcell.Key{tcell.KeyCtrlR, tcell.KeyCtrlD, tcell.KeyCtrlY, tcell.KeyCtrlQ} {
		ev := tcell.NewEventKey(key, 0, tcell.ModCtrl)
		var passed *tcell.EventKey
		if !onLoop(a, 2*time.Second, func() { passed = a.tv.GetInputCapture()(ev) }) {
			t.Fatal("the event loop never took the key")
		}
		if passed == nil {
			t.Errorf("%s was taken by the global keys", ev.Name())
		}
	}
}

// The letter alone still answers.
func TestGlobalKeys_takeTheBareLetter(t *testing.T) {
	a := runningApp(t, "http://127.0.0.1:0")
	for _, r := range "rdy" {
		ev := tcell.NewEventKey(tcell.KeyRune, r, tcell.ModNone)
		passed := ev
		if !onLoop(a, 2*time.Second, func() { passed = a.tv.GetInputCapture()(ev) }) {
			t.Fatal("the event loop never took the key")
		}
		if passed != nil {
			t.Errorf("%q is a global key", r)
		}
	}
}

// An overlay keeps its keys, ^Q with them: only q quits from under it.
func TestGlobalKeys_ctrlQUnderAnOverlayDoesNotQuit(t *testing.T) {
	a := runningApp(t, "http://127.0.0.1:0")
	ev := tcell.NewEventKey(tcell.KeyCtrlQ, 0, tcell.ModCtrl)
	var passed *tcell.EventKey
	if !onLoop(a, 2*time.Second, func() {
		a.showHelp()
		passed = a.tv.GetInputCapture()(ev)
	}) {
		t.Fatal("the event loop never took the key")
	}
	if passed == nil {
		t.Error("^Q quit from under the help")
	}
}

// ^R on :sources runs the connector: the key goes through the global capture, then the page.
func TestCtrlR_runsTheSelectedSource(t *testing.T) {
	hit := make(chan string, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodGet {
			_, _ = w.Write([]byte(`[{"id":"c1","name":"orders","enabled":true}]`))
			return
		}
		select {
		case hit <- r.Method + " " + r.URL.Path:
		default:
		}
		_, _ = w.Write([]byte(`{}`))
	}))
	t.Cleanup(srv.Close)
	a := runningApp(t, srv.URL)
	if !onLoop(a, 2*time.Second, func() { a.switchTo("sources") }) {
		t.Fatal("the event loop never started")
	}
	waitOnLoop(t, a, "the sources to render", func() bool {
		return a.sourcesPage.View().(*tview.Table).GetRowCount() > 1
	})
	onLoop(a, time.Second, func() {
		a.sourcesPage.View().(*tview.Table).Select(1, 0)
		a.tv.QueueEvent(tcell.NewEventKey(tcell.KeyCtrlR, 0, tcell.ModCtrl))
	})
	select {
	case got := <-hit:
		if got != "POST /api/platform/connectors/c1/run" {
			t.Errorf("^R asked for %s", got)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("^R never reached the hub")
	}
}

// Read as a, ^A acked a decision in :inbox and applied a :view: no handler reads the rune of a key it has not checked.
func TestKeyHandlers_readTypedCharactersOnly(t *testing.T) {
	var files []string
	for _, pattern := range []string{"*.go", "resources/*.go"} {
		found, err := filepath.Glob(pattern)
		if err != nil {
			t.Fatal(err)
		}
		files = append(files, found...)
	}
	for _, f := range files {
		if strings.HasSuffix(f, "_test.go") || f == filepath.Join("resources", "typed.go") {
			continue
		}
		src, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		if strings.Contains(string(src), ".Rune()") {
			t.Errorf("%s reads ev.Rune(): a Ctrl+letter is read as its letter — use resources.Typed(ev)", f)
		}
	}
}

package yamlnumbers

import (
	"testing"
)

// #2706: yaml.v3 decodes the first document and says nothing of the rest, so a payload with more is refused, in the
// hub's words (testdata/values.txt). What the later document holds is not judged.
func TestASecondManifestIsRefusedByItsLine(t *testing.T) {
	another, rest := values(t, "refusal-another")[0], "after the first manifest"+values(t, "refusal-rest")[0]
	for text, want := range map[string]string{
		"code: ok\n---\ncode: b\n":          "line 3" + another,
		"code: ok\n...\n---\n# note\n- a\n": "line 5" + another,
		"code: ok\n---\n---\ncode: b\n":     "line 4" + another,
		"---\ncode: ok\n---\n\"\"\n":        "line 4" + another,
		"code: ok\n---\nkind: [broken\n":    rest,
		"code: ok\n---\n]\n":                rest,
		"{code: ok}\n{code: b}\n":           rest,
		"code: ok\n---\na: b: c\n":          rest,
	} {
		if _, err := Decode([]byte(text)); err == nil || err.Error() != want {
			t.Errorf("%q: err = %v, want %q", text, err, want)
		}
	}
}

func TestOneManifestPassesWhateverMarksItsEnds(t *testing.T) {
	for _, text := range []string{"---\ncode: ok\n", "code: ok\n---\n", "code: ok\n...\n",
		"code: ok\n---\n\n# the end\n", "# head\n---\ncode: ok\n...\n# the end\n", "code: ok\n---\n---\n"} {
		got, err := Decode([]byte(text))
		if err != nil || got["code"] != "ok" {
			t.Errorf("%q: got %v, %v", text, got, err)
		}
	}
}

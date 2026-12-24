package yamlnumbers

import (
	"bufio"
	"os"
	"strings"
	"testing"
)

// values reads testdata/values.txt, the list the hub's HubYamlTest reads too: the two doors judge the same values.
func values(t *testing.T, verdict string) []string {
	t.Helper()
	f, err := os.Open("testdata/values.txt")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	var out []string
	for s := bufio.NewScanner(f); s.Scan(); {
		if v, ok := strings.CutPrefix(s.Text(), verdict+" "); ok {
			out = append(out, v)
		}
	}
	if len(out) == 0 {
		t.Fatalf("no %q line in testdata/values.txt", verdict)
	}
	return out
}

// refusal is what a refusal says after a value's line and key, as testdata/values.txt holds it for both suites.
func refusal(t *testing.T) string {
	return values(t, "refusal")[0]
}

// Refused by line and key, in the same words for every value: an unquoted value may be a secret.
func TestRefusesAValueTheReadersReadApart(t *testing.T) {
	for _, value := range values(t, "refuse") {
		err := Refuse([]byte("kind: Connector\nspec:\n  where:\n    code: " + value + "\n"))
		if err == nil {
			t.Errorf("%s: not refused", value)
			continue
		}
		if want := "line 4, spec.where.code" + refusal(t); err.Error() != want {
			t.Errorf("%s: %q, want %q", value, err, want)
		}
	}
}

func TestAValueReadTheSameEverywherePasses(t *testing.T) {
	for _, value := range append(values(t, "pass"), "|\n    010") {
		if err := Refuse([]byte("spec:\n  code: " + value + "\n")); err != nil {
			t.Errorf("%s: refused: %v", value, err)
		}
	}
}

func TestAListItemIsNamedByItsIndexAnAliasKeyByAStarAndAPlainKeyIsNotJudged(t *testing.T) {
	err := Refuse([]byte("010: a\nk: &k b\nlist:\n  - 1\n  - [2, 08]\nm:\n  *k : 010\n"))
	if err == nil || !strings.Contains(err.Error(), "line 5, list[1][1]"+refusal(t)) ||
		!strings.Contains(err.Error(), "line 7, m.*"+refusal(t)) || strings.Contains(err.Error(), "line 1,") {
		t.Fatalf("got %v", err)
	}
}

// yaml.v3 decodes the first document and no further, as the callers' decode does: a later one neither hides the
// first's numbers nor refuses it for its own.
func TestOnlyTheDocumentTheDecoderReadsIsJudged(t *testing.T) {
	err := Refuse([]byte("code: 010\n---\n: bad: [\n"))
	if err == nil || !strings.Contains(err.Error(), "line 1, code"+refusal(t)) {
		t.Errorf("a malformed later document: got %v", err)
	}
	if err := Refuse([]byte("code: ok\n---\ncode: 010\n")); err != nil {
		t.Errorf("a later document judged the first: %v", err)
	}
}

func TestEverySuchValueIsNamed(t *testing.T) {
	err := Refuse([]byte("a: 010\nb: ok\nc: True\n"))
	if err == nil || !strings.Contains(err.Error(), "line 1, a"+refusal(t)) ||
		!strings.Contains(err.Error(), "line 3, c"+refusal(t)) {
		t.Fatalf("got %v", err)
	}
}

func TestTwentyValuesAreNamedAndTheRestCounted(t *testing.T) {
	err := Refuse([]byte("l: [" + strings.Repeat("010, ", 20) + "010]\n"))
	if err == nil || !strings.Contains(err.Error(), "l[19]"+refusal(t)) ||
		strings.Contains(err.Error(), "l[20]") || !strings.HasSuffix(err.Error(), "; and 1 more") {
		t.Fatalf("got %v", err)
	}
}

// A text that is no YAML is the caller's decode to refuse, in its own words.
func TestAMalformedTextIsLeftToTheDecoder(t *testing.T) {
	if err := Refuse([]byte("a: [1,\n")); err != nil {
		t.Fatalf("got %v", err)
	}
}

// An unquoted secret is not echoed back: the refusal says where it sits, never what it holds.
func TestARefusedValueIsNeverEchoed(t *testing.T) {
	err := Refuse([]byte("spec:\n  token: 0x5EC12E7\n  pin: 04711\n"))
	if err == nil || !strings.Contains(err.Error(), "line 2, spec.token"+refusal(t)) ||
		!strings.Contains(err.Error(), "line 3, spec.pin"+refusal(t)) ||
		strings.Contains(err.Error(), "5EC12E7") || strings.Contains(err.Error(), "4711") {
		t.Fatalf("got %v", err)
	}
}

// #2618: an alias reads as its anchor's name at the hub and as the anchored value here: refused wherever it stands.
func TestAnAliasIsRefusedAsAValueAnItemAndAKey(t *testing.T) {
	alias := values(t, "refusal-alias")[0]
	err := Refuse([]byte("a: &x foo\nb: *x\nlist:\n  - *x\nm:\n  *x : 1\n"))
	want := "line 2, b" + alias + "; line 4, list[0]" + alias + "; line 6, m.*" + alias
	if err == nil || err.Error() != want {
		t.Fatalf("got %v\nwant %s", err, want)
	}
}

// #2618: yaml.v3 cannot read an alias whose anchor is not defined before it, and says so naming the anchor, with no
// line. The hub refuses it by its line, as any alias; here the words name neither.
func TestAnAliasWithNoAnchorBeforeItIsRefusedWithoutItsName(t *testing.T) {
	for _, doc := range []string{"a: 1\nb: *private_name\n", "a: *private_name\nb: &private_name 1\n"} {
		err := Refuse([]byte(doc))
		if err == nil || err.Error() != unknownAnchorWords || strings.Contains(err.Error(), "private_name") {
			t.Errorf("%q: got %v", doc, err)
		}
	}
}

// #2618: an unquoted << is a key at the hub and a merge here: refused; quoted, it is a key everywhere.
func TestAnUnquotedMergeKeyIsRefusedAndAQuotedOnePasses(t *testing.T) {
	err := Refuse([]byte("a: 1\n<<: {b: x}\n"))
	if want := "line 2, <<" + values(t, "refusal-merge")[0]; err == nil || err.Error() != want {
		t.Fatalf("got %v\nwant %s", err, want)
	}
	if err := Refuse([]byte("a: 1\n\"<<\": {b: x}\n")); err != nil {
		t.Fatalf("a quoted << refused: %v", err)
	}
}

// #2618: the shared structural cases, read by the hub's suite too: an alias and a << yaml.v3 merges are refused; an
// anchor alone, a quoted << and a !!merge tag on another key pass.
func TestAStructureTheReadersReadApartIsRefused(t *testing.T) {
	words := map[string]string{"value": values(t, "refusal")[0], "alias": values(t, "refusal-alias")[0],
		"merge": values(t, "refusal-merge")[0]}
	for _, line := range values(t, "refuse-doc") {
		doc, refused, _ := strings.Cut(line, " => ")
		var want []string
		for _, each := range strings.Fields(refused) {
			f := strings.Split(each, ",")
			want = append(want, "line "+f[0]+", "+f[1]+words[f[2]])
		}
		err := Refuse([]byte(strings.ReplaceAll(doc, `\n`, "\n")))
		if err == nil || err.Error() != strings.Join(want, "; ") {
			t.Errorf("%q: got %v\nwant %s", doc, err, strings.Join(want, "; "))
		}
	}
	for _, doc := range values(t, "pass-doc") {
		if err := Refuse([]byte(strings.ReplaceAll(doc, `\n`, "\n"))); err != nil {
			t.Errorf("%q: refused: %v", doc, err)
		}
	}
}

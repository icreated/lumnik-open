package yamlnumbers

import (
	"encoding/json"
	"strings"
	"testing"
)

// #2616: lm sends what the hub reads at its own doors. yaml.v3 alone would send a date as a UTC timestamp, an integer
// past 64 bits as a rounded float and a float past a double as text.
func TestDecodeKeepsTheWrittenText(t *testing.T) {
	for doc, want := range map[string]string{
		"since: 2026-12-21":               `{"since":"2026-12-21"}`,
		"at: 2026-12-21 10:30:00":         `{"at":"2026-12-21 10:30:00"}`,
		"at: 2026-12-21T10:30:00Z":        `{"at":"2026-12-21T10:30:00Z"}`,
		"at: !!timestamp 2026-12-21":      `{"at":"2026-12-21"}`,
		"n: 18446744073709551616":         `{"n":18446744073709551616}`,
		"n: -9223372036854775809":         `{"n":-9223372036854775809}`,
		"n: 1e309":                        `{"n":1e309}`,
		"n: 12":                           `{"n":12}`,
		"n: 12.50":                        `{"n":12.5}`,
		"n: 1.":                           `{"n":1}`,
		"n: 1.e5":                         `{"n":100000}`,
		"n: 1e+06":                        `{"n":1000000}`,
		"n: 1.e309":                       `{"n":1.0e309}`,
		"t: !!float 12":                   `{"t":12.0}`,
		"t: !!int 010":                    `{"t":8}`,
		"t: !!int 18446744073709551616":   `{"t":18446744073709551616}`,
		"t: !!int -9223372036854775809":   `{"t":-9223372036854775809}`,
		"t: !!float 1e309":                `{"t":1e309}`,
		"t: !!float 18446744073709551616": `{"t":18446744073709551616.0}`,
		"t: !!float 9223372036854775808":  `{"t":9223372036854775808.0}`,
		"t: !!float 18446744073709551615": `{"t":18446744073709551615.0}`,
		"t: !!str 12":                     `{"t":"12"}`,
		"s: \"2026-12-21\"":               `{"s":"2026-12-21"}`,
		"b: true":                         `{"b":true}`,
		"z: null":                         `{"z":null}`,
		"k: {1: x, 08: y, ~: z}":          `{"k":{"08":"y","1":"x","~":"z"}}`,
		"l: [2026-12-21, 1, [a]]":         `{"l":["2026-12-21",1,["a"]]}`,
		"a: &x foo":                       `{"a":"foo"}`,
		"first: 1\n---\nsecond: 2":        `{"first":1}`,
	} {
		payload, err := Decode([]byte(doc))
		if err != nil {
			t.Errorf("%q: %v", doc, err)
			continue
		}
		if got, _ := json.Marshal(payload); string(got) != want {
			t.Errorf("%q: sent %s, want %s", doc, got, want)
		}
	}
}

// An integer past a double is sent as written; under !!float, written as a float: the hub reads it as Infinity at its
// YAML door, and its JSON door reads a float the same, never an integer.
func TestDecodeSendsAnIntegerPastADoubleAsTheHubReadsItsTag(t *testing.T) {
	huge := "1" + strings.Repeat("0", 309)
	for doc, want := range map[string]string{
		"n: " + huge:               `{"n":` + huge + `}`,
		"n: !!int " + huge:         `{"n":` + huge + `}`,
		"n: !!float " + huge:       `{"n":` + huge + `.0}`,
		"n: !!float " + huge + ".": `{"n":` + huge + `.0}`,
	} {
		payload, err := Decode([]byte(doc))
		if got, _ := json.Marshal(payload); err != nil || string(got) != want {
			t.Errorf("%.20q…: sent %.40s…, %v", doc, got, err)
		}
	}
}

// #2616: under its tag, a number past what yaml.v3 holds is read as the hub reads it, measured on Jackson 2 and 3:
// !!int drops every _, takes a sign, and reads decimal, 0x, 0b, or octal led by a zero; !!float is a decimal number
// once its _ are dropped. Each goes out in JSON's form.
func TestDecodeSendsATaggedNumberInJSONsFormAsTheHubReadsIt(t *testing.T) {
	for doc, want := range map[string]string{
		"n: !!int +18446744073709551616":         `{"n":18446744073709551616}`,
		"n: !!int 18_446_744_073_709_551_616":    `{"n":18446744073709551616}`,
		"n: !!int -_18446744073709551616":        `{"n":-18446744073709551616}`,
		"n: !!int 0x10000000000000000":           `{"n":18446744073709551616}`,
		"n: !!int -0X1_0000_0000_0000_0000":      `{"n":-18446744073709551616}`,
		"n: !!int 0b1" + strings.Repeat("0", 64): `{"n":18446744073709551616}`,
		"n: !!int 02000000000000000000000":       `{"n":18446744073709551616}`,
		"n: !!int 0x-10000000000000000":          `{"n":-18446744073709551616}`,
		"n: !!int -0x-10000000000000000":         `{"n":18446744073709551616}`,
		"n: !!int +0x-5":                         `{"n":-5}`,
		"n: !!int -0b-1":                         `{"n":1}`,
		"n: !!float +1e309":                      `{"n":1e309}`,
		"n: !!float .5e310":                      `{"n":0.5e310}`,
		"n: !!float -.5e310":                     `{"n":-0.5e310}`,
		"n: !!float 1_0e3_09":                    `{"n":10e309}`,
		"n: !!float 001e309":                     `{"n":1e309}`,
		"n: !!float ._5":                         `{"n":0.5}`,
		"n: !!float _1.5":                        `{"n":1.5}`,
		"n: !!float -0":                          `{"n":-0.0}`,
		"n: !!float -1e-400":                     `{"n":-1e-400}`,
	} {
		payload, err := Decode([]byte(doc))
		if got, _ := json.Marshal(payload); err != nil || string(got) != want {
			t.Errorf("%q: sent %s, want %s (%v)", doc, got, want, err)
		}
	}
}

// The hub reads no number longer than 1000 characters, measured: its YAML door counts the text without its _, its
// JSON door the digits of what is sent (a float's whole, fraction and exponent). Past either, the number is refused by
// its line, never sent to fail there with none: 1000 ones under !!float pass the YAML door, but go out as 1001 digits.
func TestDecodeRefusesANumberLongerThanTheHubReads(t *testing.T) {
	d1000 := "1" + strings.Repeat("0", 999)
	for doc, sent := range map[string]bool{
		"n: " + d1000:                            true,
		"n: " + d1000 + "0":                      false,
		"n: -" + d1000:                           false,
		"n: 0." + strings.Repeat("0", 998) + "1": false,
		"n: !!int " + strings.Join(strings.SplitAfter(d1000, "0"), "_"): true,
		"n: !!int -" + d1000:                      false,
		"n: !!int 0x" + strings.Repeat("f", 900):  false, // 1084 decimal digits
		"n: !!int 0b" + strings.Repeat("1", 1000): true,  // the hub counts the digits after 0x or 0b
		"n: !!int 0b" + strings.Repeat("1", 1001): false,
		"n: !!int -0" + strings.Repeat("7", 1000): true, // octal: after its sign and first 0
		"n: !!int 0" + strings.Repeat("7", 1001):  false,
		"n: !!int +" + d1000:                      false, // decimal: with its sign
		"n: !!float " + d1000[1:]:                 true,
		"n: !!float " + strings.Repeat("1", 1000): false,
		"n: !!float +" + d1000:                    false,
	} {
		_, err := Decode([]byte(doc))
		if sent && err != nil || !sent && (err == nil ||
			err.Error() != "line 1: this number is longer than the hub reads, 1000 characters: quote it to keep it as text") {
			t.Errorf("%.30q…: %v", doc, err)
		}
	}
}

// What Refuse names, Decode refuses first, in the hub's words: an alias never reaches the walk, which would expand it.
func TestDecodeRefusesWhatTheReadersReadApart(t *testing.T) {
	_, err := Decode([]byte("a: &x foo\nb: *x"))
	if err == nil || err.Error() != "line 2, b: "+aliasWords {
		t.Fatalf("got %v", err)
	}
	if _, err := Decode([]byte("a: *private_name")); err == nil || err.Error() != unknownAnchorWords {
		t.Fatalf("got %v", err)
	}
}

// A value that does not fit its tag is refused by its line, never echoed: the hub reads !!int 12.5 as text, never as
// the number 12.5, and !!int 1e309 the same. yaml.v3's own words would quote the value. What only Java reads as a
// number — a hex float, a d or f suffix — is no YAML number form: refused too.
func TestDecodeRefusesAValueThatDoesNotFitItsTag(t *testing.T) {
	for _, doc := range []string{"a: 1\nt: !!int 12.5", "a: 1\nt: !!int 1e309", "a: 1\nt: !!bool yes",
		"a: 1\nt: !!int 00018446744073709551616", "a: 1\nt: !!int 0x", "a: 1\nt: !!float 0x1p3",
		"a: 1\nt: !!float Infinity", "a: 1\nt: !!float 1d", "a: 1\nt: !!int --5",
		"a: 1\nt: !!int +-5", "a: 1\nt: !!float .", "a: 1\nt: !!float -e5", "a: 1\nt: !!float 0x10",
		"a: 1\nt: !!float 0o17"} {
		_, err := Decode([]byte(doc))
		if err == nil || err.Error() != "line 2: this value does not fit its tag: drop the tag, or write a value of its type" {
			t.Errorf("%q: got %v", doc, err)
		}
	}
}

// yaml.v3 refuses a key written twice only into a map: the walk refuses it too, by its line.
func TestDecodeRefusesAKeyWrittenTwice(t *testing.T) {
	_, err := Decode([]byte("a: 1\nb:\n  c: 1\n  \"c\": 2\n"))
	if err == nil || err.Error() != "line 4: this key is already written above in the same mapping: keep one" {
		t.Fatalf("got %v", err)
	}
}

// An empty document is sent as nothing, as yaml.v3 decoded it into a map; a list is not a payload.
func TestDecodeSendsAnEmptyDocumentAsNothingAndRefusesAList(t *testing.T) {
	for _, doc := range []string{"", "# nothing\n", "null"} {
		if payload, err := Decode([]byte(doc)); err != nil || payload != nil {
			t.Errorf("%q: %v, %v", doc, payload, err)
		}
	}
	_, err := Decode([]byte("- a\n"))
	if err == nil || err.Error() != "line 1: the document is not a mapping of keys to values" {
		t.Fatalf("got %v", err)
	}
}

// A key the hub cannot read as text is refused by its line, not sent.
func TestDecodeRefusesAKeyThatIsAListOrAMapping(t *testing.T) {
	_, err := Decode([]byte("a: 1\n? [x]\n: 1\n"))
	if err == nil || err.Error() != "line 2: a key that is a list or a mapping cannot be sent: write it as text" {
		t.Fatalf("got %v", err)
	}
}

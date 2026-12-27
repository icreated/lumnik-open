// Package yamlnumbers refuses an unquoted YAML value that the hub today, the hub on Jackson 3 and lm read apart
// (#2594, #2615). yaml.v3 reads 010 as 8 and 08 as 8.0; the hub reads 010 as 8 and 08 as the text "08"; on Jackson 3
// the hub reads both as text, and True or ~ as text too. A door of lm that decodes a payload before sending it — the flat
// connector payload, the TUI's source edit — would otherwise send the hub a value the same text means otherwise at
// the hub's own doors.
package yamlnumbers

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strings"

	"gopkg.in/yaml.v3"
)

// jsonNumber is the hub's HubYaml.JSON_NUMBER: the only form Jackson 3's YAML reads as a number, read the same by the
// three.
var jsonNumber = regexp.MustCompile(`^-?(?:0|[1-9][0-9]*)(?:\.[0-9]*)?(?:[eE][-+]?[0-9]+)?$`)

// number is the hub's HubYaml.NUMBER: a number as yaml.v3 reads one once it has dropped every _, a sign after a
// lower-case 0b or 0o included.
var number = regexp.MustCompile(`^(?:[-+]?(?:0[xX][0-9a-fA-F]+|0[bB][01]+|0[oO][0-7]+` +
	`|(?:\.[0-9]+|[0-9]+(?:\.[0-9]*)?)(?:[eE][-+]?[0-9]+)?)|0b[-+][01]+|0o[-+][0-7]+)$`)

// words is the hub's HubYaml.WORDS: booleans and nulls to the hub today and to lm, text to Jackson 3's YAML.
var words = map[string]bool{
	"True": true, "TRUE": true, "False": true, "FALSE": true, "~": true, "Null": true, "NULL": true,
}

// infNaN is the hub's HubYaml.INF_NAN: a number to yaml.v3, which JSON cannot carry; a parse error to the hub (#2616).
var infNaN = regexp.MustCompile(`^(?:[-+]?\.(?:inf|Inf|INF)|\.(?:nan|NaN|NAN))$`)

// readsApart is the hub's HubYaml.readsApart(String): one of words, infinity or NaN, or a value that starts as a
// number, is one once its _ are dropped, and is not in JSON's form. Both suites read testdata/values.txt.
func readsApart(text string) bool {
	return words[text] || infNaN.MatchString(text) ||
		startsAsNumber(text) && !jsonNumber.MatchString(text) && number.MatchString(strings.ReplaceAll(text, "_", ""))
}

func startsAsNumber(text string) bool {
	return text != "" && strings.ContainsRune("+-.0123456789", rune(text[0]))
}

var (
	octalPrefix = regexp.MustCompile(`^[-+]?0[oO]`)
	readAsOctal = regexp.MustCompile(`^[-+]?0+[1-7][0-7]+$`)
)

// taggedReadsApart is the hub's HubYaml.readsApart(String, String): !!int on a 0o prefix, !!float on infinity, NaN
// or an integer of octal digits with a leading zero, an empty !!null, any !!binary. Every other tagged value reads the
// same in the three.
func taggedReadsApart(tag, text string) bool {
	switch tag {
	case "!!int":
		return octalPrefix.MatchString(text)
	case "!!float":
		return infNaN.MatchString(text) ||
			startsAsNumber(text) && readAsOctal.MatchString(strings.ReplaceAll(text, "_", ""))
	case "!!null":
		return text == ""
	case "!!binary":
		return true
	}
	return false
}

// named is how many values a refusal names, as the hub's: the rest are counted.
const named = 20

// Refuse names, by line and key, what in data's first document — the one yaml.v3 decodes — the hub today, the hub on
// Jackson 3 and yaml.v3 do not read the same: a value, plain or explicitly tagged; an alias, wherever it stands; a
// merge key << (#2618). Each comes with its remedy, in the hub's words; never with what the value holds, which may be
// a secret. Any other key is not judged. nil when there is none, or when data is no YAML: the caller's own decode
// refuses that, in its own words. It decodes no further than a node: an alias is never expanded. An alias with no
// anchor before it stops yaml.v3, which names the anchor and no line: that alias is refused in words that name
// neither.
func Refuse(data []byte) error {
	var doc yaml.Node
	if err := yaml.Unmarshal(data, &doc); err != nil {
		if strings.HasPrefix(err.Error(), "yaml: unknown anchor ") {
			return errors.New(unknownAnchorWords)
		}
		return nil
	}
	return refuse(&doc)
}

// What a refusal says of the text after the first document, as the hub's HubYaml.Form says it (#2706).
const (
	anotherWords = "another manifest starts here after a ---, and only the first one would be read: write one " +
		"manifest per file"
	restWords = "the text from here on is not well-formed, and would not be read: correct it, or write one manifest " +
		"per file"
)

// RefuseMore refuses what follows data's first document: yaml.Unmarshal reads that one and says nothing of the rest
// (#2706). An empty document, which a trailing --- opens, is nothing.
func RefuseMore(data []byte) error {
	dec := yaml.NewDecoder(bytes.NewReader(data))
	for first := true; ; first = false {
		var doc yaml.Node
		err := dec.Decode(&doc)
		switch {
		case errors.Is(err, io.EOF), err != nil && first: // the first one's fault is the caller's to say
			return nil
		case err != nil:
			// no line: yaml.v3's own is one short on some errors, and would name the first manifest
			return errors.New("after the first manifest: " + restWords)
		case first || len(doc.Content) == 0 || emptyValue(doc.Content[0]):
			continue
		}
		return fmt.Errorf("line %d: %s", doc.Content[0].Line, anotherWords)
	}
}

// emptyValue is a value nobody wrote: no tag, no quote, no text.
func emptyValue(n *yaml.Node) bool {
	return n.Kind == yaml.ScalarNode && n.Value == "" && n.Style == 0 && n.Anchor == ""
}

func refuse(doc *yaml.Node) error {
	var found []string
	more := 0
	walk(doc, "", func(line int, path, words string) {
		if len(found) == named {
			more++
			return
		}
		found = append(found, fmt.Sprintf("line %d, %s: %s", line, path, words))
	})
	if len(found) == 0 {
		return nil
	}
	if more > 0 {
		found = append(found, fmt.Sprintf("and %d more", more))
	}
	return errors.New(strings.Join(found, "; "))
}

// What a refusal says after a line and key, as the hub's HubYaml.Form says it: a value (#2594, #2615), an alias or
// an unquoted merge key << (#2618). Both suites read the same words from testdata/values.txt.
const (
	valueWords = "this value is not read the same by every YAML reader lumnik uses: write a typed value as 31, 7, " +
		"0.5, 1, true or null; to keep the spelling, quote it with no tag, for example \"007\""
	// the hub reads an alias as its anchor's name, lm as the anchored value
	aliasWords = "this alias is not read the same by every YAML reader lumnik uses: write the value out in full " +
		"where it is used"
	// yaml.v3 cannot read an alias with no anchor before it, nor say its line; the hub refuses it by its line
	unknownAnchorWords = "an alias names no anchor defined before it: write the value out in full where it is used"
	// the hub keeps an unquoted << as a key, lm merges the mapping it names
	mergeKeyWords = "this merge key is not read the same by every YAML reader lumnik uses: write the merged keys " +
		"out in the mapping"
)

func walk(n *yaml.Node, path string, found func(line int, path, words string)) {
	switch n.Kind {
	case yaml.DocumentNode:
		for _, c := range n.Content {
			walk(c, path, found)
		}
	case yaml.MappingNode:
		for i := 0; i+1 < len(n.Content); i += 2 {
			k := n.Content[i]
			key := keyOf(k)
			if path != "" {
				key = path + "." + key
			}
			switch {
			case k.Kind == yaml.AliasNode:
				found(k.Line, key, aliasWords)
			case k.Kind == yaml.ScalarNode && k.Value == "<<" && k.Tag == "!!merge": // yaml.v3's isMerge, once parsed
				found(k.Line, key, mergeKeyWords)
			case k.Kind == yaml.MappingNode || k.Kind == yaml.SequenceNode: // a complex key, judged as the hub judges it
				walk(k, key, found)
			}
			walk(n.Content[i+1], key, found)
		}
	case yaml.SequenceNode:
		for i, c := range n.Content {
			walk(c, fmt.Sprintf("%s[%d]", path, i), found)
		}
	case yaml.ScalarNode:
		// Style 0 is a plain value yaml.v3 reads by its text: neither quoted, nor a block, nor tagged. An explicit
		// tag is judged by its own rule. yaml.v3 drops the non-specific tag ! from a quoted value (! "010" is "010" to
		// it, as to the hub on Jackson 3), so lm passes what the hub's door refuses: 8 to the hub today.
		if n.Style == 0 && readsApart(n.Value) || n.Style&yaml.TaggedStyle != 0 && taggedReadsApart(n.Tag, n.Value) {
			found(n.Line, path, valueWords)
		}
	case yaml.AliasNode:
		found(n.Line, path, aliasWords)
	}
}

// keyOf names a mapping key: its text, an alias "*" (never its anchor, whose name may say what it holds), a complex
// key "?", as the hub names them.
func keyOf(k *yaml.Node) string {
	switch k.Kind {
	case yaml.ScalarNode:
		return k.Value
	case yaml.AliasNode:
		return "*"
	default:
		return "?"
	}
}

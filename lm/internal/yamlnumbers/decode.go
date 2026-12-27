package yamlnumbers

import (
	"encoding/json"
	"fmt"
	"math/big"
	"regexp"
	"strings"

	"gopkg.in/yaml.v3"
)

// Decode reads data's first document into the payload lm sends, as the hub reads the same text at its own doors
// (#2616). yaml.v3 alone would send a date as a UTC timestamp, an integer past 64 bits as a rounded float and a float
// past a double as text, and a nested key that is not text could not be sent as JSON. Here a date stays the text
// written, those two numbers are sent as written, and a key is its text. What Refuse names is refused first: a value
// the readers read apart, an alias and a merge key never reach the walk.
func Decode(data []byte) (map[string]any, error) {
	var doc yaml.Node
	if err := yaml.Unmarshal(data, &doc); err != nil {
		if refused := Refuse(data); refused != nil { // an alias with no anchor before it, in words that name neither
			return nil, refused
		}
		return nil, err
	}
	if err := RefuseMore(data); err != nil {
		return nil, err
	}
	return DecodeNode(&doc)
}

// DecodeNode is Decode on a document a caller has already parsed, to judge its shape first.
func DecodeNode(doc *yaml.Node) (map[string]any, error) {
	if err := refuse(doc); err != nil {
		return nil, err
	}
	if len(doc.Content) == 0 {
		return nil, nil
	}
	v, err := value(doc.Content[0])
	if err != nil {
		return nil, err
	}
	payload, ok := v.(map[string]any)
	if !ok && v != nil {
		return nil, fmt.Errorf("line %d: the document is not a mapping of keys to values", doc.Content[0].Line)
	}
	return payload, nil
}

func value(n *yaml.Node) (any, error) {
	switch n.Kind {
	case yaml.MappingNode:
		m := make(map[string]any, len(n.Content)/2)
		for i := 0; i+1 < len(n.Content); i += 2 {
			k := n.Content[i]
			if k.Kind != yaml.ScalarNode {
				return nil, fmt.Errorf("line %d: a key that is a list or a mapping cannot be sent: write it as text",
					k.Line)
			}
			if _, twice := m[k.Value]; twice {
				return nil, fmt.Errorf("line %d: this key is already written above in the same mapping: keep one",
					k.Line)
			}
			v, err := value(n.Content[i+1])
			if err != nil {
				return nil, err
			}
			m[k.Value] = v
		}
		return m, nil
	case yaml.SequenceNode:
		l := make([]any, 0, len(n.Content))
		for _, c := range n.Content {
			v, err := value(c)
			if err != nil {
				return nil, err
			}
			l = append(l, v)
		}
		return l, nil
	case yaml.ScalarNode:
		return scalar(n)
	}
	return nil, fmt.Errorf("line %d: an alias cannot be sent", n.Line) // refuse names it first
}

// lostByYAML is a plain number yaml.v3 cannot hold, which the hub reads as written: past 64 bits yaml.v3 reads an
// integer as a float, past a double it reads a number as text. Any other number keeps yaml.v3's reading, as before:
// lm's own YAML writes 1000000 as 1e+06, which goes back as the integer.
func lostByYAML(n *yaml.Node) bool {
	tag := n.ShortTag()
	return tag == "!!str" || tag == "!!float" && !strings.ContainsAny(n.Value, ".eE")
}

// hubNumberLength is the longest number the hub reads, measured: its YAML door counts the text without its _, its
// JSON door the digits of what is sent, a float's whole, fraction and exponent (Jackson's default
// StreamReadConstraints, which the hub keeps). Past either, it reads none, so lm refuses by line rather than send what
// fails there with no line. Both are checked: written in JSON's form, a number may grow (1000 ones under !!float go
// out as 1000 ones and .0).
const hubNumberLength = 1000

// sendable is num once it fits the hub's JSON door, every digit counted: a lone 0 before a dot too, which the door
// does not count, yet no number the YAML door reads is refused for it.
func sendable(n *yaml.Node, num json.Number) (any, error) {
	digits := 0
	for _, c := range num {
		if c >= '0' && c <= '9' {
			digits++
		}
	}
	if digits > hubNumberLength {
		return nil, tooLong(n)
	}
	return num, nil
}

// scalar is a date as its text, a number as the hub reads it, anything else as yaml.v3 reads it. A value that does
// not fit its tag (!!int 12.5, !!bool yes) is refused by its line: yaml.v3's own words would quote it.
func scalar(n *yaml.Node) (any, error) {
	tagged := n.Style&yaml.TaggedStyle != 0
	switch tag := n.ShortTag(); {
	case tag == "!!timestamp":
		return n.Value, nil
	case n.Style == 0 && jsonNumber.MatchString(n.Value):
		return plainNumber(n)
	case tagged && (tag == "!!int" || tag == "!!float"):
		return taggedNumber(n, tag)
	}
	var v any
	if n.Decode(&v) != nil {
		return nil, notItsTag(n)
	}
	return v, nil
}

// plainNumber is a number Refuse let through in JSON's form only: yaml.v3's reading where it holds it, else as written.
func plainNumber(n *yaml.Node) (any, error) {
	if len(n.Value) > hubNumberLength {
		return nil, tooLong(n)
	}
	if lostByYAML(n) {
		num, _ := asJSON(n.Value, false)
		return sendable(n, num)
	}
	var v any
	return v, n.Decode(&v)
}

// taggedNumber reads a number under its tag as the hub reads it, measured on Jackson 2 and 3, its _ dropped as the
// hub drops them: !!int through hubInt, !!float as written in JSON's form, which the hub's JSON door reads as the
// double its YAML door reads, Infinity past one.
func taggedNumber(n *yaml.Node, tag string) (any, error) {
	text := strings.ReplaceAll(n.Value, "_", "")
	length, read := hubIntLength(text), hubInt
	if tag == "!!float" {
		length, read = len(text), func(text string) (json.Number, bool) { return asJSON(text, true) }
	}
	if length > hubNumberLength { // before any reading: big.Int reads octal in quadratic time
		return nil, tooLong(n)
	}
	num, ok := read(text)
	if !ok {
		return nil, notItsTag(n)
	}
	return sendable(n, num) // 0x past 830 digits once decimal, 1000 ones under !!float once .0
}

func notItsTag(n *yaml.Node) error {
	return fmt.Errorf("line %d: this value does not fit its tag: drop the tag, or write a value of its type", n.Line)
}

func tooLong(n *yaml.Node) error {
	return fmt.Errorf("line %d: this number is longer than the hub reads, %d characters: quote it to keep it as text",
		n.Line, hubNumberLength)
}

// decimalNumber is a decimal number as YAML writes one, its _ dropped: a sign, zeros first, a leading or a trailing
// dot. Java reads more under !!float (0x1p3, 1d, Infinity), which is no YAML number form.
var decimalNumber = regexp.MustCompile(`^[-+]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)(?:[eE][-+]?[0-9]+)?$`)

// asJSON writes a decimal number in JSON's form, the same value: no +, no zeros first, a 0 before a leading dot and
// after a bare one. A float keeps a dot or an exponent, so the hub reads a double. false when text is none.
func asJSON(text string, float bool) (json.Number, bool) {
	if !decimalNumber.MatchString(text) {
		return "", false
	}
	sign, rest := "", text
	if rest[0] == '-' || rest[0] == '+' {
		sign, rest = strings.TrimPrefix(rest[:1], "+"), rest[1:]
	}
	mantissa, exp := rest, ""
	if i := strings.IndexAny(rest, "eE"); i >= 0 {
		mantissa, exp = rest[:i], rest[i:]
	}
	whole, frac, dotted := strings.Cut(mantissa, ".")
	if whole = strings.TrimLeft(whole, "0"); whole == "" {
		whole = "0"
	}
	switch {
	case dotted && frac == "", !dotted && float && exp == "":
		frac = ".0"
	case dotted:
		frac = "." + frac
	}
	return json.Number(sign + whole + frac + exp), true
}

// hubIntLength is an integer's length as the hub's YAML door counts it under !!int, measured: a decimal with its sign,
// 0x and 0b digits after their sign and prefix, octal digits after their sign and first 0.
func hubIntLength(text string) int {
	unsigned := text
	if strings.HasPrefix(text, "-") || strings.HasPrefix(text, "+") {
		unsigned = text[1:]
	}
	switch prefix := strings.ToLower(unsigned[:min(2, len(unsigned))]); {
	case prefix == "0x" || prefix == "0b":
		return len(unsigned) - 2
	case strings.HasPrefix(prefix, "0"):
		return len(unsigned) - 1
	}
	return len(text)
}

// decimalInt is an integer the hub reads as decimal: a zero first is octal to it.
var decimalInt = regexp.MustCompile(`^[1-9][0-9]*$`)

// hubInt reads an integer as the hub's !!int does, its _ dropped: a sign, then decimal (sent as its text, never
// parsed), or 0x, 0b or octal led by a zero, which big.Int reads. After 0x or 0b the digits may carry a sign of
// their own, as Java's BigInteger reads them: -0x-5 is 5.
func hubInt(text string) (json.Number, bool) {
	sign, digits := "", text
	if strings.HasPrefix(digits, "-") || strings.HasPrefix(digits, "+") {
		sign, digits = strings.TrimPrefix(digits[:1], "+"), digits[1:]
	}
	if decimalInt.MatchString(digits) {
		return json.Number(sign + digits), true
	}
	base := 8
	switch strings.ToLower(digits[:min(2, len(digits))]) {
	case "0x":
		base, digits = 16, digits[2:]
	case "0b":
		base, digits = 2, digits[2:]
	default: // octal led by a zero: no sign inside, --5 and +-5 are text to the hub
		if digits == "" || digits[0] == '-' || digits[0] == '+' {
			return "", false
		}
	}
	i, ok := new(big.Int).SetString(digits, base)
	if !ok {
		return "", false
	}
	if sign == "-" {
		i.Neg(i)
	}
	return json.Number(i.String()), true
}

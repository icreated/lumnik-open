package yamlnumbers

import (
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"testing"
)

// decodes is every file of lm that decodes YAML, with why it may: a door that decodes a payload and sends it to the
// hub refuses a value YAML 1.1 and 1.2 read differently first (#2594), with Refuse. A door that sends the raw text
// leaves that to the hub, which refuses the same values at its own doors.
var decodes = map[string]string{
	"internal/cli/manifest.go":            "decodeManifest: the flat connector payload, refused first",
	"internal/config/config.go":           "lm's own config, sent nowhere",
	"internal/output/output.go":           "restyles what lm prints",
	"internal/tui/newkind/flow.go":        "reads the kind only; the raw text goes to the hub",
	"internal/tui/newkind/registry.go":    "lm's compiled-in templates",
	"internal/yamlnumbers/yamlnumbers.go": "the check itself",
	"internal/yamlnumbers/decode.go":      "the payload as the hub reads it, refused first (#2616)",
}

var decoder = regexp.MustCompile(`yaml\.(Unmarshal|NewDecoder)\(`)

func TestEveryYAMLDecoderIsKnown(t *testing.T) {
	var found []string
	for _, dir := range []string{"../../internal", "../../cmd"} {
		err := filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
			if err != nil || d.IsDir() || !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
				return err
			}
			src, err := os.ReadFile(path)
			if err == nil && decoder.Match(src) {
				found = append(found, filepath.ToSlash(strings.TrimPrefix(path, "../../")))
			}
			return err
		})
		if err != nil {
			t.Fatal(err)
		}
	}
	sort.Strings(found)
	for _, f := range found {
		if _, ok := decodes[f]; !ok {
			t.Errorf("%s decodes YAML: if it sends what it decoded to the hub, call yamlnumbers.Refuse first "+
				"(#2594); then list it here with why", f)
		}
	}
	for f := range decodes {
		if !contains(found, f) {
			t.Errorf("%s is listed but decodes no YAML any more: remove it", f)
		}
	}
}

func contains(list []string, s string) bool {
	i := sort.SearchStrings(list, s)
	return i < len(list) && list[i] == s
}

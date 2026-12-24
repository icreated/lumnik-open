package cli

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// The shapes a -f flag actually receives, as a table.
//
// The rule under test is who DECIDES: the YAML parser, never the file name and never a peek at
// the first line. A pre-check on line 1 would be a second judge able to disagree with the one
// that matters — it would reject a manifest opening on a comment, and would wave through a file
// whose first line is fine and whose body is broken, handing back the raw library error anyway.
// So: the parse decides, and the first line is only ever consulted to GUESS what the file is, so
// the message can name the command that would have worked.
func TestDecodeManifest(t *testing.T) {
	cases := []struct {
		name     string
		file     string
		body     string
		wantErr  bool
		contains []string // fragments the error must carry, in the reader's own terms
		absent   []string // …and fragments it must not
	}{
		{
			// The flat payload this command actually takes — no envelope, and it must keep working.
			name: "the flat admin payload decodes",
			file: "c.yaml",
			body: "tenantId: 1\nname: ad_user\ntypeId: csv-file\nenabled: true\n",
		},
		{
			// A real kind: Connector manifest, posted to the endpoint that wants the flat fields:
			// every one lands null — tenantId is a nullable Long — so the insert carries a NULL
			// tenant_id that RLS never matches, and the refusal surfaces as an anonymous 500.
			name:     "a kind: Connector manifest is refused here and sent to the door that opens",
			file:     "acme-ad-user.yml",
			body:     "apiVersion: connectors.lumnik.io/v1\nkind: Connector\nmetadata:\n  name: x\nspec:\n  parser:\n    has_header: true\n",
			wantErr:  true,
			contains: []string{"manifest", "lm apply -f"},
		},
		{
			// #2594: yaml.v3 reads 05432 as the octal 2842 and would send the hub that; the hub, reading the same
			// text at its own doors, refuses it. This door refuses it too, by line and key, before anything is sent.
			name:     "an unquoted 05432 is refused, not sent as 2842",
			file:     "c.yaml",
			body:     "name: ad_user\ntypeId: jdbc-generic\nconfig:\n  port: 05432\n",
			wantErr:  true,
			contains: []string{"c.yaml", "line 4, config.port: this value is not read the same", "quote it"},
			absent:   []string{"05432"}, // never echoed: an unquoted number may be a secret
		},
		{
			// #2618: refused before the decode, so in our words: yaml.v3's decode would stop on this << in its own.
			name:     "a merge key is refused in the hub's words, before yaml.v3 merges or fails on it",
			file:     "c.yaml",
			body:     "name: ad_user\ntypeId: jdbc-generic\nconfig:\n  <<: 1\n",
			wantErr:  true,
			contains: []string{"c.yaml", "line 4, config.<<: this merge key is not read the same"},
			absent:   []string{"map merge"},
		},
		{
			// #2618: yaml.v3 merges an empty mapping into an empty map; the document is not empty, and the hub
			// refuses its merge key by its line.
			name:     "a merge of an empty mapping is refused, not told it is empty",
			file:     "c.yaml",
			body:     "<<: {}\n",
			wantErr:  true,
			contains: []string{"c.yaml", "line 1, <<: this merge key is not read the same"},
			absent:   []string{"it is empty"},
		},
		{
			// #2616: judged on the document, as the map decode judged it: a null document or an empty mapping is
			// empty, a kind that is not text names no envelope, an apiVersion left null is none.
			name:     "a null document is empty",
			file:     "c.yaml",
			body:     "null\n",
			wantErr:  true,
			contains: []string{"it is empty"},
		},
		{
			name:     "an empty mapping is empty",
			file:     "c.yaml",
			body:     "{}\n",
			wantErr:  true,
			contains: []string{"it is empty"},
		},
		{
			name: "a kind that is not text names no envelope",
			file: "c.yaml",
			body: "name: ad_user\ntypeId: jdbc-generic\nkind: 5\n",
		},
		{
			name: "an apiVersion left null is no envelope",
			file: "c.yaml",
			body: "name: ad_user\ntypeId: jdbc-generic\napiVersion:\n",
		},
		{
			// #2616: the document is judged, not yaml.v3's Go values: a value that does not fit its tag is refused
			// by its line, never echoed, and never told the file is no manifest.
			name:     "a value that does not fit its tag is refused by its line",
			file:     "c.yaml",
			body:     "name: ad_user\ntypeId: jdbc-generic\nconfig:\n  port: !!int 54.32\n",
			wantErr:  true,
			contains: []string{"c.yaml", "line 4: this value does not fit its tag"},
			absent:   []string{"54.32", "not a connector manifest"},
		},
		{
			name:     "a key written twice is refused by its line",
			file:     "c.yaml",
			body:     "name: ad_user\ntypeId: jdbc-generic\nname: other\n",
			wantErr:  true,
			contains: []string{"c.yaml", "line 3: this key is already written above"},
			absent:   []string{"not a connector manifest"},
		},
		{
			// #2618: yaml.v3 stops on an alias with no anchor before it, naming the anchor, with no line.
			name:     "an alias with no anchor before it is refused without the anchor's name",
			file:     "c.yaml",
			body:     "name: ad_user\ntypeId: jdbc-generic\nconfig: *private_name\n",
			wantErr:  true,
			contains: []string{"c.yaml", "an alias names no anchor defined before it"},
			absent:   []string{"private_name"},
		},
		{
			// #2618: the refusal of what the readers read apart comes after the shape checks: a wrong file keeps its
			// friendly words, not a refusal of a value inside it.
			name:     "a list holding 010 is still not a manifest",
			file:     "c.yaml",
			body:     "- 010\n",
			wantErr:  true,
			contains: []string{"YAML expects `key: value` lines"},
			absent:   []string{"not read the same"},
		},
		{
			name:     "an envelope manifest holding 010 is still sent to its door",
			file:     "c.yaml",
			body:     "kind: Connector\nmetadata:\n  name: n\nspec:\n  port: 010\n",
			wantErr:  true,
			contains: []string{"is a manifest", "lm apply -f"},
			absent:   []string{"not read the same"},
		},
		{
			name: "quoted, it decodes as the text it is",
			file: "c.yaml",
			body: "name: ad_user\ntypeId: jdbc-generic\nconfig:\n  port: \"05432\"\n",
		},
		{
			name: "a flat payload opening on a comment decodes — the pre-check I did not write would have refused it",
			file: "c.yaml",
			body: "# the nightly export\nname: ad_user\ntypeId: csv-file\n",
		},
		{
			name: "a flat payload opening on blank lines decodes too",
			file: "c.yaml",
			body: "\n\nname: ad_user\ntypeId: csv-file\n",
		},
		{
			name:     "the CSV that prompted this says so, and names the command that ingests it",
			file:     "ad_user.csv",
			body:     "ad_user_id,name,email\n1,alpha,a@x\n",
			wantErr:  true,
			contains: []string{"ad_user.csv", "not a connector manifest", "lm csv ingest"},
		},
		{
			name:     "a CSV without the extension is caught all the same — the parse decides, not the name",
			file:     "export.txt",
			body:     "ad_user_id,name,email\n1,alpha,a@x\n",
			wantErr:  true,
			contains: []string{"not a connector manifest", "lm csv ingest"},
		},
		{
			name:    "valid YAML under a .csv name decodes — the name does NOT decide",
			file:    "misnamed.csv",
			body:    "name: ad_user\ntypeId: csv-file\n",
			wantErr: false,
		},
		{
			// A one-column CSV carries no comma at all: here the extension is the ONLY signal,
			// which is why it must be allowed to say yes.
			name:     "a single-column CSV is still recognised — the extension alone may say yes",
			file:     "ids.csv",
			body:     "ad_user_id\n1\n2\n",
			wantErr:  true,
			contains: []string{"lm csv ingest"},
		},
		{
			// The hint exists to be pasted; a path with a space must survive the trip.
			name:     "a path with a space comes back quoted, so the hint stays pasteable",
			file:     "my exports.csv",
			body:     "ad_user_id,name\n1,a\n",
			wantErr:  true,
			contains: []string{"'", "my exports.csv'"},
		},
		{
			name:     "a YAML list is not a manifest either, and gets no CSV advice it cannot use",
			file:     "list.yaml",
			body:     "- one\n- two\n",
			wantErr:  true,
			contains: []string{"not a connector manifest"},
		},
		{
			// A malformed MANIFEST is not a wrong file: the reader wants the line, not advice.
			name:     "a syntax error keeps the library's line number and gets no not-a-manifest verdict",
			file:     "broken.yaml",
			body:     "name: ad_user\ntypeId csv-file\n",
			wantErr:  true,
			contains: []string{"line 2"},
			// A typo in a real manifest must not be answered with advice about CSVs.
			absent: []string{"lm csv ingest", "is not a"},
		},
		{
			name:     "an empty file is not a manifest",
			file:     "empty.yaml",
			body:     "",
			wantErr:  true,
			contains: []string{"not a connector manifest", "empty"},
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// No file is written: the decoder takes the bytes, and the path is now only a NAME
			// — what the refusal prints, and what looksLikeCsv reads an extension from. Seeding
			// a real file here would suggest a filesystem dependency the decoder no longer has.
			path := filepath.Join("/tmp/tenant", tc.file)

			payload, err := decodeManifest([]byte(tc.body), path)

			if !tc.wantErr {
				if err != nil {
					t.Fatalf("expected a decode, got: %v", err)
				}
				if payload["name"] != "ad_user" {
					t.Fatalf("expected the file's own fields, got %v", payload)
				}
				return
			}
			if err == nil {
				t.Fatalf("expected a refusal, got payload %v", payload)
			}
			for _, want := range tc.contains {
				if !strings.Contains(err.Error(), want) {
					t.Errorf("error must carry %q, got: %v", want, err)
				}
			}
			for _, unwanted := range tc.absent {
				if strings.Contains(err.Error(), unwanted) {
					t.Errorf("error must not carry %q, got: %v", unwanted, err)
				}
			}
			if strings.Contains(err.Error(), "map[string]interface") {
				t.Errorf("the library's vocabulary must not reach the reader: %v", err)
			}
		})
	}
}

// A missing file keeps its own plain error — the reader is not told about manifests when the
// problem is that nothing was read. Asserted through the command now that reading and decoding
// are separate functions: what matters is that the reader, not the decoder, answers first.
func TestDecodeManifestMissingFile(t *testing.T) {
	missing := filepath.Join(t.TempDir(), "nope.yaml")
	cmd := NewRootCmd()
	cmd.SetOut(new(strings.Builder))
	cmd.SetErr(new(strings.Builder))
	cmd.SetArgs([]string{"connector", "apply", "-f", missing})

	err := cmd.Execute()
	if err == nil {
		t.Fatal("expected an error for a missing file")
	}
	if strings.Contains(err.Error(), "not a connector manifest") {
		t.Errorf("a missing file is not a malformed manifest: %v", err)
	}
	if !strings.Contains(err.Error(), "no such file") {
		t.Errorf("the reader's own error must survive: %v", err)
	}
}

// The wiring, not the decoder: `connector apply` must route through decodeManifest, so the
// honest refusal actually reaches the reader, names "connector" specifically rather than a
// hardcoded/borrowed kind, and offers the CSV-ingest hint. It never reaches the network — the
// refusal happens before a client is ever built, which is also why no server is stubbed.
//
// This used to be two tests looping over `connector apply` and `hook apply`, guarding a decoder
// shared between them (a hardcoded "connector" once lied at hook apply's call site). #610
// removed `hook apply`'s decodeManifest wiring entirely (it refuses unconditionally, see
// hook_test.go) and decodeManifest itself dropped the now-single-caller `kind` parameter, leaving
// one caller and one test.
func TestConnectorApplyRefusesANonManifestInTheReadersTerms(t *testing.T) {
	csv := filepath.Join(t.TempDir(), "ad_user.csv")
	if err := os.WriteFile(csv, []byte("ad_user_id,name,email\n1,alpha,a@x\n"), 0o600); err != nil {
		t.Fatalf("seeding: %v", err)
	}

	cmd := NewRootCmd()
	cmd.SetOut(new(strings.Builder))
	cmd.SetErr(new(strings.Builder))
	cmd.SetArgs([]string{"connector", "apply", "-f", csv})

	err := cmd.Execute()
	if err == nil {
		t.Fatal("expected a refusal")
	}
	for _, want := range []string{"not a connector manifest", "lm csv ingest"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("error must carry %q, got: %v", want, err)
		}
	}
	if strings.Contains(err.Error(), "map[string]interface") {
		t.Errorf("the library's vocabulary must not reach the reader: %v", err)
	}
}

// The pasteability contract, for BOTH shells the project documents — asserted on the pure
// function with the platform as a parameter, so the table states each style outright instead of
// changing shape with the host that runs it.
//
// Windows is not a footnote here: docs/deploy-windows.md runs `.\lm.exe` in PowerShell, not in
// WSL — WSL is where the stack lives, PowerShell is where the CLI is typed. Single quotes are
// literal in both shells; only an embedded quote diverges (POSIX `\'`, PowerShell doubles it).
//
// Asserted on the function rather than through decodeManifest, because t.TempDir() builds its
// directory from the SUBTEST NAME: a comma in a name quoted the hint for reasons having nothing
// to do with the file under test. That is how an assertion ends up measuring its own harness.
func TestQuoteFor(t *testing.T) {
	for _, tc := range []struct{ name, goos, in, want string }{
		{"posix leaves an ordinary relative path bare", "linux", "../doc/ad_user.csv", "../doc/ad_user.csv"},
		{"posix leaves an absolute path bare", "linux", "/tmp/ad_user.csv", "/tmp/ad_user.csv"},
		{"posix quotes a space", "linux", "/tmp/my exports.csv", "'/tmp/my exports.csv'"},
		{"posix quotes a metacharacter", "linux", "/tmp/a;rm -rf.csv", "'/tmp/a;rm -rf.csv'"},
		{"posix escapes an embedded quote with a backslash", "linux", "/tmp/it's.csv", `'/tmp/it'\''s.csv'`},

		{"windows leaves a drive path bare — backslash and colon are ordinary there", "windows",
			`C:\Users\me\ad_user.csv`, `C:\Users\me\ad_user.csv`},
		{"windows quotes a space", "windows", `C:\My Files\ad_user.csv`, `'C:\My Files\ad_user.csv'`},
		{"windows doubles an embedded quote, as PowerShell wants", "windows",
			`C:\it's.csv`, `'C:\it''s.csv'`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := quoteFor(tc.goos, tc.in); got != tc.want {
				t.Errorf("quoteFor(%q, %q) = %q, want %q", tc.goos, tc.in, got, tc.want)
			}
		})
	}
}

// The EOF gesture is not the same key on both shells the project documents, and the wrong one
// reads as a hang: a PowerShell reader pressing Ctrl+D sees nothing happen. Stated as a table
// with the platform as a parameter, like quoteFor above, rather than inferred from whatever host
// runs the test.
func TestEofGestureFor(t *testing.T) {
	for _, tc := range []struct{ goos, want string }{
		{"linux", "Ctrl+D"},
		{"darwin", "Ctrl+D"},
		{"windows", "Ctrl+Z then Enter"},
	} {
		t.Run(tc.goos, func(t *testing.T) {
			if got := eofGestureFor(tc.goos); got != tc.want {
				t.Errorf("eofGestureFor(%q) = %q, want %q", tc.goos, got, tc.want)
			}
		})
	}
}

// Every message that names the EOF key must get it from eofGesture(), so a Windows reader is
// never told to press a key that does nothing there. Anchored on the sources rather than on a
// list of call sites: the next notice someone writes is covered without being enrolled.
//
// terminal.go is excluded because it DEFINES both gestures — a guard that cannot tell a
// definition from a hard-coded use fails for a reason that is not a defect. (It did, first try.)
func TestOnlyTerminalGoNamesTheEofKey(t *testing.T) {
	files, err := filepath.Glob("*.go")
	if err != nil {
		t.Fatal(err)
	}
	for _, f := range files {
		if f == "terminal.go" || strings.HasSuffix(f, "_test.go") {
			continue
		}
		b, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		if strings.Contains(string(b), "Ctrl+") {
			t.Errorf("%s hard-codes an EOF gesture — call eofGesture() so Windows reads correctly", f)
		}
	}
}

// The line six docs pages transcribe verbatim must keep its exact shape for an ordinary path —
// and start surviving the paths those pages never show. Quoting it was the point of routing the
// hint through shellArg: an unquoted path with a space breaks the moment the line is pasted.
func TestRerunCommand(t *testing.T) {
	for _, tc := range []struct{ name, in, want string }{
		// The four paths that actually appear in docs/connectors/*.md — these must not move.
		{"a bare file name is left alone", "bad.yaml", "lm apply -f bad.yaml"},
		{"a relative path is left alone", "docs/connectors/kafka/demo/90-refused.yaml",
			"lm apply -f docs/connectors/kafka/demo/90-refused.yaml"},
		{"a space is quoted, so the line survives being pasted", "my exports.yaml",
			"lm apply -f 'my exports.yaml'"},
		{"a piped manifest gets no command at all", "-", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := rerunCommand(tc.in); got != tc.want {
				t.Errorf("rerunCommand(%q) = %q, want %q", tc.in, got, tc.want)
			}
		})
	}
}

// #2616: lm connector apply sends a date and an integer past 64 bits as written, as the hub reads them at its own
// doors: yaml.v3 alone sent "2026-12-21T00:00:00Z" and a rounded float.
// A refusal names a piped manifest "stdin", as every other message of this file: never the bare "-".
func TestDecodeManifestNamesAPipedManifestStdin(t *testing.T) {
	_, err := decodeManifest([]byte("name: ad_user\nport: !!int 54.32\n"), "-")
	if err == nil || !strings.HasPrefix(err.Error(), "stdin: line 2: this value does not fit its tag") {
		t.Fatalf("got %v", err)
	}
}

func TestDecodeManifestSendsADateAndALargeNumberAsWritten(t *testing.T) {
	payload, err := decodeManifest([]byte("name: ad_user\ntypeId: rest-generic\nconfig:\n  since: 2026-12-21\n"+
		"  at: 2026-12-21 10:30:00\n  id: 18446744073709551616\n  tagged: !!int 18446744073709551616\n"+
		"  limit: !!float 1e309\n  plus: !!int +18446744073709551616\n  under: !!int 18_446_744_073_709_551_616\n"+
		"  signed: !!float +1e309\n  dot: !!float .5e310\n"), "c.yaml")
	if err != nil {
		t.Fatal(err)
	}
	sent, _ := json.Marshal(payload["config"])
	if want := `{"at":"2026-12-21 10:30:00","dot":0.5e310,"id":18446744073709551616,"limit":1e309,` +
		`"plus":18446744073709551616,"signed":1e309,"since":"2026-12-21","tagged":18446744073709551616,` +
		`"under":18446744073709551616}`; string(sent) != want {
		t.Fatalf("sent %s, want %s", sent, want)
	}
}

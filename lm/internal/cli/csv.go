package cli

import (
	"fmt"
	"io"
	"os"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

func newCsvCmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "csv",
		Short: "Quick CSV operations (one-shot ingest)",
	}
	cmd.AddCommand(newCsvIngestCmd())
	return cmd
}

func newCsvIngestCmd() *cobra.Command {
	var name string
	var scopes []string
	var limit int
	var key, encoding string

	// Remote transport flags
	var sftpKey, sftpPwd string
	var sftpPort int
	var strictHostKey bool
	var hostKeyFingerprint string
	var s3Region, s3Endpoint, s3AccessKey, s3SecretKey string
	var pattern, suffix string

	cmd := &cobra.Command{
		Use:   "ingest <file-or-url>",
		Short: "One-shot CSV ingest: infer schema, write to ext.*",
		Long:  "Ingest a CSV from a local path, sftp://..., or s3://...",
		Args:  cobra.ExactArgs(1),
		RunE: func(c *cobra.Command, args []string) error {
			cli, err := ClientFromCmd(c)
			if err != nil {
				return err
			}
			arg := args[0]
			// --scope is repeatable: the first goes in the hub's `scope` form field (it is the one
			// the rows carry), the rest ride `tags`. Same wire as before, one flag instead of two.
			// An empty scope is the hub's to default (CsvIngestService.connectorTags → "system"),
			// not ours to guess.
			var scopeVal string
			var tags []string
			if len(scopes) > 0 {
				scopeVal, tags = scopes[0], scopes[1:]
			}

			opts := client.CsvIngestOpts{Name: name, Scope: scopeVal, Tags: tags, Limit: limit, Key: key, Encoding: encoding}

			if strings.HasPrefix(arg, "sftp://") || strings.HasPrefix(arg, "s3://") {
				transport, err := buildTransport(arg, sftpKey, sftpPwd, s3Region, s3Endpoint, s3AccessKey, s3SecretKey, pattern, suffix, sftpPort, strictHostKey, hostKeyFingerprint)
				if err != nil {
					return err
				}
				result, err := cli.CsvIngestRemote(transport, opts)
				if err != nil {
					return err
				}
				result.SourceFile = arg
				printCsvIngestSummary(c.OutOrStdout(), result)
				return keyIgnored(key, result)
			}

			// Local file path (existing behavior)
			f, err := os.Open(arg)
			if err != nil {
				return err
			}
			defer f.Close()
			result, err := cli.CsvIngest(f, arg, opts)
			if err != nil {
				return err
			}
			printCsvIngestSummary(c.OutOrStdout(), result)
			return keyIgnored(key, result)
		},
	}

	cmd.Flags().StringVar(&name, "name", "", "connector name; a globbed sftp/s3 source must match a single file (default = filename basename)")
	cmd.Flags().StringSliceVar(&scopes, "scope", nil, "scope(s) the ingested table is askable in (repeatable; the first is the one the rows carry; default: system)")
	cmd.Flags().IntVar(&limit, "limit", -1, "max rows (default: all)")
	cmd.Flags().StringVar(&key, "key", "", "column that identifies a row: loading the name again then updates the row (default: a row is its whole content)")
	cmd.Flags().StringVar(&encoding, "encoding", "", "the file's encoding, such as windows-1252 or IBM850 for a DOS export (default: guessed)")

	// SFTP flags
	cmd.Flags().StringVar(&sftpKey, "key-secret", "", "SFTP: secret name for private SSH key")
	cmd.Flags().StringVar(&sftpPwd, "password-secret", "", "SFTP: secret name for password")
	cmd.Flags().IntVar(&sftpPort, "port", 22, "SFTP: port")
	cmd.Flags().BoolVar(&strictHostKey, "strict-host-key", true,
		"SFTP: refuse to connect unless the host key matches --host-key-fingerprint")
	cmd.Flags().StringVar(&hostKeyFingerprint, "host-key-fingerprint", "",
		"SFTP: expected host key, as ssh-keygen -lf prints it (SHA256:...)")
	cmd.Flags().StringVar(&pattern, "pattern", "*.csv", "SFTP: glob pattern under URL path")

	// S3 flags
	cmd.Flags().StringVar(&s3Region, "region", "", "S3: region (required for s3://)")
	cmd.Flags().StringVar(&s3Endpoint, "endpoint", "", "S3: custom endpoint (MinIO/R2/GCS)")
	cmd.Flags().StringVar(&s3AccessKey, "access-key-secret", "", "S3: secret name for access key id")
	cmd.Flags().StringVar(&s3SecretKey, "secret-key-secret", "", "S3: secret name for secret access key")
	cmd.Flags().StringVar(&suffix, "suffix", "", "S3: filter objects by suffix")

	return cmd
}

// printLoadCounts prints the three counts apart (#2704): the same file loaded again writes
// none, and the table is not empty for that.
func printLoadCounts(w io.Writer, r *client.CsvIngestResult, of string) {
	if r.TableRows == nil { // an older hub counts every row it read as written
		fmt.Fprintf(w, "  • rows written:    %d%s\n", r.RowsWritten, of)
		return
	}
	fmt.Fprintf(w, "  • rows read:       %d%s\n", r.RowsRead, of)
	fmt.Fprintf(w, "  • rows written:    %d%s\n", r.RowsWritten, writtenNote(r))
	fmt.Fprintf(w, "  • rows in table:   %d\n", *r.TableRows)
}

func writtenNote(r *client.CsvIngestResult) string {
	if r.RowsSkipped == 0 {
		return ""
	}
	return fmt.Sprintf(" (%d already there, or twice in the file)", r.RowsSkipped)
}

func fileRows(f client.CsvIngestFile) string {
	if f.TableRows == nil {
		return output.RowCount(f.RowsWritten)
	}
	return fmt.Sprintf("%s read, %d written, %d in table", output.RowCount(f.RowsRead), f.RowsWritten, *f.TableRows)
}

// keyIgnored fails a load whose --key the hub did not take: one older than the flag loads the rows by their content.
func keyIgnored(key string, r *client.CsvIngestResult) error {
	if strings.TrimSpace(key) == "" || r.Key != "" {
		return nil
	}
	return fmt.Errorf("this hub does not know --key: the rows were loaded, each known by its whole content — upgrade the hub, "+
		"then delete the load and run it again")
}

func printCsvIngestSummary(w io.Writer, r *client.CsvIngestResult) {
	if len(r.Files) > 1 {
		// Several files: each landed in its own table, with its own rows and columns (#1920).
		fmt.Fprintf(w, "Ingested %d files from %s\n", len(r.Files), r.SourceFile)
		for _, f := range r.Files {
			refreshed := ""
			if f.Refreshed {
				refreshed = " — loaded again"
			}
			fmt.Fprintf(w, "  • %s — %s: %s, %d promoted cols%s\n", f.TableName, f.SourceFile, fileRows(f), len(f.PromoteColumns), refreshed)
			for _, pc := range f.PromoteColumns {
				fmt.Fprintf(w, "      - %s (%s)\n", pc.Name, pc.Type)
			}
		}
		printLoadCounts(w, r, " (all files)")
	} else {
		if r.Refreshed {
			fmt.Fprintf(w, "Loaded %s into %s again\n", r.SourceFile, r.TableName)
		} else {
			fmt.Fprintf(w, "Ingested %s into %s\n", r.SourceFile, r.TableName)
		}
		printLoadCounts(w, r, "")
		if r.Key != "" {
			fmt.Fprintf(w, "  • key:             %s\n", r.Key)
		}
		fmt.Fprintf(w, "  • promoted cols:   %d\n", len(r.PromoteColumns))
		for _, pc := range r.PromoteColumns {
			fmt.Fprintf(w, "      - %s (%s)\n", pc.Name, pc.Type)
		}
	}
	if len(r.Warnings) > 0 {
		fmt.Fprintln(w, "  • warnings:")
		for _, msg := range r.Warnings {
			fmt.Fprintf(w, "      - %s\n", msg)
		}
	}
	if r.TableRows != nil && *r.TableRows == 0 { // a first load of no row makes no table (#2853)
		nothing := "The file has no row: nothing was written to " + r.TableName
		if len(r.Files) > 1 {
			nothing = "The files have no row: nothing was written to the tables above"
		}
		fmt.Fprintf(w, "\n%s. See `lm connector list`: each load registers a dormant connector.\n", nothing)
		return
	}
	// The hub reports which scopes the ingest made askable (spec 2026-09-02: schema card +
	// descriptor chunk ride the ingest itself) AND whether this build carries the chat door.
	// Both must be true before promising: an older hub reports no scopes, and a doorless
	// build keeps the plain summary — the schema card it builds silently is our accounting,
	// not the reader's, and a paid feature's absence is not announced (the GraphQL rule).
	table := r.TableName
	if len(r.Files) > 1 {
		table = r.Files[0].TableName // an example to ask about: the batch has one table per file
	}
	if len(r.AskableScopes) > 0 && r.ChatAvailable {
		scope := r.AskableScopes[0]
		fmt.Fprintf(w, "\n  • askable:         scope '%s' — try: lm ask --scope %s \"how many rows are in %s?\"\n", scope, scope, table)
		if len(r.Files) > 1 {
			fmt.Fprintf(w, "A dormant connector is registered per file — see `lm connector list`.\n")
			return
		}
		fmt.Fprintf(w, "A dormant connector is registered — see `lm connector list`.\n")
		return
	}
	fmt.Fprintf(w, "\nA one-shot: no run recorded, nothing indexed for chat.\n")
	if len(r.Files) > 1 {
		fmt.Fprintf(w, "The rows are in the tables above, and a dormant connector is registered per file — see `lm connector list`.\n")
		return
	}
	fmt.Fprintf(w, "The rows are in %s, and a dormant connector is registered — see `lm connector list`.\n", r.TableName)
}

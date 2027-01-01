package client

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptrace"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

// CsvIngestOpts controls a one-shot CSV ingest: the destination connector name
// and scope, tags to apply, whether RAG indexing is enabled, and an
// optional cap on rows read.
type CsvIngestOpts struct {
	Name       string
	Scope      string
	Tags       []string
	Limit      int
	Key        string // the column that identifies a row (#2755); empty: a row is its whole content
	Encoding   string // the file's encoding (#2872); empty: the hub guesses it
}

// writeTo adds the options to an ingest's form, on an upload as on a remote source; one not given is no field.
func (o CsvIngestOpts) writeTo(mw *multipart.Writer) {
	field := func(name, value string) {
		if value != "" {
			_ = mw.WriteField(name, value)
		}
	}
	field("name", o.Name)
	field("scope", o.Scope)
	field("key", o.Key)
	field("encoding", o.Encoding)
	field("tags", strings.Join(o.Tags, ","))
	if o.Limit > 0 {
		field("limit", strconv.Itoa(o.Limit))
	}
}

// CsvIngestPromote names one column the ingest promoted to its own typed field
// instead of leaving it in the raw row payload.
type CsvIngestPromote struct {
	Name string `json:"name"`
	Type string `json:"type"`
}

// CsvIngestFile is one file of a multi-file batch: the table it landed in, its
// rows and its own promoted columns (#1920).
type CsvIngestFile struct {
	SourceFile     string             `json:"sourceFile"`
	TableName      string             `json:"tableName"`
	RowsRead       int                `json:"rowsRead"`
	RowsWritten    int                `json:"rowsWritten"`
	TableRows      *int64             `json:"tableRows"` // nil from a hub older than #2704
	PromoteColumns []CsvIngestPromote `json:"promoteColumns"`
	Refreshed      bool               `json:"refreshed"`
}

// CsvIngestResult reports the outcome of a CSV ingest: the connector/endpoint
// created, the landed table, the row/chunk counts, any promoted columns, and
// warnings.
type CsvIngestResult struct {
	ConnectorID    string             `json:"connectorId"`
	EndpointID     string             `json:"endpointId"`
	TableName      string             `json:"tableName"`
	RowsRead       int                `json:"rowsRead"`
	RowsWritten    int                `json:"rowsWritten"`
	RowsSkipped    int                `json:"rowsSkipped"`
	TableRows      *int64             `json:"tableRows"` // what the table holds after the load; nil from a hub older than #2704
	PromoteColumns []CsvIngestPromote `json:"promoteColumns"`
	Warnings       []string           `json:"warnings"`
	AskableScopes  []string           `json:"askableScopes"`
	ChatAvailable  bool               `json:"chatAvailable"`
	Refreshed      bool               `json:"refreshed"`
	Files          []CsvIngestFile    `json:"files"` // one entry per file when the source held several
	Key            string             `json:"key"`   // the column the rows are known by; "" from a hub older than #2755
	Scope          string             `json:"-"` // echoed back for output
	SourceFile     string             `json:"-"`
}

// CsvIngest uploads file as a multipart form to
// POST /api/platform/sources/csv/ingest, which creates (or reuses) a csv-file
// connector and runs one synchronous ingest pass.
func (c *Client) CsvIngest(file *os.File, sourcePath string, opts CsvIngestOpts) (*CsvIngestResult, error) {
	var buf bytes.Buffer
	mw := multipart.NewWriter(&buf)

	fileField, err := mw.CreateFormFile("file", filepath.Base(file.Name()))
	if err != nil {
		return nil, err
	}
	if _, err := io.Copy(fileField, file); err != nil {
		return nil, err
	}

	opts.writeTo(mw)
	_ = mw.Close()

	result, err := c.postCsv(&buf, mw.FormDataContentType())
	var refused *APIError
	if errors.As(err, &refused) && refused.Status == http.StatusRequestEntityTooLarge {
		return nil, fmt.Errorf("%w — put a larger CSV on sftp:// or s3://", refused)
	}
	if err != nil {
		return nil, err
	}
	result.Scope = opts.Scope
	result.SourceFile = sourcePath
	return result, nil
}

const csvIngestPath = "/api/platform/sources/csv/ingest"

// csvLoadTimeout bounds a load, which the hub writes while the caller waits: up to 500 MB from sftp or s3 (#2705). A
// variable for the tests only.
var csvLoadTimeout = 30 * time.Minute

// postCsv sends one load's form and reads its result, on the client without the fast 30 s budget.
func (c *Client) postCsv(form io.Reader, contentType string) (*CsvIngestResult, error) {
	ctx, cancel := context.WithTimeout(context.Background(), csvLoadTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, "POST", strings.TrimRight(c.ctx.Server, "/")+csvIngestPath, form)
	if err != nil {
		return nil, err
	}
	var sent atomic.Bool
	req = req.WithContext(httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{
		WroteRequest: func(w httptrace.WroteRequestInfo) { sent.Store(w.Err == nil) },
	}))
	req.Header.Set("Content-Type", contentType)
	req.Header.Set("Accept", "application/json")
	if err := c.authorize(req); err != nil {
		return nil, err
	}

	resp, err := c.stream.Do(req)
	if err != nil {
		return nil, pastDeadline(err, sent.Load())
	}
	defer resp.Body.Close()
	body, readErr := io.ReadAll(resp.Body) // a refusal reads what arrived
	if resp.StatusCode >= 300 {
		return nil, &APIError{Status: resp.StatusCode, Body: string(body), RetryAfter: resp.Header.Get("Retry-After")}
	}
	if readErr != nil {
		return nil, pastDeadline(readErr, true) // a body cut short fails as itself (#2663)
	}
	var result CsvIngestResult
	if err := ReadAnswer("POST "+csvIngestPath, body, &result); err != nil {
		return nil, err
	}
	return &result, nil
}

// pastDeadline says a deadline that passed for what it is. Once the request was sent, lm stopped waiting and the hub did
// not stop loading; before, there is nothing to load.
func pastDeadline(err error, sent bool) error {
	if !errors.Is(err, context.DeadlineExceeded) {
		return err
	}
	waited := strings.Replace(csvLoadTimeout.String(), "m0s", "m", 1)
	if !sent {
		return fmt.Errorf("the hub did not take the request within %s: nothing was loaded", waited)
	}
	return fmt.Errorf("no answer within %s: the hub may still be loading the file. 'lm data tables' shows the rows landed so far. "+
		"Running the same command again is safe: it writes only the rows still missing", waited)
}

package client

import (
	"bytes"
	"encoding/json"
	"fmt"
	"mime/multipart"
)

// CsvIngestRemote posts a transport JSON (sftp/s3) instead of uploading a local file.
func (c *Client) CsvIngestRemote(transport map[string]any, opts CsvIngestOpts) (*CsvIngestResult, error) {
	var buf bytes.Buffer
	mw := multipart.NewWriter(&buf)

	transportJSON, err := json.Marshal(transport)
	if err != nil {
		return nil, fmt.Errorf("marshal transport: %w", err)
	}
	_ = mw.WriteField("transport", string(transportJSON))

	opts.writeTo(mw)
	_ = mw.Close()

	result, err := c.postCsv(&buf, mw.FormDataContentType())
	if err != nil {
		return nil, err
	}
	result.Scope = opts.Scope
	return result, nil
}

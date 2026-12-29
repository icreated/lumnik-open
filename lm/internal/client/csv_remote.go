package client

import (
	"bytes"
	"encoding/json"
	"fmt"
	"mime/multipart"
	"strconv"
	"strings"
)

// CsvIngestRemote posts a transport JSON (sftp/s3) instead of uploading a local file.
func (c *Client) CsvIngestRemote(transport map[string]any, name, scope, key string, tags []string, limit int) (*CsvIngestResult, error) {
	var buf bytes.Buffer
	mw := multipart.NewWriter(&buf)

	transportJSON, err := json.Marshal(transport)
	if err != nil {
		return nil, fmt.Errorf("marshal transport: %w", err)
	}
	_ = mw.WriteField("transport", string(transportJSON))

	if name != "" {
		_ = mw.WriteField("name", name)
	}
	if scope != "" {
		_ = mw.WriteField("scope", scope)
	}
	if key != "" {
		_ = mw.WriteField("key", key)
	}
	if len(tags) > 0 {
		_ = mw.WriteField("tags", strings.Join(tags, ","))
	}
	if limit > 0 {
		_ = mw.WriteField("limit", strconv.Itoa(limit))
	}
	_ = mw.Close()

	result, err := c.postCsv(&buf, mw.FormDataContentType())
	if err != nil {
		return nil, err
	}
	result.Scope = scope
	return result, nil
}

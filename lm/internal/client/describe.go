package client

import "encoding/json"

// DescribeConnectorType fetches the JSON schema for a connector kind via
// GET /api/platform/validator/describe/{kind}.
func (c *Client) DescribeConnectorType(kind string) (json.RawMessage, error) {
	return c.doRawJSON("GET", "/api/platform/validator/describe/"+kind, "", nil)
}

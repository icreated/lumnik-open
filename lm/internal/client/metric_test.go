package client

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/icreated/lumnik-open/lm/internal/config"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"gopkg.in/yaml.v3"
)

func TestMetricApply_postsYamlVerbatim(t *testing.T) {
	manifest := "apiVersion: apps.lumnik.io/v1\nkind: Metric\nmetadata:\n  name: revenue\n"
	var gotPath, gotType, gotBody string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath, gotType = r.Method+" "+r.URL.Path, r.Header.Get("Content-Type")
		b, _ := io.ReadAll(r.Body)
		gotBody = string(b)
		_, _ = w.Write([]byte(`{"name":"revenue","definitionVersion":3}`))
	}))
	t.Cleanup(srv.Close)

	got, err := New(config.Context{Server: srv.URL, Token: "x"}).MetricApply([]byte(manifest))
	require.NoError(t, err)
	assert.Equal(t, "POST /api/metrics/apply", gotPath)
	assert.Equal(t, "application/yaml", gotType)
	assert.Equal(t, manifest, gotBody)
	assert.Equal(t, MetricApplied{Name: "revenue", DefinitionVersion: 3}, *got)
}

func TestMetricList_decodesSummariesAndInvalidReason(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		assert.Equal(t, "GET /api/metrics", r.Method+" "+r.URL.Path)
		_, _ = w.Write([]byte(`[{"name":"revenue","title":"Revenue","entity":"Invoice","scope":"sales","status":"valid","invalidReason":null},
			{"name":"old","title":"Old","entity":"Gone","scope":"sales","status":"invalid","invalidReason":"entity Gone was deleted"}]`))
	}))
	t.Cleanup(srv.Close)

	got, err := New(config.Context{Server: srv.URL}).MetricList()
	require.NoError(t, err)
	require.Len(t, got, 2)
	assert.Equal(t, MetricSummary{Name: "revenue", Title: "Revenue", Entity: "Invoice", Scope: "sales", Status: "valid"}, got[0])
	assert.Equal(t, "entity Gone was deleted", got[1].InvalidReason)
}

func TestMetricGet_decodesRowsTruncatedAndDataAsOf(t *testing.T) {
	var gotPath string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.EscapedPath()
		_, _ = w.Write([]byte(`{"name":"revenue","title":"Revenue","definition":{"measures":[
			{"column":"total","unit":"EUR","definition":"sum(amount)"},{"column":"n","unit":null,"definition":"count()"}]},
			"columns":["month","total","n"],"rows":[{"month":"2026-01","total":12.5,"n":3},{"month":"2026-02","total":null,"n":0}],
			"truncated":true,"dataAsOf":"2026-11-22T04:00:00Z","definitionVersion":2}`))
	}))
	t.Cleanup(srv.Close)

	got, err := New(config.Context{Server: srv.URL}).MetricGet("revenue")
	require.NoError(t, err)
	assert.Equal(t, "/api/metrics/revenue", gotPath)
	assert.True(t, got.Truncated)
	assert.Equal(t, "2026-11-22T04:00:00Z", got.DataAsOf)
	assert.Equal(t, []string{"month", "total", "n"}, got.Columns)
	require.Len(t, got.Rows, 2)
	assert.Equal(t, json.Number("12.5"), got.Rows[0]["total"])
	require.Len(t, got.Definition.Measures, 2)
	assert.Equal(t, "EUR", got.Definition.Measures[0].Unit)
	assert.Equal(t, "", got.Definition.Measures[1].Unit)
	assert.Equal(t, 2, got.DefinitionVersion)
}

func TestMetricDelete_sendsDelete(t *testing.T) {
	var gotPath string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.Method + " " + r.URL.Path
		w.WriteHeader(http.StatusNoContent)
	}))
	t.Cleanup(srv.Close)
	require.NoError(t, New(config.Context{Server: srv.URL}).MetricDelete("revenue"))
	assert.Equal(t, "DELETE /api/metrics/revenue", gotPath)
}

func TestMetric_refusesANameTheHubCouldNeverStoreBeforeAnyRequest(t *testing.T) {
	calls := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { calls++ }))
	t.Cleanup(srv.Close)
	c := New(config.Context{Server: srv.URL})
	for _, name := range []string{"", "  ", " x", "x ", "\t", "Revenue", strings.Repeat("r", 41), "apply", "9x", "a-b"} {
		_, err := c.MetricGet(name)
		require.Error(t, err, "get %q", name)
		assert.Contains(t, err.Error(), "metric name")
		require.Error(t, c.MetricDelete(name), "delete %q", name)
	}
	assert.Zero(t, calls)
}

func TestMetric_hubRefusalsComeThroughTheErrorPath(t *testing.T) {
	for _, status := range []int{400, 403, 404, 409, 503} {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(status)
			_, _ = w.Write([]byte(`{"error":"the hub says no"}`))
		}))
		_, err := New(config.Context{Server: srv.URL}).MetricGet("revenue")
		require.Error(t, err)
		assert.Contains(t, err.Error(), "the hub says no")
		srv.Close()
	}
}

func TestMetricGet_notComputedYetKeepsItsAPIError(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Retry-After", "60")
		w.WriteHeader(503)
		_, _ = w.Write([]byte(`{"error":"metric not computed yet","since":" 2026-11-23T01:00:00Z "}`))
	}))
	t.Cleanup(srv.Close)

	_, err := New(config.Context{Server: srv.URL}).MetricGet("revenue")
	var notYet *MetricNotComputedYet
	require.True(t, errors.As(err, &notYet), "%v", err)
	assert.Equal(t, "2026-11-23T01:00:00Z", notYet.Since)
	var apiErr *APIError
	require.True(t, errors.As(err, &apiErr), "errors.As reaches the APIError")
	assert.Equal(t, 503, apiErr.Status)
	assert.Equal(t, "60", apiErr.RetryAfter)
	assert.Equal(t, apiErr.Error(), err.Error())
}

func TestMetricGet_trimsTheMaterializationOnce(t *testing.T) {
	cases := []struct{ name, value, want string }{
		{"absent", ``, ""},
		{"empty", `""`, ""},
		{"blank", `"   "`, ""},
		{"padded", `" x "`, "x"},
		{"plain", `"x"`, "x"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			fields := `"state":"refreshing"`
			if c.value != "" {
				fields += `,"computedAt":` + c.value + `,"since":` + c.value + `,"lastError":` + c.value
			}
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = w.Write([]byte(`{"name":"r","columns":[],"rows":[],"definitionVersion":1,"materialization":{` +
					fields + `}}`))
			}))
			t.Cleanup(srv.Close)

			got, err := New(config.Context{Server: srv.URL}).MetricGet("r")
			require.NoError(t, err)
			require.NotNil(t, got.Materialization)
			assert.Equal(t, MetricMaterialization{State: "refreshing", ComputedAt: c.want, Since: c.want, LastError: c.want},
				*got.Materialization)
		})
	}
}

// #2333: an over_time entry's season survives -o yaml/json, and an entry without one carries no season key.
func TestMetricOverTime_keepsItsSeason(t *testing.T) {
	var seasonal, plain MetricOverTime
	require.NoError(t, json.Unmarshal([]byte(`{"entry":"sb","of":"q","period":{"unit":"week","column":"d"},"horizon":26,"season":{"from":3,"to":8}}`), &seasonal))
	require.NotNil(t, seasonal.Season)
	assert.Equal(t, MetricOverTimeSeason{From: 3, To: 8}, *seasonal.Season)
	y, err := yaml.Marshal(seasonal)
	require.NoError(t, err)
	assert.Contains(t, string(y), "season:\n    from: 3\n    to: 8\n")

	require.NoError(t, json.Unmarshal([]byte(`{"entry":"e","of":"q","period":{"unit":"week","column":"d"},"horizon":12}`), &plain))
	j, err := json.Marshal(plain)
	require.NoError(t, err)
	assert.NotContains(t, string(j), "season")
}

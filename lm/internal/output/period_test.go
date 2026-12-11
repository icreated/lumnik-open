package output

import (
	"encoding/json"
	"testing"

	"github.com/stretchr/testify/assert"
)

// A subject whose member cannot be decoded shows the keys read so far, never its raw JSON (#2302).
func TestSubjectText_aMemberThatCannotBeDecodedKeepsTheKeysReadSoFar(t *testing.T) {
	assert.Equal(t, "org 7 · customer_code C-001", subjectText(json.RawMessage(`{"org":7,"customer_code":"C-001","x":`)))
	assert.Equal(t, "7", subjectText(json.RawMessage(`{"org":7,"x":`)))
	assert.Equal(t, "org 7 · customer_code C-001", subjectText(json.RawMessage(`{"org":7,"customer_code":"C-001"}`)))
	assert.Equal(t, "V-01", subjectText(json.RawMessage(`"V-01"`)))
}

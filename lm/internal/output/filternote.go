package output

import (
	"slices"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
)

// FilterNote names the unit each filter of a view compares in (#2885), the one its column is stored in; "" when the rows
// show that same unit. With no row to tell, it says it: an empty list is where the reader needs it.
func FilterNote(res *client.ViewResult, filters []string) string {
	var said []string
	for _, f := range filters {
		at := strings.IndexAny(f, "<>=~") // the grammar's operators start with one of these
		if at < 0 || f[at] == '~' {       // ~ looks for a text, not a quantity
			continue
		}
		name := strings.TrimSpace(f[:at])
		for _, col := range res.Columns {
			unit := strings.TrimSpace(col.Unit)
			if col.Name != name || unit == "" || len(res.Rows) > 0 && !shownOtherwise(res, name) {
				continue
			}
			if client.PerRowUnit(unit) {
				unit = "each row's own unit"
			}
			if note := name + " in " + unit; !slices.Contains(said, note) {
				said = append(said, note)
			}
		}
	}
	if len(said) == 0 {
		return ""
	}
	return "filters compare the stored figures: " + strings.Join(said, ", ")
}

// shownOtherwise says the tenant's display moves a figure of this column.
func shownOtherwise(res *client.ViewResult, column string) bool {
	return slices.ContainsFunc(res.Display, func(d *client.Shown) bool {
		_, moved := d.Figure(column)
		return moved
	})
}

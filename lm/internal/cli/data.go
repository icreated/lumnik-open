package cli

import (
	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/icreated/lumnik-open/lm/internal/output"
	"github.com/spf13/cobra"
)

func newDataCmd() *cobra.Command {
	d := &cobra.Command{Use: "data", Short: "Inspect ingested raw data"}

	d.AddCommand(&cobra.Command{
		Use:   "tables",
		Short: "List dynamic tables (auto-created from ingested mappings)",
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			ts, err := c.DataTables()
			if err != nil {
				return err
			}
			format, _ := cmd.Flags().GetString("output")
			return output.Print(cmd.OutOrStdout(), format,
				[]string{"MAPPING", "SCHEMA", "TABLE", "ROWS"}, ts,
				func(t client.DataTable) []string {
					return []string{t.MappingID, t.TableSchema, t.TableName, t.Rows()}
				})
		},
	})

	return d
}

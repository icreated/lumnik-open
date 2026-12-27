package cli

import (
	"fmt"
	"strings"

	"github.com/icreated/lumnik-open/lm/internal/client"
	"github.com/spf13/cobra"
)

var conflictHeaders = []string{"ENTITY", "KEY", "COLUMNS", "SOURCES"}

func conflictRow(c client.Conflict) []string {
	return []string{c.Entity, c.Key, strings.Join(c.Columns, ","), strings.Join(c.SourceNames(), ",")}
}

func newConflictsCmd() *cobra.Command {
	root := &cobra.Command{Use: "conflicts", Short: "Inspect entity conflicts and lookup ambiguities"}
	list := &cobra.Command{
		Use:   "list",
		Short: "List fused-entity rows with source conflicts or lookup ambiguities",
		RunE: func(cmd *cobra.Command, args []string) error {
			c, err := ClientFromCmd(cmd)
			if err != nil {
				return err
			}
			entity, _ := cmd.Flags().GetString("entity")
			items, unread, err := c.ConflictList(pageLimit(cmd), entity)
			if err != nil {
				return err
			}
			if err := printPage(cmd, conflictHeaders, items, conflictRow); err != nil {
				return err
			}
			if len(unread) > 0 { // after the rows, and an exit that is not 0: an empty list here is not « no conflict » (#2745)
				return fmt.Errorf("the hub could not read %s: the conflicts there are unknown, not none — "+
					"lm conflicts list --entity %s says why", strings.Join(unread, ", "), unread[0])
			}
			return nil
		},
	}
	addPageLimitFlag(list, 200, client.ConflictsPageCap, "max conflicts to list")
	list.Flags().String("entity", "", "only this entity's conflicts")
	root.AddCommand(list)
	return root
}

package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityViewCompiler;

import java.util.List;
import java.util.Locale;

/**
 * #2426: the members of a row's group that put it there, which its decision names — a zone's silent detectors. When the
 * Process decides, it reads the rows of {@code entity}'s view whose {@code memberColumn} equals the row's
 * {@code rowColumn}, keeps those its {@code when} lines hold for at the decision's instant (the clock allowed, as on the
 * row), orders them by {@code order} and freezes the first {@code limit}, each as its {@code fields}, in the decision.
 *
 * @param entity       the members' Entity, by name
 * @param memberColumn the members' column the group is read by
 * @param rowColumn    the row's column it equals
 * @param when         the lines a member must hold for, in a Process line's grammar; empty: every member of the group
 * @param fields       the columns of a member the decision shows
 * @param order        the column the members are listed by, smallest first; null: as the view reads them
 * @param limit        how many members the decision shows at most
 */
public record DecisionMembers(String entity, String memberColumn, String rowColumn, List<String> when,
                             List<String> fields, String order, int limit) {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;

    /** The members' view, schema-qualified as a card names it. */
    public String view() {
        return EntityViewCompiler.SCHEMA + ".v_" + entity.toLowerCase(Locale.ROOT);
    }
}

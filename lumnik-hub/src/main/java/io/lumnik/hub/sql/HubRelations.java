package io.lumnik.hub.sql;

import java.util.List;

/**
 * The relation prefixes the hub reserves under schema {@code connector} for the views it compiles: an entity's
 * {@code v_<entity>} and a metric's {@code metric_<name>} (#2150). A hybrid target never takes one, and the readonly
 * role's inventory reads them as data. {@code t_} is not reserved: a hybrid target may take it on purpose (#1820).
 */
public final class HubRelations {

    private HubRelations() {}

    public static final String ENTITY_VIEW = "v_";
    public static final String METRIC_VIEW = "metric_";

    public static final List<String> RESERVED_PREFIXES = List.of(ENTITY_VIEW, METRIC_VIEW);
}

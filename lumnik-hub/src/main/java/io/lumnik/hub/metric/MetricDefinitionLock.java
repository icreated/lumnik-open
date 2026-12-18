package io.lumnik.hub.metric;

import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;

import java.sql.Connection;
import java.util.Locale;

/**
 * One transaction-scoped advisory lock per metric definition, released on commit or rollback: exclusive for a write
 * of the definition, shared for a write validated against it. Every path takes it after its entity's
 * {@code EntityDefinitionLock}, never before, so no two paths wait on each other in a cycle. Its keys are
 * {@code core.metric_manifest:<name>}, the entity's {@code connector.entity_manifest:<name>}: a metric and an entity
 * of one name never share a lock.
 */
public final class MetricDefinitionLock {

    private MetricDefinitionLock() {}

    public static String key(String metric) {
        return "core.metric_manifest:" + metric.toLowerCase(Locale.ROOT);
    }

    public static void exclusive(Connection c, String metric) {
        Jdbc.advisoryXactLock(c, "MetricDefinitionLock.exclusive", key(metric));
    }

    /** For a write validated AGAINST the definition (a build's publish); blocks while the definition is being rewritten. */
    public static void shared(Connection c, String metric) {
        Jdbc.advisoryXactLockShared(c, "MetricDefinitionLock.shared", key(metric));
    }

    /** {@link #shared}, of each metric {@code entity} joins (#2288), in name order: after the entity's own lock. */
    public static void sharedJoinedBy(Connection c, EntityManifest entity) {
        entity.metricJoins().stream().map(EntityManifest.MetricJoin::metric).distinct().sorted()
            .forEach(name -> shared(c, name));
    }
}

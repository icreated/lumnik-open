package io.lumnik.hub.workflow;

import io.lumnik.hub.connector.delivery.DeliveryJudgment;
import io.lumnik.hub.connector.delivery.DeliveryJudgment.Judged;
import io.lumnik.hub.connector.delivery.SourceDelivery;
import io.lumnik.hub.connector.mapping.writer.RelationWriters;
import io.lumnik.hub.connector.mapping.writer.RelationWriters.Writer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The verdict on the sources feeding a Workflow's table, as a due or dormancy decision carries it (#2284): the
 * writers of {@code spec.on.table} ({@link RelationWriters}), each brought up to date ({@link DeliveryJudgment}), said
 * from the judgment's own snapshot. Four verdicts, never an absence: {@code healthy} (at least one writer declares a
 * delivery, every one delivered), {@code undeclared} (none declares one: the hub cannot say), {@code unhealthy} (the
 * ones that are not, listed) and {@code unavailable} (the walk or a judgment could not be read).
 */
@ApplicationScoped
public class WorkflowSourceHealth {

    static final String UNAVAILABLE_WHY = "the health of the sources feeding its table could not be read";
    static final String READS_AGAIN = "the health of the sources feeding its table reads again";

    @Inject RelationWriters writers;
    @Inject DeliveryJudgment judgment;

    /** The {@code source_health} object for {@code g}'s table now, said through the sweep's {@code conditions}: a
     *  warning when an unavailable episode starts, one line when it ends. */
    Map<String, Object> of(long tenant, WorkflowGraph g, Instant now, WorkflowConditions conditions) {
        String unavailable = null;
        List<Map<String, Object>> unhealthy = new ArrayList<>();
        boolean declared = false;
        try {
            for (Writer w : writers.of(tenant, List.of(g.table()))) {
                Judged j = judgeOrNull(tenant, w, now);
                if (j == null || !j.complete()) {
                    unavailable = "connector " + w.name() + " could not be judged";
                    break;
                }
                for (SourceDelivery d : j.endpoints()) {
                    declared = true;
                    if (!d.healthy()) unhealthy.add(source(w.name(), d));
                }
            }
        } catch (RuntimeException e) {
            unavailable = "its writers could not be read";
        }
        if (unavailable != null) {
            conditions.warnOnce(tenant, g.name(), WorkflowConditions.SOURCE_HEALTH, UNAVAILABLE_WHY + " (" + unavailable + ")");
            return Map.of("status", "unavailable");
        }
        conditions.resumed(tenant, g.name(), WorkflowConditions.SOURCE_HEALTH, READS_AGAIN);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("status", !unhealthy.isEmpty() ? "unhealthy" : declared ? "healthy" : "undeclared");
        if (!unhealthy.isEmpty()) evidence.put("sources", unhealthy);
        return evidence;
    }

    /** The verdict for one Workflow's tick, asked at most once — on its first decision to emit, never when the tick
     *  emits none. A sweep runs on one thread: the memo needs no lock. */
    Supplier<Map<String, Object>> once(long tenant, WorkflowGraph g, Instant now, WorkflowConditions conditions) {
        var memo = new Object() { Map<String, Object> verdict; };
        return () -> memo.verdict != null ? memo.verdict : (memo.verdict = of(tenant, g, now, conditions));
    }

    private Judged judgeOrNull(long tenant, Writer w, Instant now) {
        try {
            return judgment.bringUpToDate(tenant, w.id(), now);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, Object> source(String connector, SourceDelivery d) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("connector", connector);
        s.put("endpoint", d.endpoint());
        s.put("state", d.state());
        if (d.streakSince() != null) s.put("since", d.streakSince().toString());
        if (d.zone() != null) s.put("zone", d.zone());
        if (d.reason() != null) s.put("reason", d.reason());
        return s;
    }
}

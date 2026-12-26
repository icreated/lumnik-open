package io.lumnik.hub.workflow.entry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.text.Text;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.EventOutboxRow.Position;
import io.lumnik.hub.event.OutboxKey;
import io.lumnik.hub.process.watch.WatchTransition.Edge;
import io.lumnik.hub.process.watch.WatchTransition.Watch.State;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;
import io.lumnik.hub.workflow.WorkflowManifestParser;
import io.lumnik.hub.workflow.entry.EntryStore.Doc;
import io.lumnik.hub.workflow.entry.EntryStore.Watch;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * One carried version of one document, for one entry, in one transaction (#2232, export-on-workflow-entry spec §6–§9):
 * the watch is locked first, so an apply, an enable or a baseline committed meanwhile is what this reads; the document
 * is read at its position, so an older event (a replayed letter, a rewound cursor, a second hub) is nothing; an entry
 * writes the document, the next number of its never-deleted counter and the {@code workflow.entered} event together.
 */
@ApplicationScoped
public class EntryEvaluator {

    private static final ObjectMapper JSON = Mappers.writing().build();
    private static final String EMIT_SQL = "INSERT INTO core.event_outbox "
        + "(tenant_id, event_type, source, entity, entity_key, payload, dedup_key, occurred_at, created_at) "
        + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, NOW(), NOW()) "
        + "ON CONFLICT (tenant_id, dedup_key) WHERE dedup_key IS NOT NULL DO NOTHING";

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /**
     * {@code catchUp}: the baseline's own catch-up (an {@code UNKNOWN} watch whose snapshot is taken), not the live
     * consumer, which reads only an {@code OBSERVING} one.
     */
    public void evaluate(long tenant, WorkflowGraph g, EntryDef e, EventOutboxRow event, boolean catchUp) {
        Map<String, String> carried = event.getCarried();
        if (carried == null || event.getXactId() == null) return;
        String key = carried.get(g.key());
        if (Text.blank(key)) return;   // a document without an identity is not watched (the dormancy rule)
        Jdbc.transaction(adminDs, "EntryEvaluator.evaluate", c -> {
            evaluate(c, tenant, g, e, event, key, carried.get(g.column()), catchUp);
        });
    }

    private static void evaluate(Connection c, long tenant, WorkflowGraph g, EntryDef e, EventOutboxRow event,
                                 String key, String rawStatus, boolean catchUp) {
        // a look first, unlocked: a baseline holds an unknown entry's watch for its whole scan, and the live consumer,
        // which reads only an observing one, must not wait for it
        Optional<State> seen = EntryStore.stateOf(c, tenant, g.name(), e.name());
        if (seen.isEmpty() || !(seen.get() == State.OBSERVING || (catchUp && seen.get() == State.UNKNOWN))) return;
        // #2729: the next tick suspends it (EntryEpochs); until then, nothing is said in the scope the table left. Held to
        // the commit, and before the watch, as an Entity's apply takes them (#2761)
        if (!TableScope.held(c, tenant, g.scope(), g.table())) return;
        Optional<Watch> locked = EntryStore.lockWatch(c, tenant, g.name(), e.name());
        if (locked.isEmpty()) return;
        Watch w = locked.get();
        boolean open = w.state() == State.OBSERVING || (catchUp && w.state() == State.UNKNOWN && w.snapshot() != null);
        ObjectNode fingerprint = EntryFingerprint.of(g, e);
        if (!open || !w.fingerprint().equals(fingerprint)) return;
        // a write the baseline's snapshot already holds is in the baseline: evaluating it again would replay the past
        if (w.snapshot() != null && EntryStore.sees(w.snapshot(), event.getXactId())) return;
        String digest = AuditRecorder.sha256(key);
        Optional<Doc> doc = EntryStore.lockDoc(c, tenant, g.name(), e.name(), digest);
        Position at = new Position(event.getXactId(), event.getId());
        if (doc.isPresent() && doc.get().position() != null && at.compareTo(doc.get().position()) <= 0) return;
        String priorLast = doc.map(Doc::lastState).orElse(null);
        EntryEvaluation.Next next = EntryEvaluation.next(g, e, doc.map(Doc::state).orElse(null), priorLast, rawStatus);
        boolean entered = next.edge() == Edge.ENTER;
        Instant now = Instant.now();
        EntryStore.putDoc(c, tenant, g.name(), e.name(), digest, new Doc(key, next.state(), next.lastState(),
            entered ? now : doc.map(Doc::enteredAt).orElse(null), at));
        if (!entered) return;
        long seq = EntryStore.nextSeq(c, tenant, g.name(), e.name(), digest);
        emit(c, tenant, g, e, key, digest, seq, next.lastState(), priorLast, EntryFingerprint.digest(fingerprint), now,
            event.getId());
    }

    private static void emit(Connection c, long tenant, WorkflowGraph g, EntryDef e, String key, String digest, long seq,
                             String state, String fromState, String definition, Instant observedAt, long sourceEvent) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("workflow", g.name());
        payload.put("entry", e.name());
        payload.put("doc_key", key);
        payload.put("entry_seq", seq);
        payload.put("state", state);
        payload.put("from_state", fromState);
        payload.put("definition", definition);
        payload.put("observed_at", observedAt.toString());
        payload.put("source_event", sourceEvent);
        String json;
        try {
            json = JSON.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("workflow.entered: payload not written", ex);
        }
        Jdbc.update(c, "EntryEvaluator.emit", EMIT_SQL, ps -> {
            ps.setLong(1, tenant);
            ps.setString(2, WorkflowManifestParser.ENTERED_PREFIX + g.name() + "." + e.name());
            ps.setString(3, "workflow:" + g.name());
            ps.setString(4, g.table());
            ps.setString(5, OutboxKey.bounded(key));
            ps.setString(6, json);
            ps.setString(7, dedupKey(tenant, g.name(), e.name(), digest, seq));
        });
    }

    /**
     * One event per entry: a replay writes nothing more. Spec §6's form while it fits {@code dedup_key}; beyond, a digest
     * of it ({@link OutboxKey#bounded}), as every long key of the outbox.
     */
    static String dedupKey(long tenant, String workflow, String entry, String docDigest, long seq) {
        return OutboxKey.bounded("workflow-entered:" + tenant + ":" + workflow + ":" + entry + ":" + docDigest + ":"
            + seq);
    }
}

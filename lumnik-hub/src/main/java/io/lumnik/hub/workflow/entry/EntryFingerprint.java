package io.lumnik.hub.workflow.entry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;

import java.util.Comparator;

import static io.lumnik.hub.workflow.WorkflowManifestParser.norm;

/**
 * What decides an entry's membership (#2232, export-on-workflow-entry spec §8): the table, the status column, the key,
 * the set, and the whole resolver — every declared code with its aliases, since an alias added to a state outside the
 * set turns an unknown value into an exit. Labels, transitions, {@code initial} and {@code terminal} decide nothing and
 * stay out. An apply that renders the same fingerprint keeps the observation; another one starts an epoch.
 */
public final class EntryFingerprint {

    private static final ObjectMapper JSON = Mappers.canonical().build();

    private EntryFingerprint() {}

    public static ObjectNode of(WorkflowGraph g, EntryDef e) {
        ObjectNode f = JSON.createObjectNode();
        f.put("table", g.table());
        f.put("column", g.column());
        f.put("key", g.key());
        ArrayNode states = f.putArray("states");
        e.states().stream().sorted().forEach(states::add);
        ArrayNode resolver = f.putArray("resolver");
        g.states().stream().sorted(Comparator.comparing(WorkflowGraph.StateDto::code)).forEach(s -> {
            ObjectNode state = resolver.addObject();
            state.put("code", s.code());
            ArrayNode aliases = state.putArray("aliases");
            s.aliases().stream().map(a -> norm(a)).sorted().forEach(aliases::add);
        });
        return f;
    }

    /** {@code sha256:} and the hex digest of the fingerprint as written: its fields in a fixed order, its lists sorted. */
    public static String digest(JsonNode fingerprint) {
        try {
            return "sha256:" + AuditRecorder.sha256(JSON.writeValueAsString(fingerprint));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a fingerprint could not be written", e);   // never for a tree
        }
    }
}

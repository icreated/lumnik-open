package io.lumnik.hub.connector.rest.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ScriptVersion;
import io.lumnik.hub.connector.api.types.SkipReason;
import io.lumnik.hub.connector.api.types.WriteOutcome;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.mapping.MappingEngine;
import io.lumnik.hub.connector.mapping.MappingState;
import io.lumnik.hub.connector.mapping.MappingValidationException;
import io.lumnik.hub.connector.mapping.spec.MappingSpec;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.connector.mapping.writer.MultiTargetWriter;
import io.lumnik.hub.sql.PgText;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.UUID;

/**
 * ConnectorEngine bridge writer for {@code rest-generic} connectors.
 *
 * <p>Parses the hybrid {@code target} spec from the merged endpoint config and writes the batch via
 * {@link MultiTargetWriter} (a {@link MappingTarget.HybridJsonb} target) — the shared write path, no
 * write logic forked. An endpoint {@code mapping} (#1617) runs the hooks over each item's promoted columns, then the
 * columns land from the mapped row and {@code data} from the item, untouched.
 */
public class RestEndpointWriter implements ItemWriter<Map<String, Object>> {

    private final MultiTargetWriter writer;
    private final MappingEngine engine;
    private final ObjectMapper mapper;
    private long cellErrors;
    private final SequencedSet<ScriptVersion> scripts = new LinkedHashSet<>();

    public RestEndpointWriter(MultiTargetWriter writer, MappingEngine engine, ObjectMapper mapper) {
        this.writer = writer;
        this.engine = engine;
        this.mapper = mapper;
    }

    /**
     * An item holding a NUL byte anywhere is dead-lettered alone, before the mapping and whether there is one (#1855):
     * {@code data} keeps the item whole, so no hook can clean it, and the {@code jsonb} column would refuse it and fail
     * the whole batch.
     */
    @Override
    public WriteOutcome write(List<Map<String, Object>> items, ConnectorContext ctx) {
        List<Map<String, Object>> storable = new ArrayList<>(items.size());
        List<WriteOutcome.SkippedRecord> refused = new ArrayList<>();
        for (Map<String, Object> item : items) {
            if (item == null) {
                refused.add(new WriteOutcome.SkippedRecord(Map.of(), new SkipReason.MappingFailed("item",
                    "the source sent null where a row belongs: a row it does not show this caller, or one it no longer has")));
                continue;
            }
            if (!PgText.holdsNul(item)) {
                storable.add(item);
                continue;
            }
            String field = item.entrySet().stream().filter(e -> PgText.holdsNul(e.getKey()) || PgText.holdsNul(e.getValue()))
                .map(e -> PgText.storable(e.getKey())).findFirst().orElse("item");
            refused.add(new WriteOutcome.SkippedRecord(item, new SkipReason.MappingFailed(field,
                "the item holds a NUL byte (0x00), which cannot be stored; it is kept whole, so no hook can remove it")));
        }
        WriteOutcome written = writeStorable(storable, ctx);
        if (refused.isEmpty()) return written;
        List<WriteOutcome.SkippedRecord> skipped = new ArrayList<>(refused);
        int count = switch (written) {
            case WriteOutcome.AllWritten a -> a.count();
            case WriteOutcome.PartialWrite p -> {
                skipped.addAll(p.skipped());
                yield p.written();
            }
            case WriteOutcome.AllFailed f -> throw new IllegalStateException("the hybrid write cannot fail whole");
        };
        return new WriteOutcome.PartialWrite(count, skipped);
    }

    private WriteOutcome writeStorable(List<Map<String, Object>> items, ConnectorContext ctx) {
        if (items.isEmpty()) return new WriteOutcome.AllWritten(0);

        @SuppressWarnings("unchecked")
        Map<String, Object> targetCfg = (Map<String, Object>) ctx.config().get("target");
        HybridJsonbSpec spec = parseHybridSpec(targetCfg);

        MappingTarget.HybridJsonb hybrid =
            new MappingTarget.HybridJsonb(spec.table(), spec.uniqueKeyPath(), spec.promote(), ctx.endpointId(),
                spec.uniqueKeyTransform());

        // A write outside a run names none (#2164): a made-up id would read as a run's provenance.
        UUID runId = ctx.runId();
        String mappingId = "rest:" + ctx.connectorName();
        MappingSpec mapping = mappingOf(mappingId, ctx.config());
        if (mapping == null) {
            cellErrors += writer.writeHybrid(hybrid, items, null, ctx.tenantId(), runId, mappingId, "rest",
                ctx.connectorId());
            return new WriteOutcome.AllWritten(items.size());
        }
        // A carry outlives a chunk only through the csv reader's cursor; here it would restart unseen at each one.
        if (engine.carriesState(mapping.cell())) {
            throw new MappingValidationException("a hook that carries a value from one row to the next (fill-down) "
                + "does not run on a REST endpoint — each item holds its own values");
        }

        int[] unreadable = new int[items.size()];
        MappingState state = engine.state(ctx.tenantId());   // its tenant's units (#2542)
        List<Map<String, Object>> mapped = engine.transformEach(mapping,
            HybridJsonbWriter.promoted(spec, items, i -> unreadable[i]++), state);
        List<Map<String, Object>> keptItems = new ArrayList<>(items.size());
        List<Map<String, Object>> keptCells = new ArrayList<>(items.size());
        List<Map<String, Object>> droppedItems = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            if (mapped.get(i) == null) {
                droppedItems.add(items.get(i));
                continue;
            }
            keptItems.add(items.get(i));
            keptCells.add(mapped.get(i));
            cellErrors += unreadable[i];   // counted for what is written, as the engine counts a dead letter's
        }
        cellErrors += state.counters().cellErrors().get()
            + writer.writeHybrid(hybrid, keptItems, keptCells, ctx.tenantId(), runId, mappingId, "rest",
                ctx.connectorId());
        scripts.addAll(state.scripts());
        return MappingEngine.writeOutcome(items.size(), asItems(state.dropped(), droppedItems));
    }

    /**
     * Each drop as the item it came from: a dead letter keeps what the API sent, not its promoted columns. One drop per
     * dropped item, in item order — transformEach maps the items one by one and refuses a row made several.
     */
    private static List<MappingState.DroppedRow> asItems(List<MappingState.DroppedRow> drops,
                                                         List<Map<String, Object>> droppedItems) {
        if (drops.size() != droppedItems.size()) {
            throw new IllegalStateException("the mapping recorded " + drops.size() + " drops for "
                + droppedItems.size() + " dropped items");
        }
        List<MappingState.DroppedRow> out = new ArrayList<>(drops.size());
        for (int k = 0; k < drops.size(); k++) out.add(new MappingState.DroppedRow(droppedItems.get(k), drops.get(k).reason()));
        return out;
    }

    /** The endpoint's {@code mapping} as a spec over its promoted columns, or {@code null} without one. */
    MappingSpec mappingOf(String id, Map<String, Object> config) {
        if (!(config.get("mapping") instanceof Map<?, ?> block)) return null;
        return MappingSpec.fromBlock(id, null, "promoted columns of " + id, mapper.valueToTree(block));
    }

    /** Promoted values that did not read as their column's type: the row is written, the cell NULL (#1398). */
    @Override
    public long drainCellErrors() {
        long n = cellErrors;
        cellErrors = 0;
        return n;
    }

    /** The versions of the Kotlin scripts the mapping ran (#1430). */
    @Override
    public SequencedSet<ScriptVersion> drainScripts() {
        SequencedSet<ScriptVersion> ran = new LinkedHashSet<>(scripts);
        scripts.clear();
        return ran;
    }

    /** Parses the {@link HybridJsonbSpec} (table / unique key / promote) from the endpoint target config. */
    HybridJsonbSpec parseHybridSpec(Map<String, Object> t) {
        // The parse (and its DDL-identifier guard) lives on the spec itself — one parser,
        // every reader. This wrapper stays for the writer's existing call sites and tests.
        HybridJsonbSpec spec = HybridJsonbSpec.fromTargetConfig(t);
        // The validator requires it; a config stored past it must not fall to a one-shot load's rule, a row known by
        // its content (#2704), and add a version of each row at every run.
        if (spec.uniqueKeyPath() == null) {
            throw new ConfigValidationException("target.unique_key is required on " + spec.table());
        }
        return spec;
    }
}

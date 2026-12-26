package io.lumnik.hub.connector.mapping;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ScriptVersion;
import io.lumnik.hub.connector.api.types.SkipReason;
import io.lumnik.hub.sql.PgText;
import io.lumnik.hub.connector.api.types.WriteOutcome;
import io.lumnik.hub.connector.mapping.carry.CarryCodec;
import io.lumnik.hub.connector.mapping.carry.MappingCarry;
import io.lumnik.hub.connector.mapping.carry.MappingFingerprint;
import io.lumnik.hub.connector.mapping.carry.StaleCarryException;
import io.lumnik.hub.connector.mapping.hooks.HookCatalog;
import io.lumnik.hub.connector.mapping.hooks.HookDescriptor.Tier;
import io.lumnik.hub.connector.mapping.hooks.RowHook;
import io.lumnik.hub.connector.mapping.spec.ErrorPolicy;
import io.lumnik.hub.connector.mapping.spec.HookInvocation;
import io.lumnik.hub.connector.mapping.spec.MappingSpec;
import io.lumnik.hub.connector.mapping.writer.MultiTargetWriter;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.unit.UnitsStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Executes a MappingSpec pipeline: Dataset hooks (one-shot) → Row hooks (streaming) → Cell hooks (per cell).
 *
 * <h2>Usage from a ConnectorType</h2>
 * <pre>{@code
 * @ApplicationScoped
 * @ConnectorTypeId("my-source")
 * public class MyConnectorType implements ConnectorType {
 *   @Inject MappingEngine mappingEngine;
 *
 *   @Override
 *   public ItemWriter<?> writer(ConnectorContext ctx) {
 *     MappingSpec spec = buildSpec(ctx.config());  // the type builds its spec from its own config
 *     return mappingEngine.itemWriter(spec);
 *   }
 * }
 * }</pre>
 *
 * <p>End-of-stream flush gives aggregator hooks a chance to emit their last buffered group.
 *
 * <p>Thread-safety: {@code transformAndWrite} builds a fresh {@link MappingState} on every call,
 * and every call is one chunk, not one run — see {@link MappingState}'s javadoc for the
 * consequence.
 */
@ApplicationScoped
public class MappingEngine {

  @Inject HookCatalog catalog;
  @Inject MultiTargetWriter multiWriter;
  @Inject UnitsStore units;

  /**
   * Transform a chunk of rows through the mapping pipeline.
   *
   * @param spec        validated mapping
   * @param input       chunk rows (mutated in-place by cell hooks)
   * @param state       cross-chunk state (carries aggregator buffers + counters)
   * @param endOfStream true if this is the last chunk; flush aggregator buffers
   */
  public List<Map<String, Object>> transform(
      MappingSpec spec,
      List<Map<String, Object>> input,
      MappingState state,
      boolean endOfStream) {

    validateHookParams(spec, state);

    List<Map<String, Object>> rows = new ArrayList<>(input);
    state.counters().rowsIn().addAndGet(rows.size());

    rows = applyDatasetHooks(spec, rows, state);
    rows = applyRowHooks(spec, rows, state);
    if (endOfStream) flushRowHooks(spec, rows, state);
    rows = refuseNulBytes(applyCellHooks(spec, rows, state), state);

    state.counters().rowsOut().addAndGet(rows.size());
    return rows;
  }

  /**
   * The mapping over each row on its own (#1617): element {@code i} of the result is what row {@code i} became, or
   * {@code null} when a hook dropped it (and recorded why in {@code state.dropped()}). For a target that writes each
   * row beside the payload it came from — a REST item — so a row is never separated from its payload. A row that
   * becomes several, or a mapping that buffers rows ({@code aggregator}), has no payload to land beside: refused.
   */
  public List<Map<String, Object>> transformEach(MappingSpec spec, List<Map<String, Object>> input,
                                                 MappingState state) {
    validateHookParams(spec, state);
    if (spec.row().stream().anyMatch(inv -> "aggregator".equals(inv.name()))) {
      throw new MappingValidationException("aggregator merges rows, and each row here lands beside its own payload");
    }
    List<Map<String, Object>> out = new ArrayList<>(input.size());
    for (Map<String, Object> row : input) {
      List<Map<String, Object>> rows = applyDatasetHooks(spec, new ArrayList<>(List.of(row)), state);
      rows = applyCellHooks(spec, applyRowHooks(spec, rows, state), state);
      if (rows.size() > 1) {
        throw new MappingValidationException("the mapping made " + rows.size() + " rows of one — each row here lands "
            + "beside its own payload, so a hook may change or drop a row, not split it");
      }
      rows = refuseNulBytes(rows, state);   // after the split check: a fragment it drops must not hide the split
      out.add(rows.isEmpty() ? null : rows.getFirst());
    }
    return out;
  }

  /**
   * Resolve and validate every hook ONCE, before any row. Params are invariant across the
   * chunk, so a param-shape refusal that hooks used to run per row — and that slipped through
   * entirely on an empty chunk, since {@code apply()} never fired — now fires here, exactly once.
   * An UNKNOWN hook is refused here too, for the same reason: refused inside the per-row loop, it
   * would slip past an empty chunk. A unit a cell hook names is read in the tenant's units the chunk's cells are read
   * in ({@link MappingState#vocabulary}), as at the connector's apply (#2547 review).
   */
  private void validateHookParams(MappingSpec spec, MappingState state) {
    Supplier<Vocabulary> units = state::vocabulary;
    for (HookInvocation inv : spec.dataset()) catalog.validate(Tier.DATASET, inv.name(), inv.params(), units);
    for (HookInvocation inv : spec.row()) catalog.validate(Tier.ROW, inv.name(), inv.params(), units);
    for (HookInvocation inv : spec.cell()) catalog.validate(Tier.CELL, inv.name(), inv.params(), units);
  }

  /** Tier 1: dataset hooks (one-shot, may rewrite the whole chunk). */
  private List<Map<String, Object>> applyDatasetHooks(
      MappingSpec spec, List<Map<String, Object>> rows, MappingState state) {
    for (HookInvocation inv : spec.dataset()) {
      rows = catalog.dataset(inv.name()).apply(rows, inv.params(), state);
    }
    return rows;
  }

  /** Tier 2: row hooks (streaming per row; split-row emits N, aggregator may emit 0 until flush). */
  private List<Map<String, Object>> applyRowHooks(
      MappingSpec spec, List<Map<String, Object>> rows, MappingState state) {
    List<Map<String, Object>> postRow = new ArrayList<>();
    for (Map<String, Object> row : rows) {
      postRow.addAll(runRowChain(spec, row, state));
    }
    return postRow;
  }

  /**
   * Run the full row-hook chain over a single row, fanning out as hooks emit.
   *
   * <p>Defensive net (anti-phantom-protection): a dropping hook MUST record why in
   * {@code state.dropped()} — see {@code ValidateRowHook}. If the chain instead emits nothing
   * for this row and nothing was recorded, that is a future hook bug reintroducing the silent-drop
   * defect this task fixes; record a {@code MappingFailed} so the row is never simply lost.
   * Per-culprit, not per-spec: stood down only when the hook that actually emptied the chain
   * ({@code lastHook}) is the {@code aggregator} — buffering fan-in legitimately emits 0 rows per
   * input until its key changes (or {@code flush} at end-of-stream), which is not a drop. Any
   * OTHER hook emptying the chain still trips the net, whether or not an aggregator sits
   * elsewhere in the spec: the aggregator's mere presence must never mask a different hook's bug.
   */
  private List<Map<String, Object>> runRowChain(
      MappingSpec spec, Map<String, Object> row, MappingState state) {
    List<Map<String, Object>> current = List.of(row);
    int droppedBefore = state.dropped().size();
    String lastHook = null;
    for (HookInvocation inv : spec.row()) {
      RowHook hook = catalog.row(inv.name());
      if (hook == null) {
        throw new MappingValidationException("unknown row hook: " + inv.name());
      }
      List<Map<String, Object>> next = new ArrayList<>();
      for (Map<String, Object> r : current) {
        next.addAll(hook.apply(r, inv.params(), state));
      }
      current = next;
      lastHook = inv.name();
      if (current.isEmpty()) break;
    }
    boolean emptiedByAggregator = "aggregator".equals(lastHook);
    if (current.isEmpty() && !emptiedByAggregator && state.dropped().size() == droppedBefore) {
      state.dropped().add(new MappingState.DroppedRow(new HashMap<>(row),
          new SkipReason.MappingFailed(lastHook, "hook emitted no rows without declaring a drop")));
    }
    return current;
  }

  /** End-of-stream flush — gives aggregators a chance to emit the last buffered group. */
  private void flushRowHooks(MappingSpec spec, List<Map<String, Object>> rows, MappingState state) {
    for (HookInvocation inv : spec.row()) {
      RowHook hook = catalog.row(inv.name());
      if (hook != null) {
        rows.addAll(hook.flush(inv.params(), state));
      }
    }
  }

  /**
   * Tier 3: cell hooks (per cell of each row, mutates in place). A cell a hook could not deliver follows the
   * mapping's {@code on-error} for its column (#1408): {@code soft} keeps the row, {@code dlq} drops it as it was
   * read — its cell is then not counted, the count says what was <em>written</em> — and {@code fail} stops.
   */
  private List<Map<String, Object>> applyCellHooks(MappingSpec spec, List<Map<String, Object>> rows,
                                                   MappingState state) {
    ErrorPolicy policy = spec.onError();
    // The all-soft path keeps no copy of the row as it was read: only a dead letter needs one.
    if (policy.isSoft()) {
      rows.forEach(row -> applyCellChain(spec, row, state));
      return rows;
    }
    // CellHook.apply returns nothing: a hook that could not deliver its cell calls MappingState.refuseCell, which
    // counts it — so the counter's move IS the failure — and may keep why (#1968, #1971). atCellHook clears the
    // reason, so it is read right after its own hook. Safe because a MappingState is one chunk on one thread.
    // A hook without `column:` (an every-column one) follows `default`, and its letter names the hook instead.
    AtomicLong cellErrors = state.counters().cellErrors();
    List<Map<String, Object>> kept = new ArrayList<>(rows.size());
    rows:
    for (Map<String, Object> row : rows) {
      Map<String, Object> read = new HashMap<>(row);
      long rowStart = cellErrors.get();
      for (int i = 0; i < spec.cell().size(); i++) {
        HookInvocation inv = spec.cell().get(i);
        state.atCellHook(i);
        long before = cellErrors.get();
        catalog.cell(inv.name()).apply(row, inv.params(), state);
        if (cellErrors.get() == before) continue;
        String column = inv.params().path("column").asText();
        String refusal = state.cellRefusal();
        String why = refusal == null ? "" : ": " + refusal;   // a hook that gives no reason keeps the bare sentence
        switch (policy.modeFor(column)) {
          case SOFT -> { }
          case FAIL -> throw new MappingValidationException("on-error: fail — " + inv.name()
              + (column.isEmpty() ? " could not read a value" : " could not read a value of column '" + column + "'")
              + why);
          case DLQ -> {
            cellErrors.set(rowStart);
            state.dropped().add(new MappingState.DroppedRow(read, new SkipReason.MappingFailed(
                column.isEmpty() ? inv.name() : column, inv.name() + " could not read the value" + why)));
            continue rows;
          }
        }
      }
      kept.add(row);
    }
    return kept;
  }

  /**
   * The last word of the cell tier: a row that still holds a NUL byte in a value, nested ones included, is dropped alone (#1855).
   * PostgreSQL refuses U+0000 in {@code text} (22021), and the refusal used to fail the whole chunk and then the run.
   * The reason names the column and, for a text value, the hook that removes the byte; the value is never quoted
   * in a message, and the dead letter stores the row safely itself.
   */
  private static List<Map<String, Object>> refuseNulBytes(List<Map<String, Object>> rows, MappingState state) {
    List<Map<String, Object>> kept = null;   // built at the first offender: a chunk without one is returned as it came
    for (int i = 0; i < rows.size(); i++) {
      Map<String, Object> row = rows.get(i);
      String column = nulColumn(row);
      if (column == null) {
        if (kept != null) kept.add(row);
        continue;
      }
      if (kept == null) kept = new ArrayList<>(rows.subList(0, i));
      String how = row.get(column) instanceof CharSequence
          ? "remove it with cell: clean: { columns: [" + column + "], remove-control-chars: true }"
          : "it is inside a nested value, which no hook reaches";
      state.dropped().add(new MappingState.DroppedRow(row, new SkipReason.MappingFailed(column,
          "the value holds a NUL byte (0x00), which cannot be stored — " + how)));
    }
    return kept == null ? rows : kept;
  }

  /** The first column of {@code row} whose text holds a NUL byte, or {@code null}. */
  private static String nulColumn(Map<String, Object> row) {
    for (Map.Entry<String, Object> e : row.entrySet()) {
      if (PgText.holdsNul(e.getValue())) return e.getKey();
    }
    return null;
  }

  private void applyCellChain(MappingSpec spec, Map<String, Object> row, MappingState state) {
    for (int i = 0; i < spec.cell().size(); i++) {
      HookInvocation inv = spec.cell().get(i);
      state.atCellHook(i);
      catalog.cell(inv.name()).apply(row, inv.params(), state);
    }
  }

  /** What {@code mapping} (null: none) needs from the source's own columns (#2721). */
  public SourceColumns sourceColumns(JsonNode mapping) {
    return SourceColumns.of(mapping, catalog);
  }

  /** Whether one of these cell hooks carries values across rows — its state then outlives the chunk (#1452). */
  public boolean carriesState(List<HookInvocation> cell) {
    return cell.stream().map(inv -> catalog.cell(inv.name())).anyMatch(h -> h != null && h.carriesState());
  }

  /**
   * Transform a chunk and write to all configured targets in one logical step.
   * The current transaction (managed by caller) holds the writes together.
   */
  public MappingOutcome transformAndWrite(MappingSpec spec, List<Map<String, Object>> input,
                                Long tenantId, UUID runId, boolean endOfStream,
                                UUID connectorId, List<String> tags) {
    return transformAndWrite(spec, input, tenantId, runId, endOfStream, connectorId, tags, Map.of());
  }

  /**
   * @param sourceTypeHints source-declared column types, forwarded to the writer for DDL typing.
   * @return the rows this transform dropped (empty when every source row was written) — the
   *         mapping tier's honest count, source of {@code WriteOutcome.PartialWrite} — paired
   *         with how many cells the pipeline's cell hooks nulled because they could not parse
   *         the value; see {@link MappingOutcome}.
   * @throws MappingValidationException if more drops were recorded than source rows came in —
   *         belt-and-braces against a hook composition the validator doesn't refuse (e.g. a
   *         custom/future dropping hook placed after {@code split-row}) that would otherwise
   *         drop fanned fragments individually and corrupt {@code records_out} into a negative
   *         count. Refusing the run beats silently persisting the lie this task exists to fix.
   */
  public MappingOutcome transformAndWrite(MappingSpec spec, List<Map<String, Object>> input,
                                Long tenantId, UUID runId, boolean endOfStream,
                                UUID connectorId, List<String> tags,
                                Map<String, String> sourceTypeHints) {
    MappingState state = state(tenantId);
    var transformed = transform(spec, input, state, endOfStream);
    return write(spec, input.size(), transformed, state, tenantId, runId, connectorId, tags,
        sourceTypeHints, null);
  }

  /**
   * The {@code ItemWriter.prepare} half of a chunk, called OUTSIDE the write transaction: runs the
   * chunk's one transform — fresh {@link MappingState}, {@code endOfStream=false} like every
   * {@link #itemWriter} write — and, when the spec has a RAG target, renders and embeds the chunk
   * texts ahead of time: the one network call ({@code embedAll}), no JDBC but the tenant's units — read once, on a
   * connection of their own, when a cell first asks ({@link #state}) — no tenant-scoped connection.
   * {@link #writePrepared} then writes these rows without transforming them again;
   * {@link PreparedChunk} says why the chunk is never transformed twice.
   */
  /** @param carryIn what the mapping's carrying hooks held after the previous chunk of this file; null: start empty. */
  public PreparedChunk prepare(MappingSpec spec, List<Map<String, Object>> input, Long tenantId, UUID runId,
                               Map<String, Map<String, Object>> carryIn) {
    MappingState state = state(tenantId);
    if (carryIn != null) state.seedCarry(carryIn);
    var transformed = transform(spec, input, state, false);
    Map<String, float[]> vectors = multiWriter.prepare(spec.targets(), transformed, tenantId, runId,
        spec.id(), spec.version(), spec.id());
    return new PreparedChunk(input.size(), transformed, state, vectors);
  }

  /** Writes a {@link #prepare}d chunk in the caller's transaction: {@link #transformAndWrite}'s
   *  outcome and refusal, without its transform. */
  public MappingOutcome writePrepared(MappingSpec spec, PreparedChunk chunk, Long tenantId, UUID runId,
                                      UUID connectorId, List<String> tags,
                                      Map<String, String> sourceTypeHints) {
    return write(spec, chunk.sourceRows(), chunk.rows(), chunk.state(), tenantId, runId, connectorId,
        tags, sourceTypeHints, chunk.vectors());
  }

  /** @param preparedVectors row_hash → vector embedded by {@link #prepare}; {@code null} embeds inline. */
  private MappingOutcome write(MappingSpec spec, int sourceRows, List<Map<String, Object>> transformed,
                               MappingState state, Long tenantId, UUID runId, UUID connectorId,
                               List<String> tags, Map<String, String> sourceTypeHints,
                               Map<String, float[]> preparedVectors) {
    if (state.dropped().size() > sourceRows) {
      throw new MappingValidationException(
          "mapping recorded " + state.dropped().size() + " drops for " + sourceRows
              + " source rows — a hook dropped fanned fragments individually (e.g. validate-row "
              + "after split-row), which would corrupt records_out into a negative count; "
              + "refusing to write");
    }
    multiWriter.write(spec.targets(), transformed, tenantId, runId,
        spec.id(), spec.version(), spec.id(), connectorId, tags, sourceTypeHints, preparedVectors);
    return new MappingOutcome(state.dropped(), state.counters().cellErrors().get(), state.scripts());
  }

  /** What a chunk of {@code records} became when the mapping dropped {@code drops}: the engine's conservation input. */
  public static WriteOutcome writeOutcome(int records, List<MappingState.DroppedRow> drops) {
    if (drops.isEmpty()) return new WriteOutcome.AllWritten(records);
    return new WriteOutcome.PartialWrite(records - drops.size(),
        drops.stream().map(d -> new WriteOutcome.SkippedRecord(d.row(), d.reason())).toList());
  }

  /**
   * Wraps a {@link MappingSpec} into a {@code ChunkExecutor}-ready {@link ItemWriter} — the ONE
   * seam every MappingSpec-driven {@code ConnectorType} (csv-file, jdbc-generic, kafka) should
   * build its writer through, instead of a bare write-only lambda. A lambda can only implement
   * {@code ItemWriter}'s single abstract method, so it can never reach the {@code prepare} hook —
   * whatever RAG target a mapping declares would keep embedding inside the write transaction
   * regardless of how many call sites exist. This factory is the fix at the root, not per-type.
   */
  public ItemWriter<Map<String, Object>> itemWriter(MappingSpec spec) {
    return itemWriter(spec, ctx -> Map.of());
  }

  /**
   * A chunk's state: its rows read in {@code tenantId}'s units, the catalogue's and its own (#2542), read once when a
   * cell first asks — parse-quantity — on a connection of their own; the catalogue's alone for a chunk with no tenant.
   */
  public MappingState state(Long tenantId) {
    return new MappingState(() -> tenantId == null ? Vocabulary.CATALOGUE
        : units.vocabulary(ManifestOwner.of(tenantId)));
  }

  /** @param sourceTypeHints per-chunk source-declared column types (jdbc-generic; csv-file has none). */
  public ItemWriter<Map<String, Object>> itemWriter(MappingSpec spec,
      Function<ConnectorContext, Map<String, String>> sourceTypeHints) {
    return new MappingSpecItemWriter(this, spec, sourceTypeHints);
  }

  /**
   * Per-chunk bridge between {@code ItemWriter}'s two-phase lifecycle and
   * {@link #prepare}/{@link #writePrepared}/{@link #transformAndWrite}. {@code ConnectorType.writer(ctx)}
   * is called once per chunk by {@code ChunkExecutor} (a fresh {@code Prepared} step per
   * {@code executeChunk}), so a fresh instance of this class is built every chunk — its
   * {@code prepared} and {@code cellErrors} fields cannot leak across chunks or tenants: there is
   * no bean-scoped storage for a later chunk to read, the fields die with this object at the end
   * of the chunk. {@code cellErrors} is additionally drained (zeroed) by {@link #drainCellErrors},
   * mirroring {@code ItemReader.drainMalformed()} on the reader side.
   *
   * <p>When {@code prepare()} ran, {@code write()} lands the chunk it prepared — and refuses any
   * other list, whose rows it would otherwise not be landing. When it did not (a writer used
   * outside {@code ChunkExecutor}), {@code write()} transforms and writes in one step. Either way
   * the chunk is transformed exactly once, so that transform's cell-error count is the chunk's.
   */
  private static final class MappingSpecItemWriter implements ItemWriter<Map<String, Object>> {
    private final MappingEngine engine;
    private final MappingSpec spec;
    private final Function<ConnectorContext, Map<String, String>> sourceTypeHints;
    private List<Map<String, Object>> preparedFor;
    private PreparedChunk prepared;
    private long cellErrors;
    private final SequencedSet<ScriptVersion> scripts = new LinkedHashSet<>();

    MappingSpecItemWriter(MappingEngine engine, MappingSpec spec,
        Function<ConnectorContext, Map<String, String>> sourceTypeHints) {
      this.engine = engine;
      this.spec = spec;
      this.sourceTypeHints = sourceTypeHints;
    }

    @Override
    public void prepare(List<Map<String, Object>> records, ConnectorContext ctx) {
      prepare(records, ctx, null, true);
    }

    /**
     * The carry's three rules (#1452), only for a mapping whose cell hooks carry state: a chunk that starts a file
     * starts empty; any other one needs the stored carry, of THIS mapping; the carry out is encoded here, before the
     * write transaction, so a value that cannot be stored fails the chunk before anything is written.
     */
    @Override
    public JsonNode prepare(List<Map<String, Object>> records, ConnectorContext ctx, JsonNode carryIn,
                            boolean startsAFile) {
      boolean carries = engine.carriesState(spec.cell());
      String fingerprint = carries ? MappingFingerprint.of(spec) : null;
      MappingCarry in = carries && !startsAFile ? storedCarry(carryIn, fingerprint) : null;
      prepared = engine.prepare(spec, records, ctx.tenantId(), ctx.runId(), in == null ? null : in.declarations());
      preparedFor = records;
      return carries ? CarryCodec.encode(new MappingCarry(fingerprint, prepared.state().carried())) : null;
    }

    private static MappingCarry storedCarry(JsonNode carryIn, String fingerprint) {
      MappingCarry stored = CarryCodec.decode(carryIn);
      if (stored == null) {
        throw new StaleCarryException("this file is resumed mid-way and no carried values are stored for it — the "
            + "mapping gained a carrying hook since; " + StaleCarryException.RESET);
      }
      if (!stored.fingerprint().equals(fingerprint)) {
        throw new StaleCarryException("the mapping changed since this file's carried values were stored — they belong "
            + "to another mapping; " + StaleCarryException.RESET);
      }
      return stored;
    }

    @Override
    public WriteOutcome write(List<Map<String, Object>> items, ConnectorContext ctx) {
      MappingOutcome outcome;
      if (prepared == null) {
        outcome = engine.transformAndWrite(spec, items, ctx.tenantId(), ctx.runId(), /* endOfStream */ false,
            ctx.connectorId(), List.of(), sourceTypeHints.apply(ctx));
      } else {
        if (items != preparedFor) {
          throw new IllegalStateException("write() must be handed the records prepare() was given");
        }
        outcome = engine.writePrepared(spec, prepared, ctx.tenantId(), ctx.runId(), ctx.connectorId(),
            List.of(), sourceTypeHints.apply(ctx));
        prepared = null;
        preparedFor = null;
      }
      cellErrors += outcome.cellErrors();
      scripts.addAll(outcome.scripts());
      return writeOutcome(items.size(), outcome.dropped());
    }

    @Override
    public long drainCellErrors() {
      long n = cellErrors;
      cellErrors = 0;
      return n;
    }

    @Override
    public SequencedSet<ScriptVersion> drainScripts() {
      SequencedSet<ScriptVersion> ran = new LinkedHashSet<>(scripts);
      scripts.clear();
      return ran;
    }
  }
}

package io.lumnik.hub.connector.runtime;

import com.fasterxml.jackson.databind.node.TextNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.connector.api.ConnectorType;
import io.lumnik.hub.connector.api.ItemReader;
import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.types.ChunkResult;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.api.types.StreamEnd;
import io.lumnik.hub.connector.api.types.TriggerMode;
import io.lumnik.hub.connector.api.types.WriteOutcome;
import io.lumnik.hub.connector.api.types.WritePerformanceProfile;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorCursorEntity;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.repository.ConnectorCursorEntityRepository;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.testsupport.EventItSupport;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Status;
import jakarta.transaction.TransactionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the transactional boundary of {@link ChunkExecutor#executeChunk}.
 *
 * <p>The chunk used to run entirely inside ONE {@code @Transactional} method, so the pooled
 * {@code default} connection (and its {@code SET LOCAL app.current_tenant}) was held across
 * {@code reader.read(...)} — a round-trip to the customer's legacy source system. Under real
 * ingestion that exhausted the 20-slot Agroal pool.
 *
 * <p>Two properties are pinned here, and they pull in opposite directions:
 * <ol>
 *   <li><b>Latency</b> — the source round-trip must happen with NO transaction active.</li>
 *   <li><b>Atomicity</b> — the write, the cursor and the run counters must still commit
 *       together, or a cursor could advance past rows that were never written (silent data
 *       loss). So a transaction MUST be active during the write, and a writer failure must
 *       leave the cursor untouched.</li>
 * </ol>
 *
 * <p>The recorders are <b>fail-closed</b>: each is initialised to {@code true} ("a transaction
 * was active"), so a callback that never runs cannot make the latency assertion pass vacuously.
 *
 * <p>{@code executeChunk} is invoked with NO ambient transaction — the production shape
 * ({@code ConnectorEngine.executeChunkManaged}).
 */
@QuarkusTest
class ChunkExecutorTxBoundaryTest {

    @Inject ChunkExecutor exec;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject ConnectorRunRepository runs;
    @Inject ConnectorCursorEntityRepository cursors;
    @Inject TransactionManager tm;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private UUID endpointId;
    private UUID runId;
    private ConnectorRun run;
    private ConnectorEndpoint endpoint;

    /** Cursor the fake reader hands back — the value the chunk is expected to persist. */
    private static final ConnectorCursor NEXT =
        new ConnectorCursor(TextNode.valueOf("cursor-after-chunk"), Instant.EPOCH);

    /**
     * A connector type whose reader and writer are recording doubles. It is passed straight to
     * {@code executeChunk}, so nothing needs to be registered in the CDI type registry.
     */
    static class RecordingType implements ConnectorType {
        final AtomicBoolean txDuringRead    = new AtomicBoolean(true);   // fail-closed
        final AtomicBoolean txDuringPrepare = new AtomicBoolean(true);   // fail-closed
        final AtomicBoolean txDuringWrite   = new AtomicBoolean(false);  // fail-closed: a write that never ran is no tx
        final AtomicBoolean prepareCalled   = new AtomicBoolean(false);
        final AtomicBoolean writeCalled     = new AtomicBoolean(false);
        /** True only if prepare() ran and returned before write() started. */
        final AtomicBoolean prepareBeforeWrite = new AtomicBoolean(false);
        final boolean writerFails;
        final boolean prepareFails;

        RecordingType(boolean writerFails) { this(writerFails, false); }

        RecordingType(boolean writerFails, boolean prepareFails) {
            this.writerFails = writerFails;
            this.prepareFails = prepareFails;
        }

        @Override public String id() { return "tx-boundary-probe"; }
        @Override public WritePerformanceProfile defaultWriteProfile() { return new WritePerformanceProfile.Safe(); }
        @Override public Set<TriggerMode> supportedTriggerModes() { return Set.of(TriggerMode.MANUAL); }
        @Override public void validateConfig(Map<String, Object> config) { /* nothing to validate */ }

        @Override public ItemReader<Map<String, Object>> reader(ConnectorContext ctx) {
            return (chunkSize, cursor, c) -> {
                txDuringRead.set(QuarkusTransaction.getStatus() != Status.STATUS_NO_TRANSACTION);
                return new ReadResult.HasMore<>(List.of(Map.of("k", "v")), NEXT);
            };
        }

        @Override public ItemWriter<Map<String, Object>> writer(ConnectorContext ctx) {
            return new ItemWriter<>() {
                @Override public void prepare(List<Map<String, Object>> records, ConnectorContext c) {
                    txDuringPrepare.set(QuarkusTransaction.getStatus() != Status.STATUS_NO_TRANSACTION);
                    prepareCalled.set(true);
                    if (prepareFails) throw new ConnectorException("prepare blew up");   // a family, as production throws (#2683)
                }

                @Override public WriteOutcome write(List<Map<String, Object>> items, ConnectorContext c) {
                    txDuringWrite.set(QuarkusTransaction.getStatus() == Status.STATUS_ACTIVE);
                    writeCalled.set(true);
                    prepareBeforeWrite.set(prepareCalled.get());
                    if (writerFails) throw new ConnectorException("writer blew up");
                    return new WriteOutcome.AllWritten(items.size());
                }
            };
        }
    }

    /**
     * A type that refuses to BUILD its reader. This is the shape of a configuration refusal, not of
     * a crash: {@code jdbc-generic} resolves its credential from inside {@code reader(ctx)}, so
     * "no secret named acme-token" arrives exactly here, before anything has been read.
     */
    static final class UnbuildableType implements ConnectorType {
        static final String REFUSAL = "no secret named acme-token";

        @Override public String id() { return "unbuildable-probe"; }
        @Override public WritePerformanceProfile defaultWriteProfile() { return new WritePerformanceProfile.Safe(); }
        @Override public Set<TriggerMode> supportedTriggerModes() { return Set.of(TriggerMode.MANUAL); }
        @Override public void validateConfig(Map<String, Object> config) { /* nothing to validate */ }

        @Override public ItemReader<Map<String, Object>> reader(ConnectorContext ctx) {
            throw new ConfigValidationException(REFUSAL);   // a secret not served is a configuration refused
        }
    }

    /**
     * A type whose stream ends with a position, and whose {@code endOfStream} records what stands when it is called: its
     * side effects (a csv full refresh publishes and deletes rows, committed on the admin datasource) can take minutes.
     */
    final class EndingType implements ConnectorType {
        final AtomicReference<String> storedWhenEnding = new AtomicReference<>("never called");
        final AtomicBoolean txWhenEnding = new AtomicBoolean(true);   // fail-closed
        final AtomicLong countedWhenEnding = new AtomicLong(-1);
        final boolean refuses;
        /** Whether the end published its source whole, and what it leaves in place of a position when it did not. */
        boolean whole;
        ConnectorCursor unfinished = ConnectorCursor.empty();
        /** Run as the stream is ended, once it has recorded what stands. */
        Runnable ending = () -> { };

        EndingType(boolean refuses) { this.refuses = refuses; }

        @Override public String id() { return "ending-probe"; }
        @Override public WritePerformanceProfile defaultWriteProfile() { return new WritePerformanceProfile.Safe(); }
        @Override public Set<TriggerMode> supportedTriggerModes() { return Set.of(TriggerMode.MANUAL); }
        @Override public void validateConfig(Map<String, Object> config) { /* nothing to validate */ }

        @Override public ItemReader<Map<String, Object>> reader(ConnectorContext ctx) {
            return (chunkSize, cursor, c) -> new ReadResult.EndOfStream<>(List.of(Map.of("k", "v")), NEXT);
        }

        @Override public StreamEnd endOfStream(ConnectorContext ctx) {
            txWhenEnding.set(QuarkusTransaction.getStatus() != Status.STATUS_NO_TRANSACTION);
            QuarkusTransaction.requiringNew().run(() -> {
                ConnectorCursorEntity stored = cursors.findByEndpoint(endpointId);
                storedWhenEnding.set(stored == null ? null : stored.getCursorValue().asText());
                countedWhenEnding.set(runs.findById(runId).getRecordsIn());
            });
            ending.run();
            return refuses ? new StreamEnd.Refused("refused at the end") : new StreamEnd.Removed(0, whole, false);
        }

        @Override public ConnectorCursor afterUnfinishedStream(ConnectorContext ctx) {
            return unfinished;
        }
    }

    /**
     * #2830: held in the last chunk's transaction, a publication longer than its timeout ended the run Failed, its rows
     * published. The rows are written and counted first; the position waits for the end of the stream: a hub that dies in
     * between reads the source again, where a stored position would have said it was read.
     */
    @Test
    void the_stream_is_ended_outside_the_chunks_transaction_and_the_final_position_stored_after_it() {
        EndingType type = new EndingType(false);

        TenantContext.callAsSystem(() -> exec.executeChunk(run, type, endpoint, ConnectorCursor.empty(), null));

        assertThat(type.txWhenEnding.get()).as("no transaction, so no timeout, while the stream is ended").isFalse();
        assertThat(type.countedWhenEnding.get()).as("the chunk is committed").isEqualTo(1);
        assertThat(type.storedWhenEnding.get()).as("the source is not said to be read yet").isNull();
        assertThat(persistedCursor().getCursorValue().asText()).isEqualTo("cursor-after-chunk");
    }

    /**
     * #2832: applied toward another source under a running run. The reader's session is still open on the first one, the
     * endpoint is the run's own: going on, it would file one source's rows, or its position, under the other.
     */
    @Test
    void a_run_whose_source_moves_under_it_ends_and_stores_no_position() {
        AtomicReference<String> url = new AtomicReference<>("test");
        AtomicBoolean read = new AtomicBoolean();
        ConnectorType moving = new ConnectorType() {
            @Override public String id() { return "moving-probe"; }
            @Override public WritePerformanceProfile defaultWriteProfile() { return new WritePerformanceProfile.Safe(); }
            @Override public Set<TriggerMode> supportedTriggerModes() { return Set.of(TriggerMode.MANUAL); }
            @Override public void validateConfig(Map<String, Object> config) { /* nothing to validate */ }
            @Override public Map<String, Object> place(Map<String, Object> config, String method, String path, UnaryOperator<String> secrets) {
                return Map.of("url", url.get());
            }
            @Override public ItemReader<Map<String, Object>> reader(ConnectorContext ctx) {
                return (chunkSize, cursor, c) -> {
                    read.set(true);
                    return new ReadResult.HasMore<>(List.of(Map.of("k", "v")), NEXT);
                };
            }
        };
        try (OwnedRunScope scope = new OwnedRunScope(runId)) {
            assertThat(TenantContext.callAsSystem(() -> exec.executeChunk(run, moving, endpoint, ConnectorCursor.empty(), null, scope)))
                .isInstanceOf(ChunkResult.Success.class);
            var ofTheFirst = persistedCursor().getPlace();
            url.set("prod");
            read.set(false);

            ChunkResult second = TenantContext.callAsSystem(() -> exec.executeChunk(run, moving, endpoint, NEXT, null, scope));

            assertThat(second).isInstanceOfSatisfying(ChunkResult.Failure.class,
                f -> assertThat(f.message()).startsWith("url changed while this run was reading"));
            assertThat(read).isFalse();
            assertThat(persistedCursor().getPlace()).isEqualTo(ofTheFirst);
        }
    }

    /**
     * What a manifest says of one table, its schema, its path, is on the endpoint, and a run keeps the one it was accepted
     * with: it goes on, and leaves a position that the next run knows for the old table's.
     */
    @Test
    void a_run_whose_endpoint_is_applied_again_finishes_on_its_own() {
        try (OwnedRunScope scope = new OwnedRunScope(runId)) {
            RecordingType bySchema = placedBy("schema");
            TenantContext.runAsSystem(() -> exec.runStart(run, connectorOf(run), bySchema, endpoint, ConnectorCursor.empty(), scope));
            TenantContext.runAsSystem(() -> QuarkusTransaction.requiringNew()
                .run(() -> endpoints.findById(endpointId).setConfig(Map.of("schema", "prod"))));

            assertThat(TenantContext.callAsSystem(() -> exec.executeChunk(run, bySchema, endpoint, ConnectorCursor.empty(), null, scope)))
                .isInstanceOf(ChunkResult.Success.class);

            assertThat(CursorPlace.moved(persistedCursor().getPlace(), CursorPlace.of(bySchema, Map.of("schema", "prod"), "GET", "/", s -> null)))
                .containsExactly("schema");
        }
    }

    /** The run measured its target on the first source: applied toward another before the first chunk, it reads neither. */
    @Test
    void a_run_whose_connector_moves_before_its_first_chunk_ends_before_it_reads() {
        try (OwnedRunScope scope = new OwnedRunScope(runId)) {
            RecordingType byUrl = placedBy("url");
            TenantContext.runAsSystem(() -> exec.runStart(run, connectorOf(run), byUrl, endpoint, ConnectorCursor.empty(), scope));
            TenantContext.runAsSystem(() -> QuarkusTransaction.requiringNew()
                .run(() -> connectors.findById(run.getConnectorId()).setConfig(Map.of("url", "prod"))));

            ChunkResult result = TenantContext.callAsSystem(() -> exec.executeChunk(run, byUrl, endpoint, ConnectorCursor.empty(), null, scope));

            assertThat(result).isInstanceOfSatisfying(ChunkResult.Failure.class,
                f -> assertThat(f.message()).startsWith("url changed while this run was reading"));
            assertThat(byUrl.writeCalled).isFalse();
        }
    }

    private static RecordingType placedBy(String key) {
        return new RecordingType(false) {
            @Override public Map<String, Object> place(Map<String, Object> config, String method, String path, UnaryOperator<String> secrets) {
                return Map.of(key, String.valueOf(config.get(key)));
            }
        };
    }

    private Connector connectorOf(ConnectorRun run) {
        return QuarkusTransaction.requiringNew().call(() -> connectors.findById(run.getConnectorId()));
    }

    @Test
    void a_refused_end_leaves_no_stored_position() {
        EndingType type = new EndingType(true);

        ChunkResult result = TenantContext.callAsSystem(
            () -> exec.executeChunk(run, type, endpoint, ConnectorCursor.empty(), null));

        assertThat(result).isInstanceOf(ChunkResult.Failure.class);
        assertThat(persistedCursor()).as("the next run reads the source from its start").isNull();
    }

    /** An Error too ends the run Failed, its position cleared: escaping, it left the run Running until the reaper. */
    @Test
    void an_error_while_the_stream_is_ended_fails_the_chunk() {
        TenantContext.callAsSystem(() -> exec.executeChunk(run, new RecordingType(false), endpoint, ConnectorCursor.empty(), null));
        assertThat(persistedCursor()).isNotNull();
        EndingType type = new EndingType(false);
        type.ending = () -> {
            throw new NoClassDefFoundError("a class the build lost");
        };

        ChunkResult result = TenantContext.callAsSystem(() -> exec.executeChunk(run, type, endpoint, ConnectorCursor.empty(), null));

        assertThat(result).isInstanceOf(ChunkResult.Failure.class);
        assertThat(persistedCursor()).as("the next run reads the source from its start").isNull();
    }

    /** What the end published is committed: one failure to store its result must not end the run Failed. */
    @Test
    void the_end_of_a_stream_that_could_not_be_stored_once_is_stored_again() {
        failingToStoreAPosition(1, asked -> {
            ChunkResult result = TenantContext.callAsSystem(
                () -> exec.executeChunk(run, new EndingType(false), endpoint, ConnectorCursor.empty(), null));

            assertThat(result).isInstanceOf(ChunkResult.Success.class);
            assertThat(persistedCursor().getCursorValue().asText()).isEqualTo("cursor-after-chunk");
            assertThat(asked.getAsLong()).as("asked twice").isEqualTo(2);
        });
    }

    /** The end refused nothing: the position the chunks before it stored is a good one, and the next run resumes from it. */
    @Test
    void the_end_of_a_stream_that_cannot_be_stored_leaves_the_position_there_was() {
        TenantContext.callAsSystem(() -> exec.executeChunk(run, new RecordingType(false), endpoint, ConnectorCursor.empty(), null));

        failingToStoreAPosition(100, _ -> assertThat(TenantContext.callAsSystem(
            () -> exec.executeChunk(run, new EndingType(false), endpoint, ConnectorCursor.empty(), null))).isInstanceOf(ChunkResult.Failure.class));

        assertThat(persistedCursor()).isNotNull();
    }

    /**
     * #2892: what a type leaves for a source it did not publish says something false of one it did: published whole, only the
     * storing of its end failed, twice. No position is left, and nothing in its place.
     */
    @Test
    void a_source_published_whole_whose_end_is_not_stored_is_not_said_unpublished() {
        EndingType refused = new EndingType(true);
        refused.unfinished = NEXT;
        TenantContext.callAsSystem(() -> exec.executeChunk(run, refused, endpoint, ConnectorCursor.empty(), null));
        assertThat(persistedCursor()).as("refused: what the type leaves").isNotNull();
        EndingType published = new EndingType(false);
        published.whole = true;
        published.unfinished = NEXT;

        failingToStoreAPosition(2, _ -> assertThat(TenantContext.callAsSystem(
            () -> exec.executeChunk(run, published, endpoint, ConnectorCursor.empty(), null))).isInstanceOf(ChunkResult.Failure.class));

        assertThat(persistedCursor()).isNull();
    }

    /** {@code work} while the first {@code times} writes of the endpoint's position fail; it is given how many were asked. */
    private void failingToStoreAPosition(int times, Consumer<LongSupplier> work) {
        String name = "tx_boundary_" + Long.toString(System.nanoTime(), 36);
        EventItSupport.execSql(adminDs, "CREATE SEQUENCE core." + name);
        EventItSupport.execSql(adminDs, "GRANT USAGE ON SEQUENCE core." + name + " TO lumnik_app");
        EventItSupport.execSql(adminDs, "CREATE FUNCTION core." + name + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF nextval('core."
            + name + "') <= " + times + " THEN RAISE EXCEPTION 'not now'; END IF; RETURN NEW; END $$");
        EventItSupport.execSql(adminDs, "CREATE TRIGGER " + name + " BEFORE INSERT OR UPDATE ON connector.connector_cursor FOR EACH ROW WHEN "
            + "(NEW.endpoint_id = '" + endpointId + "') EXECUTE FUNCTION core." + name + "()");
        try {
            work.accept(() -> EventItSupport.scalar(adminDs, "SELECT last_value FROM core." + name));
        } finally {
            EventItSupport.execSql(adminDs, "DROP TRIGGER " + name + " ON connector.connector_cursor");
            EventItSupport.execSql(adminDs, "DROP FUNCTION core." + name + "()");
            EventItSupport.execSql(adminDs, "DROP SEQUENCE core." + name);
        }
    }

    @BeforeEach
    void seed() {
        TenantContext.runAsSystem(() -> QuarkusTransaction.requiringNew().run(() -> {
            Connector c = new Connector();
            c.setTenantId(1L);
            c.setName("tx-boundary-" + UUID.randomUUID());
            c.setTypeId("tx-boundary-probe");
            c.setConfig(Map.of());
            connectors.persist(c);
            connectors.flush();

            ConnectorEndpoint ep = new ConnectorEndpoint();
            ep.setTenantId(1L);
            ep.setConnectorId(c.getId());
            ep.setName("default");
            ep.setMethod("GET");
            ep.setPath("/default");
            ep.setEnabled(true);
            ep.setConfig(Map.of());
            endpoints.persist(ep);
            endpoints.flush();

            ConnectorRun r = new ConnectorRun();
            r.setTenantId(1L);
            r.setConnectorId(c.getId());
            r.setEndpointId(ep.getId());
            r.setStatus("Running");
            r.setSyncMode("Incremental");
            r.setStartedAt(Instant.now());
            r.setTriggeredBy("MANUAL");
            runs.persist(r);
            runs.flush();

            endpoint = ep;
            endpointId = ep.getId();
            run = r;
            runId = r.getId();
        }));
    }

    private ConnectorCursorEntity persistedCursor() {
        return TenantContext.callAsSystem(() -> QuarkusTransaction.requiringNew().call(() -> {
            cursors.getEntityManager().clear();
            return cursors.findByEndpoint(endpointId);
        }));
    }

    private ConnectorRun persistedRun() {
        return TenantContext.callAsSystem(() -> QuarkusTransaction.requiringNew().call(() -> {
            runs.getEntityManager().clear();
            return runs.findById(runId);
        }));
    }

    /** THE LATENCY PROPERTY: the source round-trip must not hold a pooled connection. */
    @Test
    void read_runs_with_no_transaction_active() {
        RecordingType type = new RecordingType(false);

        ChunkResult result = TenantContext.callAsSystem(
            () -> exec.executeChunk(run, type, endpoint, ConnectorCursor.empty(), null));

        assertThat(result).isInstanceOf(ChunkResult.Success.class);
        assertThat(type.txDuringRead.get())
            .as("reader.read() must run OUTSIDE any JTA transaction — it is a round-trip to the source system")
            .isFalse();
    }

    /** THE ATOMICITY PROPERTY: write + cursor + counters commit together. */
    @Test
    void write_cursor_and_counters_commit_together() {
        RecordingType type = new RecordingType(false);

        TenantContext.callAsSystem(() -> exec.executeChunk(run, type, endpoint, ConnectorCursor.empty(), null));

        assertThat(type.txDuringWrite.get())
            .as("writer.write() must stay INSIDE the transaction that persists the cursor")
            .isTrue();
        assertThat(persistedCursor()).isNotNull();
        assertThat(persistedCursor().getCursorValue().asText()).isEqualTo("cursor-after-chunk");
        ConnectorRun after = persistedRun();
        assertThat(after.getRecordsIn()).isEqualTo(1);
        assertThat(after.getRecordsOut()).isEqualTo(1);
        assertThat(after.getChunkCount()).isEqualTo(1);
    }

    /**
     * THE SAFETY NET: a writer failure must never advance the cursor. A cursor persisted past
     * rows that were never written is silent, unrecoverable data loss.
     */
    @Test
    void writer_failure_does_not_advance_the_cursor() {
        RecordingType type = new RecordingType(true);

        ChunkResult result = TenantContext.callAsSystem(
            () -> exec.executeChunk(run, type, endpoint, ConnectorCursor.empty(), null));

        assertThat(type.writeCalled.get()).as("the writer must actually have been invoked").isTrue();
        assertThat(result).isInstanceOf(ChunkResult.Failure.class);
        ChunkResult.Failure f = (ChunkResult.Failure) result;
        assertThat(f.message()).isEqualTo("writer blew up");
        assertThat(f.retryable()).isFalse();

        assertThat(persistedCursor())
            .as("no cursor may be persisted when the write failed")
            .isNull();
        ConnectorRun after = persistedRun();
        assertThat(after.getRecordsIn()).isZero();
        assertThat(after.getRecordsOut()).isZero();
        assertThat(after.getChunkCount()).isZero();
    }

    /**
     * THE PREPARE LATENCY PROPERTY: {@code prepare()} — where a writer does its network work
     * (e.g. RagWriter's embedAll) — must run with NO transaction active, same as the read, and
     * strictly before {@code write()} so the write transaction never sees a pending network call.
     */
    @Test
    void prepare_runs_with_no_transaction_active_and_before_write() {
        RecordingType type = new RecordingType(false);

        ChunkResult result = TenantContext.callAsSystem(
            () -> exec.executeChunk(run, type, endpoint, ConnectorCursor.empty(), null));

        assertThat(result).isInstanceOf(ChunkResult.Success.class);
        assertThat(type.prepareCalled.get()).as("prepare() must have been invoked").isTrue();
        assertThat(type.txDuringPrepare.get())
            .as("writer.prepare() must run OUTSIDE any JTA transaction — it is network work, not a DB write")
            .isFalse();
        assertThat(type.prepareBeforeWrite.get())
            .as("prepare() must complete before write() starts")
            .isTrue();
    }

    /**
     * THE PREPARE SAFETY NET: a {@code prepare()} failure must fail the chunk loudly — through
     * the same {@link ChunkResult.Failure} path as a write failure — and never advance the
     * cursor. {@code write()} must never be reached once prepare() has already blown up.
     */
    @Test
    void prepare_failure_fails_the_chunk_and_does_not_advance_the_cursor() {
        RecordingType type = new RecordingType(false, true);

        ChunkResult result = TenantContext.callAsSystem(
            () -> exec.executeChunk(run, type, endpoint, ConnectorCursor.empty(), null));

        assertThat(type.prepareCalled.get()).as("the prepare hook must actually have been invoked").isTrue();
        assertThat(type.writeCalled.get()).as("write() must never run once prepare() has failed").isFalse();
        assertThat(result).isInstanceOf(ChunkResult.Failure.class);
        ChunkResult.Failure f = (ChunkResult.Failure) result;
        assertThat(f.message()).isEqualTo("prepare blew up");
        assertThat(f.retryable()).isFalse();

        assertThat(persistedCursor())
            .as("no cursor may be persisted when prepare() failed")
            .isNull();
        ConnectorRun after = persistedRun();
        assertThat(after.getRecordsIn()).isZero();
        assertThat(after.getRecordsOut()).isZero();
        assertThat(after.getChunkCount()).isZero();
    }

    /**
     * THE FUNNEL, one step earlier. A reader that cannot be BUILT must end the chunk exactly like a
     * reader that cannot READ: a {@link ChunkResult.Failure} carrying the refusal's own words.
     *
     * <p>Before this, the {@code Prepared} step sat OUTSIDE every try/catch in {@code executeChunk}
     * and the exception escaped the method entirely. The engine's last-resort catch then finalized
     * the run {@code Failed} while bypassing {@code failRun} — so no {@code connector.run.failed}
     * event was ever emitted — and logged "failed unexpectedly" with a stack trace, showing an
     * operator a crash where a configuration refusal was all that had happened.
     */
    @Test
    void a_reader_that_cannot_be_built_fails_the_chunk() {
        ChunkResult result = TenantContext.callAsSystem(
            () -> exec.executeChunk(run, new UnbuildableType(), endpoint, ConnectorCursor.empty(), null));

        assertThat(result).isInstanceOf(ChunkResult.Failure.class);
        ChunkResult.Failure f = (ChunkResult.Failure) result;
        assertThat(f.message()).isEqualTo(UnbuildableType.REFUSAL);
        assertThat(f.retryable()).isFalse();

        assertThat(persistedCursor())
            .as("nothing was read, so no position may be persisted")
            .isNull();
        assertThat(persistedRun().getChunkCount()).isZero();
    }

    /**
     * The SECOND symptom of the same hole, and the reason the catch must live INSIDE the lambda:
     * {@code QuarkusTransaction.joiningExisting()} marks the JOINED transaction rollback-only when
     * the callable throws — catching afterwards is already too late. A caller that holds a
     * transaction (every IT that drives a chunk, and any future in-transaction caller) would find
     * its own transaction poisoned by a refusal the chunk had already reported cleanly.
     *
     * <p>Nothing is caught here on purpose: should the refusal start escaping again, this test must
     * fail with that exception's own stack trace rather than with an assertion about a throwable it
     * captured. The {@code finally} is only there so a poisoned transaction cannot leak into the
     * next test.
     */
    @Test
    void a_reader_that_cannot_be_built_leaves_the_callers_transaction_usable() {
        Attempt attempt = TenantContext.callAsSystem(() -> {
            tm.begin();
            try {
                ChunkResult result = exec.executeChunk(run, new UnbuildableType(), endpoint,
                                                       ConnectorCursor.empty(), null);
                return new Attempt(result, tm.getStatus());
            } finally {
                tm.rollback();
            }
        });

        assertThat(attempt.result()).isInstanceOf(ChunkResult.Failure.class);
        assertThat(attempt.statusAfter())
            .as("the caller's transaction must still be ACTIVE — a refusal the chunk reported"
                + " cleanly must not leave it rollback-only")
            .isEqualTo(Status.STATUS_ACTIVE);
    }

    /** What one in-transaction attempt at a chunk leaves behind. */
    private record Attempt(ChunkResult result, int statusAfter) {}
}

package io.lumnik.hub.connector.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.error.Throwables;
import io.lumnik.hub.connector.api.ConnectorType;
import io.lumnik.hub.connector.api.ItemReader;
import io.lumnik.hub.connector.api.ItemWriter;
import io.lumnik.hub.connector.api.helpers.CredentialResolver;
import io.lumnik.hub.connector.api.types.*;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorCursorEntity;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.domain.EffectiveConfig;
import io.lumnik.hub.connector.event.RunTableStats;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.RunCancelledException;
import io.lumnik.hub.connector.exceptions.SourceCallException;
import io.lumnik.hub.connector.exceptions.SourceUnreachableException;
import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.connector.repository.ConnectorCursorEntityRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.repository.ConnectorRunRepository;
import io.lumnik.hub.sql.SqlFailureText;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@ApplicationScoped
public class ChunkExecutor {

  @Inject ConnectorRepository connectors;
  @Inject ConnectorRunRepository runs;
  @Inject ConnectorCursorEntityRepository cursors;
  @Inject CredentialResolver credentials;
  @Inject DeadLetterCapture deadLetter;
  @Inject ObjectMapper mapper;
  @Inject RunTableStats stats;

  /**
   * Runs one chunk: read from the source, then write + advance the cursor + update the run
   * counters.
   *
   * <p><b>Transaction shape.</b> The chunk used to be ONE {@code @Transactional} method, so a
   * pooled {@code default} connection — and its {@code SET LOCAL app.current_tenant} — was held
   * across {@code reader.read(...)}, a network/file round-trip to the customer's legacy source.
   * Under real ingestion that exhausted the 20-slot Agroal pool. It is now two SHORT transactions
   * with the source round-trip between them:
   * <ol>
   *   <li>load the connector row and build the reader/writer,</li>
   *   <li>— read, with no transaction and no connection held —</li>
   *   <li>— {@code writer.prepare(records, ctx)}, same no-tx/no-connection zone —</li>
   *   <li>write, persist the cursor and update the counters, together.</li>
   * </ol>
   *
   * <p>Step 3, {@code prepare}, is the hook a writer with its own network round-trip (e.g.
   * RagWriter's {@code embedAll}) can use to do that work before the write transaction opens,
   * instead of holding a pooled, tenant-scoped connection idle across it — no-op by default, so
   * every {@code ItemWriter} that has nothing to prepare is unaffected. A {@code prepare}
   * failure is caught in this same no-tx zone, exactly like a read failure: it turns into a
   * {@link ChunkResult.Failure} and the write transaction never opens, so the cursor cannot
   * advance.
   *
   * <p>Step 1 keeps {@code type.reader/writer(ctx)} inside the transaction on purpose: building a
   * reader can hit the DB (jdbc-generic resolves its credential through {@code CredentialResolver}),
   * and without a JTA transaction the Agroal interceptor never sets {@code app.current_tenant}, so
   * an RLS-enforced datasource returns nothing. It is also inside the same failure funnel as every
   * other step — see {@link #prepare}.
   *
   * <p><b>Atomicity is unchanged.</b> Step 3 is a single transaction, in the same order as before:
   * the write happens first and the cursor is persisted only after it returns, so a cursor can
   * never advance past rows that were never written. {@code joiningExisting()} keeps a caller that
   * already holds a transaction (the ITs) on exactly the old single-transaction behaviour.
   */
  public ChunkResult executeChunk(ConnectorRun run, ConnectorType type,
                                  ConnectorEndpoint endpoint, ConnectorCursor cursorIn,
                                  RunBound bound) {
    // No run around this call (a caller outside the run loop): what a reader asks the scope for lives as long as
    // the call, which is what a reader's resources always did.
    try (OwnedRunScope oneChunk = new OwnedRunScope(run.getId())) {
      return executeChunk(run, type, endpoint, cursorIn, bound, oneChunk);
    }
  }

  /** As above, for a caller that owns the run's {@link RunScope} and closes it when the run ends. */
  @SuppressWarnings({"rawtypes", "unchecked"})
  public ChunkResult executeChunk(ConnectorRun run, ConnectorType type,
                                  ConnectorEndpoint endpoint, ConnectorCursor cursorIn,
                                  RunBound bound, RunScope scope) {
    Preparation.Ready prepared;
    switch (QuarkusTransaction.joiningExisting().call(() -> prepare(run, type, endpoint, bound, scope))) {
      case Preparation.Refused refused -> { return refused.failure(); }
      case Preparation.Ready ready     -> prepared = ready;
    }
    Connector c = prepared.connector();
    ConnectorContext ctx = prepared.ctx();
    ItemReader reader = prepared.reader();
    ItemWriter writer = prepared.writer();

    ReadResult result;
    try {
      // OUTSIDE any transaction — this is the source round-trip.
      result = reader.read(type.defaultChunkSize(), cursorIn, ctx);
    } catch (RunCancelledException cancelled) {
      return new ChunkResult.Cancelled();
    } catch (Throwable t) {
      return failure(c, t);
    }

    List<?> recordsRead = switch (result) {
      case ReadResult.HasMore hm -> hm.records();
      case ReadResult.EndOfStream eos -> eos.records();
      case ReadResult.EmptyButOpen ep -> List.of();
    };
    // #1452: a mapping that carries values row to row starts empty at a file's first record, and resumes from what the
    // cursor row carries otherwise — the writer applies both rules and hands back what this chunk leaves.
    boolean startsAFile = reader.startsAFile();
    boolean maps = writer != null && !recordsRead.isEmpty();
    JsonNode carryOut = null;
    if (maps) {
      try {
        // STILL OUTSIDE any transaction — a writer's own network round-trip (e.g. RagWriter's
        // embedAll) belongs here, not inside the write transaction below.
        carryOut = writer.prepare(recordsRead, ctx, cursorIn.mappingCarry(), startsAFile);
      } catch (Throwable t) {
        return failure(c, t);
      }
    }
    // A chunk that mapped no row keeps what was stored — the writer's file-start rule, restated for the one case it
    // never sees. Stored only with a position, so a refused batch moves neither.
    JsonNode carryAfter = maps ? carryOut : startsAFile ? null : cursorIn.mappingCarry();

    return QuarkusTransaction.joiningExisting().call(() -> {
      try {
        // Re-load the run INSIDE this transaction so the counter mutations below are dirty-checked
        // and flushed by its commit — the instance the caller handed us was loaded by an earlier,
        // already-ended transaction. A caller that still holds one gets the very same managed
        // instance back, so nothing changes for it.
        ConnectorRun r = runs.findById(run.getId());
        if (r == null) return new ChunkResult.Failure("Run not found: " + run.getId(), null, false);

        return switch (result) {
          case ReadResult.HasMore hm -> {
            var outcome = write(r, writer, hm.records(), ctx);
            // A batch the writer refused wholesale is a chunk FAILURE, not a success with odd
            // counters: the rows would leave the conservation identity, nothing would reach the
            // dead-letter queue, and persistCursor below would advance the cursor past them —
            // contradicting this method's own javadoc.
            if (outcome instanceof WriteOutcome.AllFailed f) yield allFailed(c, f);
            account(r, reader, writer, hm.records().size(), outcome);
            markGuessed(r, ctx, outcome);
            // After the accounting: a chunk whose accounting throws is a failure, and the transaction
            // still commits what preceded the throw — the position must not be among it, or the next
            // run resumes past rows this one never counted. Left alone, the replay is absorbed by the
            // row-hash dedup.
            persistCursor(c.getId(), endpoint.getId(), c.getTenantId(), hm.nextCursor(), carryAfter);
            yield new ChunkResult.Success(hm.records().size(), hm.nextCursor(), false);
          }
          case ReadResult.EndOfStream eos -> {
            var outcome = write(r, writer, eos.records(), ctx);
            // See the HasMore branch. There is no cursor to hold back here — the stream is done —
            // but the counters must not move either.
            if (outcome instanceof WriteOutcome.AllFailed f) yield allFailed(c, f);
            account(r, reader, writer, eos.records().size(), outcome);
            markGuessed(r, ctx, outcome);
            // A final cursor is the reader saying where the finished stream ended; like the
            // EmptyButOpen position, only a real one is stored. After the accounting: a chunk whose
            // accounting throws is a failure, and the transaction still commits what preceded the
            // throw — the position must not be among it.
            if (!eos.finalCursor().isEmpty()) {
              persistCursor(c.getId(), endpoint.getId(), c.getTenantId(), eos.finalCursor(), carryAfter);
            }
            // The type's last word on the finished stream (#1195), LAST: its side effects (a csv full
            // refresh deletes rows, committed on the admin datasource) must follow every step that can
            // still fail this chunk. A refusal, or a throw, clears the position just stored, so the
            // next run reads the source it was refused on again rather than skipping it.
            StreamEnd end;
            try {
              end = type.endOfStream(ctx);
            } catch (Exception e) {
              clearCursor(endpoint.getId());
              yield failure(c, e);
            }
            switch (end) {
              case StreamEnd.Removed removed -> {
                r.setRecordsRemoved(r.getRecordsRemoved() + removed.rows());
                if (removed.declared()) r.setContentEncoding(ConnectorRun.CONTENT_DECLARED);
                // #2470: read whole and published with no cell emptied, it replaced what an earlier run emptied
                if (removed.whole() && r.getCellErrors() == 0) r.setContentCells(ConnectorRun.CELLS_WHOLE);
              }
              case StreamEnd.Unchanged unchanged -> r.setFilesUnchanged(r.getFilesUnchanged() + unchanged.files());
              case StreamEnd.NotArchived left -> r.setFilesNotArchived(r.getFilesNotArchived() + left.files());
              case StreamEnd.Refused refused -> {
                clearCursor(endpoint.getId());
                yield new ChunkResult.Failure(refused.reason(), null, false);
              }
            }
            yield new ChunkResult.Success(eos.records().size(),
                eos.finalCursor().isEmpty() ? cursorIn : eos.finalCursor(), true);
          }
          case ReadResult.EmptyButOpen ep -> {
            // "Nothing usable this pass, the stream is still open" does not mean nothing was READ:
            // a window whose every line is unparsable yields no record and still buffers malformed
            // ones. Draining here is what keeps them out of the void.
            int malformed = captureMalformed(reader, r);
            r.setRecordsIn(r.getRecordsIn() + malformed);
            r.setRecordsSkipped(r.getRecordsSkipped() + malformed);
            // A chunk ran. This branch bypasses account(), which is the only place the counter
            // moves, so every run ending here under-reported chunks= by one — in the end-of-run log
            // line, on the run row and in the TUI. Harmless while the shape had no producer.
            r.setChunkCount(r.getChunkCount() + 1);
            // The position IS persisted. A reader gets here having moved past the records it just
            // dead-lettered, and an advance the engine never stores is redone next run: the same
            // rows dead-lettered again, for ever. This branch persisted nothing while the shape had
            // no producer, which is the trap ChunkAccountingIT named — and #467 paid for the same
            // mistake on the EndOfStream path.
            // An EMPTY position says "no position", and writing a row to say that would be a row
            // that says nothing — it reads back exactly like the absent row, while touching
            // captured_at. Only a real advance is stored.
            if (!ep.position().isEmpty()) {
              persistCursor(c.getId(), endpoint.getId(), c.getTenantId(), ep.position(), carryAfter);
            }
            // "Short of the target" needs a target, and THIS is the one place that rule lives. A
            // reader with no bound cannot be short of anything, so its empty-but-open pass ends the
            // run the way it always did. Asking each type to make that call instead put an engine
            // rule in a per-type ternary, and put it in two places.
            if (bound == null) yield new ChunkResult.Success(0, ep.position(), false);
            yield new ChunkResult.ShortOfTarget(
                "the reader stopped before this run's target (" + bound.describe() + ")"
                    + " — the next run resumes from the position this one reached");
          }
        };
      } catch (Throwable t) {
        // Swallowed here, INSIDE the transaction, exactly as before: the chunk turns into a
        // ChunkResult.Failure and the transaction commits whatever preceded the throw. Letting it
        // escape would instead mark the caller's transaction rollback-only.
        return failure(c, t);
      }
    });
  }

  /**
   * Step 1: load the connector row and build the reader/writer, INSIDE the transaction and inside
   * the funnel. A refusal here is a refusal like any other — {@code jdbc-generic} resolves its
   * credential from {@code reader(ctx)}, so "no secret named X" arrives at this exact line.
   *
   * <p>Before this method existed the preparation block sat outside every try/catch in
   * {@link #executeChunk} and a construction failure escaped the method entirely. Three things
   * followed: {@link ConnectorEngine}'s last-resort catch finalized the run {@code Failed} while
   * bypassing {@code failRun}, so no {@code connector.run.failed} event was ever emitted; the log
   * read "failed unexpectedly" with a stack trace, showing an operator a crash where a
   * configuration refusal was all that had happened; and a caller already holding a transaction
   * had it left rollback-only.
   *
   * <p>The catch lives INSIDE this method — that is, inside the transactional callable — and not
   * around {@code joiningExisting().call(...)}, for the third reason: an exception escaping a
   * JOINED transaction marks it rollback-only on its way out, so catching afterwards is already
   * too late. Same rule, same reason, as the catch inside step 4's lambda.
   *
   * <p>A connector row that is not there is named rather than dereferenced: the NPE it would
   * otherwise raise says nothing an operator can act on, and the engine already spells the twin
   * case exactly this way for a missing run row.
   */
  private Preparation prepare(ConnectorRun run, ConnectorType type,
                              ConnectorEndpoint endpoint, RunBound bound, RunScope scope) {
    Connector conn = null;
    try {
      conn = connectors.findById(run.getConnectorId());
      if (conn == null) {
        return new Preparation.Refused(new ChunkResult.Failure(
            "Connector not found: " + run.getConnectorId(), null, false));
      }
      ConnectorContext context = buildContext(run, conn, endpoint, bound, scope);
      return new Preparation.Ready(conn, context, type.reader(context), type.writer(context));
    } catch (Throwable t) {
      return new Preparation.Refused(
          failure(conn != null ? conn.getName() : String.valueOf(run.getConnectorId()), t));
    }
  }

  /**
   * The chunk's write. Rows a writer removed while writing (#1196: a jdbc table's move to one row per
   * key) are committed whatever this chunk becomes, so they reach the run's counter even when the
   * write then throws.
   */
  @SuppressWarnings("rawtypes")
  private WriteOutcome write(ConnectorRun r, ItemWriter writer, List records, ConnectorContext ctx) {
    try {
      return writeOrPassThrough(writer, records, ctx);
    } finally {
      r.setRecordsRemoved(r.getRecordsRemoved() + stats.takeRemoved(r.getId()));
    }
  }

  /** A writerless target writes nothing and everything counts as written — the pass-through case. */
  @SuppressWarnings({"rawtypes", "unchecked"})
  private static WriteOutcome writeOrPassThrough(ItemWriter writer, List records, ConnectorContext ctx) {
    return (writer != null) ? writer.write(records, ctx) : new WriteOutcome.AllWritten(records.size());
  }

  /**
   * THE CONSERVATION IDENTITY, in one place: records_in = records_out + records_skipped.
   *
   * <p>It used to live twice — once per non-empty read shape — and the two copies were identical
   * except for the cursor. That duplication is not academic: when the wholesale-refusal guard was
   * added it had to be written twice, and only one copy was covered until review caught it. A rule
   * spelled once cannot disagree with itself.
   *
   * <p>A read-time-malformed row counts on BOTH sides: it WAS read (records_in) and was NOT written
   * (records_skipped) — otherwise conservation breaks for a dead-lettered-at-read row (in=0, dlq=1).
   * Cell errors are a third tally, outside the row identity, drained exactly once: drainCellErrors()
   * empties on read, so a second call this chunk would return 0 and silently LOSE the count.
   */
  @SuppressWarnings({"rawtypes", "unchecked"})
  private void account(ConnectorRun r, ItemReader reader, ItemWriter writer, int recordsRead, WriteOutcome outcome) {
    int malformed = captureMalformed(reader, r);
    r.setRecordsIn(r.getRecordsIn() + recordsRead + malformed);
    r.setRecordsOut(r.getRecordsOut() + outcomeWritten(outcome));
    r.setRecordsSkipped(r.getRecordsSkipped()
        + outcomeSkipped(outcome, deadLetter, r, mapper)
        + malformed);
    if (writer != null) {
      long cells = writer.drainCellErrors();
      r.setCellErrors(r.getCellErrors() + cells);
      // #2470: a value the source carried is missing in the hub, whatever on-error let the run go on
      if (cells > 0) r.setContentCells(ConnectorRun.CELLS_LOST);
      r.recordScripts(writer.drainScripts());
    }
    r.setChunkCount(r.getChunkCount() + 1);
  }

  /**
   * What step 1 hands back: either everything the chunk needs from the DB-bound preparation step —
   * carried across the read — or the refusal that replaced all of it.
   *
   * <p>Two records rather than one with a nullable failure, so the compiler holds their
   * exclusivity instead of a javadoc sentence asserting it. It is also the shape the method above
   * already switches over twice, for {@link ReadResult} and {@link WriteOutcome}.
   */
  private sealed interface Preparation {

    record Ready(Connector connector, ConnectorContext ctx,
                 ItemReader<?> reader, ItemWriter<?> writer) implements Preparation {}

    record Refused(ChunkResult.Failure failure) implements Preparation {}
  }

  /**
   * A wholesale write refusal. {@code AllFailed.cause()} may be null (the record permits it), so the
   * message is taken from {@code reason()} rather than from the throwable.
   */
  private static ChunkResult.Failure allFailed(Connector c, WriteOutcome.AllFailed f) {
    Logger.getLogger(ChunkExecutor.class)
        .warnf(f.cause(), "Chunk write refused every record for connector %s: %s", c.getName(), f.reason());
    return new ChunkResult.Failure(f.reason(), f.cause(), f.cause() instanceof TransientFailureException);
  }

  /**
   * The run's own account of why it stopped.
   *
   * <p>{@code getMessage()} alone loses whatever the cause said, and the cause is often the only
   * one that knows: a writer wrapper names the table, PostgreSQL names the column and the two
   * types that would not meet. {@link SqlFailureText#withCause} joins them under the rule that
   * decides which database messages may travel at all — the log above keeps every character
   * either way.
   */
  static ChunkResult.Failure failure(Connector c, Throwable t) {
    return failure(c.getName(), t);
  }

  /**
   * The same funnel for the one step that can fail BEFORE the connector row is in hand: when
   * {@code findById} itself is what threw, the id is the only name there is.
   */
  private static ChunkResult.Failure failure(String connectorName, Throwable t) {
    Logger log = Logger.getLogger(ChunkExecutor.class);
    String text = switch (t) {
      // A call to the source that threw: its message is already the whole account, the failure's
      // kind. Its cause is the JDK's, whose message can quote the source URL (#1166) — and both a
      // stack and withCause's root message would print it. No stack: the source failed, not the
      // hub, and the kind is what an operator acts on.
      case SourceCallException described -> {
        log.warnf("Chunk failure for connector %s: %s", connectorName, described.getMessage());
        yield described.getMessage();
      }
      // A source that cannot be reached is said the same way: its sentence names the kind, and the
      // root's message is the driver's, which quotes the host (#1389).
      case SourceUnreachableException unreachable -> {
        log.warnf("Chunk failure for connector %s: %s", connectorName, unreachable.getMessage());
        yield unreachable.getMessage();
      }
      // A failure the hub wrote whole, wherever it sits in the chain, is stored as written: withCause would carry
      // its cause's message to the run, and a script's toInt() quotes the cell it could not read (#1434). The log
      // keeps the cause, with the stack.
      default -> {
        log.warnf(t, "Chunk failure for connector %s: %s", connectorName, t.getMessage());
        yield Throwables.causeChain(t).stream().filter(AuthoredRunFailure.class::isInstance).findFirst()
            .map(Throwable::getMessage)
            .orElseGet(() -> SqlFailureText.withCause(t));
      }
    };
    return new ChunkResult.Failure(text, t, t instanceof TransientFailureException);
  }

  /** Builds the per-run context for a single endpoint; the config rule lives in {@link EffectiveConfig}. */
  private ConnectorContext buildContext(ConnectorRun run, Connector c, ConnectorEndpoint endpoint,
                                        RunBound bound, RunScope scope) {
    Map<String, Object> config = EffectiveConfig.of(c, endpoint);

    return new ConnectorContext(
        run.getId(), c.getId(), endpoint.getId(), c.getTenantId(),
        c.getName(), c.getTypeId(),
        config,
        c.getSyncMode(),
        Logger.getLogger("connector." + c.getName()),
        credentials,
        Clock.systemUTC(),
        bound,
        scope);
  }

  /**
   * Asks the type what it learns about the source at run start. Called ONCE by the engine, before
   * the chunk loop and with no transaction, so the source round-trip inside does not hold a pooled
   * connection — the same rule step 2 of {@link #executeChunk} follows for the read.
   *
   * <p>The run and connector rows are PASSED, not re-read: {@link ConnectorEngine#runChunks} is
   * holding both when it calls this. The first version looked them both up again inside a
   * transaction of its own, which cost two selects and a transaction per run for rows already in
   * hand. Nothing here needs a fresh read — {@link #buildContext} uses the run's id and the
   * connector's own fields — so there is no transaction left to open.
   *
   * <p>The context handed to {@code runStart} carries no bound, which is correct and not a gap: it
   * is the context in which the bound is about to be measured. A credential the type resolves from
   * it is safe without a transaction here because {@code CredentialResolver} opens its own.
   *
   * <p>A type that cannot reach its source returns nothing rather than throwing — see
   * {@link ConnectorEngine#runChunks}. Measuring a target is a diagnostic; it must not be the thing
   * that turns a working ingestion into a failed run.
   */
  public RunStart runStart(ConnectorRun run, Connector c, ConnectorType type,
                           ConnectorEndpoint endpoint, ConnectorCursor cursor) {
    // A caller outside the run loop: whatever the type opens here is closed when the call returns.
    try (OwnedRunScope oneCall = new OwnedRunScope(run.getId())) {
      return runStart(run, c, type, endpoint, cursor, oneCall);
    }
  }

  /** As above, for the engine, which owns the run's {@link RunScope} and closes it when the run ends. */
  public RunStart runStart(ConnectorRun run, Connector c, ConnectorType type,
                           ConnectorEndpoint endpoint, ConnectorCursor cursor, RunScope scope) {
    return type.runStart(buildContext(run, c, endpoint, null, scope), cursor);
  }

  /** No stored position: the next run reads the source from its start. */
  private void clearCursor(UUID endpointId) {
    var ent = cursors.findByEndpoint(endpointId);
    if (ent != null) cursors.delete(ent);
  }

  private void persistCursor(UUID connectorId, UUID endpointId, Long tenantId, ConnectorCursor newCursor,
                             JsonNode mappingCarry) {
    var ent = cursors.findByEndpoint(endpointId);
    boolean fresh = ent == null;
    if (fresh) {
      ent = new ConnectorCursorEntity();
      ent.setTenantId(tenantId);
      ent.setConnectorId(connectorId);
      ent.setEndpointId(endpointId);
    }
    ent.setCursorValue(newCursor.value());
    ent.setMappingCarry(mappingCarry);
    ent.setCapturedAt(Instant.now());
    // Persisted once its NOT NULL fields are set: the insert carries them, no null-then-update.
    if (fresh) cursors.persist(ent);
  }

  /**
   * #2442: a chunk that wrote rows read under a guessed encoding leaves the run's content guessed, in the chunk's
   * transaction: they may hold wrong letters until the source is read again whole under a declared encoding. A full
   * refresh writes them to its stage, and keeps the mark when a guard refuses to publish it (conservative).
   */
  private static void markGuessed(ConnectorRun r, ConnectorContext ctx, WriteOutcome outcome) {
    if (outcomeWritten(outcome) > 0 && RunNotes.of(ctx.scope()).doubtsContent()) {
      r.setContentEncoding(ConnectorRun.CONTENT_GUESSED);
    }
  }

  private static int outcomeWritten(WriteOutcome o) {
    return switch (o) {
      case WriteOutcome.AllWritten a   -> a.count();
      case WriteOutcome.PartialWrite p -> p.written();
      case WriteOutcome.AllFailed f    -> 0;
    };
  }

  private static int outcomeSkipped(WriteOutcome o, DeadLetterCapture dlq, ConnectorRun r, ObjectMapper mapper) {
    if (o instanceof WriteOutcome.PartialWrite p) {
      for (var s : p.skipped()) {
        // A declared skip is not a loss, so it is not dead-lettered. The rule lives on the type
        // (SkipReason.BENIGN_NAMES) — string-keyed in the repository's query, type-keyed here and
        // in DeadLetterCapture, one source for all three.
        if (!s.reason().benign()) {
          dlq.capture(r.getConnectorId(), r.getEndpointId(), r.getId(), mapper.valueToTree(s.payload()), s.reason());
        }
      }
      return p.skipped().size();
    }
    return 0;
  }

  /**
   * Drains malformed source rows the reader isolated during this read pass and routes each to the
   * dead-letter queue, within the chunk transaction. Returns the count (added to recordsSkipped). A row the config
   * declared skippable (#1863) is in the count and in no dead letter: it was read, and it was not written.
   *
   * <p>{@code drainMalformed()} does not depend on the reader's element type, so {@code ItemReader<?>}
   * yields a properly typed {@code List<MalformedRecord>} — no raw type, no cast.
   */
  private int captureMalformed(ItemReader<?> reader, ConnectorRun r) {
    List<MalformedRecord> malformed = reader.drainMalformed();
    int declared = 0;
    for (MalformedRecord m : malformed) {
      if (m.declaredSkip()) {   // counted below as read and skipped, but nothing is wrong: no dead letter
        declared++;
        continue;
      }
      Map<String, Object> payload = new HashMap<>();
      payload.put("file", m.file());
      payload.put("line", m.line());
      payload.put("raw", m.rawValues());
      deadLetter.capture(r.getConnectorId(), r.getEndpointId(), r.getId(), mapper.valueToTree(payload),
          new SkipReason.MalformedSource(m.file(), m.line(), m.message()));
    }
    if (declared > 0) {
      Logger.getLogger(ChunkExecutor.class).infof("%d leading short row(s) skipped, run %s (parser.short_rows: skip-leading)",
          declared, r.getId());
    }
    return malformed.size();
  }
}

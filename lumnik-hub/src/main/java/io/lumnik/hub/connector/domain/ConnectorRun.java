package io.lumnik.hub.connector.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.lumnik.hub.connector.api.types.ScriptVersion;
import io.lumnik.common.domain.TenantedEntity;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Mutability;
import io.lumnik.hub.connector.persistence.converters.ImmutableJsonNodePlan;
import io.lumnik.hub.sql.PgText;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.SequencedSet;
import java.util.UUID;
import java.util.stream.StreamSupport;

@Entity
@Table(name = "connector_run", schema = "connector")
@Getter
@Setter
public class ConnectorRun extends TenantedEntity {

  @Id
  @GeneratedValue
  private UUID id;

  @Column(name = "connector_id", nullable = false)
  private UUID connectorId;

  @Column(name = "endpoint_id")
  private UUID endpointId;

  @Column(nullable = false, length = 20)
  private String status;

  @Column(name = "sync_mode", nullable = false, length = 20)
  private String syncMode;

  // NULL while Queued (V68): set once, on leaving the queue.
  @Column(name = "started_at")
  private Instant startedAt = Instant.now();

  /** #952: when the run was accepted into the queue; NULL for a run that never queued. */
  @Column(name = "queued_at")
  private Instant queuedAt;

  /** #952: witness of the definition accepted with a queued run (see DefinitionHash). */
  @Column(name = "definition_sha256")
  private String definitionSha256;

  @Column(name = "ended_at")
  private Instant endedAt;

  @Column(name = "records_in", nullable = false)
  private long recordsIn = 0;

  @Column(name = "records_out", nullable = false)
  private long recordsOut = 0;

  @Column(name = "records_skipped", nullable = false)
  private long recordsSkipped = 0;

  /** Rows removed because the source no longer holds them (#1195): outside the conservation identity. */
  @Column(name = "records_removed", nullable = false)
  private long recordsRemoved = 0;

  /** Files not read because they had not changed since the run that read them to the end (#1371). */
  @Column(name = "files_unchanged", nullable = false)
  private long filesUnchanged = 0;

  /** Files read and not moved or removed as after_process declares: they stay in the source folder (#1382). */
  @Column(name = "files_not_archived", nullable = false)
  private long filesNotArchived = 0;

  /**
   * #2442: what this run left its stream's content as — {@link #CONTENT_GUESSED} or {@link #CONTENT_DECLARED} (V146) —
   * or null, saying nothing. The stream's newest run that says something is what Lux reads.
   */
  @Column(name = "content_encoding")
  private String contentEncoding;

  /** It wrote rows of a file whose encoding it only guessed (#1885). */
  public static final String CONTENT_GUESSED = "guessed";
  /** A full refresh, it read its file whole from the first row under a declared encoding, and published it. */
  public static final String CONTENT_DECLARED = "declared";

  /**
   * #2470: whether this run left cells of its stream emptied — {@link #CELLS_LOST} or {@link #CELLS_WHOLE} (V149) — or
   * null, saying nothing. Lux reads the stream's newest run that is whole, or lost and not accepted.
   */
  @Column(name = "content_cells")
  private String contentCells;

  /** It wrote rows with cells not delivered as declared ({@link #cellErrors} above zero). */
  public static final String CELLS_LOST = "lost";
  /** A full refresh, it read its file whole from the first row with no such cell, and published it. */
  public static final String CELLS_WHOLE = "whole";

  /** #2470: when a person accepted that this lost run's values are missing; {@link #cellErrors} stays as counted. */
  @Column(name = "loss_accepted_at")
  private Instant lossAcceptedAt;

  /** #2470: who accepted it ({@code lm run accept-loss}). */
  @Column(name = "loss_accepted_by")
  private Long lossAcceptedBy;

  /**
   * What a run that read its source to the end attests of it (#2248, V116), Completed or Partial (#2351): the instant up
   * to which it observed it, never after its start. Null on any other ending (a Partial run stopped short included), and
   * when the run saw nothing new (a file found as last read, no file).
   */
  @Column(name = "source_coverage_at")
  private Instant sourceCoverageAt;

  /**
   * The outbox's high-water mark when the run ended (#1351): every row event ({@code data.row.changed})
   * the run wrote sits at or under it; its own {@code connector.run.*} event comes after. Null for a run
   * still writing, or one that ended before V76.
   */
  @Column(name = "outbox_high_water")
  private Long outboxHighWater;

  /**
   * The transaction half of that mark (V85): the outbox is read in {@code (xact_id, id)} order. Null for
   * a run that ended before V85, whose rows were all written at xact 1.
   */
  @Column(name = "outbox_high_water_xact")
  private Long outboxHighWaterXact;

  /**
   * The fingerprint of the processes on {@link #processReaders} when the run started (#1351, #2391): the run reads as
   * evaluated only while it is still theirs. Null for a run that started before V76.
   */
  @Column(name = "process_set")
  private String processSet;

  /**
   * The tables whose processes read the run's table, taken when it started (V139, #2391): the table, and the view of
   * each Entity fusing it. Null when its table is not known, or for a run from before: every row process of the tenant.
   */
  @JdbcTypeCode(SqlTypes.ARRAY)
  @Column(name = "process_readers", columnDefinition = "text[]")
  private List<String> processReaders;

  @Column(name = "cell_errors", nullable = false)
  private long cellErrors = 0;

  /** #748: the run never executed (skipped for a held endpoint lock, or the lock failed) — nothing to resolve. */
  @Column(name = "resolution_exempt", nullable = false)
  private boolean resolutionExempt;

  @Column(name = "chunk_count", nullable = false)
  private int chunkCount = 0;

  @JdbcTypeCode(SqlTypes.JSON)
  @Mutability(ImmutableJsonNodePlan.class)
  @Column(name = "cursor_before", columnDefinition = "jsonb")
  private JsonNode cursorBefore;

  @JdbcTypeCode(SqlTypes.JSON)
  @Mutability(ImmutableJsonNodePlan.class)
  @Column(name = "cursor_after", columnDefinition = "jsonb")
  private JsonNode cursorAfter;

  @Column(name = "error_message")
  private String errorMessage;

  @Column(name = "error_stack")
  private String errorStack;

  @Column(name = "triggered_by", nullable = false, length = 20)
  private String triggeredBy;

  @JdbcTypeCode(SqlTypes.JSON)
  @Mutability(ImmutableJsonNodePlan.class)
  @Column(name = "triggered_meta", columnDefinition = "jsonb")
  private JsonNode triggeredMeta;

  /**
   * #1430: each version of a Kotlin script the run's rows went through — {@code [{name, sha256}]}, once each, in the
   * order first run; null when none ran. Read and added to through {@link #scriptVersions}/{@link #recordScripts}.
   */
  @JdbcTypeCode(SqlTypes.JSON)
  @Mutability(ImmutableJsonNodePlan.class)
  @Column(name = "scripts", columnDefinition = "jsonb")
  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  private JsonNode scripts;

  public List<ScriptVersion> scriptVersions() {
    if (scripts == null) return List.of();
    return StreamSupport.stream(scripts.spliterator(), false)
        .map(n -> new ScriptVersion(n.path("name").asText(), n.path("sha256").asText()))
        .toList();
  }

  /** Adds the versions this run had not recorded yet; a new node, so the immutable plan sees the change. */
  public void recordScripts(Collection<ScriptVersion> ran) {
    if (ran.isEmpty()) return;
    SequencedSet<ScriptVersion> all = new LinkedHashSet<>(scriptVersions());
    if (!all.addAll(ran)) return;
    ArrayNode node = JsonNodeFactory.instance.arrayNode();
    all.forEach(v -> node.addObject().put("name", v.name()).put("sha256", v.sha256()));
    scripts = node;
  }

  // A failure's text may quote what failed, and what failed can hold a NUL byte, which text refuses (#1855):
  // a run that cannot record why it failed ends as "Error invoking subclass method".
  public void setErrorMessage(String errorMessage) { this.errorMessage = PgText.storable(errorMessage); }
  public void setErrorStack(String errorStack) { this.errorStack = PgText.storable(errorStack); }
}

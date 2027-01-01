package io.lumnik.hub.export.run;

import io.lumnik.hub.export.AuthoredFailure;

/**
 * A run failure whose code and reason the runner decided itself — a stored definition that no
 * longer holds, say. The message is authored here, so {@link ExportFailureText} stores it as
 * written, and {@link #code()} is the ledger's {@code failure_code} as is.
 */
public final class ExportRunFailure extends RuntimeException implements AuthoredFailure {

  private final ExportFailureCode code;

  public ExportRunFailure(ExportFailureCode code, String authoredReason) {
    super(authoredReason);
    this.code = code;
  }

  public ExportRunFailure(ExportFailureCode code, String authoredReason, Throwable cause) {
    super(authoredReason, cause);
    this.code = code;
  }

  /**
   * #2288: a metric the Export's Entity joins has no result for the tenant: its columns would be empty, said by nothing.
   * {@code why} says whether it is computed soon or invalid ({@code MetricStore.withoutResult}, #2870). A wait, not the
   * document's failure: its cause ({@link JoinedMetricNotComputed}) pauses an entry queue.
   */
  public static ExportRunFailure joinedMetricNotComputed(String why) {
    return new ExportRunFailure(ExportFailureCode.GENERATION, why + ": the columns "
        + "joined from it would be empty — run the export again once it is computed", new JoinedMetricNotComputed());
  }

  /** The cause of {@link #joinedMetricNotComputed}: what {@link QueueReaction} reads as a wait. */
  public static final class JoinedMetricNotComputed extends RuntimeException {
    JoinedMetricNotComputed() {
      super(null, null, false, false);
    }
  }

  public ExportFailureCode code() {
    return code;
  }
}

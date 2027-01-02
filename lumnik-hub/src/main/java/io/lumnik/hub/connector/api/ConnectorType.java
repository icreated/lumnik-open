package io.lumnik.hub.connector.api;

import io.lumnik.hub.connector.api.types.*;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

@SuppressWarnings("java:S1452") // wildcards are intentional in this SPI seam — callers work through the erasure
public interface ConnectorType {
  String id();

  WritePerformanceProfile defaultWriteProfile();

  Set<TriggerMode> supportedTriggerModes();

  void validateConfig(Map<String, Object> config);

  default Schema discover(ConnectorContext ctx) {
    return null;
  }

  /**
   * What this type learns about the source when a run starts: the target the run will drain to, and
   * whatever its stored position was entitled to and will never get. Called ONCE per run, outside
   * any transaction, before the first chunk — so it may talk to the source.
   *
   * <p>The default declares no target, which is the behaviour every type had before this existed: a
   * run ends when the source goes quiet for one whole chunk. csv is finite and needs none; rest
   * pages until its API says stop. kafka and jdbc-generic override it, because on a live source
   * "goes quiet" never happens and their runs never ended — see {@link RunBound}.
   *
   * @param cursor the position this run is about to resume from, so the type can say what the
   *               source has deleted underneath it
   */
  default RunStart runStart(ConnectorContext ctx, ConnectorCursor cursor) {
    return RunStart.none();
  }

  /**
   * The source and the hub table a run of {@code config} works between, each part under the manifest's word for it
   * (#2832): a stored position belongs to them, and a run that finds another starts from the beginning. Whatever changes
   * which rows the source answers with is a part, null when the manifest leaves it out; how it is reached (a password, a
   * rate, a page size) is not. A part whose secret it cannot read goes by the
   * secret's name: another name is another source, as far as can be told. Empty by default: the position is resumed whatever changed.
   *
   * @param config  the endpoint's effective config
   * @param method  the endpoint's HTTP method, null for none
   * @param path    the endpoint's path
   * @param secrets reads a {@code *_env} reference; null when it answers none
   */
  default Map<String, Object> place(Map<String, Object> config, String method, String path, UnaryOperator<String> secrets) {
    return Map.of();
  }

  /**
   * Called once the stream has ended, after the last chunk is committed, its rows written and counted, and outside any
   * transaction, as it may take minutes (#2830). The final position is stored after it: a hub that dies here reads the
   * source again. A {@link StreamEnd.Refused}, or a throw, fails the run and clears the position ({@link #afterUnfinishedStream}); a cancel of the run
   * stores none. csv-file publishes or discards the run it staged (#1195, #2268, see {@code CsvFullRefresh}); jdbc-generic moves a table written before #1196 to one row per key.
   */
  default StreamEnd endOfStream(ConnectorContext ctx) {
    return new StreamEnd.Removed(0);
  }

  /**
   * The position stored in place of the one that a refused or failed end of stream clears; empty, the default, clears it.
   * csv-file says there that its one file waits to be read whole (#2892): with no position, a file gone since would read as
   * "no file", and the next run would end Completed over the version the last one refused to replace.
   */
  default ConnectorCursor afterUnfinishedStream(ConnectorContext ctx) {
    return ConnectorCursor.empty();
  }

  /**
   * The instant up to which a run that read its source to the end observed it (#2248), Completed or Partial (#2351):
   * what a metric's {@code over_time} series counts as observed, from {@code scope}, the run's own. Empty when the run
   * saw nothing new. The engine never stores one after {@code runStart}. By default the start itself: a source the run
   * queries answers with what it held when it was asked, whatever it returned. csv-file answers with its files
   * ({@code FilesRead}).
   */
  default Optional<Instant> sourceCoverage(RunScope scope, Instant runStart) {
    return Optional.of(runStart);
  }

  ItemReader<?> reader(ConnectorContext ctx);

  default ItemWriter<?> writer(ConnectorContext ctx) {
    return null;
  }

  default ItemProcessor<?, ?> defaultProcessor(ConnectorContext ctx) {
    return ItemProcessor.identity();
  }

  default int defaultChunkSize() {
    return 500;
  }
}

package io.lumnik.hub.connector.csv;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.api.ItemReader;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.api.types.ConnectorContext;
import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.MalformedRecord;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.api.types.RunScope;
import io.lumnik.hub.connector.transport.AfterProcessAction;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.lumnik.hub.connector.transport.FileSource;
import io.lumnik.hub.connector.transport.FileSourceRegistry;
import io.lumnik.hub.connector.transport.SeekableSource;
import io.lumnik.hub.connector.rest.OutboundFailure;
import io.lumnik.hub.connector.transport.cursor.FileProcessingCursor;
import io.lumnik.hub.json.JsonFailures;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Remote (sftp/s3) CSV reader. Per read(): first archive (after_process) the files the
 * PERSISTED cursor already carries — the committed cursor is the proof their rows landed —
 * then continue the in-progress file (if the cursor names one) or take the next unprocessed
 * file from the run's listing (one listing per {@link #REFRESH_EVERY} files; a file taken from an earlier listing is checked with one {@code stat}). Each read() delivers at most
 * {@code chunkSize} rows from ONE file (lot-5b B2 — the old one-file-one-chunk read
 * materialised the whole file in heap); a file spanning several chunks is carried in the
 * cursor's {@code inProgress} block until exhausted, and only then enters the
 * watermark/lastBatch bookkeeping. The local path keeps its own row-level reader.
 *
 * <p><b>The fork (lot-5b design (A), ratified doctrine), remote edition:</b> the fast path is
 * opt-in behind verified preconditions — {@link SeekableSource} transport AND
 * checkpoint-allowlisted charset AND (on a resume) a complete checkpoint whose version token
 * still matches the listed file. It reads checkpointed windows via {@code openAt} (S3 ranged
 * GET / SFTP offset): the file is parsed once across the run, heap = O(chunk). ANY
 * precondition false, or ANY pre-parse failure while seeking/resuming, drops to the fallback —
 * which for remote files means <em>streamed skip-parse over the transport stream</em>: parse
 * from byte 0, drop the consumed prefix, stop at the chunk bound. The fallback re-reads bytes
 * (O(file) per window) but NEVER holds more than a chunk of rows in heap — non-seekable
 * transports live on it permanently, so its memory bound is load-bearing, not a corner.
 * Correctness lives in the fallback; the fast path only ever buys speed.
 *
 * <p><b>One exception to fallback-not-fail:</b> a remote file whose bytes CHANGE mid-ingestion
 * ({@code sameVersion} false between chunks, or the file no longer listed). Skip-parse over
 * mutated bytes would silently misalign with the rows already committed, and restarting the
 * file silently would double-ingest it — so this fails LOUDLY, naming the file, until the
 * operator resets the cursor or restores the file.
 *
 * <p><b>Archiving is deferred by one read() on purpose (A8, tribunal 2026-07-25):</b> the
 * read that returns a file's rows runs inside the chunk transaction — moving/deleting the
 * source there would make a crash-after-archive unreplayable (rows never committed, file
 * gone). Deferring until the cursor proves the commit makes the whole path at-least-once:
 * a crash between commit and the next read leaves the file in place, the dedup batch stops
 * re-ingestion, and the next run archives it. Replay stays idempotent (DynamicTableWriter
 * dedups by _row_hash). Mid-file reads skip the archive sweep: the read that STARTED the
 * in-progress file already swept this exact lastBatch, and re-attempting per chunk would
 * only spam already-archived warnings — the cadence stays one attempt per file-start read,
 * exactly as before.
 */
final class FileSourceCursorReader implements ItemReader<Map<String, Object>> {

    private static final Logger LOG =
        Logger.getLogger(FileSourceCursorReader.class);

    private static final String AFTER_PROCESS = "after_process";
    private static final String IN_PROGRESS = "inProgress";
    private static final String LATE = "late";
    private static final String FLOOR = "floor";

    private static final ObjectMapper M = Mappers.reading().build();
    // Tolerant reads for the inProgress block: a build must never explode on fields added
    // after it shipped — unknown properties are the compatibility seam (same posture as CsvCursor).
    private static final ObjectMapper TOLERANT = Mappers.tolerant().build();

    private final Map<String, Object> transport;
    private final CsvFileConnectorType.ParserOverrides overrides;
    private final FileSourceRegistry registry;
    private final AfterProcessAction afterProcess;
    private final Map<String, Object> markCfg;
    private final List<MalformedRecord> malformedBuffer = new ArrayList<>();
    /** Whether the last {@link #read} began a file (#1452): a carrying mapping starts that chunk empty. */
    private boolean startsAFile;
    /** The run's scope, where the files read to their end are recorded (#2248). */
    private RunScope scope;
    /** The files this endpoint has read of the folder (#2861), and what the run knows of them; null for a snapshot. */
    private final FolderFiles files;
    private FolderRead folder;
    /** The run, as the positions it stores name it (#2716). */
    private String run;
    /** A declared snapshot (#2270): the run records its pass over the file, as the local full refresh does. */
    private final boolean holdsTheSourceState;
    /** One parser per reader lifetime, so its parse-work counter can span a test-driven run. */
    private final CsvFileReader reader;

    /** Test-visible: records tokenized across every window this reader has run (O(R) proof). */
    long rowsTokenized() {
        return reader.rowsTokenized();
    }

    /**
     * @param config the FULL connector config. The apply handler stores {@code after_process} and
     *   {@code archive_path} at the TOP LEVEL (siblings of {@code transport}), not inside the transport
     *   block — so we read them from {@code config}, with a transport-block fallback for the one-shot
     *   style. {@code transport} (for {@code FileSource} build) is resolved from the same config.
     */
    FileSourceCursorReader(Map<String, Object> config, CsvFileConnectorType.ParserOverrides overrides,
                           FileSourceRegistry registry, FolderFiles files) {
        this(config, overrides, registry, files, () -> RequiredColumns.NONE);
    }

    /** @param required what the header of each file must hold (#2721) */
    FileSourceCursorReader(Map<String, Object> config, CsvFileConnectorType.ParserOverrides overrides,
                           FileSourceRegistry registry, FolderFiles files, Supplier<RequiredColumns> required) {
        this.files = files;
        this.reader = new CsvFileReader(required);
        this.holdsTheSourceState = CsvFullRefresh.isFullRefresh(config);
        this.transport = CsvFileConnectorType.resolveTransport(config);
        this.overrides = overrides;
        this.registry = registry;
        Object ap = config.containsKey(AFTER_PROCESS) ? config.get(AFTER_PROCESS)
                                                         : transport.get(AFTER_PROCESS);
        // #2270: a snapshot stays where the source wrote it, whatever door stored the connector
        this.afterProcess = holdsTheSourceState ? AfterProcessAction.LEAVE : AfterProcessAction.parse(ap);
        // markProcessed (e.g. MOVE) reads archive_* from the cfg it's given; surface the top-level
        // archive keys alongside the transport block so the relocation target is honoured regardless
        // of where the manifest put it.
        Map<String, Object> mc = new HashMap<>(transport);
        for (String k : List.of("archive_path", "archive_bucket", "archive_prefix")) {
            if (config.containsKey(k)) mc.putIfAbsent(k, config.get(k));
        }
        this.markCfg = mc;
    }

    @Override
    public ReadResult<Map<String, Object>> read(int chunkSize, ConnectorCursor stored, ConnectorContext ctx) {
        boolean refused = CsvFullRefresh.refused(stored);
        ConnectorCursor cursor = refused ? ConnectorCursor.empty() : stored;
        // The source (SFTP session, S3 client) belongs to the run, not to this chunk: the engine builds a fresh
        // reader per chunk but closes ctx.scope() once, when the run ends. Closing it here would rebuild a
        // session every 500 rows.
        startsAFile = false;
        scope = ctx.scope();
        run = String.valueOf(ctx.runId());
        FileSource source = source(ctx);
        FileProcessingCursor fpc = cursor.isEmpty()
            ? FileProcessingCursor.defaultCursor()
            : FileProcessingCursor.fromJson(cursor.value().toString());
        InProgress ip = cursor.isEmpty() ? null : InProgress.fromCursor(cursor.value());
        if (!holdsTheSourceState) {
            // A hub that kept no list of the files left a watermark, and rows that say no file: one older would take over newer
            // ones (FileOrder), and is not read.
            JsonNode floor = cursor.isEmpty() ? null : cursor.value().get(FLOOR);
            folder = FolderRead.of(scope, files, floor == null ? fpc.watermark() : Instant.parse(floor.asText()));
            folder.committed(committed(cursor, fpc), afterProcess != AfterProcessAction.LEAVE);
        }

        if (ip != null && holdsTheSourceState && !run.equals(ip.run())) {
            // #2716: a snapshot another run left half-read is read from its first row, as one local file is: whatever
            // its date, and refused when it is not there
            FileDescriptor one = source.statExact(String.valueOf(transport.get("path")))
                .orElseThrow(() -> CsvFullRefresh.goneUnpublished(String.valueOf(transport.get("path"))));
            startsAFile = true;
            return startFile(source, fpc, one, chunkSize, scope);
        }
        if (ip != null) {
            return continueFile(source, fpc, ip, chunkSize);
        }

        if (!holdsTheSourceState) archiveCommitted(source);
        FileDescriptor next = nextFile(source, fpc, ctx.scope());
        if (next == null) {
            if (refused && holdsTheSourceState) throw CsvFullRefresh.goneUnpublished(String.valueOf(transport.get("path")));
            return new ReadResult.EndOfStream<>(List.of());
        }

        startsAFile = true;
        return startFile(source, fpc, next, chunkSize, ctx.scope());
    }

    /** The files the position says are read, their rows in the table: those of the watermark, and a late one. */
    private static List<FileDescriptor> committed(ConnectorCursor cursor, FileProcessingCursor fpc) {
        List<FileDescriptor> files = new ArrayList<>(fpc.lastBatch().stream().map(e -> e.descriptor(fpc.watermark())).toList());
        JsonNode late = cursor.isEmpty() ? null : cursor.value().get(LATE);
        if (late != null) files.add(new FileDescriptor(late.path("path").asText(), late.path("size").asLong(),
            Instant.parse(late.path("lastModified").asText()), late.path("etag").isTextual() ? late.path("etag").asText() : null));
        return files;
    }

    /** A snapshot's version once a window was read (null: gone); any other file is not asked again. */
    private FileDescriptor versionAfter(FileSource source, FileDescriptor read) {
        return holdsTheSourceState ? source.statExact(read.path()).orElse(null) : read;
    }

    /** The key under which the run scope holds this endpoint's source (the scope is per endpoint run). */
    private static final String SOURCE_KEY = "file-source";
    private static final String LISTING_KEY = "file-listing";
    /**
     * How many files a listing is trusted for: past them the source is listed again, which shows what arrived while the
     * run was reading. A run over D files lists D / REFRESH_EVERY times instead of D (5 000 files: 50 listings, not 5 000).
     */
    static final int REFRESH_EVERY = 100;

    /** The files a listing found that this run has not started yet, oldest first. Held by the run scope. */
    private static final class Listing implements AutoCloseable {
        final Deque<FileDescriptor> pending = new ArrayDeque<>();
        /** Files handed out since the list was made. */
        int served;

        @Override public void close() { pending.clear(); }
    }

    /**
     * The next file to start, or {@code null} when the source has none left. The source is LISTED once to find the
     * files, not once per file (#1017: the listing is O(D), so a run over D small files was O(D²)); each file then
     * taken from an EARLIER listing is re-checked with one {@code stat}, because that list was true when it was made
     * and archiving or the outside world has acted since (the first file of a listing just made is not: the
     * listing is its check):
     * <ul>
     *   <li>gone from the source → skipped, exactly as a fresh listing would not return it;</li>
     *   <li>changed (size, mtime, etag) → the list is dropped and rebuilt, because the file now belongs somewhere
     *       else in the mtime order and the watermark rule must see it there;</li>
     *   <li>list used up, or {@link #REFRESH_EVERY} files served → listed again, which finds what arrived while
     *       the run was reading and is the answer to "nothing left", as before.</li>
     * </ul>
     * The run's scope is per endpoint run and a failing chunk fails the run, so a file taken from the list and
     * lost with its chunk is listed afresh by the next run; a chunk retried inside one run would not find it again.
     */
    private FileDescriptor nextFile(FileSource source, FileProcessingCursor fpc, RunScope scope) {
        if (holdsTheSourceState) {
            // #2270: a snapshot is the one file it names, asked by name — an empty export is listed by no listing. Its
            // date orders nothing (#2756): an older export put back is the source's state as it stands.
            FileDescriptor one = source.statExact(String.valueOf(transport.get("path"))).orElse(null);
            if (one == null) return null;
            if (fpc.alreadyProcessed(one)) {
                // #2360: the version last read, still there — the run says so, as a local run does, not "no file"
                CsvFileConnectorType.Unchanged.of(scope).files++;
                return null;
            }
            return one;
        }
        Listing listing = scope.resource(LISTING_KEY, Listing::new);
        while (listing.served < REFRESH_EVERY) {
            FileDescriptor queued = pollStartable(listing, fpc);
            if (queued == null) break;
            FileDescriptor now = source.stat(queued.path()).orElse(null);
            if (now == null) continue;
            if (queued.sameVersion(now)) {
                listing.served++;
                return now;
            }
            break;
        }
        listing.pending.clear();
        // whole, the files before the watermark too: one of them may never have been read (#2861)
        try (var stream = source.listSince(Instant.EPOCH)) {
            stream.forEach(listing.pending::add);   // already ascending by lastModified: the FileSource contract
        }
        listing.served = 0;
        FileDescriptor first = pollStartable(listing, fpc);
        if (first != null) listing.served++;
        return first;
    }

    /** The first queued file the cursor has not already seen; the ones it has are dropped on the way. */
    private FileDescriptor pollStartable(Listing listing, FileProcessingCursor fpc) {
        FileDescriptor f;
        while ((f = listing.pending.poll()) != null) {
            if (folder.unread(f) && !fpc.alreadyProcessed(f)) return f;
        }
        return null;
    }

    /**
     * The run's source. If its session died while the previous chunk was being written, it is replaced HERE,
     * at the start of the chunk, before anything was read or moved, and only once: a chunk that fails afterwards
     * fails as it always did, because it may already have downloaded half a file or archived a processed one.
     */
    private FileSource source(ConnectorContext ctx) {
        RunScope scope = ctx.scope();
        Supplier<FileSource> build = () -> registry.build(transport);
        if (!scope.resource(SOURCE_KEY, build).usable()) scope.invalidate(SOURCE_KEY);
        return scope.resource(SOURCE_KEY, build);
    }

    // -----------------------------------------------------------------------
    // First window of a file
    // -----------------------------------------------------------------------

    /**
     * Starts a new file: download it to a temp file (disk, not heap — same transfer today's
     * whole-file read already did, and the download is what encoding/delimiter auto-detection
     * needs), then parse only the FIRST window from it. On a seekable transport with an
     * allowlisted charset the window runs through the checkpointing reader, so the cursor can
     * carry a byte-anchor for the next window — the temp copy has the same bytes the transport
     * serves, so its anchors are valid against {@code openAt} on later reads.
     */
    // S5443: temp file in system dir is safe — short-lived, immediately processed, backend-only.
    @SuppressWarnings("java:S5443")
    private ReadResult<Map<String, Object>> startFile(FileSource source, FileProcessingCursor fpc,
                                                      FileDescriptor next, int chunkSize,
                                                      RunScope scope) {
        ReadingFile.of(scope).at(next.path(), next.lastModified(), true);
        List<Map<String, Object>> rows = new ArrayList<>(Math.min(chunkSize, 1024));
        Path temp;
        try {
            temp = Files.createTempFile("csv_conn_remote_", ".csv");
        } catch (IOException e) {
            throw new CsvFileConnectorType.LocalFileFailure("csv-file: the hub could not make a local copy of " + next.path(), e);
        }
        try {
            try (InputStream in = source.open(next); OutputStream out = LocalCopyFailure.marking(Files.newOutputStream(temp))) {
                in.transferTo(out);   // the transport's own transferTo: SFTP's writes straight from its packets
            } catch (LocalCopyFailure | FileSystemException local) {
                throw localCopyFailed(next.path(), local);
            } catch (IOException transport) {
                // reading the remote, its close included
                throw new RemoteReadException(next.path(), TransportReadFailure.words(transport), transport);
            }
            CsvFileReader.Config cfg = CsvFileConnectorType.effectiveConfig(temp, overrides, scope, next.path());
            Windowed w = firstWindow(source, next, temp, cfg, chunkSize, rows);
            return advance(fpc, next, cfg, w, rows, 0L, versionAfter(source, next));
        } catch (RuntimeException e) {
            throw e;
        } catch (FileSystemException e) {
            throw localCopyFailed(next.path(), e);   // reading the copy back
        } catch (Exception e) {
            throw new RemoteReadException(next.path(), RemoteReadException.readFailed(e), e);   // the copy's CSV
        } finally {
            try { Files.deleteIfExists(temp); } catch (IOException _) { /* best-effort temp cleanup */ }
        }
    }

    /** THE FORK for a file's first window — see the class javadoc for the doctrine. */
    private Windowed firstWindow(FileSource source, FileDescriptor next, Path temp,
                                 CsvFileReader.Config cfg, int chunkSize,
                                 List<Map<String, Object>> rows) throws Exception {
        if (source instanceof SeekableSource && CheckpointingReader.canCheckpoint(cfg.encoding())) {
            CheckpointingReader rdr = null;
            InputStream in = null;
            try {
                in = Files.newInputStream(temp);
                rdr = new CheckpointingReader(in, cfg.encoding());
            } catch (Exception openFailed) {
                // The stream is named so the fallback can close it. Constructed inline it was
                // unreachable, and openResumed below — and tryFirstWindow in
                // CsvFileConnectorType, the same method's other copy — already close theirs.
                if (in != null) {
                    try { in.close(); } catch (IOException _) { /* best-effort */ }
                }
                LOG.debugf(openFailed, "csv fast path unavailable for %s — using the skip-parse fallback",
                    next.path());
            }
            if (rdr != null) {
                // Rows start flowing here: a parse failure past this point propagates exactly as
                // the plain path would — falling back mid-window would deliver rows twice.
                CsvFileReader.CheckpointedWindow w = reader.readWindowCheckpointed(
                    rdr, next.path(), cfg, 0L, chunkSize, 0L, rows::add, malformedBuffer::add);
                return windowed(w, 0L);
            }
        }
        // FALLBACK — bounded skip-parse over the temp copy: heap holds at most one chunk.
        CsvFileReader.Window w = reader.readWindow(
            CsvFileReader.decoding(temp, cfg.encoding()), next.path(), cfg,
            0L, chunkSize, rows::add, malformedBuffer::add);
        return new Windowed(w.consumed(), w.fileExhausted(), null, null, null, null);
    }

    // -----------------------------------------------------------------------
    // Resumed windows of the in-progress file
    // -----------------------------------------------------------------------

    private ReadResult<Map<String, Object>> continueFile(FileSource source, FileProcessingCursor fpc,
                                                         InProgress ip, int chunkSize) {
        // One stat of this file, not a listing of the whole source (#898). Whatever its date: a snapshot is in no listing
        // (#2756), and a folder's file may be older than the last one read (#2861).
        FileDescriptor now = (holdsTheSourceState ? source.statExact(ip.path()) : source.stat(ip.path())).orElse(null);
        // A partially-ingested file that mutated or vanished is NOT resumable: skip-parse over
        // different bytes would silently misalign with the committed rows, and a silent restart
        // would double-ingest. Fail loudly, naming the file — the one exception to fallback-not-fail.
        // #2270: a snapshot's stage is judged whole, so a newer version is read from its first row, never refused.
        if (holdsTheSourceState && now != null && !ip.startedVersion().sameVersion(now)) {
            return startFile(source, fpc, now, chunkSize, scope);
        }
        if (now == null) {
            throw new ConnectorException("remote CSV " + ip.path() + " disappeared mid-ingestion after "
                + ip.rowsProcessed() + " rows were committed — the transport no longer lists it; refusing to"
                + " continue or restart it silently. Restore the file, or reset the endpoint cursor to move on.");
        }
        if (!ip.startedVersion().sameVersion(now)) {
            throw new ConnectorException("remote CSV " + ip.path() + " changed mid-ingestion after "
                + ip.rowsProcessed() + " rows were committed (was size=" + ip.size()
                + ", lastModified=" + ip.lastModified() + (ip.etag() != null ? ", etag=" + ip.etag() : "")
                + "; now size=" + now.size() + ", lastModified=" + now.lastModified()
                + (now.etag() != null ? ", etag=" + now.etag() : "")
                + ") — a file mutated mid-run is not resumable; refusing to continue or restart it silently."
                + " Reset the endpoint cursor to re-ingest it from scratch.");
        }

        ReadingFile.of(scope).at(now.path(), now.lastModified(), false);   // its date cannot have moved: checked above
        Charset enc = Charset.forName(ip.encoding());
        char delim = ip.delimiter().charAt(0);
        List<Map<String, Object>> rows = new ArrayList<>(Math.min(chunkSize, 1024));

        // THE FORK, resumed edition: seekable + allowlisted charset + a complete checkpoint →
        // seek to the anchor (ranged GET / SFTP offset) and parse only this window.
        if (source instanceof SeekableSource seekable && ip.hasCheckpoint()
                && CheckpointingReader.canCheckpoint(enc)) {
            CheckpointingReader rdr = openResumed(seekable, now, enc, ip);
            if (rdr != null) {
                // The header line is behind the anchor: parse with the cursor's captured column
                // names, the same headerless-mode machinery has-header=false files always used.
                CsvFileReader.Config headerless = new CsvFileReader.Config(
                    enc, delim, false, overrides.bomStrip(), overrides.nullValues(), ip.headers(), false, overrides.escape());
                CsvFileReader.CheckpointedWindow w;
                try {
                    w = reader.readWindowCheckpointed(rdr, ip.path(), headerless,
                        0L, chunkSize, ip.lineBase(), rows::add, malformedBuffer::add);
                } catch (RuntimeException e) {
                    throw e;   // as the fallback's: an authored failure beneath stays the one the run says
                } catch (Exception e) {
                    throw new RemoteReadException(ip.path(), RemoteReadException.readFailed(e), e);
                }
                return advance(fpc, now, headerless, windowed(w, ip.anchorByte()), rows, ip.rowsProcessed(),
                    versionAfter(source, now));
            }
        }

        // FALLBACK — streamed skip-parse over the transport stream from byte 0: the consumed
        // prefix is parsed and dropped, the window stops at the chunk bound, and the heap never
        // holds more than a chunk of rows. This is the permanent home of non-seekable transports
        // (and of any resume whose seek failed pre-parse); today's whole-file materialisation is gone.
        CsvFileReader.Config cfg = new CsvFileReader.Config(
            enc, delim, overrides.hasHeader(), overrides.bomStrip(), overrides.nullValues(), overrides.columns(),
            overrides.skipLeadingShortRows(), overrides.escape());
        try (InputStream in = TransportReadFailure.marking(source.open(now))) {
            // REPORT decoder semantics on every path: a byte the encoding does not map is said (#1887).
            Reader r = new CheckpointingReader(in, enc);
            CsvFileReader.Window w = reader.readWindow(
                r, ip.path(), cfg, ip.rowsProcessed(), chunkSize, rows::add, malformedBuffer::add);
            return advance(fpc, now, cfg,
                new Windowed(w.consumed(), w.fileExhausted(), null, null, null, null),
                rows, ip.rowsProcessed(), versionAfter(source, now));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RemoteReadException(ip.path(), RemoteReadException.readFailed(e), e);
        }
    }

    /** The first window's local copy that failed (a full disk, say): the system's message is the copy's path on the server (#2656). */
    private static RuntimeException localCopyFailed(String path, IOException e) {
        return new CsvFileConnectorType.LocalFileFailure("csv-file: the hub could not keep a local copy of " + path, e);
    }

    /** openAt + resume; any failure here is pre-parse (no rows delivered) → safe to fall back. */
    private CheckpointingReader openResumed(SeekableSource seekable, FileDescriptor now,
                                            Charset enc, InProgress ip) {
        InputStream in = null;
        try {
            in = seekable.openAt(now, ip.anchorByte());
            return CheckpointingReader.resume(TransportReadFailure.marking(in), enc, ip.charDelta());
        } catch (Exception seekOrResumeFailed) {
            if (in != null) {
                try { in.close(); } catch (IOException _) { /* best-effort */ }
            }
            // A transport that dropped while the resume read its way to the anchor is not a seek the source cannot do:
            // the read fails and keeps its anchor, where the fallback would re-stream from byte 0 with no checkpoint
            // for any window left of the file (#2682).
            if (TransportReadFailure.in(seekOrResumeFailed)) {
                throw new RemoteReadException(now.path(), TransportReadFailure.words(seekOrResumeFailed), seekOrResumeFailed);
            }
            LOG.warnf(seekOrResumeFailed,
                "csv checkpoint resume failed for %s at byte %d — using the streamed skip-parse fallback",
                now.path(), ip.anchorByte());
            return null;
        }
    }

    // -----------------------------------------------------------------------
    // Window outcome → cursor
    // -----------------------------------------------------------------------

    /**
     * One window's outcome: the plain consumed/exhausted pair plus, when the window ran on the
     * checkpoint path and named a resume point, the ABSOLUTE anchor, char delta, line base and
     * captured headers. All-null checkpoint fields → the in-progress cursor stays skip-parse-shaped.
     */
    private record Windowed(long consumed, boolean exhausted,
                            Long anchorByte, Long charDelta, Long lineBase, List<String> headers) {}

    private static Windowed windowed(CsvFileReader.CheckpointedWindow w, long baseAnchor) {
        // The window's checkpoint is relative to the stream it ran on; the cursor stores the
        // absolute byte position, so the next resume seeks the file directly.
        boolean checkpointed = w.nextCheckpoint() != null && !w.headers().isEmpty();
        return new Windowed(w.consumed(), w.fileExhausted(),
            checkpointed ? baseAnchor + w.nextCheckpoint().anchorByte() : null,
            checkpointed ? w.nextCheckpoint().charDelta() : null,
            checkpointed ? w.nextLineBase() : null,
            checkpointed ? w.headers() : null);
    }

    /**
     * Advances the cursor after a window on {@code fd}. A file is only promoted into the
     * watermark/lastBatch bookkeeping when EXHAUSTED — mid-file windows keep the incoming
     * watermark untouched and carry the position in {@code inProgress}, so a crashed run resumes
     * the file instead of re-listing past it (a snapshot is read from its first row, #2716). lastBatch de-dups files sharing the watermark
     * second — listSince is inclusive at the boundary, so it re-returns them, and files strictly
     * older than the new watermark are excluded, leaving only same-second entries.
     */
    private ReadResult<Map<String, Object>> advance(FileProcessingCursor fpc, FileDescriptor fd,
                                                    CsvFileReader.Config cfg, Windowed w,
                                                    List<Map<String, Object>> rows, long priorRows,
                                                    FileDescriptor after) {
        if (holdsTheSourceState) {
            // #2270: the version taken again after the window says whether the file was rewritten while it was read
            scope.resource(new CsvFullRefresh.PassKey(), () -> new CsvFullRefresh.Pass(fd))
                .observe(fd, after, rows.size() + malformedBuffer.size());
        }
        if (w.exhausted()) {
            FilesRead.of(scope).readToItsEnd(fd);
            // #2861: a late file moves no watermark; it is said beside it until the next read records it
            if (!holdsTheSourceState && fd.lastModified().isBefore(fpc.watermark())) {
                ConnectorCursor cursor = encodeCursor(fpc, null);
                ObjectNode late = ((ObjectNode) cursor.value()).putObject(LATE).put("path", fd.path()).put("size", fd.size())
                    .put("lastModified", fd.lastModified().toString());
                if (fd.etag() != null) late.put("etag", fd.etag());
                return new ReadResult.HasMore<>(rows, cursor);
            }
            List<FileProcessingCursor.Entry> batch = fd.lastModified().equals(fpc.watermark())
                ? new ArrayList<>(fpc.lastBatch())
                : new ArrayList<>();
            batch.add(new FileProcessingCursor.Entry(fd.path(), fd.size(), fd.etag()));
            FileProcessingCursor advanced = new FileProcessingCursor(fd.lastModified(), batch);
            // #2270: a snapshot is its one file — the run ends here, its position stored, so the end of the stream is
            // judged even when the file held no row (an empty export is refused, never a run that stopped on nothing).
            if (holdsTheSourceState) return new ReadResult.EndOfStream<>(rows, encodeCursor(advanced, null));
            // Deliberately NO markProcessed here: this file's rows are not committed yet.
            // The next read() (or the next run) archives it once the cursor proves the commit.
            return new ReadResult.HasMore<>(rows, encodeCursor(advanced, null));
        }
        InProgress next = new InProgress(fd.path(), fd.size(), fd.lastModified().toString(), fd.etag(),
            priorRows + w.consumed(), cfg.encoding().name(), String.valueOf(cfg.delimiter()),
            w.anchorByte(), w.charDelta(), w.lineBase(), w.headers(), run);
        return new ReadResult.HasMore<>(rows, encodeCursor(fpc, next));
    }

    private ConnectorCursor encodeCursor(FileProcessingCursor fpc, InProgress ip) {
        try {
            ObjectNode n = (ObjectNode) M.readTree(FileProcessingCursor.toJson(fpc));
            if (ip != null) n.set(IN_PROGRESS, M.valueToTree(ip));
            if (folder != null) n.put(FLOOR, folder.floor.toString());
            return new ConnectorCursor(n, Instant.now());
        } catch (Exception e) {
            throw new ConnectorException("the reader's cursor could not be written", e);   // the hub's own records: a defect, its cause for the log
        }
    }

    // -----------------------------------------------------------------------
    // The in-progress block
    // -----------------------------------------------------------------------

    /**
     * The cursor's {@code inProgress} block: the file currently spanning chunks. Stored as a
     * sibling of {@code FileProcessingCursor}'s fields (which ignores unknown properties, so an
     * old build simply re-reads the file whole and the {@code _row_hash} dedup absorbs the
     * replay — backward-compatible by construction; a cursor without the block is
     * forward-compatible the same way). Carries:
     * <ul>
     *   <li>the version token ({@code size}/{@code lastModified}/{@code etag}) of the bytes the
     *       committed rows came from — verified against a fresh {@code stat} every window;</li>
     *   <li>{@code rowsProcessed} (events consumed: good + isolated malformed) for the
     *       skip-parse fallback;</li>
     *   <li>the {@code encoding}/{@code delimiter} detected at the file's first window — resumed
     *       windows have no local copy to re-detect from, and re-detection on a different window
     *       could drift mid-file;</li>
     *   <li>optionally a checkpoint ({@code anchorByte}/{@code charDelta}/{@code lineBase}/
     *       {@code headers}) for the seekable fast path, mirroring {@link CsvCursor};</li>
     *   <li>the {@code run} that wrote it, as {@link CsvCursor} does (#2716).</li>
     * </ul>
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record InProgress(String path, long size, String lastModified, String etag,
                      long rowsProcessed, String encoding, String delimiter,
                      Long anchorByte, Long charDelta, Long lineBase, List<String> headers,
                      String run) {

        /** The descriptor of the bytes ingestion started on — the version token to verify. */
        FileDescriptor startedVersion() {
            return new FileDescriptor(path, size, Instant.parse(lastModified), etag);
        }

        /** A block missing what ingestion cannot resume without: where, how far, and how to split a row. */
        boolean incomplete() {
            return Text.blank(path) || size < 0 || rowsProcessed < 0
                || delimiter == null || delimiter.length() != 1;
        }

        /** Complete, sane checkpoint — same sanity bar as {@link CsvCursor#hasCheckpoint()}. */
        boolean hasCheckpoint() {
            return anchorByte != null && anchorByte >= 0
                && charDelta != null && charDelta >= 0
                && lineBase != null && lineBase >= 0
                && headers != null && !headers.isEmpty()
                && anchorByte < size;
        }

        /**
         * Reads the block from the persisted cursor node; {@code null} when absent. A block that
         * is present but unusable fails LOUDLY: silently dropping it would restart a
         * partially-ingested file — the one forbidden move on this path. (Only the essentials
         * are load-bearing; a merely-corrupt checkpoint still skip-parses via
         * {@link #hasCheckpoint()} returning false.)
         */
        static InProgress fromCursor(JsonNode cursorNode) {
            JsonNode n = cursorNode.get(IN_PROGRESS);
            if (n == null || n.isNull()) return null;
            InProgress ip;
            try {
                ip = TOLERANT.treeToValue(n, InProgress.class);
            } catch (JacksonException corrupt) {
                throw unreadable(JsonFailures.words(corrupt), n);   // Jackson's text named this record's class (#2680)
            }
            if (ip.incomplete()) throw unreadable("incomplete in-progress fields", n);
            try {
                Charset.forName(ip.encoding());
                Instant.parse(ip.lastModified());
            } catch (RuntimeException corrupt) {
                throw unreadable("its encoding or its lastModified is not readable", n);
            }
            return ip;
        }

        private static ConnectorException unreadable(String why, JsonNode n) {
            // the block holds the file's headers, the source's data: for the operator reading the log, never the run (#2683)
            LOG.warnf("remote CSV in-progress cursor is unreadable (%s): %s", why, n);
            return new ConnectorException("remote CSV in-progress cursor is unreadable (" + why
                + ") — refusing to restart the partially-ingested file silently; reset the endpoint cursor to re-ingest.");
        }
    }

    // -----------------------------------------------------------------------

    /**
     * Archives every file the persisted cursor carries — their chunks committed, or the
     * cursor would not hold them — and only the version that was read (#1385): the batch names a path, and a new
     * file dropped under the same name since (a night whose archive failed, then the next one) is not this entry's
     * file. Moved by path, it was archived unread and the listing found nothing. So the source is asked first: gone
     * means already archived, another version is left for the listing to read (its own archive follows). A move
     * that fails on the version read leaves the file where it was, and the run says so (#1382). The check is not
     * atomic with the move — neither an sftp rename nor an s3 copy is conditional — so a file dropped in the
     * milliseconds between them is still moved: the window shrinks from "until the next run" to that.
     *
     * Those that stay to archive are kept ({@link FolderFiles}), and each run tries them once more, the least recently tried
     * first (#2861).
     */
    private void archiveCommitted(FileSource source) {
        if (afterProcess == AfterProcessAction.LEAVE) return;
        for (FileDescriptor read : List.copyOf(folder.toArchive.values())) {
            if (scope.cancelRequested()) return;   // the next run archives the rest
            Boolean done = archived(source, read);
            if (done != null) folder.tried(read, done);
            else folder.toArchive.remove(read.path());   // not tried: first in the next run
        }
    }

    /** How many files in a row are refused before the run stops trying: one cause, an archive folder it may not write in. */
    private static final int ARCHIVE_FAILURES = 5;

    /** Whether there is nothing more to archive of {@code read}: moved, gone, or another version now under its name; null when it was not tried. */
    private Boolean archived(FileSource source, FileDescriptor read) {
        Set<String> notArchived = scope.resource(new NotArchivedKey(), NotArchived::new).paths;
        if (folder.archiveFailures == ARCHIVE_FAILURES) {
            notArchived.add(read.path());
            return null;
        }
        try {
            if (stillThere(source, read)) source.markProcessed(read, afterProcess, markCfg);
            folder.archiveFailures = 0;
            return true;
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            // Asked again: gone or rewritten between the check and the move is not "stays in the folder".
            if (gone(source, read)) {
                LOG.debugf(ex, "after_process %s failed for %s, which is gone or rewritten since", afterProcess, read.path());
                return true;
            }
            LOG.warnf(folder.archiveFailures++ == 0 ? ex : null, "after_process %s failed for %s — the file stays in the source folder",
                afterProcess, read.path());
            notArchived.add(read.path());
            return false;
        }
    }

    /** False when the source cannot say. */
    private static boolean gone(FileSource source, FileDescriptor read) {
        try {
            return !stillThere(source, read);
        } catch (RuntimeException _) {
            return false;
        }
    }

    /** Whether the source still holds {@code read}'s bytes. */
    private static boolean stillThere(FileSource source, FileDescriptor read) {
        return source.stat(read.path()).map(read::sameVersion).orElse(false);
    }

    /** The run-scope key of {@link NotArchived}: one per run, the reads count and endOfStream reports. */
    record NotArchivedKey() {}

    /** The files the run read and could not archive (#1382), by path: a retry of the same file counts once. */
    static final class NotArchived implements AutoCloseable {
        final Set<String> paths = new HashSet<>();

        @Override
        public void close() {
            // holds no resource; the run scope only keeps AutoCloseables
        }
    }

    @Override
    public boolean startsAFile() {
        return startsAFile;
    }

    @Override
    public List<MalformedRecord> drainMalformed() {
        var out = List.copyOf(malformedBuffer);
        malformedBuffer.clear();
        return out;
    }
}

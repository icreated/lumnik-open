package io.lumnik.hub.source.csv;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.security.ScopeGrants;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.common.text.Text;
import io.lumnik.common.tx.SuspendedTransaction;
import io.lumnik.hub.api.ApiErrors;
import io.lumnik.hub.audit.AuditRecorder;
import io.lumnik.hub.api.sources.CsvIngestForm;
import io.lumnik.hub.api.sources.CsvIngestResult;
import io.lumnik.hub.api.sources.CsvIngestResult.PromoteColumn;
import io.lumnik.hub.connector.api.types.MalformedRecord;
import io.lumnik.hub.connector.csv.CsvFileReader;
import io.lumnik.hub.connector.csv.CsvHeaderRefusedException;
import io.lumnik.hub.connector.csv.CsvRowTooLongException;
import io.lumnik.hub.connector.csv.EncodingDetector;
import io.lumnik.hub.connector.csv.RemoteReadException;
import io.lumnik.hub.connector.csv.TransportReadFailure;
import io.lumnik.hub.connector.csv.CsvFileReader.Config;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.mapping.spec.MappingTarget.HybridJsonb;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.PromotedColumn;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec.SqlType;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter;
import io.lumnik.hub.ask.DiscoveryService;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.connector.mapping.writer.MultiTargetWriter;
import io.lumnik.hub.entity.NewWriterScopes;
import io.lumnik.hub.event.RowEventGate;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.api.connector.ConnectorScope;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.connector.naming.Identifiers;
import io.lumnik.hub.connector.naming.JsonPaths;
import io.lumnik.hub.connector.transport.AfterProcessAction;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.lumnik.hub.connector.transport.FileSource;
import io.lumnik.hub.connector.transport.FileSourceRegistry;
import io.lumnik.hub.connector.transport.hook.FileSourceHookRunner;
import io.lumnik.hub.connector.transport.hook.HookScriptRefusedException;
import io.lumnik.hub.connector.transport.hook.HookSpec;
import io.lumnik.hub.connector.transport.metrics.FileSourceMetrics;
import io.lumnik.extraction.spi.ExtractedChunk;
import io.lumnik.extraction.spi.ExtractionSink;
import io.lumnik.hub.secret.SecretAudience;
import io.lumnik.hub.workflow.WorkflowIngestionCheck;
import io.lumnik.hub.process.RowWatchStore;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.lumnik.hub.sql.SqlIdentifiers;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.TransactionManager;
import jakarta.ws.rs.WebApplicationException;
import org.jboss.logging.Logger;

import java.io.File;
import java.util.Locale;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * One-shot CSV ingest: schema inference → dormant connector + endpoint → rows written to ext.* table.
 *
 * <p>Supports two ingestion paths:
 * <ul>
 *   <li><b>Local</b> — a file is uploaded directly (original behaviour).</li>
 *   <li><b>Remote</b> — a {@code transport} block in the form selects an SFTP or S3 source;
 *       each matching remote file is buffered to a temp file and fed through the local pipeline.</li>
 * </ul>
 *
 * <p>The connector and endpoint are created with {@code enabled = false} / no schedule so the
 * caller can inspect, promote, or delete them before enabling scheduled sync.
 */
@ApplicationScoped
public class CsvIngestService {

    private static final Pattern INTEGER = Pattern.compile("-?(?:0|[1-9]\\d*)");
    private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9]\\d*)(?:\\.\\d+)?");
    private static final Pattern ZEROS_FIRST = Pattern.compile("[+-]?0\\d");
    /** The other spellings of a number a DECIMAL column takes, {@code .5}, {@code +5}, {@code 1.2E3}: bounded (#1090). */
    private static final Pattern SPELT_DECIMAL =
        Pattern.compile("[+-]?(?:\\d{1,38}(?:\\.\\d{0,38})?|\\.\\d{1,38})(?:[eE][+-]?\\d{1,2})?");

    private static final Logger LOG = Logger.getLogger(CsvIngestService.class);

    private static final String LOCAL = "local";

    /**
     * The name belongs to a CONFIGURED connector — refused (409). A dormant one-shot twin
     * is not refused: re-ingesting it is one more breath (see the breath block below).
     */
    public static class DuplicateIngestName extends RuntimeException {
        DuplicateIngestName(String name) {
            super("the name '" + name + "' belongs to a configured connector — "
                + "pass a different --name, or delete that connector first (lm connector delete)");
        }
    }

    /**
     * A row, or a load, this one-shot door cannot take as written: the file is the installer's to fix, so the
     * resource's {@code IllegalArgumentException} mapper answers a 400 naming its line (#1248). The
     * message never carries the file — on this door it is the hub's own upload temp path.
     */
    static final class RefusedRow extends IllegalArgumentException {
        RefusedRow(String message) {
            super(message);
        }
    }

    private static void refuse(MalformedRecord m) {
        throw new RefusedRow("malformed CSV row at line " + m.line() + " — " + m.message());
    }

    /** An existing dormant one-shot under this (tenant, name): the body a breath reuses. */
    private record PriorOneShot(UUID connectorId, UUID endpointId, List<String> oldTags,
                                String uniqueKey, String declaredKey, List<PromotedColumn> storedPromote) {

        /** The key the hub took on its own before #2704, whose values are typed and may replace one another. */
        boolean guessedKey() {
            return uniqueKey != null && declaredKey == null;
        }
    }

    /** Where an endpoint's config keeps the column {@code --key} named: beside its target, whose key may be a guessed one. */
    private static final String DECLARED_KEY = "declared_key";

    private static final int BATCH_SIZE = 500;
    private static final ObjectMapper JSON = Mappers.writing().build();

    @Inject EntityManager em;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject AuditRecorder audit;
    @Inject ConnectorRepository connectors;
    @Inject ConnectorEndpointRepository endpoints;
    @Inject DiscoveryService discovery;
    @Inject Instance<ExtractionSink> sinks;
    @Inject @Analytic Instance<ChatPort> analyticChat;
    @Inject DynamicTableRegistry dynamicTables;
    @Inject WorkflowIngestionCheck workflowCheck;
    @Inject TransactionManager transactionManager;
    @Inject MultiTargetWriter writer;
    @Inject FileSourceRegistry fileSourceRegistry;
    @Inject FileSourceHookRunner hooks;
    @Inject FileSourceMetrics metrics;

    /**
     * The ingest opens its transactions inside, per file — never an {@code @Transactional} interceptor on this method:
     * a file's owner commits before its first batch, and each batch holds that owner while it is written (#2635), see
     * {@link #executeLocalFile}. The remote path archives ({@code after_process}: a real MOVE/DELETE on the source) only
     * once every file's rows have committed, see {@link #executeViaFileSource}.
     */
    public CsvIngestResult execute(CsvIngestForm form, long tenantId) {
        // Ensure the JDBC interceptor sees the correct tenant for native queries.
        return TenantContext.callAs(tenantId, () -> ingest(form, tenantId));
    }

    private CsvIngestResult ingest(CsvIngestForm form, long tenantId) {
        // A blank name is an absent name — normalized once here rather than re-checked downstream.
        // Four sites disagreed on blank-vs-null; the sharpest passed the blank through buildSubForm
        // until executeLocalFile fell back to the name of the ephemeral TEMP DOWNLOAD, landing rows
        // in ext.csv_ingest_remote_<random> — a different table every run.
        if (Text.blank(form.name)) form.name = null;
        form.key = Text.blank(form.key) ? null : form.key.strip();

        Map<String, Object> transportCfg = form.resolveTransport();
        String kind = (String) transportCfg.getOrDefault("kind", LOCAL);

        // #2001: a local ingest IS the uploaded file. A `path` named a file on the hub's own disk, and `after_process` /
        // `archive_path` what to do with it after: read, delete or move anything the process could reach. Nothing but
        // the kind is the caller's to say — another key would be accepted, then ignored.
        if (LOCAL.equals(kind)) {
            List<String> refused = transportCfg.keySet().stream().filter(k -> !"kind".equals(k)).sorted().toList();
            if (!refused.isEmpty()) {
                throw new IllegalArgumentException("a local ingest is the uploaded file: its transport takes no "
                    + String.join(", ", refused) + " — send the file as the `file` part, or name a remote transport "
                    + "(sftp, s3). To read a folder of the hub, declare a csv-file connector manifest.");
            }
            File file = form.resolveFile();
            if (file == null) throw new IllegalArgumentException("local transport requires a file upload");
            return executeLocalFile(form, tenantId, file);
        }

        // Remote path (SFTP, S3): iterate files via FileSource, buffer each to a temp file, reuse local pipeline.
        return executeViaFileSource(form, tenantId, transportCfg);
    }

    // ── Local file pipeline ───────────────────────────────────────────────────

    private CsvIngestResult executeLocalFile(CsvIngestForm form, long tenantId, File file) {
        // Unnamed upload: the table carries the CALLER's filename (the multipart part name),
        // never the server-side buffer's — RESTEasy names that one resteasy-reactive…upload,
        // and the remote pipeline's twin test already pinned the same rule for temp downloads.
        String callerFile = (form.fileUpload != null
                && Text.present(form.fileUpload.fileName()))
            ? form.fileUpload.fileName() : file.getName();
        String name = slugify(
            Text.present(form.name) ? form.name : stripExt(callerFile)
        );
        String tableName = "ext." + name;
        Path path = file.toPath();
        // Honour caller's format hints, auto-detect the rest, then type the columns on every row to load (#2715): a value
        // past a sample would be empty in a column typed without it. The whole file is read: a malformed row refuses the
        // ingest before anything is written, its owner neither.
        EncodingDetector.Guess encoding = encodingOf(path, form);
        Config cfg = buildConfig(path, form, encoding.charset());
        int limit = (form.limit != null && form.limit > 0) ? form.limit : Integer.MAX_VALUE;
        ColumnTypes read = typesOf(path, cfg, limit, columnTypes(tableName));
        List<PromotedColumn> inferred = read.columns();

        // Before its owner is written too: a refused load leaves the one-shot's scope and columns as they were.
        PriorOneShot before = QuarkusTransaction.requiringNew().call(() -> findPrior(tenantId, name));
        String key = keyOf(form, before, name);
        if (key != null) requireOneRowPerKey(key, path, cfg, limit);
        List<String> replaced = before != null && before.guessedKey()
            ? replacedByKey(name, before, inferred, path, cfg, limit) : List.of();

        // #2635: the owner first, then the rows. The batches are written on the admin datasource, outside any
        // transaction: the dormant connector and its endpoint commit before the first one, which the writer records its
        // table under before any row, so every row written has a living owner that a delete finds. A load that stops
        // halfway leaves its rows to a resend, which refreshes that connector, or to its delete.
        Owner owned = QuarkusTransaction.requiringNew()
            .call(() -> own(form, tenantId, name, tableName, callerFile, read, key));
        // #2765: another tenant may have made the table, or a column, since the file was typed. The table is made ready
        // now, before any row; from here no column of it changes its type. In others than those read: typed again.
        ColumnTypes types = read.rows == 0 ? read : asMade(owned, read, tenantId, name, tableName, path, cfg, limit);
        Owner owner = types == read ? owned : QuarkusTransaction.requiringNew()
            .call(() -> retyped(owned, types, tenantId, name, tableName, callerFile));
        List<String> warnings = new ArrayList<>();
        if (encoding.weak()) warnings.add(guessed(encoding));
        warnings.addAll(types.leftInData());
        warnings.addAll(types.notHeld());
        warnings.addAll(replaced);
        var target = new HybridJsonb(tableName, owner.uniqueKey(), owner.promoted(), owner.endpointId());
        // Written as the file holds it, but for a key the hub guessed: its rows are stored under the typed value (#2704).
        List<PromotedColumn> typedAs = owner.uniqueKey() == null || owner.declaredKey() != null ? null : owner.recorded();
        Loaded loaded = readAndWrite(path, cfg, target, typedAs, limit, tenantId, name, owner.connectorId(),
            !owner.breath());
        // Counted under the connector's hold, as a batch is written: a delete waits, or is found done and told (409).
        long tableRows = QuarkusTransaction.requiringNew().call(() -> {
            hold(owner.connectorId(), tenantId, name);
            long rows = tableRows(tableName, tenantId);
            // #2858: a process on it waits for its rows, no longer. Said under the hold too: said after a delete that came
            // in between, it would be of a table that is gone, and the process start on the first rows of the next one.
            RowWatchStore.loadedWhole(adminDs, tenantId, tableName);
            return rows;
        });

        // The rows are committed: the descriptor follows (#2638 review), under the scopes the connector has now — another
        // ingest of the name may have retagged it. It is published with no transaction open (the RAG sink writes in one
        // of its own and refuses a JTA connection) and no lock held across the model's embedding, owned by the connector:
        // its delete takes it, and for a connector deleted meanwhile none is written — so none of a table that is gone,
        // nor over the descriptor of the one created again under its name. A connector gone by then is told (409).
        List<String> tags = QuarkusTransaction.requiringNew().call(() ->
            Optional.ofNullable(connectors.findByIdForTenant(owner.connectorId(), tenantId))
                .map(c -> List.copyOf(c.getTags())).orElse(null));
        if (tags == null) throw deletedDuring(name);
        SuspendedTransaction.run(transactionManager,
            () -> publishDescriptor(tenantId, tableName, owner.connectorId(), tags, owner.promoted(), tableRows));
        if (QuarkusTransaction.requiringNew().call(() -> Optional.ofNullable(connectors.findByIdForTenant(owner.connectorId(),
            tenantId)).filter(c -> !c.isDeleted()).isEmpty())) {
            throw deletedDuring(name);
        }
        // Then the cards and the workflows, which read committed state, with no transaction open: a caller's, around the
        // ingest, is not theirs, and the credential resolver cannot join one (#938). A failure never fails an ingest
        // whose rows are durable.
        Set<String> scopes = new LinkedHashSet<>(tags);
        scopes.addAll(owner.tags());
        scopes.addAll(owner.oldTags());
        SuspendedTransaction.run(transactionManager, () -> refreshAfterImport(tenantId, tableName, scopes));

        List<PromoteColumn> resultCols = owner.promoted().stream()
            .map(pc -> new PromoteColumn(pc.name(), pc.type().name().toLowerCase(Locale.ROOT), types.rows))
            .toList();
        return new CsvIngestResult(
            owner.connectorId(), owner.endpointId(), tableName,
            loaded.read(), loaded.written(), loaded.read() - loaded.written(), tableRows,
            resultCols, warnings,
            tags, chatAvailable(), owner.breath(), List.of(), owner.declaredKey()
        );
    }

    /** The types of the file's columns, on every row to load; a column the table has keeps its own. */
    private static ColumnTypes typesOf(Path file, Config cfg, int limit, Map<String, SqlType> table) {
        ColumnTypes types = new ColumnTypes(table);
        readRows(file, cfg, limit, types::add);
        return types;
    }

    /**
     * The table made ready for {@code owned}'s columns, and the file's types against it: {@code read} itself when the table
     * holds every column in the type {@code read} gave it — the file's own, not those a stored endpoint kept: a load that
     * stopped before its table was made left one.
     */
    private ColumnTypes asMade(Owner owned, ColumnTypes read, long tenantId, String name, String tableName, Path file,
                               Config cfg, int limit) {
        Map<String, SqlType> made = QuarkusTransaction.requiringNew().call(() -> {
            hold(owned.connectorId(), tenantId, name);
            try {
                return writer.prepareHybrid(new HybridJsonb(tableName, owned.uniqueKey(), owned.promoted(), owned.endpointId()),
                    tenantId, owned.connectorId());
            } catch (HybridJsonbWriter.AnotherWriterException arrived) {
                throw anotherArrived(name, true, !owned.breath());
            } catch (ConfigValidationException outOfScope) {   // a writer recorded since the owner was (#2854)
                throw new ConfigValidationException(outOfScope.getMessage() + " Nothing of the file was written"
                    + (owned.breath() ? "." : ": delete the one-shot '" + name + "', left empty."), outOfScope);
            }
        });
        boolean same = Stream.concat(read.columns().stream(), owned.promoted().stream())
            .allMatch(pc -> made.getOrDefault(pc.name(), pc.type()) == pc.type());
        return same ? read : typesOf(file, cfg, limit, made);
    }

    /**
     * {@code owned} in {@code types}, its endpoint recording them beside what another load of the name recorded meanwhile:
     * read again, under the lock its owner is written under.
     */
    private Owner retyped(Owner owned, ColumnTypes types, long tenantId, String name, String tableName, String callerFile) {
        PriorOneShot now = findPrior(tenantId, name);
        if (now == null || !now.connectorId().equals(owned.connectorId())) throw deletedDuring(name);
        List<PromotedColumn> recorded = mergePromote(mergePromote(owned.stored(), types.columns()), now.storedPromote());
        List<PromotedColumn> promoted = types.asTheTable(recorded);
        upsertDormantEndpoint(owned.endpointId(), owned.connectorId(), tenantId, name, callerFile, tableName,
            owned.uniqueKey(), owned.declaredKey(), owned.keyGuessed() ? recorded : promoted);
        return new Owner(owned.connectorId(), owned.endpointId(), owned.breath(), owned.tags(), owned.oldTags(),
            owned.stored(), promoted, recorded, owned.uniqueKey(), owned.declaredKey());
    }

    /** What a load did: the file's rows it read, and those it inserted or changed (#2704). */
    private record Loaded(int read, int written) {}

    /** The rows the table holds for the tenant; none when no row was ever written, which makes no table. */
    private long tableRows(String tableName, long tenantId) {
        String table = SqlIdentifiers.quoteTable(tableName);
        if (!Jdbc.exists(adminDs, "CsvIngestService.tableRows", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, table))) return 0;
        return Jdbc.queryOne(adminDs, "CsvIngestService.tableRows", "SELECT count(*) FROM " + table
            + " WHERE tenant_id = ?", ps -> ps.setLong(1, tenantId), rs -> rs.getLong(1)).orElse(0L);
    }

    /**
     * The types of the columns the table already has, whoever loaded it first: the table is every tenant's that uses the
     * name, and a column keeps its type. Empty when there is no table.
     */
    private Map<String, SqlType> columnTypes(String tableName) {
        return Jdbc.transaction(adminDs, "CsvIngestService.columnTypes",
            (Jdbc.TxFunction<Map<String, SqlType>>) c -> HybridJsonbWriter.columnTypes(c, tableName));
    }

    /** What a load says of a column that keeps its type and does not hold every value of the file (#2715). */
    private static String notHeld(String column, SqlType type) {
        return "column '" + column + "' of the table is " + type.name().toLowerCase(Locale.ROOT) + " since its first load, "
            + "and the file holds other values in it: there, they are empty or lose their leading zeros. To keep them, "
            + "load the file under another name";
    }

    /** How many different keys {@link #replacedByKey} remembers at most: a repeat of a later one is not seen. */
    static final int KEYS_HELD = 1_000_000;

    private int keysHeld = KEYS_HELD;

    /** Sets the cap, returning the one before: a test lowers it (through the bean, never its proxy's field). */
    int keysHeld(int max) {
        int before = keysHeld;
        keysHeld = max;
        return before;
    }

    /**
     * What a one-shot first loaded before #2704 says when rows of the file replace one another; until then they went
     * without a word. It took its first promoted column as its key (never one named as a column of the hub, {@code id}
     * among them) and keeps it: its rows are stored under those keys. A row with no key refuses the load before anything
     * is written: the writer would stop on it, half the file loaded. A file with more different keys than it remembers
     * is said checked in part, whatever was found: silence would mean that no row was replaced.
     */
    private List<String> replacedByKey(String name, PriorOneShot before, List<PromotedColumn> inferred, Path file,
                                              Config cfg, int limit) {
        List<PromotedColumn> promoted = mergePromote(before.storedPromote(), inferred);
        String column = promoted.stream().filter(pc -> before.uniqueKey().equals(pc.jsonPath())).map(PromotedColumn::name)
            .findFirst().orElse("id");
        HybridJsonbSpec spec = new HybridJsonbSpec("ext." + name, before.uniqueKey(), promoted);
        Set<Long> keys = new HashSet<>();   // a digest of each: a key may be a long text
        long[] n = {0, 0};
        boolean[] partial = {false};
        readRows(file, cfg, limit, row -> {
            n[0]++;
            String key = HybridJsonbWriter.keyOf(coerce(Collections.singletonMap(column, row.get(column)), promoted, before.uniqueKey()), spec);
            if (key == null) {
                throw new RefusedRow("record " + n[0] + " of the file has no value in '" + column
                    + "', the column this one-shot knows its rows by since its first load. Fill it, or load the file "
                    + "under another name: a new one-shot keeps every row");
            }
            Long digest = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).getMostSignificantBits();
            if (keys.contains(digest)) n[1]++;
            else if (keys.size() < keysHeld) keys.add(digest);
            else partial[0] = true;
        });
        if (n[1] == 0 && !partial[0]) return List.of();
        String gesture = ": this one-shot knows a row by that column since its first load. To keep every row, load the "
            + "file under another name";
        String found = (partial[0] ? "At least " : "") + n[1] + (n[1] == 1 ? " row" : " rows")
            + " of the file replaced another with the same '" + column + "'";
        if (!partial[0]) return List.of(found + gesture);
        return List.of("the check for replaced rows is incomplete: the file has more than " + keysHeld + " different values of '"
            + column + "', and those met after them were not checked. " + (n[1] == 0 ? "Rows with the same '" + column
            + "' replace one another" : found) + gesture);
    }

    /**
     * The one-shot's owner, committed before its first batch (#2635): its connector, endpoint, tags and columns, typed as
     * the table types them. {@code recorded} has the types a one-shot keyed before made its keys with; {@code stored},
     * the columns its endpoint held before this load.
     */
    private record Owner(UUID connectorId, UUID endpointId, boolean breath, List<String> tags, List<String> oldTags,
                         List<PromotedColumn> stored, List<PromotedColumn> promoted, List<PromotedColumn> recorded,
                         String uniqueKey, String declaredKey) {

        boolean keyGuessed() {
            return uniqueKey != null && declaredKey == null;
        }
    }

    /**
     * Upserts the dormant connector and its endpoint, the file's {@code inferred} columns merged with a prior's, and
     * audits that connector write when it commits (#1193): before the first batch, so a load that fails after it leaves
     * no unaudited connector (#2635).
     */
    private Owner own(CsvIngestForm form, long tenantId, String name, String tableName, String callerFile,
                      ColumnTypes types, String checkedKey) {
        // A taken name forks three ways at the threshold (never as the unique constraint's
        // anonymous 500): free → first breath; a dormant one-shot twin → ONE MORE BREATH
        // (reuse the connector, add the rows it does not hold, refresh card and descriptor); a configured
        // connector → the honest 409. One entity query answers all three; the race window
        // between this read and the write is closed by the guarded upsert below.
        PriorOneShot prior = findPrior(tenantId, name);
        boolean breath = prior != null;
        if (!breath) requireOneTablePerName(name);

        // Stored columns keep their names and order; genuinely new columns append — the writer's schema
        // evolution adds them. Their TYPES are the table's, which may not be those the endpoint holds:
        // another tenant that uses the name typed it (#2764 review).
        List<PromotedColumn> stored = breath ? taken(prior.storedPromote(), types.table) : List.of();
        refuseUnwritableNames(types.columns(), stored);
        List<PromotedColumn> recorded = mergePromote(stored, types.columns());
        List<PromotedColumn> promoted = types.asTheTable(recorded);
        UUID connectorId = breath ? prior.connectorId() : UUID.randomUUID();
        List<String> connectorTags = connectorTags(form);
        // Before the owner is written: refused by its first batch, the load would leave an empty one-shot (#2854).
        NewWriterScopes.requireWithinWriters(adminDs, tenantId, tableName, connectorId, name, connectorTags);
        if (breath) {
            // A managed row has ONE writer: findPrior's entity lives in the persistence
            // context, and setTags below dirties it — a native upsert here was silently
            // reverted by the stale entity's full-column flush at commit (review catch,
            // pinned by the scope-migration breath test). Config rides the same flush.
            connectors.findById(connectorId).setConfig(connectorConfigMap(callerFile));
        } else {
            upsertDormantConnector(connectorId, tenantId, name, callerFile);
        }
        // The scope is a tag, and tags are what SchemaCardRefresher and rediscover walk —
        // without them the one-shot has no scope to be askable under. Entity gesture, the
        // ConnectorTagsResource pattern. On a breath the command's scope WINS (re-ingesting
        // is a re-publication act) — and the old scopes get a rediscover so their cards let go.
        connectors.findById(connectorId).setTags(connectorTags);

        UUID endpointId = breath ? prior.endpointId() : UUID.randomUUID();
        // No key guessed (#2704): a column unique in this file may repeat in the next, and its rows would replace one
        // another. A one-shot loaded before keeps the key its rows are stored under. One the caller names is said (#2755):
        // asked again here, under the lock the owner is written under.
        String declaredKey = keyOf(form, prior, name);
        if (!Objects.equals(declaredKey, checkedKey)) {   // the file was checked for another key, or for none
            throw new WebApplicationException(ApiErrors.conflict("another load of '" + name + "' has just named its key: run "
                + "this one again"));
        }
        String uniqueKey = declaredKey != null ? JsonPaths.member(declaredKey) : breath ? prior.uniqueKey() : null;
        if (uniqueKey != null) refuseBesideAnotherWriter(tenantId, name, breath ? prior.connectorId() : null);
        // A key is made of the typed value: a keyed one-shot's endpoint keeps the types that made them.
        upsertDormantEndpoint(endpointId, connectorId, tenantId, name, callerFile, tableName, uniqueKey, declaredKey,
            uniqueKey == null || declaredKey != null ? promoted : recorded);
        audit.recordAfterCommit("Connector", connectorId.toString(), "APPLY", Map.of(
            "via", "csv-ingest", "table", tableName, "tags", connectorTags, "refreshed", breath));
        return new Owner(connectorId, endpointId, breath, connectorTags, breath ? prior.oldTags() : List.of(), stored, promoted,
            recorded, uniqueKey, declaredKey);
    }

    /**
     * Refuses the columns the table cannot take (#2853), before anything is written. A long name is not quoted: without a
     * header, the names are the first row's values.
     */
    private static void refuseUnwritableNames(List<PromotedColumn> ofTheFile, List<PromotedColumn> ofTheTable) {
        Map<String, String> kept = new HashMap<>();
        ofTheTable.forEach(column -> kept.put(SqlIdentifiers.keptName(column.name()), column.name()));
        Set<String> file = new HashSet<>();
        for (PromotedColumn column : ofTheFile) {
            if (SqlIdentifiers.OF_EVERY_TABLE.contains(column.name())) {
                throw new RefusedRow("the file has a column named '" + column.name() + "', a name PostgreSQL keeps for itself: "
                    + "rename it in the file's header");
            }
            String name = SqlIdentifiers.keptName(column.name());
            if (!file.add(name)) throw oneColumn("two columns of the file");
            if (!kept.getOrDefault(name, column.name()).equals(column.name())) throw oneColumn("a column of the file and one of the table");
        }
    }

    private static RefusedRow oneColumn(String which) {
        return new RefusedRow(which + " begin with the same " + SqlIdentifiers.MAX_NAME_BYTES + " bytes, all PostgreSQL keeps of a "
            + "name: they would be one column. Rename it in the file's header");
    }

    /**
     * What the endpoint holds of the table's columns. A load that failed as its table was made left names no table took
     * (#2853): kept, they would refuse the file corrected since.
     */
    private static List<PromotedColumn> taken(List<PromotedColumn> stored, Map<String, SqlType> table) {
        return stored.stream().filter(c -> !SqlIdentifiers.OF_EVERY_TABLE.contains(c.name())
            && (SqlIdentifiers.keptName(c.name()).equals(c.name()) || table.containsKey(SqlIdentifiers.keptName(c.name())))).toList();
    }

    /**
     * The column that identifies a row for this load: the caller's, or the one the one-shot was first loaded with; null
     * when its rows are known by their content, or by a key guessed before #2704. A one-shot keeps how it knows its rows:
     * under another key, those it holds would stay beside the new ones.
     */
    private static String keyOf(CsvIngestForm form, PriorOneShot prior, String name) {
        if (prior == null) return form.key;
        if (form.key == null || form.key.equals(prior.declaredKey())) return prior.declaredKey();
        String knows = prior.declaredKey() != null ? "by '" + prior.declaredKey() + "'"
            : prior.uniqueKey() != null ? "by a column taken at its first load" : "by their whole content: it was loaded without a key";
        throw new WebApplicationException(ApiErrors.conflict("the one-shot '" + name + "' knows its rows " + knows
            + ". Load the file under another name, or delete the one-shot first, with its rows"));
    }

    /**
     * A load by a key, declared or guessed before #2704, replaces the rows of its keys, whoever wrote them: refused beside
     * another connector, a REST endpoint's rows are keyed too. A load without a key only adds. Asked here before the owner
     * is written; one that arrives later is refused by each batch ({@link #flushBatch}).
     */
    private void refuseBesideAnotherWriter(long tenantId, String name, UUID own) {
        boolean another = Jdbc.transaction(adminDs, "CsvIngestService.refuseBesideAnotherWriter",
            (Jdbc.TxFunction<Boolean>) c -> DynamicTableRegistry.writtenByAnother(c, tenantId, "ext", name, own));
        if (another) throw new WebApplicationException(ApiErrors.conflict("another connector writes ext." + name + ": a load "
            + "with a key would replace its rows. Load the file under another name"));
    }

    /**
     * @param nothing whether no row of the file was written yet
     * @param fresh whether the one-shot is this load's own, so left empty when nothing was
     */
    private static WebApplicationException anotherArrived(String name, boolean nothing, boolean fresh) {
        String left = !nothing ? "what it had written stays, with the one-shot '" + name + "'. Load the file under another name"
            : "nothing of the file was written. Load it under another name"
                + (fresh ? ", and delete the one-shot '" + name + "', left empty" : "");
        return new WebApplicationException(ApiErrors.conflict("another connector started to write ext." + name
            + " during this load, which stopped: a load with a key would replace its rows; " + left));
    }

    /** The longest key, in bytes: past it, the table's unique index may refuse the row, half the file written. */
    private static final int KEY_BYTES = 1000;

    /**
     * Refuses, before anything is written, a file where {@code key} does not identify one row: no such column, a row
     * without a value in it, or two rows with the same one. Rows are said by their number among the file's records, its
     * header not counted: one may span several lines. A value is never said.
     */
    private void requireOneRowPerKey(String key, Path file, Config cfg, int limit) {
        Map<Long, Integer> seen = new HashMap<>();   // a digest of each: a key may be a long text
        int[] n = {0};
        readRows(file, cfg, limit, row -> {
            n[0]++;
            if (!row.containsKey(key)) throw new RefusedRow("the file has no column '" + key + "', named as its key");
            Object value = row.get(key);
            if (value == null || value.toString().isBlank()) {
                throw new RefusedRow("record " + n[0] + " of the file has no value in '" + key + "', its key: fill it, or load "
                    + "the file without a key");
            }
            byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > KEY_BYTES) {
                throw new RefusedRow("record " + n[0] + " of the file has a value longer than " + KEY_BYTES + " bytes in '" + key
                    + "': too long for a key. Name another column");
            }
            Integer first = seen.putIfAbsent(UUID.nameUUIDFromBytes(bytes).getMostSignificantBits(), n[0]);
            if (first != null) {
                throw new RefusedRow("records " + first + " and " + n[0] + " of the file hold the same '" + key + "': it does not "
                    + "identify one row. Name another column, or load the file without a key");
            }
            if (seen.size() > keysHeld) {
                throw new RefusedRow("the file has more than " + keysHeld + " records: too many to check that '" + key
                    + "' identifies one row. Write a csv-file connector for it");
            }
        });
        if (n[0] == 0) throw new RefusedRow("the file has no row: nothing says that '" + key + "' is its key");
    }

    /**
     * Holds the one-shot's connector until the caller's transaction ends, its row {@code FOR SHARE} (#2635): a door that
     * locks it for writing (a delete, a retag) waits for the batch being written, while the registry's foreign key does
     * not. Before each batch it is read again: gone, or no longer the dormant one-shot, the rest is not written; and the
     * caller must still hold the scopes it lives in, which a retag since may have moved (#1212).
     */
    private void hold(UUID connectorId, long tenantId, String name) {
        Connector c = connectors.findByIdForTenantForShare(connectorId, tenantId);
        if (c == null || c.isDeleted()) throw deletedDuring(name);
        if (!dormantOneShot(c)) throw new DuplicateIngestName(name);
        ConnectorScope.refuseUnlessHolds(c.getTags());
    }

    /** A one-shot deleted while its file was written: the delete took what was written, the rest is not. */
    private static WebApplicationException deletedDuring(String name) {
        return new WebApplicationException(ApiErrors.conflict("the one-shot '" + name + "' was deleted during this "
            + "ingest, with all it had written"));
    }

    /** A one-shot's connector: a {@code csv-file} one that never runs, its config saying so. */
    private static boolean dormantOneShot(Connector c) {
        return "csv-file".equals(c.getTypeId()) && !c.isEnabled() && Boolean.TRUE.equals(c.getConfig().get("dormant"));
    }

    /**
     * The dormant one-shot twin under (tenant, name) as a breath body, {@code null} when the
     * name is free — a configured connector's name throws the 409 here. One entity query;
     * the ORM's own mappings replace hand-parsing (tags are a mapped List, config a mapped
     * Map, and the target block goes through THE parser, transform preserved).
     */
    private PriorOneShot findPrior(long tenantId, String name) {
        // Locked until the owner commits: the scope decision below is taken on this row. Unlocked, a
        // retag committed in between was judged on its old tags, then overwritten, while the rows landed
        // in the table of the connector's new scope (#1216 review). Each batch is then written under a
        // hold that takes that decision again (#2635). The apply door holds the same row the same way
        // (byAddressForUpdate).
        Connector c = connectors.byAddressForUpdate(tenantId, name)
            .filter(found -> !found.isDeleted())
            .orElse(null);
        if (c == null) return null;
        // A breath rewrites the one-shot's config, writes its table and replaces its tags: the
        // caller must hold the scopes it lives in, or they take over another scope's (#1212).
        // Before the 409 below, so a name of another scope answers with the uniform refusal.
        ConnectorScope.refuseUnlessHolds(c.getTags());
        if (!dormantOneShot(c)) throw new DuplicateIngestName(name);
        var endpoint = endpoints.findByName(c.getId(), name).orElseThrow(() ->
            new IllegalStateException("dormant one-shot '" + name + "' has no endpoint row"));
        @SuppressWarnings("unchecked")
        Map<String, Object> target = (Map<String, Object>) endpoint.getConfig().getOrDefault("target", Map.of());
        HybridJsonbSpec spec = HybridJsonbSpec.fromTargetConfig(target);
        return new PriorOneShot(c.getId(), endpoint.getId(), List.copyOf(c.getTags()),
            spec.uniqueKeyPath(), (String) endpoint.getConfig().get(DECLARED_KEY), spec.promote());
    }

    /** Stored columns first (names, order and types are the table's); new ones append. */
    private static List<PromotedColumn> mergePromote(List<PromotedColumn> stored, List<PromotedColumn> inferred) {
        Map<String, PromotedColumn> byName = new LinkedHashMap<>();
        for (PromotedColumn pc : stored) byName.put(pc.name(), pc);
        for (PromotedColumn pc : inferred) byName.putIfAbsent(pc.name(), pc);
        return new ArrayList<>(byName.values());
    }

    /** The scope is first (it keys the card), then the caller's extra tags. */
    public static List<String> connectorTags(CsvIngestForm form) {
        List<String> tags = new ArrayList<>();
        tags.add(Text.present(form.scope) ? form.scope.trim() : "system");
        if (form.tags != null) {
            for (String t : form.tags.split(",")) {
                if (!t.isBlank() && !tags.contains(t.trim())) tags.add(t.trim());
            }
        }
        return tags;
    }

    /**
     * One command, an askable table (spec 2026-09-02): the descriptor chunk, one per table under its connector's
     * tags (which its text names) — per-row indexing stays the configured connector's territory. Owned by that connector
     * (#2638 review): it goes with it, carries its tags as they are when written, and none is written for a connector that
     * is gone. Fails soft with the SchemaCardRefresher contract: the rows are durable, and {@code lm source rediscover} remains the
     * manual recovery.
     */
    private void publishDescriptor(long tenantId, String tableName, UUID connectorId, List<String> tags,
                                   List<PromotedColumn> promoted, long rows) {
        try {
            StringBuilder text = new StringBuilder("Table ").append(tableName)
                .append(" (one-shot CSV ingest, ").append(rows).append(" rows). Columns: external_id");
            for (PromotedColumn pc : promoted) {
                text.append(", ").append(pc.name()).append(" (").append(pc.type().name().toLowerCase(Locale.ROOT)).append(")");
            }
            text.append(", data (jsonb). Tags: ").append(String.join(", ", tags)).append(".");
            ExtractedChunk chunk = new ExtractedChunk("table", "csv-oneshot", tableName,
                text.toString(), Map.of("rows", String.valueOf(rows)));
            for (ExtractionSink sink : sinks) {
                sink.indexOwned(tenantId, "oneshot:" + tableName, connectorId, List.of(chunk));
            }
        } catch (RuntimeException e) {
            LOG.warnf(e, "one-shot descriptor indexing failed for %s (rows are durable)", tableName);
        }
    }

    /**
     * Rediscovers each of {@code scopes} so the schema card holds the table, or lets go of it; then the workflows that
     * check after each import check this table (#2164). Each fails soft, as {@link #publishDescriptor} does.
     */
    private void refreshAfterImport(long tenantId, String tableName, Set<String> scopes) {
        for (String tag : scopes) {
            try {
                TenantContext.callAsSystem(() -> discovery.rediscover(tenantId, tag));
            } catch (Exception e) {
                LOG.warnf("one-shot rediscover failed for scope '%s' — manual `lm source rediscover` remains available: %s",
                    tag, e.getMessage());
            }
        }
        // An import as much as a run (#2164): the workflows that check after each import check this table, in their own
        // transactions; it swallows its own failure, and so does this.
        try {
            TenantContext.runAsSystem(() -> workflowCheck.checkAfterImport(tenantId, tableName));
        } catch (Exception e) {
            LOG.warnf("one-shot workflow check failed for %s (rows are durable): %s", tableName, e.getMessage());
        }
    }

    /**
     * Upsert the dormant (enabled=false) connector row — one statement serves the first
     * breath and every later one, and the {@code dormant} guard closes the threshold's
     * read-write race fail-closed: losing the race to a configured connector updates
     * nothing, and zero rows IS the 409 (never the constraint's anonymous 500).
     */
    private void upsertDormantConnector(UUID connectorId, long tenantId, String name, String sourceFileName) {
        int rows = em.createNativeQuery(
            "INSERT INTO connector.connector" +
            " (id, tenant_id, org_id, name, type_id, config, enabled)" +
            " VALUES (:id, :tid, 0, :name, 'csv-file', CAST(:cfg AS jsonb), false)" +
            " ON CONFLICT (tenant_id, name) DO UPDATE SET config = EXCLUDED.config" +
            " WHERE connector.config->>'dormant' = 'true'")
            .setParameter("id", connectorId)
            .setParameter("tid", tenantId)
            .setParameter("name", name)
            .setParameter("cfg", buildConnectorConfig(sourceFileName))
            .executeUpdate();
        if (rows == 0) throw new DuplicateIngestName(name);
    }

    /** Upsert the dormant endpoint row carrying the (possibly merged) target config. */
    // S107: the parameters are the endpoint row's columns, passed straight to one statement.
    @SuppressWarnings("java:S107")
    private void upsertDormantEndpoint(UUID endpointId, UUID connectorId, long tenantId, String name,
                                       String sourceFileName, String tableName, String uniqueKey, String declaredKey,
                                       List<PromotedColumn> promoted) {
        em.createNativeQuery(
            "INSERT INTO connector.connector_endpoint" +
            " (id, connector_id, tenant_id, org_id, name, path, config, enabled, scope_bound)" +
            " VALUES (:id, :cid, :tid, 0, :name, :path, CAST(:cfg AS jsonb), false, :bound)" +
            // The WHERE is index INFERENCE, not a filter: since V45 the endpoint's name rule is a
            // partial unique index (a deleted endpoint stops holding its name), and PostgreSQL only
            // infers a partial index when the statement repeats its predicate. Without it every
            // one-shot ingest — not merely a conflicting one — dies at plan time with "no unique or
            // exclusion constraint matching the ON CONFLICT specification". Same form as
            // InboxResource's ON CONFLICT (tenant_id, dedup_key) WHERE dedup_key IS NOT NULL.
            " ON CONFLICT (connector_id, name) WHERE deleted_at IS NULL DO UPDATE" +
            " SET path = EXCLUDED.path, config = EXCLUDED.config, scope_bound = EXCLUDED.scope_bound")
            .setParameter("id", endpointId)
            .setParameter("cid", connectorId)
            .setParameter("tid", tenantId)
            .setParameter("name", name)
            .setParameter("path", sourceFileName)
            .setParameter("cfg", buildEndpointConfig(tableName, uniqueKey, declaredKey, promoted))
            .setParameter("bound", ScopeGrants.granted().isPresent())
            .executeUpdate();
    }

    /** Reads the file's first {@code limit} rows and writes them in batches. */
    private Loaded readAndWrite(Path file, Config cfg, HybridJsonb target, List<PromotedColumn> recorded, int limit,
                                long tenantId, String name, UUID connectorId, boolean fresh) {
        List<Map<String, Object>> batch = new ArrayList<>(BATCH_SIZE);
        int[] read = {0};
        int[] written = {0};
        readRows(file, cfg, limit, row -> {
            batch.add(row);
            read[0]++;
            if (batch.size() >= BATCH_SIZE) {
                try {
                    written[0] += flushBatch(target, recorded, batch, tenantId, name, connectorId, read[0] == batch.size(), fresh);
                } catch (RuntimeException failure) {
                    throw new WriteFailed(failure);
                }
            }
        });
        if (!batch.isEmpty()) {
            written[0] += flushBatch(target, recorded, batch, tenantId, name, connectorId, read[0] == batch.size(), fresh);
        }
        return new Loaded(read[0], written[0]);
    }

    /**
     * Hands the file's first {@code limit} rows to {@code rows}. The file is read to its end all the same: a malformed
     * row, wherever it is, refuses the load, naming its line.
     */
    private static void readRows(Path file, Config cfg, int limit, Consumer<Map<String, Object>> rows) {
        int[] n = {0};
        try {
            new CsvFileReader().readAll(file, cfg, row -> {
                if (n[0]++ < limit) rows.accept(row);
            }, CsvIngestService::refuse);
        } catch (WriteFailed e) {
            throw e.failure;
        } catch (RefusedRow refused) {
            throw refused;
        } catch (CsvHeaderRefusedException header) {
            throw new RefusedRow("the file cannot be loaded: " + header.why());
        } catch (CsvRowTooLongException row) {
            throw new RefusedRow("the file cannot be loaded: " + row.why());
        } catch (Exception e) {
            throw new ConnectorException("Failed to read CSV file", e);   // the file is the hub's upload temp path (#2656)
        }
    }

    /**
     * A batch's write failure on its way through the reader's catch, which wraps the read's own (#2627): written from
     * inside the reader, a batch failed as itself, not as a "Failed to read CSV file".
     */
    private static final class WriteFailed extends RuntimeException {
        final RuntimeException failure;

        WriteFailed(RuntimeException failure) {
            super(failure);
            this.failure = failure;
        }
    }

    /**
     * Write the buffered batch to the target and clear it, in a transaction that holds the one-shot's connector while the
     * batch is written (#2635): a delete waits for it, then takes it, and the next batch finds the connector gone. The
     * hold is taken before the writer's own locks, on the admin datasource, so no wait goes round.
     *
     * <p>A row known by its content (#2704) is written as the file holds it, its typed columns beside: typed, {@code 01000}
     * and {@code 1000} are one number, and two rows would be one. An empty cell is left out, so a column added with no
     * value changes no row. A one-shot keyed before keeps the typed row it always wrote, its key read from it,
     * in the types its endpoint {@code recorded} (null for any other). The columns are typed as the table's, both ways.
     *
     * @param first whether it is the load's first batch
     * @param fresh whether the one-shot is this load's own
     * @return the rows inserted or changed
     */
    private int flushBatch(HybridJsonb target, List<PromotedColumn> recorded, List<Map<String, Object>> batch,
                           long tenantId, String name, UUID connectorId, boolean first, boolean fresh) {
        boolean asWritten = recorded == null;
        List<Map<String, Object>> items = batch.stream()
            .map(row -> asWritten ? filled(row) : coerce(row, recorded, target.uniqueKeyPath())).toList();
        List<Map<String, Object>> cells = batch.stream().map(row -> typedCells(row, target.promote())).toList();
        int written = QuarkusTransaction.requiringNew().call(() -> {
            hold(connectorId, tenantId, name);
            // No run: a one-shot ingest is none, and its rows say so (#2164) — never a made-up run id.
            try {
                return (int) writer.writeHybridCounted(target, items, cells, tenantId, "csv:" + name, "csv-ingest",
                    connectorId).changed();
            } catch (HybridJsonbWriter.AnotherWriterException arrived) {
                throw anotherArrived(name, first, fresh);
            }
        });
        batch.clear();
        return written;
    }

    /** The row's cells that hold a value. */
    private static Map<String, Object> filled(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>(row);
        out.values().removeIf(Objects::isNull);
        return out;
    }

    /** The row's promoted columns alone, each read as its type. */
    private static Map<String, Object> typedCells(Map<String, Object> row, List<PromotedColumn> promoted) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (PromotedColumn col : promoted) out.put(col.name(), typed(row.get(col.name()), col.type()));
        return out;
    }

    // ── Remote file pipeline (SFTP / S3) ─────────────────────────────────────

    /** Everything parsed once from the transport config, shared across the listed files. */
    private record RemotePlan(HookSpec fileFilter, HookSpec preProcess, HookSpec postProcess,
                              AfterProcessAction action, String kind, String connectorLabel, long maxFileSize) {}

    private RemotePlan parsePlan(CsvIngestForm form, Map<String, Object> transportCfg) {
        return new RemotePlan(
            parseHook(transportCfg.get("file_filter")),
            parseHook(transportCfg.get("pre_process")),
            parseHook(transportCfg.get("post_process")),
            parseAction(transportCfg.getOrDefault("after_process", "leave")),
            (String) transportCfg.getOrDefault("kind", LOCAL),
            form.name != null ? form.name : "unknown",
            ((Number) transportCfg.getOrDefault("max_file_size", 500L * 1024 * 1024)).longValue());
    }

    /** One file whose rows are written and which is awaiting its post-commit {@code after_process}. */
    private record Ingested(FileDescriptor descriptor, CsvIngestResult result) {}

    /**
     * Lists the source, writes every file, each its owner and its batches committing as the local path does (#2635), and
     * only once all of them have committed applies {@code after_process} + {@code post_process} to each ingested file.
     *
     * <p><b>The commit is the proof (A8's twin, tribunal 2026-07-26).</b> {@code markProcessed} is a
     * real MOVE/DELETE on the source. Running it as the files are written — as this loop used to —
     * meant a failure on file <i>k</i> left files 1..<i>k</i>-1 already gone. Deferring it past the
     * last file makes a failure at worst re-ingestible: every file is still there. The batches already
     * written stay, each file's with its dormant connector, and an ingest sent again keeps them once (#2627).
     */
    private CsvIngestResult executeViaFileSource(CsvIngestForm form, long tenantId,
                                                  Map<String, Object> transportCfg) {
        // The connector's tags are the scopes its transport's secrets must serve (#2015) — for the whole ingest, as a run
        // holds them for its whole endpoint, so a transport reading a secret after it is built meets the same rule.
        try {
            return SecretAudience.get(connectorTags(form), () -> ingestViaFileSource(form, tenantId, transportCfg));
        } catch (RuntimeException e) {
            throw RemoteSourceFailure.of(e);   // the sentence a run would store, for the door to say (#2853)
        }
    }

    private CsvIngestResult ingestViaFileSource(CsvIngestForm form, long tenantId, Map<String, Object> transportCfg) {
        RemotePlan plan = parsePlan(form, transportCfg);

        try (FileSource source = buildSource(transportCfg, plan.kind())) {
            long listStart = System.currentTimeMillis();
            List<FileDescriptor> files = source.listSince(Instant.EPOCH)
                .filter(f -> hooks.shouldProcess(plan.fileFilter(), f, source))
                .toList();
            metrics.recordListed(plan.kind(), plan.connectorLabel(), files.size(),
                System.currentTimeMillis() - listStart);

            if (files.isEmpty()) throw nothingToRead(transportCfg, plan);
            refuseNamedBatch(form, files);
            refuseKeyedFilesOfOneTable(form, tenantId, files);
            refuseFilesOutOfScope(form, tenantId, files);

            // Reads and writes only — the source is READ here (each file is downloaded), but never
            // MUTATED: no markProcessed until every file is written.
            List<Ingested> ingested = new ArrayList<>();
            CsvIngestResult result = ingestAll(files, source, form, tenantId, plan, ingested);

            // ── committed: the rows are durable, the source may now be archived ──
            applyAfterProcess(source, ingested, transportCfg, plan);
            return result;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectorException("FileSource " + plan.kind() + " failed", e);   // the library's text to the log, never pasted (#2683)
        }
    }

    /** Nothing listed is no ingest (#2853): said as one, it named a table and a connector that do not exist. */
    private static IllegalArgumentException nothingToRead(Map<String, Object> cfg, RemotePlan plan) {
        String asked = "s3".equals(plan.kind())
            ? "s3://" + cfg.get("bucket") + "/" + cfg.getOrDefault("prefix", "") + "*" + cfg.getOrDefault("suffix", "")
            : String.valueOf(cfg.get("path"));
        return new IllegalArgumentException("no file matches " + asked + ": nothing was ingested. An empty file is not read"
            + (plan.fileFilter() == null ? "" : ", nor one the file_filter leaves out"));
    }

    /**
     * Refuses {@code name} on a multi-file source, before a single byte is downloaded (A11,
     * tribunal 2026-07-26).
     *
     * <p>Every listed file registers its own dormant connector under the form's {@code name}, so
     * the second one violates {@code connector_tenant_id_name_key} and the whole run dies on a raw
     * constraint error — and the default remote gesture is multi-file
     * ({@code lm csv ingest sftp://host/dir/} globs {@code *.csv}).
     *
     * <p>Refused rather than redesigned, per the A4/A5/A9 jurisprudence. Fusing a folder into one
     * dataset means one dormant connector for the whole batch — which a connector manifest with a
     * glob already declares on the scheduled path. The one-shot path is an <i>inspection</i>
     * gesture: it hands back something to inspect, promote, or delete. Nothing is taken away here
     * (this combination never once succeeded); an incomprehensible failure becomes a refusal that
     * teaches. Lifting it = the per-batch registration redesign, demand-triggered.
     */
    private void refuseNamedBatch(CsvIngestForm form, List<FileDescriptor> files) {
        if (form.name == null || files.size() <= 1) return;   // blank was normalized to null in execute
        throw new IllegalArgumentException(String.format(
            "name '%s' would ingest %d files into one dataset, which the one-shot path cannot "
            + "register: each file creates its own dormant connector under that name. "
            + "Point at a single file, or drop the name to get one dataset per file. "
            + "To fuse a folder into one dataset, declare a connector manifest with a glob path.",
            form.name, files.size()));
    }

    /**
     * Refuses a key when two of the files land in one table ({@code orders-1.csv}, {@code orders_1.csv}): each file is
     * checked alone, and the second would replace the rows of the first (#2755). The key named, or the one the one-shot keeps.
     */
    private void refuseKeyedFilesOfOneTable(CsvIngestForm form, long tenantId, List<FileDescriptor> files) {
        Map<String, String> byTable = new HashMap<>();
        for (FileDescriptor file : files) {
            String table = "ext." + slugify(stripExt(file.name()));
            String first = byTable.putIfAbsent(table, file.name());
            if (first != null && (form.key != null || keyed(tenantId, table))) {
                throw new IllegalArgumentException("the files '" + first + "' and '" + file.name() + "' both land in " + table
                    + ": by their key, the second would replace the rows of the first. Load them one at a time, each with its name");
            }
        }
    }

    /** #2854: a folder is judged whole, before its first file is loaded: refused at the third, it would leave two behind. */
    private void refuseFilesOutOfScope(CsvIngestForm form, long tenantId, List<FileDescriptor> files) {
        if (files.size() < 2) return;   // one file is judged as it is loaded
        for (FileDescriptor file : files) {
            String name = slugify(stripExt(file.name()));
            PriorOneShot prior = QuarkusTransaction.requiringNew().call(() -> findPrior(tenantId, name));
            try {
                NewWriterScopes.requireWithinWriters(adminDs, tenantId, "ext." + name, prior == null ? null : prior.connectorId(),
                    name, connectorTags(form));
            } catch (ConfigValidationException outOfScope) {
                throw new ConfigValidationException(file.path() + ": " + outOfScope.getMessage()
                    + " Nothing of the folder was loaded: load that file alone, with its --name", outOfScope);
            }
        }
    }

    private boolean keyed(long tenantId, String table) {
        PriorOneShot prior = QuarkusTransaction.requiringNew().call(() -> findPrior(tenantId, table.substring("ext.".length())));
        return prior != null && prior.declaredKey() != null;
    }

    /** Writes every listed file through the local pipeline, collecting each one for post-commit archiving. */
    private CsvIngestResult ingestAll(List<FileDescriptor> files, FileSource source, CsvIngestForm form,
                                      long tenantId, RemotePlan plan, List<Ingested> ingested) {
        int totalRowsRead = 0;
        int totalRowsWritten = 0;
        Map<String, Long> tables = new LinkedHashMap<>();   // two files of one name share a table: counted once
        List<String> warnings = new ArrayList<>();
        List<PromoteColumn> promoteCols = new ArrayList<>();
        List<String> allScopes = new ArrayList<>();
        boolean anyRefreshed = false;
        List<CsvIngestResult.FileResult> perFileSummaries = new ArrayList<>();

        for (FileDescriptor descriptor : files) {
            CsvIngestResult perFile;
            try {
                perFile = ingestRemoteFile(descriptor, source, form, tenantId, plan);
            } catch (IOException e) {   // never the library's text (#2683)
                throw new ConnectorException("CSV ingest failed for " + descriptor.path(), e);
            }
            ingested.add(new Ingested(descriptor, perFile));
            perFileSummaries.add(new CsvIngestResult.FileResult(descriptor.path(), perFile.tableName(),
                perFile.rowsRead(), perFile.rowsWritten(), perFile.tableRows(), perFile.promoteColumns() == null ? List.of() : perFile.promoteColumns(),
                perFile.refreshed()));
            totalRowsRead    += perFile.rowsRead();
            totalRowsWritten += perFile.rowsWritten();
            tables.put(perFile.tableName(), perFile.tableRows());
            for (String warning : perFile.warnings()) {
                warnings.add(files.size() > 1 ? descriptor.path() + ": " + warning : warning);
            }
            if (promoteCols.isEmpty() && perFile.promoteColumns() != null) {
                promoteCols.addAll(perFile.promoteColumns());
            }
            for (String t : perFile.askableScopes()) if (!allScopes.contains(t)) allScopes.add(t);
            anyRefreshed |= perFile.refreshed();
        }

        CsvIngestResult last = ingested.getLast().result();   // one file at least: an empty listing is refused
        return new CsvIngestResult(last.connectorId(), last.endpointId(), last.tableName(),
            totalRowsRead, totalRowsWritten, totalRowsRead - totalRowsWritten,
            tables.values().stream().mapToLong(Long::longValue).sum(), promoteCols, warnings,
            allScopes, chatAvailable(), anyRefreshed, files.size() > 1 ? perFileSummaries : List.of(), last.key());
    }

    /**
     * Archives every file whose rows are now committed. A per-file failure WARNs and continues:
     * throwing here could not undo the commit, it would only report failure over durable data.
     * A file left behind is the operator's signal — the same contract the connector path's
     * {@code FileSourceCursorReader.archiveCommitted} settled under A8.
     */
    private void applyAfterProcess(FileSource source, List<Ingested> ingested,
                                   Map<String, Object> transportCfg, RemotePlan plan) {
        for (Ingested i : ingested) {
            // Two independent post-commit side effects, each with its own guard: a failed archive
            // must not silence the notification hook, and neither may be reported as the other.
            try {
                markProcessed(source, i.descriptor(), transportCfg, plan);
            } catch (RuntimeException e) {
                LOG.warnf(e, "after_process %s failed for %s — the rows are committed; the file stays on the source",
                    plan.action(), i.descriptor().path());
            }
            try {
                hooks.postProcess(plan.postProcess(), i.descriptor(), i.result());
            } catch (RuntimeException e) {
                LOG.warnf(e, "post_process hook failed for %s — the rows are committed and unaffected",
                    i.descriptor().path());
            }
        }
    }

    /**
     * Buffer one remote file to a temp path and run it through the local pipeline. Deliberately does
     * NOT mark the file processed: the files after it may still fail, and archiving before they are
     * written is exactly the loss A8's twin closed — see {@link #applyAfterProcess}.
     */
    @SuppressWarnings("java:S5443") // temp file in system dir is safe: short-lived, immediately processed, backend-only
    private CsvIngestResult ingestRemoteFile(FileDescriptor descriptor, FileSource source, CsvIngestForm form,
                                             long tenantId, RemotePlan plan)
            throws IOException {
        if (descriptor.size() > plan.maxFileSize()) {
            throw new IllegalArgumentException(String.format(
                "File %s exceeds max_file_size (%d > %d). Configure max_file_size or split the file producer-side.",
                descriptor.path(), descriptor.size(), plan.maxFileSize()));
        }

        Path temp = Files.createTempFile("csv_ingest_remote_", ".csv");
        try {
            bufferToTemp(source, descriptor, plan, temp);

            CsvIngestForm sub = buildSubForm(form, descriptor, temp);
            return executeLocalFile(sub, tenantId, temp.toFile());
        } catch (HookScriptRefusedException | WebApplicationException | DuplicateIngestName
                 | RowEventGate.SubscriptionsUnread e) {
            // A refused pre_process script_ref, a re-ingest of another scope's one-shot (#1212), a one-shot
            // deleted or taken by a configured connector while written (#2635), or
            // subscriptions that could not be read (#2627) — preserve as-is so
            // it keeps mapping to its own answer at the HTTP boundary, instead of an unmapped 500 below.
            throw e;
        } catch (RefusedRow refused) {
            throw new RefusedRow(descriptor.path() + ": " + refused.getMessage());   // one of the files of a folder
        } catch (RuntimeException e) {
            throw new ConnectorException("CSV ingest failed for " + descriptor.path(), e);   // its own words with its cause's (#2853)
        } finally {
            try { Files.deleteIfExists(temp); } catch (IOException _) { /* best-effort temp cleanup */ }
        }
    }

    /** Download the remote file (applying the pre-process transform) into {@code temp}, recording open metrics. */
    private void bufferToTemp(FileSource source, FileDescriptor descriptor, RemotePlan plan, Path temp)
            throws IOException {
        try (InputStream raw = TransportReadFailure.marking(source.open(descriptor));
             InputStream stream = hooks.transform(plan.preProcess(), descriptor, raw)) {
            Files.copy(stream, temp, StandardCopyOption.REPLACE_EXISTING);
        } catch (TransportReadFailure dropped) {
            metrics.recordOpen(plan.kind(), plan.connectorLabel(), "error");
            throw new RemoteReadException(descriptor.path(), dropped);
        } catch (RuntimeException e) {
            metrics.recordOpen(plan.kind(), plan.connectorLabel(), "error");
            throw e;
        }
        metrics.recordOpen(plan.kind(), plan.connectorLabel(), "ok");
        metrics.recordBytesRead(plan.kind(), plan.connectorLabel(), Files.size(temp));
    }

    /** A sub-form for the local pipeline that inherits all of the parent form's format hints. */
    private CsvIngestForm buildSubForm(CsvIngestForm form, FileDescriptor descriptor, Path temp) {
        CsvIngestForm sub = new CsvIngestForm();
        sub.file       = temp.toFile();
        sub.name       = (form.name != null) ? form.name : slugify(stripExt(descriptor.name()));
        sub.scope      = form.scope;
        sub.tags       = form.tags;
        sub.delimiter  = form.delimiter;
        sub.encoding   = form.encoding;
        sub.limit      = form.limit;
        sub.key        = form.key;
        return sub;
    }

    private void markProcessed(FileSource source, FileDescriptor descriptor,
                               Map<String, Object> transportCfg, RemotePlan plan) {
        try {
            source.markProcessed(descriptor, plan.action(), transportCfg);
            metrics.recordAfterProcess(plan.kind(), plan.action().name(), "ok");
        } catch (RuntimeException e) {
            metrics.recordAfterProcess(plan.kind(), plan.action().name(), "error");
            throw e;
        }
    }

    // ── FileSource factory helper ─────────────────────────────────────────────

    /**
     * Builds a {@link FileSource} and wraps any exception in a clear, transport-prefixed error
     * so failures are immediately identifiable (Task 13: failure granularity hardening).
     */
    private FileSource buildSource(Map<String, Object> transportCfg, String kind) {
        try {
            return fileSourceRegistry.build(transportCfg);
        } catch (ConfigValidationException e) {
            // a configuration problem the door answers 400 by name, not a transport that failed (#2015, #2002)
            throw e;
        } catch (RuntimeException e) {
            throw new ConnectorException("FileSource " + kind + " failed", e);   // the library's text to the log (#2683)
        }
    }

    // ── Hook / action helpers ─────────────────────────────────────────────────

    private HookSpec parseHook(Object node) {
        if (!(node instanceof Map<?, ?> m)) return null;
        return new HookSpec((String) m.get("kind"), (String) m.get("script_ref"));
    }

    private AfterProcessAction parseAction(Object node) {
        return AfterProcessAction.parse(node);
    }

    // ── Config ────────────────────────────────────────────────────────────────

    /** The caller's encoding, sure; else a guess, which reads the whole file (#2712) and says whether it is a weak one. */
    private static EncodingDetector.Guess encodingOf(Path file, CsvIngestForm form) {
        if (Text.blank(form.encoding)) return EncodingDetector.guess(file);
        try {
            return new EncodingDetector.Guess(Charset.forName(form.encoding.strip()), 100, false);
        } catch (IllegalArgumentException unknown) {
            throw new RefusedRow("the encoding given is not one the hub knows — name it as in UTF-8, windows-1252, ISO-8859-15 "
                + "or IBM850");
        }
    }

    /** Said as a connector's run says it, with this door's gesture. */
    private static String guessed(EncodingDetector.Guess encoding) {
        return "the encoding was guessed as " + encoding.charset().name() + " (confidence " + encoding.confidence() + "%): a DOS "
            + "file reads so with wrong accents. If they are wrong, delete the load and load it again with its real encoding, as in "
            + "--encoding IBM850";
    }

    /**
     * PostgreSQL keeps 63 bytes of a name: past them, two names that begin alike are one table, and the rows of one load
     * land among another's (#2872). A name here is ASCII, so a byte is a character. Asked of a new load only: one made
     * before under a longer name is known by that name, its key with it, and another name would be another writer.
     */
    private static void requireOneTablePerName(String name) {
        if (name.length() > SqlIdentifiers.MAX_NAME_BYTES) throw new RefusedRow("the table ext." + name + " cannot be made: its name has "
            + name.length() + " characters and PostgreSQL keeps " + SqlIdentifiers.MAX_NAME_BYTES + " — give the load a shorter one with --name");
    }

    private Config buildConfig(Path file, CsvIngestForm form, Charset enc) {
        // the caller's delimiter, detected when it is not given
        Config auto = CsvFileReader.autoDetect(file, enc);
        char delim = (form.delimiter != null && !form.delimiter.isEmpty())
            ? form.delimiter.charAt(0) : auto.delimiter();
        return new Config(enc, delim, auto.hasHeader(), auto.bomStrip(), auto.nullValues(), null);
    }

    // ── Schema inference ──────────────────────────────────────────────────────

    /**
     * The widest type of each column over the rows it is given, in header order. Absence is not evidence: an empty cell
     * says nothing about a column's type (146k real orders once landed with NUMERIC amounts as TEXT because of blanks); a
     * column with no typed value at all stays TEXT. A column the table already has keeps its type, and is told when it
     * does not hold a value of the file.
     */
    static final class ColumnTypes {   // package-private: pinned by CsvTypeInferenceTest
        private final Map<String, SqlType> types = new LinkedHashMap<>();
        private final Map<String, SqlType> table;
        private final Set<String> notHeld = new LinkedHashSet<>();
        private int rows;

        ColumnTypes(Map<String, SqlType> table) {
            this.table = table;
        }

        void add(Map<String, Object> row) {
            rows++;
            row.forEach((k, v) -> {
                SqlType kept = table.get(k);
                if (kept != null) {
                    types.putIfAbsent(k, kept);
                    if (!notHeld.contains(k) && !holds(kept, v)) notHeld.add(k);
                    return;
                }
                SqlType prev = types.get(k);
                if (prev == SqlType.TEXT) return;   // nothing is wider
                SqlType t = inferType(v);
                if (t != null) types.put(k, prev == null ? t : widerType(prev, t));
                else types.putIfAbsent(k, null);
            });
        }

        /** One sentence per column of the file whose name the table has for a column of its own (#2872). */
        List<String> leftInData() {
            return types.keySet().stream().filter(k -> !promotable(k)).map(k -> "column '" + k + "' of the file is kept in data only "
                + "(data->>'" + k.replace("'", "''") + "'): the table's own column " + k.toLowerCase(Locale.ROOT) + " is the hub's. "
                + "Rename it in the file to have a column of it").toList();
        }

        /** One sentence per column of the table that does not hold every value given. */
        List<String> notHeld() {
            return notHeld.stream().filter(ColumnTypes::promotable).map(k -> CsvIngestService.notHeld(k, table.get(k))).toList();
        }

        private static boolean promotable(String column) {
            return !HybridJsonbSpec.RESERVED_COLUMNS.contains(column.toLowerCase(Locale.ROOT));
        }

        /** {@code columns}, each in the type the table holds it in, when it has it. */
        List<PromotedColumn> asTheTable(List<PromotedColumn> columns) {
            return columns.stream().map(pc -> new PromotedColumn(pc.name(), pc.jsonPath(),
                table.getOrDefault(pc.name(), pc.type()), pc.transform())).toList();
        }

        List<PromotedColumn> columns() {
            return types.entrySet().stream()
                .filter(e -> promotable(e.getKey()))
                .map(e -> new PromotedColumn(e.getKey(), JsonPaths.member(e.getKey()),
                        e.getValue() != null ? e.getValue() : SqlType.TEXT, Optional.empty()))
                .toList();
        }
    }

    /** @return the value's type, or {@code null} when the cell is empty — absence is not evidence. */
    private static SqlType inferType(Object v) {
        if (v == null) return null;
        String s = v.toString().trim();
        if (s.isEmpty()) return null;
        if (INTEGER.matcher(s).matches() && reads(SqlType.BIGINT, s)) return SqlType.BIGINT;
        if (NUMBER.matcher(s).matches() && reads(SqlType.DECIMAL, s)) return SqlType.DECIMAL;
        if (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false")) return SqlType.BOOLEAN;
        // DATE and TIMESTAMPTZ: the HybridJsonbWriter serializes rows via ObjectMapper (bare instance)
        // which cannot handle java.time types without JavaTimeModule. Keep temporal values as TEXT to
        // avoid serialization failures in RowHasher and HybridJsonbWriter's JSON round-trip.
        // Callers needing typed date columns can promote via the REST connector mapping config.
        return SqlType.TEXT;
    }

    /** Whether the writer reads {@code cell} as {@code type}: it would be empty in the column otherwise. */
    private static boolean reads(SqlType type, Object cell) {
        return HybridJsonbWriter.converted(cell, type) != HybridJsonbWriter.UNREADABLE;
    }

    /** Whether a column of {@code type} gives {@code cell} back: a number loses the zeros a code starts with. */
    private static boolean holds(SqlType type, Object cell) {
        Object value = typed(cell, type);
        if (value == null) return true;   // an empty cell
        return reads(type, value) && !(value instanceof Number && ZEROS_FIRST.matcher(cell.toString().trim()).lookingAt());
    }

    /** Returns the wider of two SqlTypes — TEXT wins over everything. */
    static SqlType widerType(SqlType a, SqlType b) {   // package-private: pinned by CsvTypeInferenceTest
        if (a == b) return a;
        if ((a == SqlType.BIGINT && b == SqlType.DECIMAL)
                || (a == SqlType.DECIMAL && b == SqlType.BIGINT)) {
            return SqlType.DECIMAL;   // a bigint IS a decimal — 0 and 59.4 share a column type
        }
        return SqlType.TEXT;
    }

    // ── JSON config builders ──────────────────────────────────────────────────

    private static Map<String, Object> connectorConfigMap(String fileName) {
        return Map.of(
            "kind", "csv-file",
            "path", fileName,
            "dormant", true
        );
    }

    private String buildConnectorConfig(String fileName) {
        try {
            return JSON.writeValueAsString(connectorConfigMap(fileName));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private String buildEndpointConfig(String tableName, String uniqueKey, String declaredKey,
                                       List<PromotedColumn> promoted) {
        try {
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("kind", "hybrid");
            target.put("table", tableName);
            if (uniqueKey != null) target.put("unique_key", uniqueKey);
            target.put("promote", promoted.stream().map(pc -> Map.of(
                "name", pc.name(),
                "path", pc.jsonPath(),
                "type", pc.type().name().toLowerCase(Locale.ROOT)
            )).toList());
            return JSON.writeValueAsString(declaredKey == null ? Map.of("target", target)
                : Map.of("target", target, DECLARED_KEY, declaredKey));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ── Type coercion ─────────────────────────────────────────────────────────

    /**
     * CSV rows arrive as {@code Map<String, String>} (all values are strings).
     * HybridJsonbWriter.bindTyped expects Java types that match the SqlType
     * (e.g. Long for BIGINT, Boolean for BOOLEAN). This method coerces string
     * values to the correct Java type before the row is written. The column at {@code keyPath} is read as
     * it was when the rows were stored under it ({@link #typedKey}).
     */
    private static Map<String, Object> coerce(Map<String, Object> row,
                                              List<PromotedColumn> promoted, String keyPath) {
        if (promoted.isEmpty()) return row;
        Map<String, Object> out = new LinkedHashMap<>(row);
        for (PromotedColumn col : promoted) {
            Object raw = row.get(col.name());
            if (raw != null) out.put(col.name(), col.jsonPath().equals(keyPath) ? typedKey(raw, col.type()) : typed(raw, col.type()));
        }
        return out;
    }

    /**
     * One cell as the keys of a one-shot loaded before #2704 were made of it, for the key alone: any text but
     * {@code true} is false, a decimal has no bound. Never to be corrected: another reading is another key, and the row
     * stored under the first one would stay beside the new one.
     */
    private static Object typedKey(Object raw, SqlType type) {
        String s = raw.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return switch (type) {
                case BIGINT -> Long.parseLong(s);
                case INTEGER -> Integer.parseInt(s);
                case DECIMAL -> new BigDecimal(s);
                case BOOLEAN -> Boolean.parseBoolean(s);
                default -> raw;
            };
        } catch (NumberFormatException _) {
            return raw;
        }
    }

    /** One cell as its column's type; null when it is blank, the text itself when it does not read as that type. */
    private static Object typed(Object raw, SqlType type) {
        String s = raw == null ? "" : raw.toString().trim();
        if (s.isEmpty()) return null;
        return switch (type) {
            case BIGINT, INTEGER, DECIMAL, BOOLEAN -> {
                Object value = type == SqlType.DECIMAL && SPELT_DECIMAL.matcher(s).matches() ? new BigDecimal(s)
                    : HybridJsonbWriter.converted(s, type);
                // the writer handles it: an unreadable cell is null, the row's `data` keeps it
                yield value == HybridJsonbWriter.UNREADABLE ? raw : value;
            }
            default -> raw;  // TEXT, DATE, TIMESTAMPTZ, JSONB stay as string
        };
    }

    // ── String helpers ────────────────────────────────────────────────────────

    private static String stripExt(String s) {
        int i = s.lastIndexOf('.');
        return (i > 0) ? s.substring(0, i) : s;
    }

    private static String slugify(String s) {
        return Identifiers.slug(s, "table");
    }

    /**
     * What {@code lm csv ingest} reads before it promises "askable … try: lm ask": a chat model is
     * resolvable. Not "a sink is": with {@code lumnik.ai.enabled=false} the sink stays (it keeps the
     * corpus consistent, D17) while the chat does not.
     */
    boolean chatAvailable() {
        return analyticChat.isResolvable();
    }
}

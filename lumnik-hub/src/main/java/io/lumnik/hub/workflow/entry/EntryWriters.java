package io.lumnik.hub.workflow.entry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.csv.CsvFullRefresh;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;
import io.lumnik.hub.connector.domain.EffectiveConfig;
import io.lumnik.hub.connector.jdbc.JdbcConnectorType;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Which endpoints of a tenant write a table, and whether each one sees a document come back to content it already had
 * (#2232, export-on-workflow-entry spec §5). An entry promises every OUTSIDE → INSIDE; an unkeyed writer that skips a
 * row it already landed cannot keep that promise, so an entry is refused on, or suspended over, a table one writes.
 *
 * <p>A writer sees returns when it is keyed (a hybrid {@code target.table} by its {@code unique_key}, a JDBC table by its
 * {@code pk_columns}) or reads one local CSV file as a full refresh (#1195). The kafka type is matched by its id only:
 * open code never names the closed one.
 */
@ApplicationScoped
public class EntryWriters {

    private static final ObjectMapper JSON = Mappers.reading().build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final String T = "connector.t_";

    /** The runs still writing: what an epoch waits for. */
    static final String IN_FLIGHT = "('" + ConnectorRunStatus.QUEUED.sqlValue() + "', '"
        + ConnectorRunStatus.RUNNING.sqlValue() + "')";

    /**
     * One endpoint writing a table: whose, which table, why a return does not reach it (null: it does), and whether it
     * writes by a key, a row keeping its {@code id} across a change (#2292): a hybrid target that declares
     * a {@code unique_key} (a one-shot load declares none, #2704), and a JDBC table, whose {@code pk_columns} is required.
     */
    public record Path(UUID endpointId, String connector, String endpoint, String table, String why, boolean keyed) {
        public boolean seesReturns() {
            return why == null;
        }
    }

    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** The table {@code config} (the connection with the endpoint laid over it) writes, and how; empty when none. */
    static Optional<Path> classify(UUID endpointId, String connector, String endpoint, String type,
                                   Map<String, Object> config) {
        // a hybrid target first: the one-shot import is a csv-file connector writing one (#2001)
        if (config.get("target") instanceof Map<?, ?> target && target.get("table") instanceof String table)
            return Optional.of(target.get("unique_key") != null
                ? new Path(endpointId, connector, endpoint, table, null, true)
                : new Path(endpointId, connector, endpoint, table, "a one-shot load is written without a key; a csv-file connector on the file is read whole at each run", false));
        boolean jdbc = "jdbc-generic".equals(type);   // pk_columns is required: the one connector type written by a key
        String name = jdbc ? JdbcConnectorType.hubName(config) : (String) config.get("name");
        if (name == null) return Optional.empty();
        String why = switch (type) {
            case "jdbc-generic" -> null;
            case "csv-file" -> CsvFullRefresh.isFullRefresh(config) ? null
                : "reads several files, or a remote one not declared a snapshot, without a key";
            case "kafka" -> "a topic is written without a key";
            default -> "writes without a key";
        };
        return Optional.of(new Path(endpointId, connector, endpoint, T + name, why, jdbc));
    }

    /**
     * The table a run of {@code endpoint} writes, spelled as the writer names it (#2391): {@link #classify}'s, verbatim —
     * the writer quotes the name it is given, and its row events carry that spelling. Null when the config names none,
     * or names it with something other than a text: the run's start must never throw on a config the run itself will
     * refuse in its own words.
     */
    public static String tableOf(Connector c, ConnectorEndpoint endpoint) {
        Map<String, Object> config = EffectiveConfig.merge(c.getConfig(), endpoint.getConfig());
        if (config.get("name") != null && !(config.get("name") instanceof String)) return null;
        return classify(endpoint.getId(), c.getName(), endpoint.getName(), c.getTypeId(), config)
            .map(Path::table).orElse(null);
    }

    /** Every endpoint of the tenant that writes a table, enabled or not: the one-shot import's is dormant. */
    private List<Path> writers(long tenant) {
        return present(Jdbc.query(adminDs, "EntryWriters.writersOf", WRITERS_SQL, ps -> ps.setLong(1, tenant), EntryWriters::path));
    }

    /** {@link #writers(long)} on the caller's connection. */
    private static List<Path> writers(Connection c, long tenant) {
        return present(Jdbc.query(c, "EntryWriters.writersOf", WRITERS_SQL, ps -> ps.setLong(1, tenant), EntryWriters::path));
    }

    private static final String WRITERS_SQL = "SELECT e.id, c.name, e.name, c.type_id, c.config::text, "
        + "e.config::text FROM connector.connector_endpoint e "
        + "JOIN connector.connector c ON c.id = e.connector_id AND c.tenant_id = e.tenant_id "
        + "WHERE e.tenant_id = ? AND e.deleted_at IS NULL AND e.archived_at IS NULL "
        + "AND c.deleted_at IS NULL AND c.archived_at IS NULL ORDER BY c.name, e.name";

    private static Optional<Path> path(ResultSet rs) throws SQLException {
        return classify(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4),
            EffectiveConfig.merge(map(rs.getString(5)), map(rs.getString(6))));
    }

    private static List<Path> present(List<Optional<Path>> paths) {
        return paths.stream().flatMap(Optional::stream).toList();
    }

    /** Every endpoint of the tenant that writes {@code table}, run yet or not, on the caller's connection (#2292). */
    public static List<Path> writersOf(Connection c, long tenant, String table) {
        return writersOf(writers(c, tenant), table);
    }

    /** Every endpoint of the tenant that writes {@code table}. */
    private List<Path> writersOf(long tenant, String table) {
        return writersOf(writers(tenant), table);
    }

    private static List<Path> writersOf(List<Path> writers, String table) {
        return writers.stream().filter(w -> w.table().equalsIgnoreCase(table)).toList();
    }

    /** Why an entry cannot be kept on {@code table}: the first writer that does not see a return; empty when none. */
    public Optional<String> blindness(long tenant, String table) {
        return writersOf(tenant, table).stream().filter(w -> !w.seesReturns()).findFirst()
            .map(w -> "spec.entries: endpoint '" + w.connector() + "/" + w.endpoint() + "' writes " + table
                + " without seeing a document come back (" + w.why() + ") — declare a key on it, read one local "
                + "file, or declare one remote file refresh.snapshot (a full refresh)");
    }

    /** {@link #writing(long, Collection)} on every table {@code entity} reads (#2234: the drainer and the list ask it). */
    public boolean writing(long tenant, EntityManifest entity) {
        return writing(tenant, Arrays.stream(EntityViewCompiler.tables(entity))
            .map(table -> EntityViewCompiler.SCHEMA + "." + table).toList());
    }

    /**
     * Whether a run is queued or running on an endpoint that writes one of {@code tables} (#2233: an Export's delivery
     * waits for it). Most of the time no run of the tenant is in flight at all, and that is one indexed query; else the
     * endpoints are read once for every table.
     */
    public boolean writing(long tenant, Collection<String> tables) {
        if (!Jdbc.exists(adminDs, "EntryWriters.anyInFlight", "SELECT 1 FROM connector.connector_run "
                + "WHERE tenant_id = ? AND status IN " + IN_FLIGHT, ps -> ps.setLong(1, tenant)))
            return false;
        Set<String> wanted = tables.stream().map(t -> t.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        return !runsOn(tenant, writers(tenant).stream()
            .filter(w -> wanted.contains(w.table().toLowerCase(Locale.ROOT))).map(Path::endpointId).toList()).isEmpty();
    }

    /** The runs queued or running on the endpoints that write {@code table}. */
    public List<UUID> runsInFlight(long tenant, String table) {
        return runsOn(tenant, writersOf(tenant, table).stream().map(Path::endpointId).toList());
    }

    private List<UUID> runsOn(long tenant, List<UUID> endpoints) {
        if (endpoints.isEmpty()) return List.of();
        return Jdbc.query(adminDs, "EntryWriters.runsInFlight", "SELECT id FROM connector.connector_run "
                + "WHERE tenant_id = ? AND endpoint_id = ANY (?) AND status IN " + IN_FLIGHT,
            ps -> {
                ps.setLong(1, tenant);
                ps.setArray(2, ps.getConnection().createArrayOf("uuid", endpoints.toArray()));
            },
            rs -> rs.getObject(1, UUID.class));
    }

    private static Map<String, Object> map(String json) {
        if (json == null) return Map.of();
        try {
            return JSON.readValue(json, MAP);
        } catch (Exception e) {
            throw new IllegalStateException("EntryWriters: a stored config does not parse", e);
        }
    }
}

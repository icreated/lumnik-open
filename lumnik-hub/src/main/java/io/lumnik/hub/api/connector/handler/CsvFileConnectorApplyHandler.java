package io.lumnik.hub.api.connector.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.csv.CsvFullRefresh;
import io.lumnik.hub.connector.csv.MappingTypeDrift;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.connector.mapping.writer.DynamicTableRegistry;
import io.lumnik.hub.connector.mapping.writer.TableAnew;
import io.lumnik.hub.connector.naming.Identifiers;
import io.lumnik.hub.connector.registry.ConnectorTypeId;
import io.lumnik.hub.connector.repository.ConnectorCursorEntityRepository;
import io.lumnik.hub.connector.repository.ConnectorEndpointRepository;
import io.lumnik.hub.connector.repository.ConnectorRepository;
import io.lumnik.hub.validator.ValidationError;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@ApplicationScoped
@ConnectorTypeId("csv-file")
public class CsvFileConnectorApplyHandler implements ConnectorApplyHandler {

    private static final ObjectMapper JSON = Mappers.reading().build();

    private static final String KIND_CSV_FILE = "csv-file";
    private static final String TRANSPORT = "transport";
    private static final String PARSER = "parser";
    private static final String MAPPING = "mapping";
    private static final String INDEXES = "indexes";
    private static final String AFTER_PROCESS = "after_process";
    private static final String REFRESH = "refresh";
    private static final String EXPECTS = "expects";
    private static final String ARCHIVE_PATH = "archive_path";

    @Inject ConnectorRepository connRepo;
    @Inject ConnectorEndpointRepository epRepo;
    @Inject ConnectorCursorEntityRepository cursorRepo;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Override public String kind() { return KIND_CSV_FILE; }

    @Override
    public ApplyResult apply(JsonNode doc, long tenant) {
        JsonNode meta = doc.path("metadata");
        String name = meta.path("name").asText();
        JsonNode spec = doc.path("spec");

        Optional<Connector> existing = connRepo.byAddressForUpdate(tenant, name);
        Object mappingBefore = existing.map(c -> mappingOf(c)).orElse(null);
        Connector conn = ApplyUpsert.connector(adminDs, connRepo, tenant, name, KIND_CSV_FILE, meta, spec,
            c -> buildConnectorConfig(c, spec));
        defaultEndpoint(epRepo, conn);

        // #1882: the files an earlier run read were read through another mapping. The unchanged-skip answers for the
        // bytes, not for what the mapping makes of them: drop the cursor, the next run reads them again.
        if (!Objects.equals(mappingBefore, mappingOf(conn))) {
            epRepo.findByName(conn.getId(), "default").ifPresent(ep -> {
                var cursor = cursorRepo.findById(ep.getId());
                if (cursor != null) cursorRepo.delete(cursor);
            });
        }
        return new ApplyResult(name, conn.getId(), 1, overItsRows(conn, mappingBefore, existing.isPresent()));
    }

    private static Object mappingOf(Connector c) {
        return c.getConfig() == null ? null : c.getConfig().get(MAPPING);
    }

    /** What the mapping means for the rows the table already holds: another type (#1882), rows written twice (#2859). */
    private List<ValidationError> overItsRows(Connector conn, Object mappingBefore, boolean existed) {
        if (mappingBefore == null && mappingOf(conn) == null) return List.of();
        String table = "t_" + Identifiers.slug(conn.getName(), "table");
        if (!RowsUnderTheOldManifest.holds(adminDs, "connector." + table, conn.getTenantId())) return List.of();
        List<ValidationError> said = new ArrayList<>(typeDrift(conn, table, mapping(mappingBefore), mapping(mappingOf(conn))));
        // a new connector changed nothing: the rows there are another one's, which its first run is refused beside (#1199)
        if (existed && !Objects.equals(mappingBefore, mappingOf(conn)) && !CsvFullRefresh.isFullRefresh(conn.getConfig()))
            said.add(RowsUnderTheOldManifest.mapping(conn.getName(), "connector." + table));
        return said;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapping(Object stored) {
        return stored instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private List<ValidationError> typeDrift(Connector conn, String table, Map<String, Object> before, Map<String, Object> after) {
        Map<String, String> held = new HashMap<>();
        Jdbc.query(adminDs, "CsvFileConnectorApplyHandler.typeDrift",
            "SELECT column_name, udt_name FROM information_schema.columns WHERE table_schema = 'connector'"
                + " AND table_name = ?",
            ps -> ps.setString(1, table), rs -> held.put(rs.getString(1), rs.getString(2)));
        return MappingTypeDrift.warnings("connector." + table, before, after, held, TableAnew.retype(conn.getName(),
            DynamicTableRegistry.goesWith(adminDs, conn.getId(), "connector", table), "apply the manifest under another metadata.name"));
    }

    /**
     * The one endpoint a csv-file connector runs: {@code default}, writing the table named after the
     * connector. Both connector doors write it — this one and the flat {@code POST
     * /api/platform/connectors} — so a connector created either way runs the same (#1189). The
     * endpoint carries the table name in its config and {@code transport.path} as its path; parser,
     * mapping and the rest are read from the connector's config.
     */
    public static void defaultEndpoint(ConnectorEndpointRepository epRepo, Connector conn) {
        String path = conn.getConfig() != null && conn.getConfig().get(TRANSPORT) instanceof Map<?, ?> t
            && t.get("path") != null ? String.valueOf(t.get("path")) : "";
        String table = Identifiers.slug(conn.getName(), "table");
        ApplyUpsert.endpoint(epRepo, conn, conn.getTenantId(), "default", "GET", path, Map.of("name", table));
    }

    @SuppressWarnings("unchecked") // JSON.convertValue(..., Map.class) — raw Map is the Jackson contract here
    private Map<String, Object> buildConnectorConfig(Connector conn, JsonNode spec) {
        Map<String, Object> connCfg = new HashMap<>(conn.getConfig() != null ? conn.getConfig() : Map.of());
        connCfg.put("kind", KIND_CSV_FILE);
        connCfg.put(TRANSPORT, JSON.convertValue(spec.path(TRANSPORT), Map.class));
        // The three omittable blocks of this kind. ApplyUpsert.putOrRemove owns why the gesture is
        // shaped the way it is; what is local to here is that `indexes` is read out of `spec.target`
        // and stored FLAT — the block is the manifest's shape, not the config's.
        ApplyUpsert.putOrRemove(connCfg, PARSER, spec.path(PARSER), Map.class);
        ApplyUpsert.putOrRemove(connCfg, MAPPING, spec.path(MAPPING), Map.class);
        ApplyUpsert.putOrRemove(connCfg, INDEXES, spec.path("target").path(INDEXES), List.class);
        ApplyUpsert.putOrRemove(connCfg, REFRESH, spec.path(REFRESH), Map.class);
        ApplyUpsert.putOrRemove(connCfg, EXPECTS, spec.path(EXPECTS), Map.class);   // #2274
        if (!spec.path(AFTER_PROCESS).isMissingNode()) {
            connCfg.put(AFTER_PROCESS, spec.path(AFTER_PROCESS).asText());
        }
        // blankOrNull and NOT putOrRemove: this field is a string. JsonNodes.blankOrNull's javadoc
        // says why the two predicates do not substitute for each other in either direction.
        JsonNode archivePath = spec.path(ARCHIVE_PATH);
        if (JsonNodes.blankOrNull(archivePath)) {
            connCfg.remove(ARCHIVE_PATH);
        } else {
            connCfg.put(ARCHIVE_PATH, archivePath.asText());
        }
        return connCfg;
    }
}

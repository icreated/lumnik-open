package io.lumnik.hub.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.ScriptVersion;
import io.lumnik.hub.connector.api.types.SkipPolicy;
import io.lumnik.hub.connector.domain.Connector;
import io.lumnik.hub.connector.domain.ConnectorDeadLetter;
import io.lumnik.hub.connector.domain.ConnectorEndpoint;
import io.lumnik.hub.connector.domain.ConnectorRun;
import io.lumnik.hub.connector.domain.ConnectorRunStatus;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.testsupport.EventItSupport;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.UserTransaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the JSON columns Hibernate maps hold (#2592), pinned before Hibernate 8 writes and reads them with Jackson 3
 * (#2501). Each one is written through its entity, its stored {@code jsonb} text read back on the admin datasource, and
 * the entity read again: the text is what PostgreSQL keeps, the value is what the hub then works with.
 *
 * <p>Hibernate writes them with its own mapper ({@code quarkus.hibernate-orm.mapping.format.global=ignore}): a plain
 * Jackson 2 {@code ObjectMapper} with every module found. The values are the shapes production gives each column. No
 * date or time reaches that mapper: a date in a source row, a cursor or a trigger is already text or a number when
 * its tree or map is built, by another mapper. A text pinned here is PostgreSQL's ({@code jsonb} orders keys by
 * length, then bytes), so a change of key order alone does not show; a change of value, type or form does.
 *
 * <p>Red here after a Hibernate or Jackson upgrade means stored rows would change, or read back differently: keep the
 * old form in the mapping, never the literal.
 *
 * <p>{@code WebhookDelivery.payload} is pinned beside its entity ({@code WebhookDeliveryPayloadIT}), whose
 * constructor is its package's. Not pinned here: {@code AuditOutboxRow.changes}, which Hibernate never writes or reads
 * (native SQL writes it); {@code ConnectorCredential.metadata}, which nothing sets; and {@code connector_cursor}'s
 * {@code cursor_value} and {@code mapping_carry}, which an {@code AttributeConverter} reads and writes with
 * {@code Mappers.reading()}, whose rules {@code MappersTest} pins: the columns themselves are not.
 */
@QuarkusTest
class JsonColumnsIT {

    private static final String PREFIX = "json-columns-it-";
    private static final String PROBE = "json.columns.probe";
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    @Inject EntityManager em;
    @Inject UserTransaction utx;
    @Inject ObjectMapper mapper;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** A connector takes its endpoints, runs and dead letters with it; the probe's events go by their type. */
    @AfterEach
    void purge() {
        EventItSupport.execSql(adminDs, "DELETE FROM connector.connector WHERE name LIKE '" + PREFIX + "%'");
        EventItSupport.execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = '" + PROBE + "'");
    }

    /** A connector's and an endpoint's config: what an apply or a request body gives, nulls and nesting included. */
    @Test
    void aConfigMapIsStoredAndReadBackAsGiven() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("kind", "rest-generic");
        config.put("pageSize", 500);
        config.put("maxBytes", 9_000_000_000L);
        config.put("backoff", 1.5);
        config.put("strict", true);
        config.put("pk-columns", List.of("id", "line"));
        config.put("auth", Map.of("type", "bearer"));
        config.put("user", null);
        Connector c = persist(connector(config));
        ConnectorEndpoint ep = persist(endpoint(c.getId(), config));

        String expected = "{\"auth\": {\"type\": \"bearer\"}, \"kind\": \"rest-generic\", \"user\": null, "
            + "\"strict\": true, \"backoff\": 1.5, \"maxBytes\": 9000000000, \"pageSize\": 500, "
            + "\"pk-columns\": [\"id\", \"line\"]}";
        assertThat(stored("SELECT config::text FROM connector.connector WHERE id = ?", c.getId()))
            .containsExactly(expected);
        assertThat(stored("SELECT config::text FROM connector.connector_endpoint WHERE id = ?", ep.getId()))
            .containsExactly(expected);
        assertThat(found(Connector.class, c.getId()).getConfig()).isEqualTo(config);
        assertThat(found(ConnectorEndpoint.class, ep.getId()).getConfig()).isEqualTo(config);
    }

    /** A skip policy carries its type by name. Production keeps the default, {@code SkipUpTo(100)}. */
    @ParameterizedTest(name = "{1}")
    @MethodSource("policies")
    void aSkipPolicyIsStoredByItsTypeNameAndReadBack(SkipPolicy policy, String expected) {
        Connector c = connector(Map.of("kind", "csv-file"));
        c.setSkipPolicy(policy);
        UUID id = persist(c).getId();

        assertThat(stored("SELECT skip_policy::text FROM connector.connector WHERE id = ?", id))
            .containsExactly(expected);
        assertThat(found(Connector.class, id).getSkipPolicy()).isEqualTo(policy);
    }

    static Stream<Arguments> policies() {
        return Stream.of(
            Arguments.of(new SkipPolicy.SkipUpTo(100), "{\"type\": \"SkipUpTo\", \"maxSkips\": 100}"),
            Arguments.of(new SkipPolicy.SkipUpTo(0), "{\"type\": \"SkipUpTo\", \"maxSkips\": 0}"),
            Arguments.of(new SkipPolicy.AlwaysSkip(), "{\"type\": \"AlwaysSkip\"}"),
            Arguments.of(new SkipPolicy.NeverSkip(), "{\"type\": \"NeverSkip\"}"));
    }

    /** The column's default (V9): a connector inserted without a policy holds that text, and reads as the same one. */
    @Test
    void theColumnsDefaultSkipPolicyReadsAsSkipUpToAHundred() {
        UUID id = persist(connector(Map.of("kind", "csv-file"))).getId();
        Jdbc.update(adminDs, "default skip policy", "UPDATE connector.connector SET skip_policy = DEFAULT WHERE id = ?",
            ps -> ps.setObject(1, id));

        assertThat(stored("SELECT skip_policy::text FROM connector.connector WHERE id = ?", id))
            .containsExactly("{\"type\": \"SkipUpTo\", \"maxSkips\": 100}");
        assertThat(found(Connector.class, id).getSkipPolicy()).isEqualTo(new SkipPolicy.SkipUpTo(100));
    }

    /**
     * A run's cursors, trigger and scripts are trees. A cursor is a copy of {@code cursor_value}, read as a tree, its
     * numbers ints, longs and doubles. A long that fits (the trigger's user) reads back as an int.
     */
    @Test
    void aRunsTreesAreStoredAsGivenAndReadBack() {
        UUID source = UUID.fromString("2f1c7c0e-1b9a-4a52-9c1e-6b1f2d0a7e55");
        ObjectNode cursor = NODES.objectNode()
            .put("watermark", "2026-10-01T00:00:00Z").put("id", 42).put("seq", 9_007_199_254_740_993L)
            .put("rate", 0.25).put("amount", 12.5).putNull("note");
        ObjectNode trigger = NODES.objectNode().put("sourceRunId", source.toString()).put("userId", 7L);
        ConnectorRun run = run(persist(connector(Map.of("kind", "csv-file"))).getId());
        run.setCursorBefore(cursor);
        run.setCursorAfter(cursor);
        run.setTriggeredMeta(trigger);
        run.recordScripts(List.of(new ScriptVersion("enrich.kts", "9f86d081")));
        UUID id = persist(run).getId();

        String cursorText = "{\"id\": 42, \"seq\": 9007199254740993, \"note\": null, \"rate\": 0.25, "
            + "\"amount\": 12.5, \"watermark\": \"2026-10-01T00:00:00Z\"}";
        assertThat(stored("SELECT cursor_before::text, cursor_after::text, triggered_meta::text, scripts::text "
                + "FROM connector.connector_run WHERE id = ?", id))
            .containsExactly(cursorText, cursorText,
                "{\"userId\": 7, \"sourceRunId\": \"2f1c7c0e-1b9a-4a52-9c1e-6b1f2d0a7e55\"}",
                "[{\"name\": \"enrich.kts\", \"sha256\": \"9f86d081\"}]");

        ConnectorRun read = found(ConnectorRun.class, id);
        assertThat(read.getCursorBefore()).isEqualTo(cursor);
        assertThat(read.getCursorAfter()).isEqualTo(cursor);
        assertThat(read.getTriggeredMeta()).as("a long that fits reads back as an int")
            .isEqualTo(trigger.deepCopy().put("userId", 7));
        assertThat(read.scriptVersions()).containsExactly(new ScriptVersion("enrich.kts", "9f86d081"));
    }

    /**
     * A dead letter's payload is its source row, made a tree by the mapper Quarkus injects ({@code ChunkExecutor}):
     * a JDBC row, its decimal stripped of its trailing zeros, its timestamp and date as text (that mapper's own forms,
     * pinned by {@code InjectedMapperIT}). Hibernate stores the tree; the decimal reads back as a double. Its detail is
     * the skip reason's tree.
     *
     * <p>Red here with {@code InjectedMapperIT} red too means the injected mapper moved, not Hibernate's: fix its
     * customizer first.
     */
    @Test
    void aDeadLettersPayloadAndDetailAreStoredAsGiven() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("sku", "A-1");
        row.put("qty", 3);
        row.put("price", new BigDecimal("12.50"));
        row.put("at", new Timestamp(1797755400500L));
        row.put("day", Date.valueOf("2026-12-20"));
        row.put("comment", null);
        row.put("shipped", false);
        row.put("lines", List.of(1, 2));
        JsonNode payload = mapper.valueToTree(row);
        ObjectNode detail = NODES.objectNode();
        detail.putArray("violations").add("amount < 0");
        ConnectorDeadLetter letter = new ConnectorDeadLetter();
        letter.setTenantId(1L);
        letter.setConnectorId(persist(connector(Map.of("kind", "csv-file"))).getId());
        letter.setPayload(payload);
        letter.setSkipReason("ValidationFailed");
        letter.setSkipDetail(detail);
        UUID id = persist(letter).getId();

        assertThat(stored("SELECT payload::text, skip_detail::text FROM connector.connector_dead_letter WHERE id = ?", id))
            .containsExactly("{\"at\": \"2026-12-20T08:30:00.500+00:00\", \"day\": \"2026-12-20\", \"qty\": 3, "
                + "\"sku\": \"A-1\", \"lines\": [1, 2], \"price\": 12.5, \"comment\": null, \"shipped\": false}",
                "{\"violations\": [\"amount < 0\"]}");

        ConnectorDeadLetter read = found(ConnectorDeadLetter.class, id);
        assertThat(read.getPayload()).as("the decimal reads back as the double 12.5")
            .isEqualTo(((ObjectNode) payload.deepCopy()).put("price", 12.5));
        assertThat(read.getSkipDetail()).isEqualTo(detail);
    }

    /**
     * An event's payload: counts, flags, nested maps, and the decimals of a record another mapper converted to a map
     * (an org's coordinates). A decimal keeps its scale in the stored text, and reads back as a double; a long that
     * fits reads back as an int.
     */
    @Test
    void anEventsPayloadIsStoredAsGivenAndReadBack() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("records", 1200L);
        payload.put("ok", true);
        payload.put("tables", Map.of("t_orders", Map.of("in", 10L)));
        payload.put("latitude", new BigDecimal("48.8566"));
        payload.put("price", new BigDecimal("1.50"));
        payload.put("oldParentId", null);
        long id = persist(EventOutboxRow.of(1L, PROBE, payload)).getId();

        assertThat(stored("SELECT payload::text FROM core.event_outbox WHERE id = ?", id))
            .containsExactly("{\"ok\": true, \"price\": 1.50, \"tables\": {\"t_orders\": {\"in\": 10}}, "
                + "\"records\": 1200, \"latitude\": 48.8566, \"oldParentId\": null}");

        Map<String, Object> readBack = new LinkedHashMap<>(payload);
        readBack.put("records", 1200);
        readBack.put("tables", Map.of("t_orders", Map.of("in", 10)));
        readBack.put("latitude", 48.8566);
        readBack.put("price", 1.5);
        assertThat(found(EventOutboxRow.class, id).getPayload()).isEqualTo(readBack);
    }

    /** Hibernate never writes {@code carried} (a row writer's native insert does); it reads it, nulls included. */
    @Test
    void anEventsCarriedColumnsReadAsStored() {
        long id = Jdbc.queryOne(adminDs, "carried event", """
                INSERT INTO core.event_outbox (tenant_id, event_type, source, payload, carried, occurred_at, created_at)
                VALUES (1, ?, 'json-columns-it', '{}'::jsonb,
                        '{"status": "OPEN", "note": "", "gone": null}'::jsonb, NOW(), NOW())
                RETURNING id""", ps -> ps.setString(1, PROBE), rs -> rs.getLong(1)).orElseThrow();

        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("status", "OPEN");
        expected.put("note", "");
        expected.put("gone", null);
        assertThat(found(EventOutboxRow.class, id).getCarried()).isEqualTo(expected);
    }

    /** Disabled, no schedule: nothing runs it. */
    private static Connector connector(Map<String, Object> config) {
        Connector c = new Connector();
        c.setTenantId(1L);
        c.setName(PREFIX + System.nanoTime());
        c.setTypeId("csv-file");
        c.setEnabled(false);
        c.setConfig(config);
        return c;
    }

    private static ConnectorEndpoint endpoint(UUID connectorId, Map<String, Object> config) {
        ConnectorEndpoint ep = new ConnectorEndpoint();
        ep.setTenantId(1L);
        ep.setConnectorId(connectorId);
        ep.setName("default");
        ep.setMethod("GET");
        ep.setPath("/json-columns");
        ep.setEnabled(false);
        ep.setConfig(config);
        return ep;
    }

    private static ConnectorRun run(UUID connectorId) {
        ConnectorRun run = new ConnectorRun();
        run.setTenantId(1L);
        run.setConnectorId(connectorId);
        run.setStatus(ConnectorRunStatus.COMPLETED.sqlValue());
        run.setSyncMode("full");
        run.setTriggeredBy("Manual");
        return run;
    }

    private <T> T persist(T entity) {
        return EventItSupport.runInTxAsSystem(utx, () -> {
            em.persist(entity);
            return entity;
        });
    }

    /** The entity as a new persistence context reads it. */
    private <T> T found(Class<T> type, Object id) {
        return EventItSupport.runInTxAsSystem(utx, () -> em.find(type, id));
    }

    /** Each column {@code sql} selects, as text, for the row {@code id}. */
    private List<String> stored(String sql, Object id) {
        return Jdbc.queryOne(adminDs, "stored", sql, ps -> ps.setObject(1, id), rs -> {
            List<String> columns = new ArrayList<>();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) columns.add(rs.getString(i));
            return columns;
        }).orElseThrow();
    }
}

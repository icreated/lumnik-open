package io.lumnik.hub.connector.mapping.writer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2714: the check that a run brings one row per key reads a chunk's keys through the key's index, whatever the run
 * already wrote. It compared each chunk with every row of the run, and the first load of a big table was quadratic.
 */
@QuarkusTest
class RepeatedKeyPlanIT {

    private static final String SOURCE = "jdbc:plan2714";
    private static final int WRITTEN = 20_000;
    private static final MappingTarget.Table SPEC = new MappingTarget.Table("connector", "t_plan2714", true,
        MappingTarget.OnConflict.SKIP, List.of(), false, List.of("order_id", "line"));
    private static final Map<String, String> TYPES = Map.of("order_id", "BIGINT", "line", "TEXT");

    @Inject SourceKeyIndex keyIndex;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private final UUID runId = UUID.randomUUID();

    @BeforeEach
    void aRunThatWroteManyRows() {
        sql("DROP TABLE IF EXISTS connector.t_plan2714");
        sql("CREATE TABLE connector.t_plan2714 (id BIGSERIAL PRIMARY KEY, _row_hash TEXT NOT NULL, "
            + "_source TEXT, _run_id UUID, tenant_id BIGINT NOT NULL, order_id BIGINT, line TEXT, "
            + "UNIQUE (tenant_id, _row_hash))");
        sql("CREATE INDEX ON connector.t_plan2714 (tenant_id, line)");   // one a manifest declares
        keyIndex.ensure(SPEC, SOURCE, 1L, null);
        // Every tenth row has no line: a key that holds a NULL is a key too (#1196).
        sql("INSERT INTO connector.t_plan2714 (_row_hash, _source, _run_id, tenant_id, order_id, line) "
            + "SELECT 'h' || g, '" + SOURCE + "', '" + runId + "', 1, g, CASE WHEN g % 10 = 0 THEN NULL ELSE 'L' || g END "
            + "FROM generate_series(1, " + WRITTEN + ") g");
        // No ANALYZE: a first load outruns autovacuum, and its plan is made without statistics.
    }

    @AfterEach
    void drop() {
        sql("DROP TABLE IF EXISTS connector.t_plan2714");
    }

    @Test
    void aChunksKeysAreReadThroughTheIndexAndNotAgainstEveryRowWritten() throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        LongStream.rangeClosed(WRITTEN + 1, WRITTEN + 500).forEach(g -> rows.add(key(g, g % 10 == 0 ? null : "L" + g)));

        List<String> plans = plans(rows);

        assertThat(plans).as("the rows whose key is filled, and those whose line is empty").hasSize(2);
        assertThat(plans).allSatisfy(plan -> assertThat(plan)
            .containsPattern("Index (Only )?Scan using t_plan2714_key_1 on t_plan2714 t .*\\n +Index Cond: \\(\\(order_id = "));
    }

    @Test
    void aKeyThisRunWroteWithOtherContentIsRefused() {
        assertThatThrownBy(() -> check(key(7, "L7"), "other")).isInstanceOf(ConfigValidationException.class)
            .hasMessageContaining("pk_columns (order_id, line)");
    }

    @Test
    void aKeyThatHoldsANullIsRefusedToo() {
        assertThatThrownBy(() -> check(key(10, null), "other")).isInstanceOf(ConfigValidationException.class)
            .hasMessageContaining("pk_columns (order_id, line)");
    }

    @Test
    void anEmptyKeyIsAKey() {
        sql("INSERT INTO connector.t_plan2714 (_row_hash, _source, _run_id, tenant_id) VALUES ('h0', '" + SOURCE + "', '"
            + runId + "', 1)");
        assertThatThrownBy(() -> check(key(null, null), "other")).isInstanceOf(ConfigValidationException.class);
    }

    @Test
    void theRepeatIsFoundWhicheverRowOfTheChunkHoldsIt() {
        List<Map<String, Object>> rows = List.of(key(WRITTEN + 1L, "new"), key(WRITTEN + 2L, null), key(10, null));
        assertThatThrownBy(() -> check(rows, List.of(hash("a"), hash("b"), hash("other"))))
            .isInstanceOf(ConfigValidationException.class);
    }

    @Test
    void theSameRowReadAgainAndANullBesideAFilledKeyAreNoRepeat() {
        assertThatCode(() -> check(key(7, "L7"), "h7")).doesNotThrowAnyException();
        assertThatCode(() -> check(key(10, null), "h10")).doesNotThrowAnyException();
        assertThatCode(() -> check(key(7, null), "other")).as("(7, empty) is not (7, L7)").doesNotThrowAnyException();
        assertThatCode(() -> check(key(10, ""), "other")).as("an empty text is not a NULL").doesNotThrowAnyException();
    }

    private void check(Map<String, Object> row, String hash) {
        check(List.of(row), List.of(hash(hash)));
    }

    private void check(List<Map<String, Object>> rows, List<Map<String, Object>> sys) {
        keyIndex.refuseRepeatedKeyInRun(SPEC, rows, sys, TYPES, 1L, SOURCE, runId);
    }

    /** What the check asks PostgreSQL for {@code rows}, each statement planned with its own values. */
    private List<String> plans(List<Map<String, Object>> rows) throws SQLException {
        List<Map<String, Object>> sys = rows.stream().map(r -> hash("n" + r.get("order_id"))).toList();
        List<String> out = new ArrayList<>();
        try (Connection c = adminDs.getConnection()) {
            for (SourceKeyIndex.KeyProbe probe : SourceKeyIndex.probes(SPEC, rows, sys)) {
                out.add(String.join("\n", Jdbc.query(c, "explain", "EXPLAIN " + probe.sql(SPEC, TYPES, 1L, SOURCE),
                    ps -> probe.bind(ps, TYPES, runId), rs -> rs.getString(1))));
            }
        }
        return out;
    }

    private static Map<String, Object> key(Number order, String line) {
        Map<String, Object> row = new HashMap<>();
        row.put("order_id", order == null ? null : order.longValue());
        row.put("line", line);
        return row;
    }

    private static Map<String, Object> hash(String h) {
        return Map.of("_row_hash", h);
    }

    private void sql(String sql) {
        execSql(adminDs, sql);
    }
}

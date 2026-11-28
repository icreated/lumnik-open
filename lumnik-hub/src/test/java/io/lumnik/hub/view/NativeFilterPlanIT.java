package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.sql.TenantRlsScope;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2177: read as every reader reads — {@code lumnik_readonly}, under RLS — a filter on an indexed whole-number or
 * temporal column reaches its index, ordering and equality alike. Under RLS PostgreSQL makes an index condition only of
 * a {@code LEAKPROOF} operator, which today's text-cast expression is not and the native companion is.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NativeFilterPlanIT {

    private static final String TABLE = "connector.t_nf_plan";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;

    @BeforeAll
    void seed() throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + TABLE);
            st.execute("CREATE TABLE " + TABLE + " (id bigserial, tenant_id bigint NOT NULL, i8 int8, i4 int4, nu numeric,"
                + " d date, t timestamp, tz timestamptz)");
            st.execute("INSERT INTO " + TABLE + " (tenant_id, i8, i4, nu, d, t, tz) SELECT 1, g, g, g / 10.0,"
                + " DATE '2020-01-01' + (g % 3000), TIMESTAMP '2020-01-01' + g * interval '1 minute',"
                + " TIMESTAMPTZ '2020-01-01 00:00+00' + g * interval '1 minute' FROM generate_series(1, 200000) g");
            for (String col : new String[] {"i8", "i4", "d", "t", "tz"}) {
                st.execute("CREATE INDEX t_nf_plan_" + col + " ON " + TABLE + " (" + col + ")");
            }
            st.execute("ALTER TABLE " + TABLE + " ENABLE ROW LEVEL SECURITY");
            st.execute("CREATE POLICY tenant_isolation ON " + TABLE
                + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
            st.execute("GRANT SELECT ON " + TABLE + " TO lumnik_app, lumnik_readonly");
            st.execute("ANALYZE " + TABLE);
        }
    }

    @AfterAll
    void drop() throws Exception {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + TABLE);
        }
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @CsvSource({
        "i8, bigint, <=, 1000",
        "i8, bigint, =, 1000",
        "i4, integer, <, 1000.5",
        "i4, integer, =, 1000",
        "d, date, <=, 2020-02-01",
        "d, date, =, 2020-02-01",
        "t, timestamp without time zone, >=, 2020-04-01 10:00",
        "t, timestamp without time zone, =, 2020-01-02 10:00",
        "tz, timestamp with time zone, <, 2020-01-02 00:00+00",
        "tz, timestamp with time zone, =, 2020-01-02T10:00Z"})
    void a_typed_filter_reaches_the_columns_index_under_rls(String column, String type, String op, String value)
            throws Exception {
        ViewFilter f = new ViewFilter(column, op, value);
        String index = "Index Cond: \\(.*" + column + " ";
        String inlined = plan(FilterSql.inlined(f, type), List.of());
        assertThat(inlined).as(inlined).containsPattern(index);
        // as the view reads it: placeholders bound as strings, each companion's cast to the column's type
        FilterSql.Bound bound = FilterSql.bound(f, type, type);
        String viaBinds = plan(bound.sql(), bound.values());
        assertThat(viaBinds).as(viaBinds).containsPattern(index);
        // and the proof it is the companion's doing: today's expression alone reaches no index under RLS
        String today = plan(ReferenceFilterSql.inlined(f, type), List.of());
        assertThat(today).as(today).doesNotContainPattern(index);
    }

    /** {@code numeric}'s operators are not LEAKPROOF: its filter gets no companion, and its SQL is today's. */
    @ParameterizedTest(name = "nu {0} {1}")
    @CsvSource({"<=, 100", "=, 100"})
    void a_numeric_filter_keeps_todays_sql(String op, String value) {
        ViewFilter f = new ViewFilter("nu", op, value);
        assertThat(FilterSql.inlined(f, "numeric")).isEqualTo(ReferenceFilterSql.inlined(f, "numeric"));
    }

    private String plan(String where, List<String> values) throws Exception {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, 1L);
                StringBuilder out = new StringBuilder();
                try (PreparedStatement ps = c.prepareStatement("EXPLAIN (COSTS OFF) SELECT id FROM " + TABLE + " WHERE " + where)) {
                    for (int i = 0; i < values.size(); i++) ps.setString(i + 1, values.get(i));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) out.append(rs.getString(1)).append('\n');
                    }
                }
                return out.toString();
            }
        });
    }
}

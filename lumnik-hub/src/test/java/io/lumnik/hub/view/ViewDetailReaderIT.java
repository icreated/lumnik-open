package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@QuarkusTest
class ViewDetailReaderIT {

    @Inject ViewDetailReader reader;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @BeforeEach
    void seed() {
        // fused-style table WITH a _conflicts ledger column
        exec("CREATE TABLE IF NOT EXISTS connector.t_view_detail_demo "
           + "(customer_code text, name text, _conflicts text)");
        exec("TRUNCATE connector.t_view_detail_demo");
        exec("INSERT INTO connector.t_view_detail_demo VALUES "
           + "('C-200','Marie','{\"name\": [{\"src\":\"cust_siebel\",\"value\":\"Marie\"},"
           + "{\"src\":\"t_cust_csv\",\"value\":\"MARIE A.\"}]}')");
        // raw table WITHOUT a _conflicts column
        exec("CREATE TABLE IF NOT EXISTS connector.t_view_detail_raw (customer_code text, name text)");
        exec("TRUNCATE connector.t_view_detail_raw");
        exec("INSERT INTO connector.t_view_detail_raw VALUES ('C-1','Solo')");
        // duplicate-key table for the ambiguity case
        exec("CREATE TABLE IF NOT EXISTS connector.t_view_detail_dup (customer_code text, name text)");
        exec("TRUNCATE connector.t_view_detail_dup");
        exec("INSERT INTO connector.t_view_detail_dup VALUES ('DUP','A'), ('DUP','B')");
    }

    private ResolvedView view(String table) {
        return new ResolvedView("Demo", table, List.of(
                new ResolvedView.Column("customer_code", "Code", "text"),
                new ResolvedView.Column("name", "Name", "text")));
    }

    @Test
    @Transactional
    void readsOneRecordWithItsLedger() {
        ViewDetailReader.DetailRead r = reader.read(1L, view("connector.t_view_detail_demo"), "C-200");
        assertThat(r.ledgerPresent()).isTrue();
        assertThat(r.rows()).hasSize(1);
        assertThat(r.rows().get(0).values()).containsExactly("C-200", "Marie");
        assertThat(r.rows().get(0).conflictsJson()).contains("MARIE A.");
    }

    /** #2203: a record's numeric(18,8) zero reads 0, never 0E-8; a money zero keeps its decimals. */
    @Test
    @Transactional
    void aNumericZeroWrittenWithAnExponentReadsAPlainZero() {
        exec("DROP TABLE IF EXISTS connector.t_view_detail_zero");
        exec("CREATE TABLE connector.t_view_detail_zero (customer_code text, amount numeric(18,8), price numeric(10,2))");
        exec("INSERT INTO connector.t_view_detail_zero VALUES ('C-0', 0, 0)");
        ViewDetailReader.DetailRead r = reader.read(1L, new ResolvedView("Zero", "connector.t_view_detail_zero", List.of(
                new ResolvedView.Column("customer_code", "Code", "text"),
                new ResolvedView.Column("amount", "Amount", "numeric"),
                new ResolvedView.Column("price", "Price", "numeric"))), "C-0");
        assertThat(r.rows().get(0).values()).extracting(String::valueOf).containsExactly("C-0", "0", "0.00");
    }

    @Test
    @Transactional
    void rawTableHasNoLedger() {
        ViewDetailReader.DetailRead r = reader.read(1L, view("connector.t_view_detail_raw"), "C-1");
        assertThat(r.ledgerPresent()).isFalse();
        assertThat(r.rows()).hasSize(1);
        assertThat(r.rows().get(0).values()).containsExactly("C-1", "Solo");
        assertThat(r.rows().get(0).conflictsJson()).isNull();
    }

    @Test
    @Transactional
    void ambiguousKeyReturnsTwoRows() {
        ViewDetailReader.DetailRead r = reader.read(1L, view("connector.t_view_detail_dup"), "DUP");
        assertThat(r.rows()).hasSize(2);   // LIMIT 2 → the resource maps this to 400
    }

    @Test
    @Transactional
    void unknownKeyReturnsNoRows() {
        ViewDetailReader.DetailRead r = reader.read(1L, view("connector.t_view_detail_raw"), "GHOST");
        assertThat(r.rows()).isEmpty();
    }

    /**
     * #2867: a record opens by the value its row was served with. PostgreSQL writes a timestamp and a decimal otherwise, and
     * a CHAR column pads its codes: compared as texts, no row was found, for a row on the screen.
     */
    @ParameterizedTest
    @CsvSource({
        "timestamptz, 2026-07-01 00:00:00+00, 2026-07-01T00:00:00Z",
        "timestamptz, 2026-07-01 12:30:15.123456+00, 2026-07-01T12:30:15.123456Z",
        "date, 2026-07-01, 2026-07-01",
        "'numeric(12,2)', 1500.00, 1500",
        "'numeric(12,2)', 1500.00, 1500.00",
        "bigint, 123456789012345678, 123456789012345678",
        "'double precision', 0.1, 0.1",
        // the last value of each is the key Fiches sends, as fiches-key.test.mjs reads it from the hub's answer
        "numeric, 0.0000001, 1E-7",
        "'numeric(20,10)', -0.0000001500, -1.500E-7",
        "numeric, 1e-40, 1E-40",
        "'double precision', 0.0000001, 1e-7",
        "'double precision', 1e-40, 1e-40",
        "'double precision', 1e300, 1e+300",
        "'double precision', 1e21, 1e+21",
        "text, 'P-1       ', P-1",
        "text, 'P-1       ', 'P-1       '",
        "text, ' P-1', ' P-1'",
        "char(10), P-1, P-1",
        "boolean, true, true",
        "timestamptz, infinity, infinity",
        "text, 2026-07-01 10:00, 2026-07-01 10:00",
    })
    @Transactional
    void aRecordOpensByTheValueItsRowWasServedWith(String type, String stored, String key) {
        exec("DROP TABLE IF EXISTS connector.t_view_detail_typed");
        exec("CREATE TABLE connector.t_view_detail_typed (k " + type + ", name text)");
        exec("INSERT INTO connector.t_view_detail_typed VALUES ('" + stored + "', 'the one'), (NULL, 'no key')");
        String card = type.replaceAll("\\(.*", "");
        ViewDetailReader.DetailRead r = reader.read(1L, new ResolvedView("Typed", "connector.t_view_detail_typed", List.of(
            new ResolvedView.Column("k", "K", card), new ResolvedView.Column("name", "Name", "text"))), key);
        assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row.values().get(1)).isEqualTo("the one"));
    }

    /** Two records whose keys differ by a blank only, each opened by its own. */
    @ParameterizedTest
    @CsvSource({"'A', bare", "'A ', padded"})
    @Transactional
    void aKeyThatIsTheTextItselfWins(String key, String name) {
        exec("DROP TABLE IF EXISTS connector.t_view_detail_typed");
        exec("CREATE TABLE connector.t_view_detail_typed (k text, name text)");
        exec("INSERT INTO connector.t_view_detail_typed VALUES ('A  ', 'other'), ('A ', 'padded'), ('A', 'bare')");
        ViewDetailReader.DetailRead r = reader.read(1L, new ResolvedView("Typed", "connector.t_view_detail_typed", List.of(
            new ResolvedView.Column("k", "K", "text"), new ResolvedView.Column("name", "Name", "text"))), key);
        assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row.values().get(1)).isEqualTo(name));
    }

    @Test
    @Transactional
    void aRecordOpensByATimestampWithoutAZone() {
        // served as an instant, read in the JVM's zone, which is the session's too
        aRecordOpensByTheValueItsRowWasServedWith("timestamp", "2026-07-01 08:00:00",
            Timestamp.valueOf("2026-07-01 08:00:00").toInstant().toString());
    }
}

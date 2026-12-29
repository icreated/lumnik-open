package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.api.types.RunStatus;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.lux.LuxChain.Chain;
import io.lumnik.hub.metric.MetricFreshness;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.MetricMaterializer;
import io.lumnik.hub.metric.MetricRefreshStore;
import io.lumnik.hub.metric.MetricViewCompiler;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.hub.unit.UnitsManifestParser;
import io.lumnik.hub.unit.UnitsStore;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.StreamSupport;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2720: what the Entity leaves out of a figure — a row without its key, a value in a unit the hub does not know — is
 * counted with the figure, in its snapshot and within its own filters, and lowers its trust unless the source accepts it.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class LeftOutIT {

    private static final String KEYS = "content.rows-without-key";
    private static final String UNITS = "content.units-unknown";

    @Inject LuxChain chains;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject MetricViewCompiler metrics;
    @Inject MetricMaterializer materializer;
    @Inject MetricRefreshStore refreshes;
    @Inject UnitsStore units;

    @TempDir Path dir;

    @BeforeEach
    void tables() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, "t_lo_lines", "v_lo_line", "no", "amount numeric", "day date", "status",
            "customer", "w numeric", "wu", "paid date");
        execSql(adminDs, "ALTER TABLE connector.t_lo_lines ADD COLUMN id BIGINT GENERATED ALWAYS AS IDENTITY");
        EntitySourceTableFixture.create(adminDs, "t_lo_customers", "v_lo_customer", "code", "region", "credit numeric", "cu");
        RegisteredTables.register(adminDs, 1L, "t_lo_lines");
        RegisteredTables.register(adminDs, 1L, "t_lo_customers");
    }

    @AfterEach
    void clean() {
        chains.dropAll();
        execSql(adminDs, "DELETE FROM core.vital_manifest WHERE name LIKE 'vt-lo%'");
        MetricBuilds.drop(adminDs, "lo_m");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_lo_customer CASCADE");   // it may join lo_joined, or be under v_lo_line
        MetricBuilds.drop(adminDs, "lo_joined");
        execSql(adminDs, "DELETE FROM core.metric_join_memory WHERE metric = 'lo_joined'");
        for (String e : List.of("lo_over", "lo_line", "lo_customer")) {
            execSql(adminDs, "DROP VIEW IF EXISTS connector.v_" + e);
            execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
        }
        execSql(adminDs, "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1");
        for (String t : List.of("t_lo_lines", "t_lo_customers")) {
            execSql(adminDs, "DROP TABLE IF EXISTS connector." + t);
            execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name = '" + t + "'");
        }
    }

    // -- through a real file, to the word Lux says

    @Test
    void aRowWithoutItsKeyIsNotConfirmedUntilTheSourceIsRepaired() {
        Chain c = chains.csv(1L, "lo_file", dir, LuxChain.inTwelveHours(), null, r -> r.headers(TestIdentity.tenantAndUser(1)));
        chains.publish(c);
        vital(c.metric(), "share");
        assertThat(rule().at("/confirmed").asBoolean()).as("a whole file").isTrue();

        chains.deliver(c, "code,status\nA1,open\n,overdue\n", Instant.now().minusSeconds(120));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        chains.publish(c);

        assertThat(rule().at("/confirmed").asBoolean()).isFalse();
        assertThat(rule().at("/trust/state").asText()).isEqualTo("unknown");
        JsonNode reason = reason(KEYS);
        assertThat(reason.path("component").asText()).isEqualTo("table:connector." + c.table());
        assertThat(reason.path("count").asLong()).isEqualTo(1);

        chains.deliver(c, "code,status\nA1,open\nA2,overdue\n", Instant.now().minusSeconds(60));
        assertThat(chains.run(c)).isInstanceOf(RunStatus.Completed.class);
        chains.publish(c);
        assertThat(rule().at("/confirmed").asBoolean()).as("repaired").isTrue();
    }

    /** From before the counts: the figure stays, nothing says what it leaves out, and the hub owes it a build. */
    @Test
    void aResultWithNoCountsIsNotProvenAndIsComputedAgain() {
        Chain c = chains.csv(1L, "lo_old", dir, LuxChain.inTwelveHours(), null, r -> r.headers(TestIdentity.tenantAndUser(1)));
        chains.publish(c);
        vital(c.metric(), "share");
        execSql(adminDs, "UPDATE core.metric_generation SET left_out = NULL WHERE metric = '" + c.metric() + "'");

        assertThat(rule().at("/confirmed").asBoolean()).isFalse();
        assertThat(rule().at("/business/state").asText()).as("the figure stays").isNotEqualTo("unknown");
        assertThat(reason("result.unproven").isMissingNode()).isFalse();
        int version = Jdbc.queryOne(adminDs, "v", "SELECT definition_version FROM core.metric_manifest WHERE name = ?",
            ps -> ps.setString(1, c.metric()), rs -> rs.getInt(1)).orElseThrow();
        MetricFreshness.Verdict verdict = Jdbc.transaction(adminDs, "judge", conn -> {
            return MetricFreshness.judge(conn, 1L, c.metric(), version, MetricFreshness.live(conn, 1L, c.entity()).orElseThrow());
        });
        assertThat(verdict).isEqualTo(MetricFreshness.Verdict.OWED);

        chains.publish(c);
        assertThat(rule().at("/confirmed").asBoolean()).isTrue();
    }

    // -- what counts, read on the metric

    private static final String LINE = """
        kind: Entity
        name: lo_line
        scopes: [desk]
        match: [no]
        columns:
          weight: { unit: kg }
        sources:
          - table: t_lo_lines
            map: { no: no, amount: amount, day: day, status: status, customer: customer, w: weight, wu: weight_unit }
            units: { weight: "{weight_unit}" }
        """;

    private static final String CUSTOMER = """
        kind: Entity
        name: lo_customer
        scopes: [desk]
        match: [code]
        columns:
          credit: { unit: kg }
        sources:
          - table: t_lo_customers
            map: { code: code, region: region, credit: credit, cu: credit_unit }
            units: { credit: "{credit_unit}" }
        """;

    @Test
    void anAcceptedSourceIsStillCountedAndShown() {
        line("NULL, 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        entity(LINE.replace("    units:", "    rows_without_key: accepted\n    units:"));
        metric("", "{ sum: amount, unit: EUR }");

        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 1 accepted");
        vital("lo_m", "total");
        assertThat(reason(KEYS).isMissingNode()).as("it lowers nothing").isTrue();
    }

    /** The result's own filters say which rows are its own: an old line out of the period weighs nothing. */
    @Test
    void aRowOutsideTheFiltersDoesNotWeigh() {
        line("NULL, 10, '2020-01-01', 'open', 'C1', 1, 'kg'");
        line("'L1', 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        entity(LINE);

        metric("  where: [\"day>=2026-01-01\"]\n", "{ sum: amount, unit: EUR }");
        assertThat(leftOut()).isEmpty();
        metric("", "{ sum: amount, unit: EUR, where: [\"day>=2026-01-01\"] }");
        assertThat(leftOut()).as("a measure's own filter").isEmpty();
        metric("", "{ sum: amount, unit: EUR }");
        assertThat(leftOut()).as("the whole history").containsExactly("connector.t_lo_lines - 1");
    }

    /** A filter on the very column that is missing cannot put the row outside. */
    @Test
    void aFilterOnTheMissingKeyLeavesTheRowIn() {
        line("NULL, 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        entity(LINE);
        metric("  where: [\"no=L1\"]\n", "{ sum: amount, unit: EUR }");

        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 1");
    }

    @Test
    void anUnknownUnitCountsOnlyWhereTheFigureReadsTheColumn() {
        line("'L1', 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        line("'L2', 20, '2026-12-01', 'open', 'C1', 90000, 'KGS.'");
        entity(LINE);

        metric("", "{ sum: amount, unit: EUR }");
        assertThat(leftOut()).as("no weight in it").isEmpty();
        metric("", "{ sum: weight, unit: kg }");
        assertThat(leftOut()).containsExactly("- weight 1");
        metric("  where: [\"weight>5\"]\n", "{ sum: amount, unit: EUR }");
        assertThat(leftOut()).as("read by a filter, which cannot judge it").containsExactly("- weight 1");
        metric("  where: [\"status=closed\"]\n", "{ sum: weight, unit: kg }");
        assertThat(leftOut()).as("outside the filters").isEmpty();
        vital("lo_m", "total");
        assertThat(reason(UNITS).isMissingNode()).isTrue();

        metric("", "{ sum: weight, unit: kg }");
        assertThat(reason(UNITS).path("column").asText()).isEqualTo("weight");
        assertThat(reason(UNITS).path("component").asText()).isEqualTo("entity:lo_line");
        String yaml = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: lo }\nspec:\n  units:\n    \"KGS.\": { is: 1 kg }\n";
        units.apply(UnitsManifestParser.INSTANCE.parse(yaml), yaml, 1L, null);
        MetricBuilds.publish(adminDs, refreshes, materializer, 1L, "lo_m");
        assertThat(leftOut()).as("the unit is named").isEmpty();
    }

    /** An Entity over another's view: what the first left out never reaches the second, and is missing from it too. */
    @Test
    void whatAnEntityBeneathLeftOutCounts() {
        line("NULL, 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        line("NULL, 10, '2020-01-01', 'open', 'C1', 1, 'kg'");
        line("'L2', 20, '2026-12-01', 'open', 'C1', 90000, 'KGS.'");
        entity(LINE);
        entity("""
            kind: Entity
            name: lo_over
            scopes: [desk]
            match: [ref]
            sources:
              - table: v_lo_line
                map: { no: ref, amount: amount, day: on_day, weight: mass }
            """);
        metric("lo_over", "  where: [\"on_day>=2026-01-01\"]\n", "{ sum: mass, unit: kg }");

        assertThat(leftOut()).containsExactly("- mass 1", "connector.t_lo_lines - 1");
    }

    /** A lookup that meets nothing is ordinary; a value it does meet, in a unit nobody knows, is missing. */
    @Test
    void anOptionalJoinLeftEmptyIsNoLoss() {
        line("'L1', 10, '2026-12-01', 'open', 'NOBODY', 1, 'kg'");
        line("'L2', 10, '2026-12-01', 'open', NULL, 1, 'kg'");
        entity(CUSTOMER);
        entity(LINE + """
            joins:
              - table: v_lo_customer
                from: customer
                to: code
                map: { region: region, credit: customer_credit }
            """);
        metric("  by: [region]\n", "{ sum: customer_credit, unit: kg }");
        assertThat(leftOut()).isEmpty();

        execSql(adminDs, "INSERT INTO connector.t_lo_customers (tenant_id, code, region, credit, cu) VALUES "
            + "(1, 'C9', 'FR', 5, 'KGS.')");
        line("'L3', 10, '2026-12-01', 'open', 'C9', 1, 'kg'");
        metric("  by: [region]\n", "{ sum: customer_credit, unit: kg }");
        assertThat(leftOut()).containsExactly("- customer_credit 1");
    }

    /** The lookup of a line without its number still says its region: out of the filter, it weighs nothing. */
    @Test
    void aRowWithoutItsKeyIsJudgedOnWhatItsLookupSays() {
        execSql(adminDs, "INSERT INTO connector.t_lo_customers (tenant_id, code, region) VALUES (1, 'C1', 'FR')");
        line("NULL, 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        entity(LINE + """
            joins:
              - table: t_lo_customers
                from: customer
                to: code
                map: { region: region }
            """);

        metric("  where: [\"region=DE\"]\n", "{ sum: amount, unit: EUR }");
        assertThat(leftOut()).isEmpty();
        metric("  where: [\"region=FR\"]\n", "{ sum: amount, unit: EUR }");
        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 1");
    }

    /** The counts are read under the tenant, as the figure is. */
    @Test
    void anotherTenantsRowsAreNeverCounted() {
        execSql(adminDs, "INSERT INTO connector.t_lo_lines (tenant_id, no, amount) VALUES (2, NULL, 10)");
        entity(LINE);
        metric("", "{ sum: amount, unit: EUR }");

        assertThat(leftOut()).isEmpty();
    }

    /** Two sources, a key of two columns, durations: a line is judged on its own source's columns, unknown on the other's. */
    @Test
    void severalSourcesAndACompositeKey() {
        line("'L1', 10, '2026-12-01', NULL, 'C1', 1, 'kg'");
        line("NULL, 10, '2020-01-01', 'open', 'C1', 1, 'kg'");
        execSql(adminDs, "INSERT INTO connector.t_lo_customers (tenant_id, code, region) VALUES (1, NULL, 'open')");
        entity("""
            kind: Entity
            name: lo_line
            scopes: [desk]
            match: [no, status]
            sources:
              - table: t_lo_lines
                map: { no: no, status: status, amount: amount, day: day, paid: paid }
              - table: t_lo_customers
                map: { code: no, region: status }
            """);
        metric("  where: [\"day>=2026-01-01\"]\n  durations:\n    age: { from: day, to: paid, open: empty }\n",
            "{ avg: age, unit: d }");

        assertThat(leftOut()).as("the old line is outside; the other source cannot say its day")
            .containsExactly("connector.t_lo_customers - 1", "connector.t_lo_lines - 1");
    }

    /** A stream's reading before its latest: a line without its key has none, and a filter on it decides nothing. */
    @Test
    void aStreamWithItsReadingBefore() {
        line("'S1', 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        line("'S1', 12, '2026-12-03', 'open', 'C1', 1, 'kg'");
        line("NULL, 12, '2026-12-03', 'open', 'C1', 1, 'kg'");
        entity("""
            kind: Entity
            name: lo_line
            scopes: [desk]
            match: [no]
            sources:
              - table: t_lo_lines
                latest_by: day
                previous: 1d
                map: { no: no, amount: amount, day: day }
            formulas:
              rise: { formula: "amount - amount_before", unit: EUR }
            columns:
              amount: { unit: EUR }
            """);
        metric("  where: [\"amount_before>5\"]\n", "{ sum: amount, unit: EUR }");

        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 1");
    }

    /** Under {@code resolution:} the key is the source's identity, and an unread value beneath is found by it. */
    @Test
    void anEntityThatResolvesItsRows() {
        line("NULL, 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        line("'L2', 20, '2026-12-01', 'open', 'C1', 90000, 'KGS.'");
        entity(LINE);
        entity("""
            kind: Entity
            name: lo_over
            scopes: [desk]
            sources:
              - table: v_lo_line
                map: { no: ref, weight: mass, status: status }
            resolution:
              identity: { v_lo_line: ref }
              cascade:
                - id: ref
                  exact: { fields: [ref] }
            """);
        metric("lo_over", "", "{ sum: mass, unit: kg }");

        assertThat(leftOut()).containsExactly("- mass 1", "connector.t_lo_lines - 1");
    }

    /** Accepting on the Entity beneath changes what a figure over the other may say: computed again, and back again. */
    @Test
    void anAcceptanceReachesTheFiguresOverAnEntityReadingIt() {
        line("NULL, 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        entity(LINE);
        entity("""
            kind: Entity
            name: lo_over
            scopes: [desk]
            match: [ref]
            sources:
              - table: v_lo_line
                map: { no: ref, amount: amount }
            """);
        metric("lo_over", "", "{ sum: amount, unit: EUR }");
        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 1");

        entity(LINE.replace("    units:", "    rows_without_key: accepted\n    units:"));
        assertThat(owed()).isTrue();
        MetricBuilds.publish(adminDs, refreshes, materializer, 1L, "lo_m");
        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 1 accepted");

        entity(LINE);
        assertThat(owed()).isTrue();
    }

    private boolean owed() {
        return Jdbc.exists(adminDs, "owed", "SELECT 1 FROM core.metric_refresh WHERE tenant_id = 1 AND metric = 'lo_m'", ps -> {});
    }

    /** The other source gives the weight in a unit the hub knows: the figure has it, and nothing is missing. */
    @Test
    void aValueAnotherSourceGivesIsNotMissing() {
        line("'L1', 10, '2026-12-01', 'open', 'C1', 90000, 'KGS.'");
        line("'L2', 10, '2026-12-01', 'open', 'C1', 90000, 'KGS.'");
        execSql(adminDs, "INSERT INTO connector.t_lo_customers (tenant_id, code, credit, cu) VALUES (1, 'L1', 3, 'kg')");
        entity(LINE + """
              - table: t_lo_customers
                map: { code: no, credit: weight, cu: weight_unit }
                units: { weight: "{weight_unit}" }
            """);

        metric("", "{ sum: weight, unit: kg }");
        assertThat(leftOut()).as("L2 only").containsExactly("- weight 1");
        metric("  where: [\"weight>5\"]\n", "{ sum: amount, unit: EUR }");
        assertThat(leftOut()).as("3 kg is outside, and known").containsExactly("- weight 1");
    }

    /** No number, and a customer whose credit nobody can read: the filter on it decides nothing. */
    @Test
    void aRowWithoutItsKeyWhoseLookupIsUnread() {
        execSql(adminDs, "INSERT INTO connector.t_lo_customers (tenant_id, code, credit, cu) VALUES (1, 'C9', 5, 'KGS.'), "
            + "(1, 'C1', 2, 'kg')");
        line("NULL, 10, '2026-12-01', 'open', 'C9', 1, 'kg'");
        line("NULL, 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        entity(CUSTOMER);
        entity(LINE + """
            joins:
              - table: v_lo_customer
                from: customer
                to: code
                map: { credit: customer_credit }
            """);
        metric("  where: [\"customer_credit>5\"]\n", "{ sum: amount, unit: EUR }");

        assertThat(leftOut()).as("C1's credit is known, and outside").containsExactly("connector.t_lo_lines - 1");
    }

    /** The latest reading is in kg, the one before it in a unit nobody knows: a figure of the one before misses it. */
    @Test
    void aReadingBeforeInAnUnknownUnit() {
        line("'S1', 10, '2026-12-01', 'open', 'C1', 90000, 'KGS.'");
        line("'S1', 10, '2026-12-03', 'open', 'C1', 1, 'kg'");
        line("'S2', 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        line("'S2', 10, '2026-12-03', 'open', 'C1', 90000, 'KGS.'");
        entity("""
            kind: Entity
            name: lo_line
            scopes: [desk]
            match: [no]
            columns:
              weight: { unit: kg }
            sources:
              - table: t_lo_lines
                latest_by: day
                previous: 1d
                map: { no: no, day: day, w: weight, wu: weight_unit }
                units: { weight: "{weight_unit}" }
            """);

        metric("", "{ sum: weight_before, unit: kg }");
        assertThat(leftOut()).containsExactly("- weight_before 1");
        metric("", "{ sum: weight, unit: kg }");
        assertThat(leftOut()).containsExactly("- weight 1");
    }

    /** Two measures: a column weighs within the filters of the one that reads it, not of its neighbour. */
    @Test
    void aColumnWeighsWithinTheMeasureThatReadsIt() {
        line("'L1', 10, '2026-12-01', 'open', 'C1', 90000, 'KGS.'");
        entity(LINE);

        metric("", "{ count: rows }\n    shipped: { sum: weight, unit: kg, where: [\"status=closed\"] }");
        assertThat(leftOut()).isEmpty();
        metric("", "{ count: rows }\n    shipped: { sum: weight, unit: kg, where: [\"status=open\"] }");
        assertThat(leftOut()).containsExactly("- weight 1");
    }

    /** Keyed by the customer over an Entity keyed by the number: a line with no customer, its weight unread beneath. */
    @Test
    void aRowOfAnEntityBeneathWithoutThisKeyAndUnread() {
        line("'L2', 10, '2026-12-01', 'open', NULL, 90000, 'KGS.'");
        line("'L3', 10, '2026-12-01', 'open', NULL, 1, 'kg'");
        entity(LINE);
        entity("""
            kind: Entity
            name: lo_over
            scopes: [desk]
            match: [customer]
            sources:
              - table: v_lo_line
                map: { customer: customer, weight: mass, amount: amount }
            """);
        metric("lo_over", "  where: [\"mass>5\"]\n", "{ sum: amount, unit: EUR }");

        assertThat(leftOut()).as("L3 is known, and outside").containsExactly("connector.v_lo_line - 1");
    }

    /** The window of the reading before is itself in a unit nobody knows: no reading before, and the figure misses it. */
    @Test
    void aWindowInAnUnknownUnit() {
        line("'S1', 10, '2026-12-01', 'open', 'C1', 1440, 'MINUTS'");
        line("'S1', 12, '2026-12-03', 'open', 'C1', 1440, 'MINUTS'");
        entity("""
            kind: Entity
            name: lo_line
            scopes: [desk]
            match: [no]
            columns:
              window: { unit: min }
            sources:
              - table: t_lo_lines
                latest_by: day
                previous: "{window}m"
                map: { no: no, amount: amount, day: day, w: window, wu: window_unit }
                units: { window: "{window_unit}" }
            """);
        metric("", "{ sum: amount_before, unit: EUR }");

        assertThat(leftOut()).containsExactly("- window 1");
    }

    /** The unit of a line without its number comes from a lookup beneath: read there, 1 kg is outside the filter. */
    @Test
    void aUnitReadFromALookupBeneath() {
        execSql(adminDs, "INSERT INTO connector.t_lo_customers (tenant_id, code, cu) VALUES (1, 'C1', 'kg'), (1, 'C9', 'KGS.')");
        line("NULL, 10, '2026-12-01', 'open', 'C1', 1, NULL");
        line("NULL, 10, '2026-12-01', 'open', 'C9', 1, NULL");
        entity("""
            kind: Entity
            name: lo_line
            scopes: [desk]
            match: [no]
            sources:
              - table: t_lo_lines
                map: { no: no, amount: amount, customer: customer, w: written }
            joins:
              - table: t_lo_customers
                from: customer
                to: code
                map: { cu: weight_unit }
            """);
        entity("""
            kind: Entity
            name: lo_over
            scopes: [desk]
            match: [no]
            columns:
              weight: { unit: kg }
            sources:
              - table: v_lo_line
                map: { no: no, amount: amount, written: weight, weight_unit: weight_unit }
                units: { weight: "{weight_unit}" }
            """);
        metric("lo_over", "  where: [\"weight>5\"]\n", "{ sum: amount, unit: EUR }");

        assertThat(leftOut()).as("only the unit nobody knows").containsExactly("connector.t_lo_lines - 1");
    }

    /** A metric its Entity joins misses a weight: this figure, of amounts, reads none of it. */
    @Test
    void whatAJoinedResultLeftOutIsNotThisFigures() {
        line("'L1', 10, '2026-12-01', 'open', 'C1', 90000, 'KGS.'");
        execSql(adminDs, "INSERT INTO connector.t_lo_customers (tenant_id, code, credit, cu) VALUES (1, 'C1', 5, 'kg')");
        entity(LINE);
        metric("lo_joined", "lo_line", "  by: [customer]\n", "{ sum: weight, unit: kg }");
        entity(CUSTOMER + """
            joins:
              - metric: lo_joined
                on: { customer: code }
                map: { total: shipped }
            """);
        metric("lo_customer", "", "{ sum: credit, unit: kg }");
        vital("lo_m", "total");

        assertThat(leftOut()).isEmpty();
        assertThat(rule().toString()).contains("lo_customer").doesNotContain(UNITS);
    }

    /** #2789: forty invoices whose number is only spaces were one row of the Entity, thirty-nine amounts gone unsaid. */
    @Test
    void aKeyOfSpacesIsNoKey() {
        line("'L1', 5, '2026-12-01', 'open', 'C1', 1, 'kg'");
        line("' L2 ', 5, '2026-12-01', 'open', 'C1', 1, 'kg'");
        for (int i = 1; i <= 40; i++) line("'" + " ".repeat(i % 3) + "', 10, '2026-12-01', 'open', 'C1', 1, 'kg'");
        entity(LINE);
        metric("", "{ sum: amount, unit: EUR }");

        assertThat(total()).as("spaces around a number leave it one").isEqualTo("10");
        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 40");
        vital("lo_m", "total");
        assertThat(reason(KEYS).path("count").asLong()).isEqualTo(40);

        entity(LINE.replace("    units:", "    rows_without_key: accepted\n    units:"));
        MetricBuilds.publish(adminDs, refreshes, materializer, 1L, "lo_m");
        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 40 accepted");
        assertThat(reason(KEYS).isMissingNode()).isTrue();
    }

    /** #2789: one part of the key is enough; a part that is a date or a number is there or not, never blank. */
    @Test
    void oneBlankPartOfACompositeKeyIsEnough() {
        line("'L1', 5, '2026-12-01', 'open', 'C1', 1, 'kg'");
        line("'L1', 5, '2026-12-01', '  ', 'C1', 1, 'kg'");
        line("'L1', 5, '2026-12-01', '', 'C1', 1, 'kg'");
        line("'L1', 5, NULL, 'open', 'C1', 1, 'kg'");
        entity("""
            kind: Entity
            name: lo_line
            scopes: [desk]
            match: [no, status, day, amount]
            sources:
              - table: t_lo_lines
                map: { no: no, status: status, day: day, amount: amount, w: weight }
            """);
        metric("", "{ sum: weight, unit: kg }");

        assertThat(total()).isEqualTo("1");
        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 3");
    }

    /** #2789: under {@code resolution:} the identity is the key; one blank is no address of its own. */
    @Test
    void anIdentityOfSpacesIsNone() {
        line("'L1', 5, '2026-12-01', 'open', 'C1', 1, 'kg'");
        line("'  ', 5, '2026-12-01', 'open', 'C1', 1, 'kg'");
        entity("""
            kind: Entity
            name: lo_line
            scopes: [desk]
            sources:
              - table: t_lo_lines
                map: { no: no, amount: amount }
            resolution:
              identity: { t_lo_lines: no }
              cascade:
                - id: no
                  exact: { fields: [no] }
            """);
        metric("", "{ sum: amount, unit: EUR }");

        assertThat(total()).isEqualTo("5");
        assertThat(leftOut()).containsExactly("connector.t_lo_lines - 1");
    }

    private static String total() {
        return given().headers(TestIdentity.tenantAndUser(1)).get("/api/metrics/lo_m").then().statusCode(200).extract()
            .as(JsonNode.class).at("/rows/0/total").decimalValue().stripTrailingZeros().toPlainString();
    }

    private void line(String values) {
        execSql(adminDs, "INSERT INTO connector.t_lo_lines (tenant_id, no, amount, day, status, customer, w, wu) VALUES (1, "
            + values + ")");
    }

    private void entity(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, 1L);
    }

    private void metric(String spec, String measure) {
        metric("lo_line", spec, measure);
    }

    private void metric(String entity, String spec, String measure) {
        metric("lo_m", entity, spec, measure);
    }

    private void metric(String name, String entity, String spec, String measure) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata: { name: %s }
            spec:
              scope: desk
              title: Left out
              source: { entity: %s }
              materialize: true
            %s  measures:
                total: %s
            """.formatted(name, entity, spec, measure);
        metrics.apply(MetricManifestParser.INSTANCE.parse(yaml), yaml, null, 1L);
        MetricBuilds.publish(adminDs, refreshes, materializer, 1L, name);
    }

    /** {@code <table or -> <column or -> <rows>[ accepted]}, as {@code GET /api/metrics/lo_m} says it, sorted. */
    private static List<String> leftOut() {
        JsonNode body = given().headers(TestIdentity.tenantAndUser(1)).get("/api/metrics/lo_m").then()
            .log().ifValidationFails().statusCode(200).extract().as(JsonNode.class);
        return StreamSupport.stream(body.at("/materialization/leftOut").spliterator(), false)
            .map(n -> n.path("table").asText("-") + " " + n.path("column").asText("-") + " " + n.path("rows").asLong()
                + (n.path("accepted").asBoolean() ? " accepted" : "")).sorted().toList();
    }

    private static void vital(String metric, String measure) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata: { name: vt-lo }
            spec:
              metric: %s
              measure: %s
              above: { watch: 100000, critical: 1000000 }
            """.formatted(metric, measure);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(1)).contentType("application/yaml").body(yaml)
            .post("/api/vitals/apply").then().log().ifValidationFails().statusCode(200);
    }

    private static JsonNode rule() {
        return LuxContract.rule(given().headers(TestIdentity.tenantAndUser(1)), "vt-lo");
    }

    private static JsonNode reason(String code) {
        return StreamSupport.stream(rule().at("/trust/reasons").spliterator(), false)
            .filter(r -> r.path("code").asText().equals(code)).findFirst()
            .orElse(MissingNode.getInstance());
    }
}

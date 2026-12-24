package io.lumnik.hub.metric;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityDefinitionLock;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.metric.MetricStore.StoredMetric;
import io.lumnik.hub.metric.MetricViewCompiler.MetricDelete;
import io.lumnik.hub.metric.MetricViewCompiler.MetricApplyResult;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.sql.TenantRlsScope;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.MetricBuilds;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.view.ViewFilter;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.lumnik.hub.sql.SqlIdentifiers.quoteIdent;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2150: a metric's storage, its transactional apply and its delete, against a real catalogue. RlsEnforcedProfile, an
 * existing profile: only there do {@code lumnik_readonly} exist and the tables' RLS apply to the hub's readers, which
 * the grants, the two-tenant sums and every read here depend on. Each read runs as the Ask reads: the readonly pool,
 * under {@link TenantRlsScope}.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricApplyIT {

    private static final String TABLE = "t_metric2150";
    private static final String SECOND = "t_metric2150_b";
    private static final String DST = "t_metric2150_dst";
    private static final String MAT = "t_metric2156_mat";
    private static final String ENTITY = "AcmeOrder2150";
    private static final String MAT_ENTITY = "AcmeMat2156";
    private static final List<String> ENTITIES =
        List.of("acmeorder2150", "acmefused2150", "acmedst2150", "acmeother2150", "acmemat2156");
    private static final String CANARY = "connector.x2150";

    @Inject MetricViewCompiler compiler;
    @Inject MetricStore store;
    @Inject MetricReader reader;
    @Inject EntityViewCompiler entities;
    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject @DataSource("readonly") AgroalDataSource readonlyDs;
    @Inject AgroalDataSource defaultDs;

    private final MetricManifestParser parser = new MetricManifestParser();

    @BeforeEach
    void aTableAndAnEntityOverIt() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_acmeorder2150", "order_no", "status", "amount numeric",
            "segment", "ordered_on date");
        entity("""
            kind: Entity
            name: AcmeOrder2150
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_metric2150
                map: { order_no: order_no, status: status, amount: amount, segment: segment, ordered_on: ordered_on }
            """);
    }

    @AfterEach
    void clean() {
        // every view over this test's entity views, whatever it is named and wherever it lives (a materialised
        // metric's compute view is in core): a refused name must not outlive its test
        List<String> views = Jdbc.query(adminDs, "MetricApplyIT.views", "SELECT DISTINCT "
            + "quote_ident(n.nspname) || '.' || quote_ident(c.relname) "
            + "FROM pg_catalog.pg_depend d JOIN pg_catalog.pg_rewrite r ON r.oid = d.objid "
            + "JOIN pg_catalog.pg_class c ON c.oid = r.ev_class JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace "
            + "WHERE d.refobjid = ANY (SELECT to_regclass('connector.' || quote_ident('v_' || e)) FROM unnest(?) e) "
            + "AND c.oid <> d.refobjid", ps -> ps.setArray(1, ps.getConnection().createArrayOf("text",
                ENTITIES.toArray())), rs -> rs.getString(1));
        views.forEach(v -> sql("DROP VIEW IF EXISTS " + v));
        // a materialised metric's published view reads its points, not the entity
        Jdbc.query(adminDs, "MetricApplyIT.published", "SELECT c.relname FROM pg_catalog.pg_class c "
            + "WHERE c.relnamespace = 'connector'::regnamespace AND c.relkind = 'v' "
            + "AND c.relname LIKE 'metric\\_metric2156%'", ps -> {}, rs -> rs.getString(1))
            .forEach(v -> sql("DROP VIEW IF EXISTS connector." + quoteIdent(v)));
        sql("DROP VIEW IF EXISTS " + CANARY);
        sql("DROP TABLE IF EXISTS core.metric_compute_metric2156_taken");
        sql("DELETE FROM core.metric_manifest WHERE name LIKE '%metric2150%' OR name LIKE '%metric2156%' "
            + "OR lower(entity) IN (" + String.join(", ", ENTITIES.stream().map(e -> "'" + e + "'").toList()) + ")");
        sql("DELETE FROM core.metric_definition WHERE name LIKE '%metric2150%' OR name LIKE '%metric2156%'");
        for (String e : ENTITIES) {
            sql("DROP VIEW IF EXISTS connector." + quoteIdent("v_" + e));
            sql("DELETE FROM connector.entity_manifest WHERE name = '" + e + "'");
        }
        for (String t : List.of(TABLE, SECOND, DST, MAT)) {
            sql("DROP TABLE IF EXISTS connector." + t);
            sql("DELETE FROM connector.dynamic_table WHERE table_schema = 'connector' AND table_name = '" + t + "'");
        }
    }

    @Test
    void applyCreatesASecurityInvokerViewGrantedToBothRoles() {
        applied(metric("metric2150_open", "measures:\n  n: { count: rows }"), 1L);

        String view = "connector.\"metric_metric2150_open\"";
        assertThat(Jdbc.queryOne(adminDs, "reloptions", "SELECT reloptions::text FROM pg_catalog.pg_class "
            + "WHERE oid = to_regclass(?)", ps -> ps.setString(1, view), rs -> rs.getString(1)))
            .hasValueSatisfying(o -> assertThat(o).contains("security_invoker=true"));
        for (String role : List.of("lumnik_app", "lumnik_readonly"))
            assertThat(Jdbc.queryOne(adminDs, "privilege", "SELECT has_table_privilege(?, ?, 'SELECT')",
                ps -> { ps.setString(1, role); ps.setString(2, view); }, rs -> rs.getBoolean(1))).contains(true);
        assertThat(store.find(1L, "metric2150_open")).hasValueSatisfying(s -> {
            assertThat(s.entity()).isEqualTo(ENTITY);
            assertThat(s.scope()).isEqualTo("desk");
            assertThat(s.owner()).isEqualTo(1L);
            assertThat(s.status()).isEqualTo("valid");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(comment("metric2150_open")).isEqualTo("lumnik metric v1");
    }

    @Test
    void countOverCountIsDecimal() {
        rows(1, "('O1', 'rejected', 10, 'retail', '2026-07-01')", "('O2', 'rejected', 10, 'retail', '2026-07-01')",
            "('O3', 'rejected', 10, 'b2b', '2026-07-01')", "('O4', 'open', 10, NULL, '2026-07-01')");
        applied(metric("metric2150_rate", """
            measures:
              placed: { count: segment }
              orders: { count: rows }
              rate:   { formula: placed / orders, unit: ratio }"""), 1L);

        assertThat(read(1L, "SELECT trim_scale(rate)::text FROM connector.\"metric_metric2150_rate\"")).containsExactly(List.of("0.75"));
    }

    /**
     * #2299: the numerator and the denominator of a rate count the same rows. In b2b no row passes the filter: its
     * count and its sum read 0, its average stays empty, its rate is 0 out of 2. A sum whose passing rows are all
     * empty stays empty (b2b's O6), not 0.
     */
    @Test
    void aFilteredCountOverItsUnfilteredOneIsAnHonestRate() {
        rows(1, "('O1', 'paid', 4, 'retail', '2026-07-01')", "('O2', 'paid', 12, 'retail', '2026-07-01')",
            "('O3', 'paid', 9, 'retail', '2026-07-01')", "('O4', 'open', 3, 'retail', '2026-07-01')",
            "('O5', 'paid', 30, 'b2b', '2026-07-01')", "('O6', 'paid', NULL, 'b2b', '2026-07-01')");
        applied(metric("metric2150_on_time", """
            where:
              - status=paid
            by: [segment]
            measures:
              invoices: { count: rows }
              on_time:  { count: rows, where: [amount<=10] }
              on_time_amount: { sum: amount, unit: EUR, where: [amount<=10] }
              on_time_mean:   { avg: amount, unit: EUR, where: [amount<=10] }
              rate:     { formula: "round(on_time / invoices * 100, 1)", unit: "%" }
              unpriced: { sum: amount, unit: EUR, where: [order_no=O6] }"""), 1L);

        assertThat(read(1L, "SELECT segment, invoices::text, on_time::text, on_time_amount::text, "
            + "trim_scale(on_time_mean)::text, trim_scale(rate)::text, unpriced::text "
            + "FROM connector.\"metric_metric2150_on_time\" ORDER BY segment")).containsExactly(
            Arrays.asList("b2b", "2", "0", "0", null, "0", null),
            Arrays.asList("retail", "3", "2", "13", "6.5", "66.7", "0"));
    }

    @Test
    void emptyEntityNoByIsOneRow() {
        applied(metric("metric2150_empty", """
            measures:
              orders: { count: rows }
              total:  { sum: amount, unit: EUR }"""), 1L);

        assertThat(read(1L, "SELECT orders::text, total::text FROM connector.\"metric_metric2150_empty\""))
            .containsExactly(Arrays.asList("0", null));
    }

    @Test
    void zeroDenominatorIsNull() {
        rows(1, "('O1', 'open', 0, 'retail', '2026-07-01')");
        applied(metric("metric2150_zero", """
            measures:
              orders: { count: rows }
              total:  { sum: amount, unit: EUR }
              per:    { formula: orders / total, unit: per EUR }"""), 1L);

        assertThat(read(1L, "SELECT orders::text, (per IS NULL)::text FROM connector.\"metric_metric2150_zero\""))
            .containsExactly(List.of("1", "true"));
    }

    @Test
    void twoTenantsEachSeeTheirOwnSum() {
        rows(1, "('O1', 'open', 10, 'retail', '2026-07-01')", "('O2', 'open', 20, 'retail', '2026-07-01')");
        rows(2, "('O1', 'open', 5, 'retail', '2026-07-01')");
        applied(metric("metric2150_sum", "measures:\n  total: { sum: amount, unit: EUR }"), 1L);

        String sql = "SELECT total::text FROM connector.\"metric_metric2150_sum\"";
        assertThat(read(1L, sql)).containsExactly(List.of("30"));
        assertThat(read(2L, sql)).containsExactly(List.of("5"));
    }

    /**
     * The door's read as the real lumnik_readonly: its SELECT grant is enough to lock the view ACCESS SHARE (and, the
     * view being security_invoker, what it reads) and to count its columns in the catalogue, and the rows are the
     * tenant's own, ordered by every column.
     */
    @Test
    void theReaderLocksTheViewAsTheReadonlyRole() {
        rows(1, "('O1', 'open', 10, 'retail', '2026-07-01')", "('O2', 'open', 20, 'b2b', '2026-07-01')");
        rows(2, "('O1', 'open', 5, 'retail', '2026-07-01')");
        applied(metric("metric2150_locked", "by: [segment]\nmeasures:\n  total: { sum: amount, unit: EUR }"), 1L);

        MetricReader.MetricRows read = reader.read(1L, "metric2150_locked", 10);
        assertThat(read.definitionVersion()).isEqualTo(1);
        assertThat(read.columns()).containsExactly("segment", "total", "_disputed");
        assertThat(read.rows()).extracting(r -> r.get("segment") + "=" + ((Number) r.get("total")).intValue())
            .containsExactly("b2b=20", "retail=10");
    }

    @Test
    void nameTakenByAnotherOwnerIs409Outcome() {
        String yaml = metric("metric2150_taken", "measures:\n  n: { count: rows }");
        applied(yaml, 1L);

        assertThat(compiler.apply(parser.parse(yaml), yaml, null, 2L))
            .isEqualTo(new MetricApplyResult.NameTaken());
        assertThat(store.find(1L, "metric2150_taken")).hasValueSatisfying(s -> {
            assertThat(s.owner()).isEqualTo(1L);
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(store.find(2L, "metric2150_taken")).isEmpty();
        assertThat(comment("metric2150_taken")).isEqualTo("lumnik metric v1");
        assertThat(definitions("metric2150_taken")).isEqualTo(1);
    }

    @Test
    void aStoredScopeTheCallerLacksIsHeldOutOfScope() {
        String yaml = metric("metric2150_held", "measures:\n  n: { count: rows }");
        applied(yaml, 1L);

        assertThat(compiler.apply(parser.parse(yaml), yaml, Set.of("other"), 1L))
            .isEqualTo(new MetricApplyResult.NameHeldOutOfScope());
        assertThat(store.find(1L, "metric2150_held")).hasValueSatisfying(s -> assertThat(s.definitionVersion()).isEqualTo(1));
        assertThat(comment("metric2150_held")).isEqualTo("lumnik metric v1");
        assertThat(definitions("metric2150_held")).isEqualTo(1);

        assertThat(compiler.apply(parser.parse(yaml), yaml, Set.of("desk"), 1L))
            .isEqualTo(new MetricApplyResult.Applied(2, Optional.of("desk")));
        assertThat(store.find(1L, "metric2150_held")).hasValueSatisfying(s -> assertThat(s.definitionVersion()).isEqualTo(2));
        assertThat(comment("metric2150_held")).isEqualTo("lumnik metric v2");
    }

    /** The definitions outlive a delete: the name applied again continues their count, and never collides with them. */
    @Test
    void deleteThenReapplyContinuesTheVersion() {
        rows(1, "('O1', 'open', 10, 'retail', '2026-07-01')");
        String yaml = metric("metric2150_reborn", "measures:\n  total: { sum: amount, unit: EUR }");
        applied(yaml, 1L);
        applied(yaml, 1L);
        assertThat(compiler.delete(1L, "metric2150_reborn", null)).isInstanceOf(MetricDelete.Deleted.class);

        applied(yaml, 1L);

        assertThat(store.find(1L, "metric2150_reborn")).hasValueSatisfying(s -> assertThat(s.definitionVersion()).isEqualTo(3));
        assertThat(comment("metric2150_reborn")).isEqualTo("lumnik metric v3");
        assertThat(versions("metric2150_reborn")).containsExactly(1, 2, 3);
        assertThat(read(1L, "SELECT total::text FROM connector.\"metric_metric2150_reborn\"")).containsExactly(List.of("10"));
    }

    /** The definition row is written after the DDL: when it fails, the new view goes back with the row. */
    @Test
    void aFailureAfterTheDdlRollsEverythingBack() throws Exception {
        rows(1, "('O1', 'open', 10, 'retail', '2026-07-01')");
        String v1 = metric("metric2150_late", "measures:\n  total: { sum: amount, unit: EUR }");
        applied(v1, 1L);
        sql("INSERT INTO core.metric_definition (name, version, citation) VALUES ('metric2150_late', 2, '{}')");
        String v2 = metric("metric2150_late", "measures:\n  total: { sum: amount, unit: EUR }\n  n: { count: rows }");

        // the definition insert, which runs after the DDL, is what fails
        assertThatThrownBy(() -> compiler.apply(parser.parse(v2), v2, null, 1L))
            .hasMessageContaining("MetricViewCompiler.compileOn definition")
            .satisfies(e -> assertThat(Jdbc.sqlStateOf(e)).isEqualTo("23505"));

        assertThat(store.find(1L, "metric2150_late")).hasValueSatisfying(s -> {
            assertThat(s.yaml()).isEqualTo(v1);
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(comment("metric2150_late")).isEqualTo("lumnik metric v1");
        try (Connection c = adminDs.getConnection()) {
            assertThat(Jdbc.query(c, "columns", "SELECT attname FROM pg_catalog.pg_attribute WHERE attrelid = "
                + "to_regclass(?) AND attnum > 0 ORDER BY attnum", ps -> ps.setString(1,
                MetricCompiler.viewName("metric2150_late")), rs -> rs.getString(1))).containsExactly("total", "_disputed");
        }
        assertThat(read(1L, "SELECT total::text FROM connector.\"metric_metric2150_late\"")).containsExactly(List.of("10"));
    }

    /**
     * A re-apply moving a metric from one entity to another holds both entities' locks: an entity event on the one
     * it leaves (exclusive) is waited for, so that event never sees the metric move behind its lock.
     */
    @Test
    void aMovedMetricWaitsForTheEntityItLeaves() throws Exception {
        entity(other("AcmeOther2150"));
        applied(metric("metric2150_moved", "measures:\n  n: { count: rows }"), 1L);
        String moved = metric("metric2150_moved", "AcmeOther2150", "measures:\n  n: { count: rows }");

        AtomicReference<CompletableFuture<MetricApplyResult>> apply = new AtomicReference<>();
        Jdbc.transaction(adminDs, "MetricApplyIT.holder", c -> {
            EntityDefinitionLock.exclusive(c, ENTITY);
            apply.set(CompletableFuture.supplyAsync(() -> compiler.apply(parser.parse(moved), moved, null, 1L),
                TestThreads.OWN));
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(ENTITY), 1);
            return null;
        });
        assertThat(apply.get().get(30, TimeUnit.SECONDS)).isInstanceOf(MetricApplyResult.Applied.class);
        assertThat(store.find(1L, "metric2150_moved")).hasValueSatisfying(s -> assertThat(s.entity()).isEqualTo("AcmeOther2150"));
    }

    /**
     * An apply that read the row over one entity, then waited on its lock while the row moved to another, starts
     * over: its second attempt holds both entities, the one it applies over and the one the row moved to (it waits
     * on the second only after taking the first, in name order), and applies.
     */
    @Test
    void aMetricMovedWhileWaitingIsAppliedOnTheNextAttempt() throws Exception {
        entity(other("AcmeOther2150"));
        String yaml = metric("metric2150_raced", "measures:\n  n: { count: rows }");
        applied(yaml, 1L);

        CompletableFuture<MetricApplyResult> apply;
        try (Connection orderLock = holding(ENTITY); Connection otherLock = holding("AcmeOther2150")) {
            apply = CompletableFuture.supplyAsync(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L),
                TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(ENTITY), 1);
            moveAndCommit(orderLock, "metric2150_raced", "AcmeOther2150");
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key("AcmeOther2150"), 1);
            otherLock.commit();
        }

        assertThat(apply.get(30, TimeUnit.SECONDS)).isInstanceOf(MetricApplyResult.Applied.class);
        assertThat(store.find(1L, "metric2150_raced")).hasValueSatisfying(s -> {
            assertThat(s.entity()).isEqualTo(ENTITY);
            assertThat(s.definitionVersion()).isEqualTo(2);
        });
        assertThat(comment("metric2150_raced")).isEqualTo("lumnik metric v2");
    }

    /** A row that moves again under each of the apply's three attempts refuses the apply, to be retried, and changes nothing. */
    @Test
    void aMetricThatKeepsMovingIsRefusedForARetry() throws Exception {
        entity(other("AcmeOther2150"));
        entity(other("AcmeFused2150"));
        String yaml = metric("metric2150_raced", "measures:\n  n: { count: rows }");
        applied(yaml, 1L);

        CompletableFuture<MetricApplyResult> apply;
        try (Connection orderLock = holding(ENTITY); Connection otherLock = holding("AcmeOther2150");
             Connection fusedLock = holding("AcmeFused2150")) {
            apply = CompletableFuture.supplyAsync(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L),
                TestThreads.OWN);
            // each attempt waits on the entity the row moved to last, and finds it moved again
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(ENTITY), 1);
            moveAndCommit(orderLock, "metric2150_raced", "AcmeOther2150");
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key("AcmeOther2150"), 1);
            moveAndCommit(otherLock, "metric2150_raced", "AcmeFused2150");
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key("AcmeFused2150"), 1);
            moveAndCommit(fusedLock, "metric2150_raced", "AcmeOther2150");
        }

        assertThatThrownBy(() -> apply.get(30, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class)
            .hasRootCauseMessage("metric metric2150_raced changed while applying; retry");
        assertThat(store.find(1L, "metric2150_raced")).hasValueSatisfying(s -> {
            assertThat(s.entity()).isEqualTo("AcmeOther2150");
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(comment("metric2150_raced")).isEqualTo("lumnik metric v1");
    }

    /**
     * Two fresh applies of one name over one entity, both past their first read before either takes a lock: the one
     * that finds the row the other wrote holds its entity already, so it continues, as v2, instead of a retry.
     */
    @Test
    void twoConcurrentFreshAppliesAreV1AndV2() throws Exception {
        String yaml = metric("metric2150_twins", "measures:\n  n: { count: rows }");
        List<CompletableFuture<MetricApplyResult>> applies = new ArrayList<>();
        Jdbc.transaction(adminDs, "MetricApplyIT.gate", c -> {
            EntityDefinitionLock.exclusive(c, ENTITY);
            for (int i = 0; i < 2; i++)
                applies.add(CompletableFuture.supplyAsync(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L),
                    TestThreads.OWN));
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(ENTITY), 2);
            return null;
        });

        for (CompletableFuture<MetricApplyResult> a : applies)
            assertThat(a.get(30, TimeUnit.SECONDS)).isInstanceOf(MetricApplyResult.Applied.class);
        assertThat(versions("metric2150_twins")).containsExactly(1, 2);
        assertThat(store.find(1L, "metric2150_twins")).hasValueSatisfying(s -> assertThat(s.definitionVersion()).isEqualTo(2));
    }

    /**
     * A name's history outlives its delete and its owner, but stays its owner's: another tenant applying the name
     * continues the count, so the versions never collide, and reads only its own definitions.
     */
    @Test
    void definitionsKeepTheirOwner() throws Exception {
        String yaml = metric("metric2150_owned", "measures:\n  n: { count: rows }");
        applied(yaml, 1L);
        assertThat(store.definition(1L, "metric2150_owned", 1)).hasValueSatisfying(d -> assertThat(d).contains("Orders"));
        assertThat(store.definition(2L, "metric2150_owned", 1)).isEmpty();

        assertThat(compiler.delete(1L, "metric2150_owned", null)).isInstanceOf(MetricDelete.Deleted.class);
        applied(yaml, 2L);

        assertThat(store.find(2L, "metric2150_owned")).hasValueSatisfying(s -> assertThat(s.definitionVersion()).isEqualTo(2));
        assertThat(store.definition(2L, "metric2150_owned", 2)).isPresent();
        assertThat(store.definition(2L, "metric2150_owned", 1)).isEmpty();
        assertThat(store.definition(1L, "metric2150_owned", 1)).isEmpty();
        assertThat(store.definition(1L, "metric2150_owned", 2)).isEmpty();
        assertThat(Jdbc.query(adminDs, "owners", "SELECT version || ':' || owner_tenant_id FROM core.metric_definition "
            + "WHERE name = 'metric2150_owned' ORDER BY version", ps -> {}, rs -> rs.getString(1)))
            .containsExactly("1:1", "2:2");
    }

    /** The Java API asks what the parser asks: a name, an entity and a scope never null, blank or padded. */
    @ParameterizedTest
    @CsvSource(nullValues = "NULL", value = {
        "NULL,AcmeOrder2150,desk,metadata.name", "'',AcmeOrder2150,desk,metadata.name",
        "'   ',AcmeOrder2150,desk,metadata.name", "' metric2150_pad ',AcmeOrder2150,desk,metadata.name",
        "metric2150_pad,NULL,desk,spec.source.entity", "metric2150_pad,'',desk,spec.source.entity",
        "metric2150_pad,'   ',desk,spec.source.entity", "metric2150_pad,' AcmeOrder2150 ',desk,spec.source.entity",
        "metric2150_pad,AcmeOrder2150,NULL,spec.scope", "metric2150_pad,AcmeOrder2150,'',spec.scope",
        "metric2150_pad,AcmeOrder2150,'   ',spec.scope", "metric2150_pad,AcmeOrder2150,' desk ',spec.scope"})
    void applyRefusesANullBlankOrPaddedIdentifier(String name, String entity, String scope, String field) {
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("n", new Measure.CountRows());

        assertThatThrownBy(() -> compiler.apply(
                new MetricManifest(name, scope, "Orders", null, entity, List.of(), List.of(), null, measures),
                "yaml", null, 1L))
            .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith(field);
        assertThat(store.find(1L, "metric2150_pad")).isEmpty();
    }

    /** An index or a sequence takes the view's name in the schema: the apply says so, before any DDL, and changes nothing. */
    @ParameterizedTest
    @CsvSource({"taken2150i,'CREATE INDEX metric_taken2150i ON connector.t_taken2150 (id)','DROP TABLE connector.t_taken2150',index",
        "taken2150s,'CREATE SEQUENCE connector.metric_taken2150s','DROP SEQUENCE connector.metric_taken2150s',sequence"})
    void applyRefusesAMetricNameTakenByAnIndexOrASequence(String name, String create, String drop, String kind) {
        sql("CREATE TABLE connector.t_taken2150 (id int)");
        sql(create);
        try {
            String yaml = metric(name, "measures:\n  n: { count: rows }");
            assertThatThrownBy(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("metadata.name: connector.metric_" + name + " is already taken by a " + kind
                    + "; choose another metric name");
            assertThat(store.find(1L, name)).isEmpty();
            assertThat(Jdbc.exists(adminDs, "defs", "SELECT 1 FROM core.metric_definition WHERE name = ?",
                ps -> ps.setString(1, name))).isFalse();
        } finally {
            sql(drop);
            sql("DROP TABLE IF EXISTS connector.t_taken2150");
        }
    }

    /** A reporting view made by hand under the metric's name is not the metric's: refused, and still there. */
    @Test
    void applyRefusesAViewNotMadeByAMetric() {
        sql("CREATE VIEW connector.metric_handmade2150 AS SELECT 1 AS one");
        try {
            String yaml = metric("handmade2150", "measures:\n  n: { count: rows }");
            assertThatThrownBy(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("metadata.name: connector.metric_handmade2150 is already taken by a view"
                    + "; choose another metric name");
            assertThat(Jdbc.exists(adminDs, "view", "SELECT 1 FROM pg_catalog.pg_class WHERE oid = "
                + "to_regclass('connector.metric_handmade2150') AND relkind = 'v'", ps -> { })).isTrue();
            assertThat(store.find(1L, "handmade2150")).isEmpty();
        } finally {
            sql("DROP VIEW IF EXISTS connector.metric_handmade2150");
        }
    }

    /** CREATE VIEW creates a row type of the same name: a standalone type holding it is refused cleanly. */
    @Test
    void applyRefusesAMetricNameTakenByAType() {
        sql("CREATE TYPE connector.metric_typed2150 AS ENUM ('a')");
        try {
            String yaml = metric("typed2150", "measures:\n  n: { count: rows }");
            assertThatThrownBy(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("metadata.name: connector.metric_typed2150 is already taken by a type"
                    + "; choose another metric name");
            assertThat(store.find(1L, "typed2150")).isEmpty();
        } finally {
            sql("DROP TYPE IF EXISTS connector.metric_typed2150");
        }
    }

    @Test
    void anEntityOfAnotherTenantIsNotFound() {
        sql("UPDATE connector.entity_manifest SET owner_tenant_id = 1 WHERE name = 'acmeorder2150'");
        String yaml = metric("metric2150_foreign", "measures:\n  n: { count: rows }");
        assertThatThrownBy(() -> compiler.apply(parser.parse(yaml), yaml, null, 2L))
            .isInstanceOf(NotFoundException.class).hasMessageContaining(ENTITY);
        assertThat(store.find(2L, "metric2150_foreign")).isEmpty();
        assertThat(viewExists("metric2150_foreign")).isFalse();
    }

    @Test
    void reapplyBumpsDefinitionVersion() {
        applied(metric("metric2150_again", "measures:\n  n: { count: rows }"), 1L);
        applied(metric("metric2150_again", "measures:\n  n: { count: rows }\n  total: { sum: amount, unit: EUR }"), 1L);

        assertThat(store.find(1L, "metric2150_again")).hasValueSatisfying(s -> {
            assertThat(s.definitionVersion()).isEqualTo(2);
            assertThat(s.yaml()).contains("total");
        });
        assertThat(comment("metric2150_again")).isEqualTo("lumnik metric v2");
        assertThat(Jdbc.query(adminDs, "definitions", "SELECT version, citation->'measures'->-1->>'column' "
                + "FROM core.metric_definition WHERE name = 'metric2150_again' ORDER BY version", ps -> {},
            rs -> rs.getInt(1) + ":" + rs.getString(2))).containsExactly("1:n", "2:total");
    }

    @Test
    void theCitationHoldsTheTitleUnitsAndDefinitions() {
        applied(metric("metric2150_cited", """
            where: [status=open]
            by: [segment]
            measures:
              total: { sum: amount, unit: EUR }"""), 1L);

        assertThat(Jdbc.queryOne(adminDs, "citation", "SELECT citation::text FROM core.metric_definition "
            + "WHERE name = 'metric2150_cited' AND version = 1", ps -> {}, rs -> rs.getString(1)))
            .contains("{\"title\": \"Orders\", \"grouped\": true, \"measures\": [{\"unit\": \"EUR\", "
                + "\"column\": \"total\", \"definition\": \"sum(amount) where status=open, by segment\", "
                + "\"expression\": \"sum(amount)\"}]}");
    }

    @Test
    void failedTypeCheckRollsTheRowBack() {
        String yaml = metric("metric2150_text", "measures:\n  total: { sum: status, unit: EUR }");
        assertThatThrownBy(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("status is text in " + ENTITY);

        assertThat(store.find(1L, "metric2150_text")).isEmpty();
        assertThat(viewExists("metric2150_text")).isFalse();
        assertThat(definitions("metric2150_text")).isZero();
    }

    @Test
    void failedReapplyKeepsThePreviousEverything() {
        rows(1, "('O1', 'open', 10, 'retail', '2026-07-01')");
        String v1 = metric("metric2150_keep", "measures:\n  total: { sum: amount, unit: EUR }");
        applied(v1, 1L);
        String v2 = metric("metric2150_keep", "measures:\n  total: { sum: status, unit: EUR }");

        assertThatThrownBy(() -> compiler.apply(parser.parse(v2), v2, null, 1L))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(read(1L, "SELECT total::text FROM connector.\"metric_metric2150_keep\"")).containsExactly(List.of("10"));
        assertThat(store.find(1L, "metric2150_keep")).hasValueSatisfying(s -> {
            assertThat(s.yaml()).isEqualTo(v1);
            assertThat(s.definitionVersion()).isEqualTo(1);
        });
        assertThat(comment("metric2150_keep")).isEqualTo("lumnik metric v1");
        assertThat(definitions("metric2150_keep")).isEqualTo(1);
    }

    /**
     * A session left with {@code standard_conforming_strings = off}: under it a backslash before a quote would end
     * the literal, and the rest of the filter would run as SQL. {@code compileOn} pins it on in its own transaction,
     * so the filter keeps exactly the rows whose status holds the text as written, and the canary survives.
     */
    @Test
    void standardConformingStringsOffCannotChangeALiteral() throws Exception {
        String payload = "a\\'; DROP VIEW " + CANARY + "; --";
        sql("CREATE VIEW " + CANARY + " AS SELECT 1 AS one");
        rows(1, "('O1', " + standard(payload) + ", 10, 'retail', '2026-07-01')",
            "('O2', " + standard("a'; DROP VIEW " + CANARY + "; --") + ", 20, 'retail', '2026-07-01')",
            "('O3', 'open', 40, 'retail', '2026-07-01')");
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("total", new Measure.Aggregate("sum", new MetricExpr.Column("amount"), "EUR"));
        MetricManifest m = new MetricManifest("metric2150_scs", "desk", "Orders", null, ENTITY,
            List.of(new ViewFilter("status", "~", payload)), List.of(), null, measures);

        try (Connection c = adminDs.getConnection()) {
            try (Statement st = c.createStatement()) {
                st.execute("SET standard_conforming_strings = off");
            }
            try {
                Jdbc.transaction(c, "MetricApplyIT.scs", tx -> {
                    Validated v = MetricValidator.validate(m, compiler.columnsOf(tx, 1L, ENTITY));
                    compiler.compileOn(tx, v, 1);
                    return null;
                });
            } finally {
                try (Statement st = c.createStatement()) {
                    st.execute("RESET standard_conforming_strings");
                }
            }
        }

        assertThat(read(1L, "SELECT total::text FROM connector.\"metric_metric2150_scs\"")).containsExactly(List.of("10"));
        assertThat(Jdbc.exists(adminDs, "canary", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, CANARY))).isTrue();
    }

    @Test
    void compileOnRefusesAConnectionOutsideATransaction() throws Exception {
        LinkedHashMap<String, Measure> measures = new LinkedHashMap<>();
        measures.put("n", new Measure.CountRows());
        MetricManifest m = new MetricManifest("metric2150_auto", "desk", "Orders", null, ENTITY,
            List.of(), List.of(), null, measures);
        try (Connection c = adminDs.getConnection()) {
            Validated v = MetricValidator.validate(m, compiler.columnsOf(c, 1L, ENTITY));
            assertThatThrownBy(() -> compiler.compileOn(c, v, 1)).isInstanceOf(IllegalStateException.class);
        }
        assertThat(viewExists("metric2150_auto")).isFalse();
    }

    @Test
    void deleteDropsViewAndRowKeepsDefinitions() {
        applied(metric("metric2150_gone", "measures:\n  n: { count: rows }"), 1L);

        assertThat(compiler.delete(2L, "metric2150_gone", null)).isInstanceOf(MetricDelete.Absent.class);
        assertThat(viewExists("metric2150_gone")).isTrue();

        assertThat(compiler.delete(1L, "metric2150_gone", null)).isInstanceOf(MetricDelete.Deleted.class);
        assertThat(viewExists("metric2150_gone")).isFalse();
        assertThat(store.find(1L, "metric2150_gone")).isEmpty();
        assertThat(definitions("metric2150_gone")).isEqualTo(1);
        assertThat(compiler.delete(1L, "metric2150_gone", null)).isInstanceOf(MetricDelete.Absent.class);
    }

    /**
     * A delete that read the row over one entity, then waited on its lock while the row moved to another, starts over
     * from the row as it now is, waits on the entity it moved to, and deletes it: never a false that a door would
     * answer as a 404 for a metric that is there.
     */
    @Test
    void aMetricMovedWhileWaitingIsDeletedOnTheNextAttempt() throws Exception {
        entity(other("AcmeOther2150"));
        applied(metric("metric2150_raced", "measures:\n  n: { count: rows }"), 1L);

        CompletableFuture<MetricDelete> delete;
        try (Connection orderLock = holding(ENTITY); Connection otherLock = holding("AcmeOther2150")) {
            delete = CompletableFuture.supplyAsync(() -> compiler.delete(1L, "metric2150_raced", null),
                TestThreads.OWN);
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key(ENTITY), 1);
            moveAndCommit(orderLock, "metric2150_raced", "AcmeOther2150");
            LockWaits.awaitAdvisoryWaiters(adminDs, EntityDefinitionLock.key("AcmeOther2150"), 1);
            otherLock.commit();
        }

        assertThat(delete.get(30, TimeUnit.SECONDS)).isInstanceOf(MetricDelete.Deleted.class);
        assertThat(store.find(1L, "metric2150_raced")).isEmpty();
        assertThat(viewExists("metric2150_raced")).isFalse();
        assertThat(definitions("metric2150_raced")).isEqualTo(1);
    }

    /** A name is never stripped: blank or padded, it finds nothing and deletes nothing. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", " metric2150_pad "})
    void aBlankOrPaddedNameFindsAndDeletesNothing(String name) {
        applied(metric("metric2150_pad", "measures:\n  n: { count: rows }"), 1L);

        assertThat(store.find(1L, name)).isEmpty();
        assertThat(compiler.delete(1L, name, null)).isInstanceOf(MetricDelete.Absent.class);
        assertThat(viewExists("metric2150_pad")).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", " AcmeOrder2150 "})
    void aBlankOrPaddedEntityIsNotFound(String entity) throws Exception {
        try (Connection c = adminDs.getConnection()) {
            assertThatThrownBy(() -> compiler.columnsOf(c, 1L, entity)).isInstanceOf(NotFoundException.class);
        }
    }

    @Test
    void theStoreListsByOwnerAndScopeAndMarksStatus() throws Exception {
        applied(metric("metric2150_listed", "measures:\n  n: { count: rows }"), 1L);

        assertThat(store.list(1L, Optional.empty())).extracting(l -> l.metric().name())
            .contains("metric2150_listed");
        assertThat(store.list(1L, Optional.of(Set.of("desk")))).extracting(l -> l.metric().name())
            .contains("metric2150_listed");
        assertThat(store.list(1L, Optional.of(Set.of("other")))).extracting(l -> l.metric().name())
            .doesNotContain("metric2150_listed");
        assertThat(store.list(2L, Optional.empty())).extracting(l -> l.metric().name())
            .doesNotContain("metric2150_listed");

        try (Connection c = adminDs.getConnection()) {
            assertThat(store.overEntity(c, "acmeorder2150")).extracting(StoredMetric::name)
                .containsExactly("metric2150_listed");
            store.markInvalid(c, "metric2150_listed", "entity deleted");
            assertThat(store.find(1L, "metric2150_listed")).hasValueSatisfying(s -> {
                assertThat(s.status()).isEqualTo("invalid");
                assertThat(s.invalidReason()).isEqualTo("entity deleted");
                assertThat(s.definitionVersion()).isEqualTo(1);
            });
            store.markValid(c, "metric2150_listed", 2);
            assertThat(store.find(1L, "metric2150_listed")).hasValueSatisfying(s -> {
                assertThat(s.status()).isEqualTo("valid");
                assertThat(s.invalidReason()).isNull();
                assertThat(s.definitionVersion()).isEqualTo(2);
            });
        }
    }

    /** Two sources disagree on {@code amount} for O1: a metric reading it counts the row, one reading the key does not. */
    @Test
    void disputedCountsRowsWhoseMeasuredColumnIsInDispute() throws Exception {
        EntitySourceTableFixture.create(adminDs, SECOND, "v_acmefused2150", "order_no", "amount numeric");
        rows(1, "('O1', 'open', 10, 'retail', '2026-07-01')", "('O2', 'open', 20, 'retail', '2026-07-01')");
        sql("INSERT INTO connector." + SECOND + " (tenant_id, order_no, amount) VALUES (1, 'O1', 12), (1, 'O2', 20)");
        entity("""
            kind: Entity
            name: AcmeFused2150
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_metric2150
                map: { order_no: order_no, amount: amount }
              - table: t_metric2150_b
                map: { order_no: order_no, amount: amount }
            """);
        applied(metric("metric2150_disputed", "AcmeFused2150", "measures:\n  total: { sum: amount, unit: EUR }"), 1L);
        applied(metric("metric2150_keys", "AcmeFused2150", "measures:\n  orders: { count: order_no }"), 1L);

        assertThat(read(1L, "SELECT \"_disputed\"::text FROM connector.\"metric_metric2150_disputed\""))
            .containsExactly(List.of("1"));
        assertThat(read(1L, "SELECT orders::text, \"_disputed\"::text FROM connector.\"metric_metric2150_keys\""))
            .containsExactly(List.of("2", "0"));
    }

    /**
     * Each instant lands on the day and the month a Paris clock reads: across both DST changes, and on 31 July at
     * 22:30 UTC, which is already 1 August in Paris. A zoned, a millisecond-precision zoned, a naive (read as UTC, as
     * the entity view reads it) and a date column; the date is the business date itself.
     */
    @ParameterizedTest
    @CsvSource({
        "at_tz,day,2026-03-29:2|2026-08-01:1|2026-10-25:2",
        "at_ms,day,2026-03-29:2|2026-08-01:1|2026-10-25:2",
        "at_naive,day,2026-03-29:2|2026-08-01:1|2026-10-25:2",
        "on_day,day,2026-03-29:2|2026-08-01:1|2026-10-25:2",
        "at_tz,month,2026-03-01:2|2026-08-01:1|2026-10-01:2",
        "at_ms,month,2026-03-01:2|2026-08-01:1|2026-10-01:2",
        "at_naive,month,2026-03-01:2|2026-08-01:1|2026-10-01:2",
        "on_day,month,2026-03-01:2|2026-08-01:1|2026-10-01:2"})
    void grainFilesRowsByZoneAcrossDst(String column, String grain, String expected) throws Exception {
        EntitySourceTableFixture.create(adminDs, DST, "v_acmedst2150", "order_no", "at_tz timestamptz",
            "at_ms timestamptz(3)", "at_naive timestamp", "on_day date");
        String[][] instants = {{"D1", "2026-03-29T00:30:00Z", "2026-03-29"}, {"D2", "2026-03-29T01:30:00Z", "2026-03-29"},
            {"D3", "2026-10-25T00:30:00Z", "2026-10-25"}, {"D4", "2026-10-25T01:30:00Z", "2026-10-25"},
            {"D5", "2026-07-31T22:30:00Z", "2026-08-01"}};
        for (String[] r : instants)
            sql("INSERT INTO connector." + DST + " (tenant_id, order_no, at_tz, at_ms, at_naive, on_day) VALUES (1, '"
                + r[0] + "', '" + r[1] + "', '" + r[1] + "', ('" + r[1] + "'::timestamptz AT TIME ZONE 'UTC'), '"
                + r[2] + "')");
        entity("""
            kind: Entity
            name: AcmeDst2150
            scopes: [desk]
            zone: Europe/Paris
            match: [order_no]
            sources:
              - table: t_metric2150_dst
                map: { order_no: order_no, at_tz: at_tz, at_ms: at_ms, at_naive: at_naive, on_day: on_day }
            """);
        // What the metric reads: the entity view fuses every timestamp source into a plain timestamptz, its precision
        // and a naive one's missing zone (read as UTC) included. The compiler's typmod and naive branches are its unit
        // test's: no entity view hands them to a metric today.
        try (Connection c = adminDs.getConnection()) {
            assertThat(EntityViewCompiler.viewColumnTypes(c, "AcmeDst2150"))
                .containsEntry("at_tz", "timestamp with time zone").containsEntry("at_ms", "timestamp with time zone")
                .containsEntry("at_naive", "timestamp with time zone").containsEntry("on_day", "date");
        }
        String name = "metric2150_" + column + "_" + grain;
        applied(metric(name, "AcmeDst2150", "by: { " + grain + ": " + column + " }\nmeasures:\n  n: { count: rows }"), 1L);

        List<String> got = read(1L, "SELECT " + quoteIdent(grain) + "::date::text || ':' || n FROM connector."
            + quoteIdent("metric_" + name) + " ORDER BY 1").stream().map(r -> r.get(0)).toList();
        assertThat(String.join("|", got)).isEqualTo(expected);
    }

    /**
     * V103 replayed, its shipped text, over a hub where connector.metric_* already names a table: the migration stops
     * before creating anything, naming the table and the gesture. In one transaction, rolled back.
     */
    @Test
    void v103RefusesARelationThatAlreadyHoldsTheMetricPrefix() throws Exception {
        String script = v103();
        inRollback(st -> {
            st.execute("CREATE TABLE connector.metric_taken2150 (id int)");
            assertThatThrownBy(() -> st.execute(script)).isInstanceOf(SQLException.class)
                .hasMessageContaining("connector.metric_taken2150 already exists")
                .hasMessageContaining("any other: rename or drop it")
                .hasMessageContaining("the prefix metric_ is reserved for metric views (#2150)");
        });
    }

    /** A standalone type (enum, domain, range) holds the prefix too; a table's own row type does not count twice. */
    @Test
    void v103RefusesAStandaloneTypeThatHoldsTheMetricPrefix() throws Exception {
        String script = v103();
        inRollback(st -> {
            st.execute("CREATE TYPE connector.metric_kind2150 AS ENUM ('a')");
            assertThatThrownBy(() -> st.execute(script)).isInstanceOf(SQLException.class)
                .hasMessageContaining("V103: connector.metric_kind2150 already exists");
        });
    }

    /** A hybrid table the ledger records is named with the connector that writes it, and the gesture that moves it. */
    @Test
    void v103NamesTheConnectorThatWritesTheTable() throws Exception {
        String guard = v103Guard();
        inRollback(st -> {
            st.execute("CREATE TABLE connector.metric_rest2150 (id int)");
            st.execute("INSERT INTO connector.hybrid_table (table_schema, table_name) "
                + "VALUES ('connector', 'metric_rest2150')");
            st.execute("INSERT INTO connector.connector (id, tenant_id, name, type_id) VALUES "
                + "('00000000-0000-0000-0000-000000002150', 1, 'orders2150', 'rest-generic')");
            st.execute("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, "
                + "schema_inferred, connector_id) VALUES (1, 'hybrid:connector.metric_rest2150', 'connector', "
                + "'metric_rest2150', '{}', '00000000-0000-0000-0000-000000002150')");
            assertThatThrownBy(() -> st.execute(guard)).isInstanceOf(SQLException.class)
                .hasMessageContaining("connector.metric_rest2150 (written by connector orders2150 of tenant 1)")
                .hasMessageContaining("point that connector's target at another name, apply the connector again and "
                    + "run it, then drop the old table");
        });
    }

    /** An index or a sequence shares the schema's namespace with the views, so one called metric_* stops the migration. */
    @Test
    void v103RefusesAnIndexOrASequenceToo() throws Exception {
        String guard = v103Guard();
        inRollback(st -> {
            st.execute("CREATE TABLE connector.plain2150 (id int)");
            st.execute("CREATE INDEX metric_idx2150 ON connector.plain2150 (id)");
            assertThatThrownBy(() -> st.execute(guard)).isInstanceOf(SQLException.class)
                .hasMessageContaining("connector.metric_idx2150 already exists");
        });
        inRollback(st -> {
            st.execute("CREATE SEQUENCE connector.metric_seq2150");
            assertThatThrownBy(() -> st.execute(guard)).isInstanceOf(SQLException.class)
                .hasMessageContaining("connector.metric_seq2150 already exists");
        });
    }

    // --- materialised (#2156) ---

    /**
     * By a 3 000-character text, a numeric(38,10) source and a Paris month; a real source summed and averaged, a
     * decimal, a date. The entity view reads every number source as numeric, so those are the types a metric sees.
     */
    private static final String MAT_SPEC = """
        by: [label, big, { month: at_tz }]
        measures:
          n:     { count: rows }
          total: { sum: score, unit: pt }
          mean:  { avg: score, unit: pt }
          exact: { sum: big, unit: EUR }
          last:  { max: at_tz }""";

    private void materialisedFixture() throws Exception {
        EntitySourceTableFixture.create(adminDs, MAT, "v_acmemat2156", "order_no", "label", "score real",
            "big numeric(38,10)", "at_tz timestamptz");
        entity("""
            kind: Entity
            name: AcmeMat2156
            scopes: [desk]
            zone: Europe/Paris
            match: [order_no]
            sources:
              - table: t_metric2156_mat
                map: { order_no: order_no, label: label, score: score, big: big, at_tz: at_tz }
            """);
    }

    /** The live view and the published one of the same manifest: the same columns, in the same order, of the same types. */
    @Test
    void a_materialised_published_view_has_the_live_columns_and_types() throws Exception {
        materialisedFixture();
        applied(metric("metric2156_live", MAT_ENTITY, MAT_SPEC), 1L);
        applied(metric("metric2156_mat", MAT_ENTITY, "materialize: true\n" + MAT_SPEC), 1L);

        List<String> live = columns(MetricCompiler.viewName("metric2156_live"));
        assertThat(live).containsExactly("label text", "big numeric", "month timestamp without time zone",
            "n bigint", "total numeric", "mean numeric", "exact numeric", "last timestamp with time zone",
            "_disputed bigint");
        assertThat(columns(MetricCompiler.viewName("metric2156_mat"))).isEqualTo(live);
        assertThat(columns(MetricCompiler.computeViewName("metric2156_mat"))).isEqualTo(live);
        assertThat(comment("metric2156_mat")).isEqualTo("lumnik metric v1");
        assertThat(store.find(1L, "metric2156_mat")).hasValueSatisfying(s -> assertThat(s.status()).isEqualTo("valid"));
        String compute = MetricCompiler.computeViewName("metric2156_mat");
        assertThat(privilege("lumnik_app", compute)).isTrue();
        assertThat(privilege("lumnik_readonly", compute)).as("no reader reaches the compute view").isFalse();
        assertThat(privilege("lumnik_readonly", MetricCompiler.viewName("metric2156_mat"))).isTrue();
        assertThat(Jdbc.queryOne(adminDs, "materialize", "SELECT materialize FROM core.metric_manifest WHERE name = ?",
            ps -> ps.setString(1, "metric2156_mat"), rs -> rs.getBoolean(1))).contains(true);
    }

    /**
     * A generation built by hand from the compute view, as a build does, and made current: the published view reads
     * back what the live view computes, every digit of a real and of a numeric(38,10), a zoned month, a 3 000-character
     * label, a null dimension and a null measure; another tenant's rows in neither.
     */
    @Test
    void a_round_trip_through_points_returns_the_live_values() throws Exception {
        materialisedFixture();
        String longLabel = "x".repeat(3000);
        String insert = "INSERT INTO connector." + MAT + " (tenant_id, order_no, label, score, big, at_tz) VALUES ";
        sql(insert + "(1, 'A', '" + longLabel + "', 0.1234567, 12345678901234567890.0123456789, '2026-03-29T00:30:00Z'), "
            + "(1, 'B', '" + longLabel + "', 1.1, 1.5, '2026-03-29T01:30:00Z'), "
            + "(1, 'C', 'short', NULL, NULL, '2026-07-31T22:30:00Z'), "
            + "(1, 'D', NULL, 3.3, 2, NULL), "
            + "(2, 'E', 'short', 9, 9, '2026-01-01T00:00:00Z')");
        applied(metric("metric2156_live", MAT_ENTITY, MAT_SPEC), 1L);
        applied(metric("metric2156_mat", MAT_ENTITY, "materialize: true\n" + MAT_SPEC), 1L);
        assertThat(read(1L, "SELECT count(*) FROM connector.\"metric_metric2156_mat\"")).as("no current generation yet")
            .containsExactly(List.of("0"));

        long generation = Jdbc.queryOne(adminDs, "generation", "INSERT INTO core.metric_generation (tenant_id, metric, "
            + "metric_id, definition_version, request_seq, watermark, computed_at, points, current) VALUES (1, "
            + "'metric2156_mat', " + MetricBuilds.idOf("metric2156_mat") + ", 1, "
            + "nextval('core.metric_request_seq'), '{}', now(), 0, true) RETURNING id", ps -> {}, rs -> rs.getLong(1))
            .orElseThrow();
        String points = MetricCompiler.pointsInsert(MetricValidator.validate(
            parser.parse(metric("metric2156_mat", MAT_ENTITY, "materialize: true\n" + MAT_SPEC)), columnsOf(MAT_ENTITY)),
            Map.of("label", "text", "big", "bigint"));
        try (Connection c = defaultDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SET LOCAL app.current_tenant = '1'");
            }
            try (var ps = c.prepareStatement(points)) {
                ps.setLong(1, generation);
                ps.setLong(2, 1L);
                assertThat(ps.executeUpdate()).isEqualTo(4);
            }
            c.commit();
        }

        String order = " ORDER BY label, big, month";
        List<List<String>> live = read(1L, "SELECT * FROM connector.\"metric_metric2156_live\"" + order);
        assertThat(live).hasSize(4);
        assertThat(live).anySatisfy(r -> assertThat(r.get(0)).hasSize(3000));
        assertThat(live).anySatisfy(r -> assertThat(r.get(4)).as("a null measure").isNull());
        assertThat(read(1L, "SELECT * FROM connector.\"metric_metric2156_mat\"" + order)).isEqualTo(live);
    }

    /**
     * The encoding of a measure, on values no entity view hands a metric today (it reads every number as numeric): the
     * JSON of a real or a double keeps its shortest exact form, where a cast to numeric first would round it to 6 or 15
     * digits.
     */
    @Test
    void a_measure_is_stored_as_the_json_of_its_own_value() {
        String roundTrip = "SELECT ((jsonb_build_object('m', to_jsonb(x)) ->> 'm')::%1$s = x)::text, "
            + "((jsonb_build_object('m', to_jsonb(x::numeric)) ->> 'm')::%1$s = x)::text FROM (SELECT %2$s AS x) v";
        assertThat(read(1L, roundTrip.formatted("real", "0.1234567::real"))).containsExactly(List.of("true", "false"));
        assertThat(read(1L, roundTrip.formatted("double precision", "(0.1::float8 + 0.2::float8)")))
            .containsExactly(List.of("true", "false"));
        assertThat(read(1L, roundTrip.formatted("numeric", "12345678901234567890.0123456789::numeric(38,10)")))
            .containsExactly(List.of("true", "true"));
    }

    /** Off, its compute view and every stored point go, the live view comes back; on again, both views; deleted, none. */
    @Test
    void delete_and_materialize_false_drop_both_views() {
        String on = metric("metric2156_flip", "materialize: true\nmeasures:\n  n: { count: rows }");
        applied(on, 1L);
        String compute = MetricCompiler.computeViewName("metric2156_flip");
        assertThat(relationExists(compute)).isTrue();
        assertThat(viewExists("metric2156_flip")).isTrue();
        stored("metric2156_flip");

        applied(metric("metric2156_flip", "measures:\n  n: { count: rows }"), 1L);
        assertThat(relationExists(compute)).isFalse();
        assertThat(comment("metric2156_flip")).isEqualTo("lumnik metric v2");
        assertThat(storedRows("metric2156_flip")).as("generations and obligations, every tenant's").isZero();
        rows(1, "('O1', 'open', 10, 'retail', '2026-07-01')");
        assertThat(read(1L, "SELECT n::text FROM connector.\"metric_metric2156_flip\"")).as("live again")
            .containsExactly(List.of("1"));

        applied(on, 1L);
        assertThat(relationExists(compute)).isTrue();
        assertThat(comment("metric2156_flip")).isEqualTo("lumnik metric v3");
        assertThat(compiler.delete(1L, "metric2156_flip", null)).isInstanceOf(MetricDelete.Deleted.class);
        assertThat(relationExists(compute)).isFalse();
        assertThat(viewExists("metric2156_flip")).isFalse();
    }

    /** An apply with materialize writes its universe's obligations in its own transaction; without it, none are kept. */
    @Test
    void apply_with_materialize_writes_the_universe_obligations_in_its_transaction() {
        sql("INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (91563, 't2156apply', "
            + "'Apply', now(), now()) ON CONFLICT (id) DO NOTHING");
        try {
            applied(metric("metric2156_oblig", "materialize: true\nmeasures:\n  n: { count: rows }"), 1L);
            List<Long> owed = Jdbc.query(adminDs, "owed", "SELECT tenant_id FROM core.metric_refresh WHERE metric = ?",
                ps -> ps.setString(1, "metric2156_oblig"), rs -> rs.getLong(1));
            assertThat(owed).isNotEmpty().doesNotContain(DeploymentTenancy.HUBADMIN_TENANT);
            assertThat(Jdbc.queryOne(adminDs, "version", "SELECT definition_version FROM core.metric_refresh "
                + "WHERE metric = ? LIMIT 1", ps -> ps.setString(1, "metric2156_oblig"), rs -> rs.getInt(1))).contains(1);
            assertThat(Jdbc.queryOne(adminDs, "reason", "SELECT reason FROM core.metric_refresh "
                + "WHERE metric = ? LIMIT 1", ps -> ps.setString(1, "metric2156_oblig"), rs -> rs.getString(1)))
                .contains("apply");
            applied(metric("metric2156_oblig", "measures:\n  n: { count: rows }"), 1L);
            assertThat(storedRows("metric2156_oblig")).isZero();
        } finally {
            sql("DELETE FROM identity.tenant WHERE id = 91563");
        }
    }

    /**
     * An apply that fails after {@code requestUniverse} ran leaves no obligation. No natural failure point follows
     * it, so a deferred constraint trigger on the obligations raises at COMMIT: the obligation was written in the
     * apply's transaction (the trigger only fires for a written row) and the commit's failure takes it back with the rest.
     */
    @Test
    void an_apply_that_fails_after_its_obligations_were_written_leaves_none() {
        try {
            // scoped to this test's metric: the run hook may write other obligations while it is open
            sql("CREATE FUNCTION core.metric2156_fail_commit() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'metric2156 commit refused'; END $$");
            sql("CREATE CONSTRAINT TRIGGER metric2156_fail_commit AFTER INSERT ON core.metric_refresh "
                + "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.metric = 'metric2156_late') "
                + "EXECUTE FUNCTION core.metric2156_fail_commit()");
            String yaml = metric("metric2156_late", "materialize: true\nmeasures:\n  n: { count: rows }");
            assertThatThrownBy(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L))
                .hasStackTraceContaining("metric2156 commit refused");
            assertThat(storedRows("metric2156_late")).isZero();
            assertThat(store.find(1L, "metric2156_late")).as("the manifest rolled back too").isEmpty();
        } finally {
            sql("DROP TRIGGER IF EXISTS metric2156_fail_commit ON core.metric_refresh");
            sql("DROP FUNCTION IF EXISTS core.metric2156_fail_commit()");
        }
    }

    /** core is the hub's own, but a table there under a compute view's name is not a view to drop: refused, nothing written. */
    @Test
    void a_relation_under_the_compute_view_name_is_refused() {
        sql("CREATE TABLE core.metric_compute_metric2156_taken (id int)");
        String yaml = metric("metric2156_taken", "materialize: true\nmeasures:\n  n: { count: rows }");
        assertThatThrownBy(() -> compiler.apply(parser.parse(yaml), yaml, null, 1L))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("metadata.name: core.metric_compute_metric2156_taken is already taken by a table; "
                + "choose another metric name");
        assertThat(store.find(1L, "metric2156_taken")).isEmpty();
        assertThat(viewExists("metric2156_taken")).isFalse();
    }

    /** The name and type of each column of {@code relation}, in their order. */
    private List<String> columns(String relation) {
        return Jdbc.query(adminDs, "columns", "SELECT a.attname || ' ' || format_type(a.atttypid, a.atttypmod) "
            + "FROM pg_catalog.pg_attribute a WHERE a.attrelid = to_regclass(?) AND a.attnum > 0 AND NOT a.attisdropped "
            + "ORDER BY a.attnum", ps -> ps.setString(1, relation), rs -> rs.getString(1));
    }

    private boolean privilege(String role, String relation) {
        return Jdbc.queryOne(adminDs, "privilege", "SELECT has_table_privilege(?, ?, 'SELECT')", ps -> {
            ps.setString(1, role);
            ps.setString(2, relation);
        }, rs -> rs.getBoolean(1)).orElseThrow();
    }

    private boolean relationExists(String qualified) {
        return Jdbc.exists(adminDs, "relation", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, qualified));
    }

    private EntityColumns columnsOf(String entity) throws SQLException {
        try (Connection c = adminDs.getConnection()) {
            return compiler.columnsOf(c, 1L, entity);
        }
    }

    /** A generation with a point and an obligation, for two tenants: what a materialised metric keeps. */
    private void stored(String metric) {
        // the apply already owes its universe a build: start from none, so the seeded rows are the whole count
        sql("DELETE FROM core.metric_refresh WHERE metric = '" + metric + "'");
        for (long tenant : List.of(1L, 2L)) {
            sql("WITH g AS (INSERT INTO core.metric_generation (tenant_id, metric, metric_id, definition_version, "
                + "request_seq, watermark, computed_at, points, current) VALUES (" + tenant + ", '" + metric + "', "
                + MetricBuilds.idOf(metric) + ", 1, 1, '{}', now(), "
                + "1, true) RETURNING id) INSERT INTO core.metric_point (generation_id, tenant_id, group_key, measures, "
                + "disputed) SELECT id, " + tenant + ", '{}', '{}', 0 FROM g");
            sql("INSERT INTO core.metric_refresh (tenant_id, metric, request_seq, definition_version, reason, "
                + "requested_at, next_attempt_at) VALUES (" + tenant + ", '" + metric + "', 1, 1, 'apply', now(), now())");
        }
        assertThat(storedRows(metric)).isEqualTo(4);
    }

    private long storedRows(String metric) {
        return Jdbc.queryOne(adminDs, "stored", "SELECT (SELECT count(*) FROM core.metric_generation WHERE metric = ?) "
            + "+ (SELECT count(*) FROM core.metric_refresh WHERE metric = ?)", ps -> {
                ps.setString(1, metric);
                ps.setString(2, metric);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    private interface StatementWork {
        void run(Statement st) throws Exception;
    }

    private void inRollback(StatementWork work) throws Exception {
        try (Connection c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                work.run(st);
            } finally {
                c.rollback();
            }
        }
    }

    private static String v103() throws Exception {
        try (InputStream in = MetricApplyIT.class.getResourceAsStream("/db/migration/core/V103__metric_manifest.sql")) {
            assertThat(in).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** V103's first statement, its prefix guard, as shipped: the rest would create tables this hub already has. */
    private static String v103Guard() throws Exception {
        String script = v103();
        int end = script.indexOf("END $$;") + "END $$;".length();
        return script.substring(script.indexOf("DO $$"), end);
    }

    // --- helpers ---

    private static String metric(String name, String spec) {
        return metric(name, ENTITY, spec);
    }

    private static String metric(String name, String entity, String spec) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: %s
            spec:
              scope: desk
              title: Orders
              source:
                entity: %s
            """.formatted(name, entity) + spec.indent(2);
    }

    /** A second entity over the test's table, to move a metric to. */
    private static String other(String name) {
        return """
            kind: Entity
            name: %s
            scopes: [desk]
            match: [order_no]
            sources:
              - table: t_metric2150
                map: { order_no: order_no, amount: amount }
            """.formatted(name);
    }

    /** A transaction of its own on the admin pool, holding {@code entity}'s definition lock exclusively until it ends. */
    private Connection holding(String entity) throws SQLException {
        Connection c = adminDs.getConnection();
        c.setAutoCommit(false);
        EntityDefinitionLock.exclusive(c, entity);
        return c;
    }

    /** Moves the stored metric to {@code entity} and commits, which releases the lock {@code c} holds. */
    private static void moveAndCommit(Connection c, String metric, String entity) throws SQLException {
        Jdbc.update(c, "MetricApplyIT.move", "UPDATE core.metric_manifest SET entity = ? WHERE name = ?", ps -> {
            ps.setString(1, entity);
            ps.setString(2, metric);
        });
        c.commit();
    }

    private void applied(String yaml, long tenant) {
        assertThat(compiler.apply(parser.parse(yaml), yaml, null, tenant)).isInstanceOf(MetricApplyResult.Applied.class);
    }

    /** Applied from the hub's own tenant, so shared, as EntityFusionRlsIT does: a customer tenant's needs registry rows. */
    private void entity(String yaml) {
        assertThat(entities.apply(new EntityManifestParser().parse(yaml), yaml, null, DeploymentTenancy.HUBADMIN_TENANT))
            .isInstanceOf(ScopeGuardedUpsert.Applied.class);
    }

    private void rows(long tenant, String... values) {
        for (String v : values)
            sql("INSERT INTO connector." + TABLE + " (tenant_id, order_no, status, amount, segment, ordered_on) VALUES ("
                + tenant + ", " + v.substring(1));
    }

    /** {@code s} as a standard string literal: quotes doubled, a backslash itself. */
    private static String standard(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /** Every row, each column as text, read as the Ask reads: the readonly pool, bound to {@code tenant}. */
    private List<List<String>> read(long tenant, String sql) {
        return QuarkusTransaction.requiringNew().call(() -> {
            try (Connection c = readonlyDs.getConnection()) {
                TenantRlsScope.applyTo(c, tenant);
                return Jdbc.query(c, "MetricApplyIT.read", sql, ps -> {}, MetricApplyIT::row);
            }
        });
    }

    private static List<String> row(ResultSet rs) throws Exception {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) row.add(rs.getString(i));
        return row;
    }

    private String comment(String metric) {
        return Jdbc.queryOne(adminDs, "comment", "SELECT obj_description(to_regclass(?), 'pg_class')",
            ps -> ps.setString(1, MetricCompiler.viewName(metric)), rs -> rs.getString(1)).orElse(null);
    }

    private boolean viewExists(String metric) {
        return Jdbc.exists(adminDs, "view", "SELECT 1 WHERE to_regclass(?) IS NOT NULL",
            ps -> ps.setString(1, MetricCompiler.viewName(metric)));
    }

    private List<Integer> versions(String metric) {
        return Jdbc.query(adminDs, "versions", "SELECT version FROM core.metric_definition WHERE name = ? "
            + "ORDER BY version", ps -> ps.setString(1, metric), rs -> rs.getInt(1));
    }

    private long definitions(String metric) {
        return Jdbc.queryOne(adminDs, "definitions", "SELECT count(*) FROM core.metric_definition WHERE name = ?",
            ps -> ps.setString(1, metric), rs -> rs.getLong(1)).orElseThrow();
    }

    private void sql(String s) {
        execSql(adminDs, s);
    }
}

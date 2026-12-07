package io.lumnik.hub.process;

import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.process.RowBaseline.Step;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2287: a row Process takes a silent baseline when it is applied, when its rule changes, when it is enabled again —
 * and the boundary between that baseline and the events: what the baseline read is the starting point, every change
 * after it is evaluated against it, whether its event is processed before or after the flip. The baseline is driven by
 * hand ({@code lumnik.process.baseline.every=off} in {@code %test}), step by step where the order is the point.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class RowBaselineIT {

    private static final String TYPE = "decision.rbl";
    private static final String VIEW = "connector.v_rblorder";
    private static final String TABLE = "connector.t_rbl_orders";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject RowBaseline baseline;
    @Inject SchemaCardStore cards;

    private RowBaseline worker;
    private Duration lease;
    private int pageSize;
    private int pagesAtApply;

    private static final String ENTITY = """
        kind: Entity
        name: RblOrder
        match: [num]
        scopes: [rbl]
        sources:
          - table: t_rbl_orders
            map: { num: num, status: status, amount: amount }
        """;

    private static String process(String table, String when, String message) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: rbl }
            spec:
              scope: %s
              on: { event: data.row.changed, table: %s }
              when: [ "status=ACCEPTEE", "%s" ]
              emit: { type: decision.rbl, message: "%s", key: num }
            """.formatted(TABLE.equals(table) ? "rblraw" : "rbl", table, when, message);
    }

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private long scalar(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    @BeforeEach
    void seed() {
        worker = (RowBaseline) ClientProxy.unwrap(baseline);
        lease = worker.lease;
        pageSize = worker.pageSize;
        pagesAtApply = worker.pagesAtApply;
        exec("DELETE FROM core.process_manifest WHERE name = 'rbl'");
        exec("DELETE FROM core.event_outbox WHERE source = 'it-rbl' OR event_type = '" + TYPE + "'");
        exec("DELETE FROM connector.dynamic_table WHERE mapping_id = 'rbl-orders'");
        exec("DROP VIEW IF EXISTS connector.\"v_rblorder\"");
        exec("DROP TABLE IF EXISTS " + TABLE);
        exec("CREATE TABLE " + TABLE + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
           + "num text, status text, amount numeric)");
        exec("ALTER TABLE " + TABLE + " ENABLE ROW LEVEL SECURITY");
        exec("CREATE POLICY tenant_isolation ON " + TABLE
           + " USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::bigint)");
        exec("GRANT SELECT ON " + TABLE + " TO lumnik_app, lumnik_readonly");
        exec("INSERT INTO connector.dynamic_table (tenant_id, mapping_id, table_schema, table_name, schema_inferred) "
           + "VALUES (1, 'rbl-orders', 'connector', 't_rbl_orders', '{}'::jsonb)");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY)
            .post("/api/entities/apply").then().statusCode(200);
        List<SchemaCard.Column> cols = List.of(new SchemaCard.Column("num", "text", "Order"),
            new SchemaCard.Column("status", "text", "Status"), new SchemaCard.Column("amount", "numeric", "Amount"));
        cards.save(1, "registry", new SchemaCard("rbl", List.of(new SchemaCard.Table(VIEW, "Orders", cols))));
        // the raw table in a scope of its own: the Entity's apply rewrites its scope's card
        cards.save(1, "registry", new SchemaCard("rblraw", List.of(new SchemaCard.Table(TABLE, "Order rows", cols))));
    }

    @AfterEach
    void restore() {
        worker.lease = lease;
        worker.pageSize = pageSize;
        worker.pagesAtApply = pagesAtApply;
    }

    // ── the door ────────────────────────────────────────────────────────────────────────────────────────────────────

    private Response apply(String table, String when, String message) {
        return given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(process(table, when, message)).when().post("/api/processes/apply");
    }

    private JsonPath applied(String table, String when) {
        Response r = apply(table, when, "{num} accepted");
        assertThat(r.statusCode()).as(r.body().asString()).isEqualTo(200);
        return r.jsonPath();
    }

    private void applyOnView() {
        applied(VIEW, "amount>100");
    }

    private String state() {
        return given().header("X-Tenant-Id", "1").when().get("/api/processes").jsonPath()
            .getString("find { it.name == 'rbl' }.state");
    }

    private void enabled(boolean on) {
        given().header("X-Tenant-Id", "1").contentType("application/json").body("{\"enabled\": " + on + "}")
            .when().put("/api/processes/rbl/enabled").then().statusCode(200);
    }

    // ── rows, events, decisions ─────────────────────────────────────────────────────────────────────────────────────

    /** A row written by a run, without its event yet: what the next {@link #event} announces. */
    private void row(String num, String status, String amount, String hash) {
        exec("DELETE FROM " + TABLE + " WHERE num = '" + num + "' AND tenant_id = 1");
        exec("INSERT INTO " + TABLE + " (tenant_id, _row_hash, num, status, amount) VALUES (1, '" + hash + "', '" + num
            + "', '" + status + "', " + amount + ")");
    }

    private void event(String hash) {
        exec("INSERT INTO core.event_outbox (tenant_id, event_type, source, entity, entity_key, payload, occurred_at, created_at) "
           + "VALUES (1, 'data.row.changed', 'it-rbl', '" + TABLE + "', '" + hash + "', '{\"op\":\"update\"}'::jsonb, NOW(), NOW())");
        awaitSwept();
    }

    private void awaitSwept() {
        long max = scalar("SELECT COALESCE(MAX(id), 0) FROM core.event_outbox");
        await().atMost(25, SECONDS).untilAsserted(() ->
            assertThat(scalar("SELECT COALESCE(MAX(last_event_id), 0) FROM core.event_consumer WHERE consumer_name = 'process'"))
                .isGreaterThanOrEqualTo(max));
    }

    private List<String> decisions() {
        return outbox("entity_key");
    }

    /** One column of the decisions emitted, in their order. */
    private List<String> outbox(String column) {
        List<String> out = new ArrayList<>();
        try (Connection c = adminDs.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT " + column + " FROM core.event_outbox WHERE tenant_id = 1 "
                 + "AND event_type = ? ORDER BY id")) {
            ps.setString(1, TYPE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (Exception e) { throw new RuntimeException(e); }
        return out;
    }

    private long subjects() {
        return scalar("SELECT count(*) FROM core.process_row_subject WHERE process_id = '" + rbl() + "'");
    }

    /** The watch's read position, as PostgreSQL writes the array; null when it has none. */
    private String cursor() {
        return watch("baseline_after::text");
    }

    /** One column of the Process's watch, as text. */
    private String watch(String column) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT " + column + " FROM core.process_row_watch WHERE process_id = '"
                 + rbl() + "'")) {
            rs.next();
            return rs.getString(1);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private long parked() {
        return scalar("SELECT count(*) FROM core.process_row_parked WHERE process_id = '" + rbl() + "'");
    }

    private UUID rbl() {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT id FROM core.process_manifest WHERE tenant_id = 1 AND name = 'rbl'")) {
            rs.next();
            return rs.getObject(1, UUID.class);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    /** The Process's baseline, claimed and started: the order the test drives it in is the point. */
    private RowBaseline.Run started() {
        RowBaseline.Claim claim = worker.claim(rbl()).orElseThrow();
        return worker.start(claim);
    }

    private void pagesDone(RowBaseline.Run run) {
        Step s;
        do { s = worker.page(run); } while (s == Step.MORE);
        assertThat(s).isEqualTo(Step.DONE);
    }

    private void finish(RowBaseline.Run run) {
        assertThat(finishing(run)).isEqualTo(Step.DONE);
    }

    /** The drain to its end, then the flip when the drain got there: the last step. */
    private Step finishing(RowBaseline.Run run) {
        Step s;
        do { s = worker.drain(run); } while (s == Step.MORE);
        return s == Step.DONE ? worker.flip(run) : s;
    }

    // ── what is true at the baseline is the starting point ──────────────────────────────────────────────────────────

    @Test
    void rowsInsideAtApplyDecideNothingWhenTheyStayInside() {
        row("O-1", "ACCEPTEE", "500", "h1");
        applyOnView();
        assertThat(state()).isEqualTo("baselining");
        worker.runFor(rbl());
        assertThat(state()).isEqualTo("observing");

        row("O-1", "ACCEPTEE", "600", "h2");
        event("h2");
        assertThat(decisions()).isEmpty();
    }

    /** #2287 review: a small table is read before the apply answers — a run right after it is evaluated. */
    @Test
    void aSmallTableIsObservingWhenTheApplyAnswers() {
        worker.pagesAtApply = 10;
        row("O-1", "LIVREE", "500", "h1");
        applyOnView();
        assertThat(state()).isEqualTo("observing");
        row("O-1", "ACCEPTEE", "500", "h2");
        event("h2");
        assertThat(decisions()).containsExactly("O-1");
    }

    /**
     * …and one that does not fit gives its claim back, keeping what it read (#2292): the worker takes it at once and
     * goes on after the door's last page, never from the start.
     */
    @Test
    void aTableTooLargeForTheDoorIsResumedWhereTheDoorStopped() {
        worker.pagesAtApply = 1;
        worker.pageSize = 1;
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        row("O-3", "ACCEPTEE", "500", "h3");
        applyOnView();
        assertThat(state()).isEqualTo("baselining");
        assertThat(cursor()).isEqualTo("{O-1}");
        RowBaseline.Claim claim = worker.claim(rbl()).orElseThrow();
        assertThat(claim.after()).as("given back: claimable at once, where it stopped").containsExactly("O-1");
        assertThat(subjects()).as("a claim keeps what the door judged").isEqualTo(1);
        RowBaseline.Run run = worker.start(claim);
        assertThat(run.afterKey.values()).containsExactly("O-1");
        pagesDone(run);
        finish(run);
        assertThat(state()).isEqualTo("observing");
        assertThat(subjects()).isEqualTo(3);
        assertThat(cursor()).as("an observing watch holds no read position").isNull();
    }

    /**
     * #2292 code review: an Entity re-applied on another match key changes what every subject of its view is — the
     * read position kept by the door included. Each row Process on it takes a new baseline, from its start.
     */
    @Test
    void anEntityReAppliedOnAnotherMatchKeyStartsItsProcessesBaselinesAgain() {
        worker.pagesAtApply = 1;
        worker.pageSize = 1;
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        applyOnView();
        assertThat(cursor()).isEqualTo("{O-1}");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY.replace("match: [num]", "match: [num, status]"))
            .post("/api/entities/apply").then().statusCode(200);
        assertThat(cursor()).isNull();
        assertThat(subjects()).isZero();
        worker.runFor(rbl());
        assertThat(state()).isEqualTo("observing");
        assertThat(subjects()).isEqualTo(2);
    }

    /** #2292 code review: an Entity deleted, then applied again on another match key, resets its Processes too. */
    @Test
    void anEntityDeletedThenAppliedOnAnotherMatchKeyStartsItsProcessesBaselinesAgain() {
        row("O-1", "ACCEPTEE", "500", "h1");
        applyOnView();
        worker.runFor(rbl());
        assertThat(state()).isEqualTo("observing");
        assertThat(subjects()).isEqualTo(1);
        given().headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .delete("/api/entities/RblOrder").then().statusCode(204);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY.replace("match: [num]", "match: [num, status]"))
            .post("/api/entities/apply").then().statusCode(200);
        assertThat(state()).isEqualTo("baselining");
        assertThat(subjects()).isZero();
    }

    /**
     * #2292 code review: a table made again under its name (its rows numbered from 1 again) is another relation: the
     * claim drops the read position kept from the other one, and the baseline starts over.
     */
    @Test
    void aTableMadeAgainDuringABaselineIsReadFromItsStart() {
        worker.pagesAtApply = 1;
        worker.pageSize = 1;
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        row("O-3", "ACCEPTEE", "500", "h3");
        applied(TABLE, "amount>100");
        assertThat(cursor()).isNotNull();
        event("h3");                               // parked: row 3 of the table that is about to go
        assertThat(parked()).isEqualTo(1);
        exec("DROP TABLE " + TABLE + " CASCADE");   // the Entity's view with it: this Process reads the table
        exec("CREATE TABLE " + TABLE + " (id bigserial PRIMARY KEY, tenant_id bigint NOT NULL, _row_hash text, "
           + "num text, status text, amount numeric)");
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        RowBaseline.Claim claim = worker.claim(rbl()).orElseThrow();
        assertThat(claim.after()).as("another relation: from its start").isNull();
        assertThat(subjects()).isZero();
        assertThat(parked()).as("a row id of the other relation").isZero();
        RowBaseline.Run run = worker.start(claim);
        pagesDone(run);
        finish(run);
        assertThat(subjects()).isEqualTo(2);
    }

    /** #2292 code review: an apply rebuilds the Entity's view — another relation: a baseline on it starts over. */
    @Test
    void anEntityViewRebuiltDuringABaselineIsReadFromItsStart() {
        worker.pagesAtApply = 1;
        worker.pageSize = 1;
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        applyOnView();
        assertThat(cursor()).isEqualTo("{O-1}");
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(DeploymentTenancy.HUBADMIN_TENANT))
            .contentType("application/yaml").body(ENTITY).post("/api/entities/apply").then().statusCode(200);
        assertThat(worker.claim(rbl()).orElseThrow().after()).isNull();
        assertThat(subjects()).isZero();
    }

    /** #2292 code review: a run that fails keeps what its committed pages read; the next claim resumes there. */
    @Test
    void aFailedRunResumesAfterItsLastCommittedPage() {
        worker.pagesAtApply = 1;
        worker.pageSize = 1;
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        applyOnView();
        RowBaseline.Claim claim = worker.claim(rbl()).orElseThrow();
        worker.failed(claim, new IllegalArgumentException("a moment's failure"));
        expireLease();
        assertThat(worker.claim(rbl()).orElseThrow().after()).containsExactly("O-1");
        assertThat(subjects()).isEqualTo(1);
    }

    /** #2292: a table that fills the door's pages exactly is read whole there; the worker reads one empty page. */
    @Test
    void aTableThatFitsExactlyFlipsAfterOneEmptyPage() {
        worker.pagesAtApply = 2;
        worker.pageSize = 1;
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        applyOnView();
        RowBaseline.Claim claim = worker.claim(rbl()).orElseThrow();
        assertThat(claim.after()).containsExactly("O-2");
        RowBaseline.Run run = worker.start(claim);
        assertThat(worker.page(run)).as("nothing after the door's last row").isEqualTo(Step.DONE);
        finish(run);
        assertThat(state()).isEqualTo("observing");
        assertThat(subjects()).isEqualTo(2);
    }

    /** #2292: a table's read position is its last row's id. */
    @Test
    void aTableBaselineResumesAfterItsLastId() {
        worker.pagesAtApply = 1;
        worker.pageSize = 1;
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        applied(TABLE, "amount>100");
        long first = scalar("SELECT id FROM " + TABLE + " WHERE num = 'O-1'");
        RowBaseline.Claim claim = worker.claim(rbl()).orElseThrow();
        assertThat(claim.after()).containsExactly(Long.toString(first));
        assertThat(worker.start(claim).afterId).isEqualTo(first);
    }

    @Test
    void aRowEnteringAfterTheBaselineDecides() {
        row("O-1", "LIVREE", "500", "h1");
        applyOnView();
        worker.runFor(rbl());

        row("O-1", "ACCEPTEE", "500", "h2");
        event("h2");
        assertThat(decisions()).containsExactly("O-1");
    }

    @Test
    void aRowUnknownAtTheBaselineDecidesNothingWhenItBecomesInside() {
        row("O-1", "ACCEPTEE", "NULL", "h1");
        applyOnView();
        worker.runFor(rbl());

        row("O-1", "ACCEPTEE", "500", "h2");
        event("h2");
        assertThat(decisions()).as("never seen outside: no entry").isEmpty();
    }

    // ── the door: what re-baselines, what keeps the state ───────────────────────────────────────────────────────────

    @Test
    void anIdenticalReApplyKeepsTheState() {
        row("O-1", "LIVREE", "500", "h1");
        applyOnView();
        worker.runFor(rbl());
        applyOnView();
        assertThat(state()).isEqualTo("observing");
    }

    @Test
    void aMessageOnlyReApplyKeepsTheState() {
        applyOnView();
        worker.runFor(rbl());
        applied(VIEW, "amount>100");
        assertThat(apply(VIEW, "amount>100", "{num} accepted, again").statusCode()).isEqualTo(200);
        assertThat(state()).isEqualTo("observing");
    }

    @Test
    void anApplyWith15Then15Point0DoesNotRebaseline() {
        applied(VIEW, "amount>15");
        worker.runFor(rbl());
        applied(VIEW, "amount>15.0");
        assertThat(state()).isEqualTo("observing");
    }

    @Test
    void aChangedWhenTakesANewBaseline() {
        applyOnView();
        worker.runFor(rbl());
        applied(VIEW, "amount>1000");
        assertThat(state()).isEqualTo("baselining");
    }

    @Test
    void anEnableTakesANewBaseline() {
        applyOnView();
        worker.runFor(rbl());
        enabled(false);
        assertThat(state()).as("a disable keeps what was seen").isEqualTo("observing");
        enabled(true);
        assertThat(state()).isEqualTo("baselining");
    }

    @Test
    void anApplyOnAKeylessTableWarnsInWords() {
        assertThat(applied(TABLE, "amount>100").getList("warnings", String.class))
            .containsExactly(RowIdentity.NO_KEY_WARNING);
    }

    @Test
    void anApplyOnAKeyedTableOrAnEntityDoesNotWarn() {
        // the key first: an apply on the Entity builds its managed index on this table in the background, and DDL
        // racing it deadlocks
        exec("ALTER TABLE " + TABLE + " ADD COLUMN _source text");
        exec("CREATE UNIQUE INDEX t_rbl_orders_key_1 ON " + TABLE + " (num) WHERE tenant_id = 1 AND _source = 'erp'");
        assertThat(applied(TABLE, "amount>100").getList("warnings", String.class)).doesNotContain(RowIdentity.NO_KEY_WARNING);
        assertThat(applied(VIEW, "amount>100").getList("warnings", String.class)).doesNotContain(RowIdentity.NO_KEY_WARNING);
    }

    @Test
    void theUpgradeSeedBaselinesAnExistingProcess() {
        row("O-1", "ACCEPTEE", "500", "h1");
        applyOnView();
        // as V121 leaves a Process applied before it: baselining, no fingerprint
        exec("UPDATE core.process_row_watch SET phase = 'BASELINING', fingerprint = NULL, baseline_cause = 'upgrade' "
           + "WHERE tenant_id = 1");
        worker.runFor(rbl());
        assertThat(state()).isEqualTo("observing");
        row("O-1", "ACCEPTEE", "600", "h2");
        event("h2");
        assertThat(decisions()).isEmpty();
    }

    // ── the boundary: a change after the baseline's read, whenever its event is processed ──────────────────────────

    @Test
    void aRowReadOutsideThatEntersBeforeTheFlipIsParkedAndDecidesAtTheFlip() {
        row("O-1", "LIVREE", "500", "h1");
        applyOnView();
        RowBaseline.Run run = started();
        pagesDone(run);
        row("O-1", "ACCEPTEE", "500", "h2");
        event("h2");
        assertThat(parked()).isEqualTo(1);
        assertThat(decisions()).isEmpty();

        finish(run);
        assertThat(decisions()).containsExactly("O-1");
        assertThat(parked()).isZero();
    }

    /** #2291: a Process turned off during its baseline is no longer read for, and decides nothing. */
    @Test
    void aProcessDisabledDuringItsBaselineDecidesNothingAtTheFlip() {
        row("O-1", "LIVREE", "500", "h1");
        applyOnView();
        RowBaseline.Run run = started();
        pagesDone(run);
        row("O-1", "ACCEPTEE", "500", "h2");
        event("h2");
        assertThat(parked()).isEqualTo(1);
        enabled(false);

        assertThat(finishing(run)).as("the reading stops: the next enable takes a new baseline").isEqualTo(Step.STALE);
        assertThat(decisions()).isEmpty();
    }

    /** #2291: a re-apply that keeps the baseline (only its message changed) decides the parked subjects with its rule. */
    @Test
    void aReApplyDuringTheBaselineDecidesWithTheStoredRule() {
        row("O-1", "LIVREE", "500", "h1");
        applyOnView();
        RowBaseline.Run run = started();
        pagesDone(run);
        row("O-1", "ACCEPTEE", "500", "h2");
        event("h2");
        assertThat(apply(VIEW, "amount>100", "{num} accepted, re-applied").statusCode()).isEqualTo(200);

        finish(run);
        assertThat(messages()).containsExactly("O-1 accepted, re-applied");
    }

    /** #2291: a table gone is said in words, once; its repeats change nothing on the watch. */
    @Test
    void aBaselineOverATableThatIsGoneSaysSoInWords() {
        applied(TABLE, "amount>100");
        exec("DROP TABLE " + TABLE + " CASCADE");
        worker.runFor(rbl());
        assertThat(reason()).isEqualTo("the table it watches no longer exists");

        expireLease();   // taken again, as at the next lease
        RowBaseline.Claim again = worker.claim(rbl()).orElseThrow();
        Throwable gone = catchThrowable(() -> worker.page(worker.start(again)));
        assertThat(worker.failed(again, (RuntimeException) gone)).as("a table still gone is not said again").isFalse();
        assertThat(worker.failed(again, new IllegalArgumentException("not a database failure")))
            .as("another failure is said anew").isTrue();
        assertThat(reason()).isEqualTo("its starting point could not be read: an internal step failed")
            .doesNotContain("Exception");
    }

    @Test
    void aBaselineOverAnEntityViewThatIsGoneSaysToApplyTheEntity() {
        applyOnView();
        exec("DROP VIEW connector.\"v_rblorder\"");
        worker.runFor(rbl());
        assertThat(reason()).isEqualTo("the Entity view it watches no longer exists — apply the Entity again");
    }

    @Test
    void aDisabledProcessIsNotClaimed() {
        applyOnView();
        enabled(false);
        assertThat(worker.claim(rbl())).isEmpty();
    }

    private void expireLease() {
        exec("UPDATE core.process_row_watch SET leased_until = now() - interval '1 second' WHERE process_id = '" + rbl() + "'");
    }

    private List<String> messages() {
        return outbox("payload->>'message'");
    }

    @Test
    void anEventHeldInTheOutboxUntilAfterTheFlipDecidesTheSame() {
        row("O-1", "LIVREE", "500", "h1");
        applyOnView();
        RowBaseline.Run run = started();
        pagesDone(run);
        row("O-1", "ACCEPTEE", "500", "h2");   // its event comes only once the Process observes
        finish(run);
        event("h2");
        assertThat(decisions()).containsExactly("O-1");
    }

    @Test
    void anEventForARowInsideAtTheBaselineHeldUntilAfterTheFlipDecidesNothing() {
        row("O-1", "ACCEPTEE", "500", "h1");
        applyOnView();
        RowBaseline.Run run = started();
        pagesDone(run);
        row("O-1", "ACCEPTEE", "600", "h2");
        finish(run);
        event("h2");
        assertThat(decisions()).isEmpty();
    }

    @Test
    void baselineTrueThenEventFalseLeavesItOutside() {
        row("O-1", "ACCEPTEE", "500", "h1");
        applyOnView();
        RowBaseline.Run run = started();
        pagesDone(run);
        row("O-1", "LIVREE", "500", "h2");
        event("h2");                               // parked; the baseline wrote INSIDE before it
        finish(run);                               // the replay sees it outside: re-armed
        assertThat(decisions()).isEmpty();

        row("O-1", "ACCEPTEE", "500", "h3");
        event("h3");
        assertThat(decisions()).containsExactly("O-1");
    }

    @Test
    void baselineFalseThenEventTrueDecides() {
        row("O-1", "LIVREE", "500", "h1");
        applyOnView();
        RowBaseline.Run run = started();
        worker.page(run);                          // reads O-1 outside
        row("O-1", "ACCEPTEE", "500", "h2");
        event("h2");                               // parked
        pagesDone(run);
        finish(run);
        assertThat(decisions()).containsExactly("O-1");
    }

    @Test
    void theFlipReplaysOnlyTheTail() {
        worker.pageSize = 2;
        for (int i = 1; i <= 5; i++) row("O-" + i, "LIVREE", "500", "a" + i);
        applyOnView();
        RowBaseline.Run run = started();
        pagesDone(run);
        for (int i = 1; i <= 5; i++) {
            row("O-" + i, "ACCEPTEE", "500", "b" + i);
            event("b" + i);
        }
        assertThat(parked()).isEqualTo(5);
        assertThat(worker.drain(run)).isEqualTo(Step.MORE);    // two replayed, three left, while the Process still parks
        assertThat(parked()).isEqualTo(3);
        row("O-6", "ACCEPTEE", "500", "b6");
        event("b6");                                           // parked meanwhile
        assertThat(parked()).isEqualTo(4);
        finish(run);
        assertThat(decisions()).hasSize(6);
        assertThat(parked()).isZero();
    }

    // ── stale runs: a reset, a resumed claim, a lease kept alive ───────────────────────────────────────────────────

    @Test
    void aResetDuringABaselineMakesTheStaleRunWriteNothing() {
        worker.pageSize = 1;
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "ACCEPTEE", "500", "h2");
        applyOnView();
        RowBaseline.Run run = started();
        assertThat(worker.page(run)).isEqualTo(Step.MORE);
        assertThat(cursor()).isEqualTo("{O-1}");
        applied(VIEW, "amount>1000");             // a new rule: a new baseline, a new token
        assertThat(cursor()).as("a reset erases the read position").isNull();
        assertThat(worker.page(run)).isEqualTo(Step.STALE);
        assertThat(subjects()).isZero();
        assertThat(cursor()).as("a stale page never advances it").isNull();
    }

    @Test
    void aCrashedBaselineIsTakenAgainAfterItsLease() {
        row("O-1", "ACCEPTEE", "500", "h1");
        applyOnView();
        started();                                 // claimed, then « crashed »: never driven
        assertThat(worker.claim(rbl())).as("leased: not claimable").isEmpty();
        exec("UPDATE core.process_row_watch SET leased_until = now() - interval '1 second' WHERE tenant_id = 1");
        worker.runFor(rbl());
        assertThat(state()).isEqualTo("observing");
    }

    @Test
    void aZombieWorkerIsRefusedAfterAResumedClaim() {
        row("O-1", "ACCEPTEE", "500", "h1");
        row("O-2", "LIVREE", "500", "h2");
        applyOnView();
        RowBaseline.Run zombie = started();
        exec("UPDATE core.process_row_watch SET leased_until = now() - interval '1 second' WHERE tenant_id = 1");
        RowBaseline.Run resumed = started();
        pagesDone(resumed);
        finish(resumed);
        long kept = scalar("SELECT count(*) FROM core.process_row_subject WHERE process_id = '" + rbl() + "'");

        assertThat(worker.page(zombie)).isEqualTo(Step.STALE);
        assertThat(worker.flip(zombie)).isEqualTo(Step.STALE);
        assertThat(scalar("SELECT count(*) FROM core.process_row_subject WHERE process_id = '" + rbl() + "'")).isEqualTo(kept);
        assertThat(state()).isEqualTo("observing");
    }

    /** …and a zombie that fails after a resumed claim says nothing on the watch: its failure is no longer the watch's. */
    @Test
    void aZombieThatFailsAfterAResumedClaimWritesNoReason() {
        row("O-1", "ACCEPTEE", "500", "h1");
        applyOnView();
        RowBaseline.Claim zombie = worker.claim(rbl()).orElseThrow();
        exec("UPDATE core.process_row_watch SET leased_until = now() - interval '1 second' WHERE process_id = '" + rbl() + "'");
        RowBaseline.Run resumed = started();
        worker.failed(zombie, new IllegalStateException("the zombie's own failure"));
        assertThat(reason()).as("while the resumed baseline runs").isNull();
        pagesDone(resumed);
        finish(resumed);
        worker.failed(zombie, new IllegalStateException("the zombie's own failure"));
        assertThat(reason()).as("once the Process observes").isNull();
        assertThat(state()).isEqualTo("observing");
    }

    private String reason() {
        return watch("reason");
    }

    @Test
    void aBaselineLongerThanItsLeaseRenewsAndIsNeverReclaimed() throws Exception {
        worker.lease = Duration.ofSeconds(2);
        worker.pageSize = 1;
        for (int i = 1; i <= 4; i++) row("O-" + i, "ACCEPTEE", "500", "r" + i);
        applyOnView();
        RowBaseline.Run run = started();
        Step s;
        do {
            Thread.sleep(1_000);                   // each page within the lease, the whole run longer than it
            assertThat(worker.claim(rbl())).as("renewed: never reclaimed").isEmpty();
            s = worker.page(run);
        } while (s == Step.MORE);
        assertThat(s).isEqualTo(Step.DONE);
        finish(run);
        assertThat(state()).isEqualTo("observing");
        assertThat(scalar("SELECT count(*) FROM core.process_row_subject WHERE process_id = '" + rbl() + "'")).isEqualTo(4);
    }

    @Test
    void aBatchNeverMakesAParkingConsumerWait() throws Exception {
        row("O-1", "ACCEPTEE", "500", "h1");
        applyOnView();
        RowBaseline.Run run = started();
        try (Connection parking = adminDs.getConnection()) {
            parking.setAutoCommit(false);
            try (Statement st = parking.createStatement()) {   // a consumer parking holds the watch FOR KEY SHARE
                st.execute("SELECT 1 FROM core.process_row_watch WHERE tenant_id = 1 FOR KEY SHARE");
                Step s = CompletableFuture.supplyAsync(() -> worker.page(run)).get(10, SECONDS);
                assertThat(s).isIn(Step.MORE, Step.DONE);
            }
            parking.rollback();
        }
    }

    /** #2287 code review: a baseline that cannot be taken says why in the list, and keeps its parked subjects. */
    @Test
    void aFailingBaselineSaysWhy() {
        applied(TABLE, "amount>100");
        exec("DROP VIEW IF EXISTS connector.\"v_rblorder\"");
        exec("DROP TABLE " + TABLE);
        worker.runFor(rbl());
        JsonPath list = given().header("X-Tenant-Id", "1").when().get("/api/processes").jsonPath();
        assertThat(list.getString("find { it.name == 'rbl' }.state")).isEqualTo("baselining");
        assertThat(list.getString("find { it.name == 'rbl' }.reason")).isEqualTo("the table it watches no longer exists");
    }

    @Test
    void aWatchWithNoBaselineToTakeIsNotClaimed() {
        applyOnView();
        worker.runFor(rbl());
        assertThat(worker.claim(rbl())).isEqualTo(Optional.empty());
    }
}

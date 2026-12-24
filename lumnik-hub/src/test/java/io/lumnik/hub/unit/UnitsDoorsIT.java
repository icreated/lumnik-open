package io.lumnik.hub.unit;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.unit.Lookup;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.auth.NoBypassOidcProfile;
import io.lumnik.hub.tenant.DeploymentTenancy;
import io.lumnik.hub.testsupport.TestThreads;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/**
 * #2522: the storage and the doors of kind: Units. One per tenant; NULL is the hub's shared default; a tenant reads its
 * own, else the shared one, else today's. A display has no scope: its doors are the whole tenant's.
 */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class UnitsDoorsIT {

    private static final String SCOPE_REFUSAL = "{\"error\":\"scope not granted\"}";

    @Inject UnitsStore store;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @BeforeEach
    @AfterEach
    void clean() {
        Jdbc.update(adminDs, "UnitsDoorsIT.clean", "DELETE FROM core.units_manifest", ps -> {});
        Jdbc.update(adminDs, "UnitsDoorsIT.clean", "DELETE FROM core.audit_outbox WHERE entity_type = 'Units'", ps -> {});
    }

    private static String units(String name, String display) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Units
            metadata:
              name: %s
            spec:
              display:
            """.formatted(name) + display;
    }

    private static final String US = units("us-office", "    locale: en-US\n    system: us\n    length: mi\n    mass: lb\n");

    private static RequestSpecification caller(String role, String scope, long tenant) {
        Set<String> roles = new HashSet<>(List.of(role, "lm_user"));
        if (scope != null) roles.add("scope:" + scope);
        return given().auth().oauth2(NoBypassOidcProfile.token(roles, null, tenant));
    }

    private static RequestSpecification integrator() {
        return caller("lm_integrator", null, 1L);
    }

    private static RequestSpecification user(long tenant) {
        return caller("lm_user", null, tenant);
    }

    private static Response apply(RequestSpecification as, String yaml) {
        return as.config(YamlBody.CONFIG).contentType("application/yaml").body(yaml).post("/api/units/apply");
    }

    private int auditRows(String name) {
        return Jdbc.queryOne(adminDs, "UnitsDoorsIT.audit", "SELECT count(*) FROM core.audit_outbox WHERE "
            + "entity_type = 'Units' AND entity_key = ?", ps -> ps.setString(1, name), rs -> rs.getInt(1)).orElseThrow();
    }

    @Test
    void appliedThenReadAndReappliedAsANewRevision() {
        long r1 = apply(integrator(), US).then().statusCode(200).body("name", equalTo("us-office"))
            .extract().jsonPath().getLong("revision");
        long r2 = apply(integrator(), US).then().statusCode(200).extract().jsonPath().getLong("revision");
        assertThat(r2).isGreaterThan(r1);
        user(1L).get("/api/units").then().statusCode(200).body("name", equalTo("us-office"))
            .body("locale", equalTo("en-US")).body("system", equalTo("us"))
            .body("units.length", equalTo("mi")).body("units.mass", equalTo("lb"))
            .body("shared", equalTo(false)).body("revision", equalTo((int) r2)).body("appliedAt", containsString("T"));
        assertThat(auditRows("us-office")).isEqualTo(2);
    }

    /**
     * Without any, a tenant reads today's: fr-FR, and no system — every figure in the unit it is stored in, which is not
     * metric (#2527 review). A display that names no system answers none either.
     */
    @Test
    void withoutAnyATenantReadsTodays() {
        user(1L).get("/api/units").then().statusCode(200).body("locale", equalTo("fr-FR"))
            .body("$", not(hasKey("system"))).body("units", anEmptyMap()).body("$", not(hasKey("name")));
        apply(integrator(), units("en-only", "    locale: en-US\n")).then().statusCode(200);
        user(1L).get("/api/units").then().body("locale", equalTo("en-US")).body("$", not(hasKey("system")));
    }

    /** One per tenant: another name replaces it. */
    @Test
    void anotherNameReplacesTheTenantsOwn() {
        apply(integrator(), US).then().statusCode(200);
        apply(integrator(), units("eu-office", "    locale: de-DE\n")).then().statusCode(200);
        user(1L).get("/api/units").then().body("name", equalTo("eu-office")).body("locale", equalTo("de-DE"))
            .body("units", anEmptyMap());
    }

    /** A tenant reads its own, else the hub's shared one; it never reads another tenant's, nor deletes the shared one. */
    @Test
    void aTenantReadsItsOwnElseTheSharedOne() {
        String shared = units("hub-default", "    locale: en-GB\n    system: uk\n");
        store.apply(UnitsManifestParser.INSTANCE.parse(shared), shared, DeploymentTenancy.HUBADMIN_TENANT, null);
        apply(integrator(), US).then().statusCode(200);

        user(1L).get("/api/units").then().body("name", equalTo("us-office")).body("shared", equalTo(false));
        user(2L).get("/api/units").then().body("name", equalTo("hub-default")).body("shared", equalTo(true))
            .body("system", equalTo("uk"));
        caller("lm_integrator", null, 2L).delete("/api/units").then().statusCode(404);
        user(2L).get("/api/units").then().body("name", equalTo("hub-default"));
    }

    /** A tenant's own this hub no longer reads is passed over: the shared one is read, else today's. */
    @Test
    void anOwnDisplayThisHubCannotReadIsPassedOver() {
        String shared = units("hub-default", "    locale: en-GB\n");
        store.apply(UnitsManifestParser.INSTANCE.parse(shared), shared, DeploymentTenancy.HUBADMIN_TENANT, null);
        Jdbc.update(adminDs, "UnitsDoorsIT.unreadable", "INSERT INTO core.units_manifest (name, yaml_text, owner_tenant_id) "
            + "VALUES ('from-elsewhere', 'kind: Units\nspec: { display: { locale: xx } }', 1)", ps -> {});
        user(1L).get("/api/units").then().body("name", equalTo("hub-default")).body("locale", equalTo("en-GB"));
        user(1L).get("/api/bff/v1/me").then().body("display.locale", equalTo("en-GB"));
    }

    /** Deleting its own, a tenant reads the shared one again, or today's. */
    @Test
    void deletingItsOwnFallsBack() {
        apply(integrator(), US).then().statusCode(200);
        integrator().delete("/api/units").then().statusCode(204);
        user(1L).get("/api/units").then().body("locale", equalTo("fr-FR")).body("$", not(hasKey("name")));
        integrator().delete("/api/units").then().statusCode(404);
        assertThat(auditRows("us-office")).isEqualTo(2);
    }

    @Test
    void onlyAnIntegratorAppliesOrDeletes() {
        apply(user(1L), US).then().statusCode(403);
        user(1L).delete("/api/units").then().statusCode(403);
    }

    /** A display is the whole tenant's: a caller bound to a scope is refused its doors, uniformly. */
    @Test
    void aBoundCallerIsRefusedUniformly() {
        apply(caller("lm_integrator", "sales", 1L), US).then().statusCode(403).body(equalTo(SCOPE_REFUSAL));
        caller("lm_user", "sales", 1L).get("/api/units").then().statusCode(403).body(equalTo(SCOPE_REFUSAL));
    }

    @Test
    void aManifestItCannotHonourIsABadRequest() {
        apply(integrator(), units("us-office", "    length: kg\n")).then().statusCode(400)
            .body("error", equalTo("spec.display.length: a unit of a mass, not of a length"));
        apply(integrator(), units("us-office", "    currency: USD\n")).then().statusCode(400)
            .body("error", containsString("spec.display.currency"));
    }

    /** The PWA and lm read the display once, with who is calling: a bound user too. */
    @Test
    void meCarriesTheDisplay() {
        user(1L).get("/api/bff/v1/me").then().statusCode(200).body("display.locale", equalTo("fr-FR"))
            .body("display", not(hasKey("system"))).body("display.units", anEmptyMap());
        apply(integrator(), US).then().statusCode(200);
        caller("lm_user", "sales", 1L).get("/api/bff/v1/me").then().statusCode(200)
            .body("display.locale", equalTo("en-US")).body("display.system", equalTo("us"))
            .body("display.units.length", equalTo("mi"));
    }

    private static String cellar(String units) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Units
            metadata:
              name: cellar
            spec:
              display: { locale: fr-FR }
              units:
            """ + units;
    }

    private static final String TONNEAU = "    tonneau: { is: 900 L, aliases: [tonneaux] }\n";

    /**
     * #2539: a tenant's units, append only. Applied again as they were, or with a new one, they pass; a unit changed, an
     * alias left out, a unit left out, the manifest deleted — each a {@code 409} naming the unit, nothing written.
     */
    @Test
    void aTenantsUnitsAreKeptOnceApplied() {
        apply(integrator(), cellar(TONNEAU)).then().statusCode(200);
        user(1L).get("/api/units").then().statusCode(200).body("defines.tonneau.is", equalTo("900 L"))
            .body("defines.tonneau.aliases", equalTo(List.of("tonneaux")));
        apply(integrator(), cellar(TONNEAU)).then().statusCode(200);
        apply(integrator(), cellar(TONNEAU + "    barrique: { is: 225 L }\n")).then().statusCode(200);
        String kept = ": a unit once applied keeps its name and definition; apply it again as it was";

        apply(integrator(), cellar("    tonneau: { is: 1000 L, aliases: [tonneaux] }\n    barrique: { is: 225 L }\n"))
            .then().statusCode(409).body("error", equalTo("spec.units.tonneau" + kept));
        apply(integrator(), cellar("    tonneau: { is: 0.9 m3 }\n    barrique: { is: 225 L }\n"))
            .then().statusCode(409).body("error", equalTo("spec.units.tonneaux" + kept));
        apply(integrator(), US).then().statusCode(409).body("error", equalTo("spec.units.tonneau" + kept));
        integrator().delete("/api/units").then().statusCode(409).body("error", containsString("units are kept"));
        user(1L).get("/api/units").then().body("defines.barrique.is", equalTo("225 L"));

        // the same quantity written otherwise is the same unit
        apply(integrator(), cellar("    tonneau: { is: 0.9 m3, aliases: [tonneaux] }\n    barrique: { is: 225 L }\n"))
            .then().statusCode(200);
        assertThat(store.vocabulary(1L).lookup("tonneaux")).isInstanceOf(Lookup.Known.class);
        assertThat(store.vocabulary(2L)).isEqualTo(Vocabulary.CATALOGUE);
        assertThat(store.vocabulary(null)).isEqualTo(Vocabulary.CATALOGUE);
    }

    /**
     * A new name the catalogue reads — its unit, an alias, a near miss — is the catalogue's: a 400. One it came to read
     * after the tenant applied it (written here as a hub that read it otherwise would have) is kept, and stays kept.
     */
    @Test
    void aNewNameTheCatalogueReadsIsRefusedOneAppliedBeforeIsKept() {
        apply(integrator(), cellar("    L: { is: 1000 mL }\n")).then().statusCode(400)
            .body("error", equalTo("spec.units.L: a name of the catalogue's L: a tenant unit never takes it"));
        apply(integrator(), cellar("    tonneau: { is: 900 L, aliases: [KG] }\n")).then().statusCode(400)
            .body("error", equalTo("spec.units.tonneau.aliases: a name that reads like kg: a tenant unit never takes it"));
        Jdbc.update(adminDs, "UnitsDoorsIT.older", "INSERT INTO core.units_manifest (name, yaml_text, owner_tenant_id) "
            + "VALUES ('cellar', ?, 1)", ps -> ps.setString(1, cellar("    kg: { is: 2 g }\n")));
        assertThat(store.vocabulary(1L).defines("kg")).isTrue();
        apply(integrator(), cellar("    kg: { is: 2 g }\n" + TONNEAU)).then().statusCode(200);
        apply(integrator(), cellar(TONNEAU)).then().statusCode(409).body("error", containsString("spec.units.kg:"));
    }

    private void stored(String yaml) {
        Jdbc.update(adminDs, "UnitsDoorsIT.stored", "INSERT INTO core.units_manifest (name, yaml_text, owner_tenant_id) "
            + "VALUES ('from-elsewhere', ?, 1)", ps -> ps.setString(1, yaml));
    }

    /**
     * #2544 review: a stored manifest this hub cannot read in full. Its units are what append only keeps, so a write reads
     * them alone: readable — its display not — they are kept as any; unreadable, the hub cannot tell what it would drop,
     * and neither replaces nor deletes the manifest ({@code 409}); none at all, it is replaced or deleted as before.
     */
    @Test
    void aStoredManifestThisHubCannotReadKeepsItsUnits() {
        stored(cellar(TONNEAU).replace("locale: fr-FR", "locale: xx"));   // its display unreadable, its units not
        user(1L).get("/api/units").then().body("locale", equalTo("fr-FR")).body("$", not(hasKey("name")));
        assertThat(store.vocabulary(1L).defines("tonneau")).isTrue();
        apply(integrator(), US).then().statusCode(409).body("error", containsString("spec.units.tonneau:"));
        integrator().delete("/api/units").then().statusCode(409);
        apply(integrator(), cellar(TONNEAU)).then().statusCode(200);   // applied again, read again

        clean();
        String unreadable = "a unit this hub reads otherwise; apply or delete it from a hub that reads it";
        stored(cellar("    tonneau: { is: 900 Lx }\n"));   // its units unreadable
        apply(integrator(), US).then().statusCode(409).body("error", containsString(unreadable));
        apply(integrator(), cellar(TONNEAU)).then().statusCode(409).body("error", containsString(unreadable));
        integrator().delete("/api/units").then().statusCode(409).body("error", containsString(unreadable));
        assertThat(store.vocabulary(1L)).isEqualTo(Vocabulary.CATALOGUE);

        clean();
        stored("kind: Units\nspec: { display: { locale: xx } }");   // no units: nothing to keep
        apply(integrator(), US).then().statusCode(200);
        clean();
        stored("kind: Units\nspec: { display: { locale: xx } }");
        integrator().delete("/api/units").then().statusCode(204);
    }

    /** The shared Units manifest defines no units: an Entity every tenant shares reads the catalogue only. */
    @Test
    void theSharedOneDefinesNoUnits() {
        String shared = cellar(TONNEAU);
        assertThatThrownBy(() -> store.apply(UnitsManifestParser.INSTANCE.parse(shared), shared,
            DeploymentTenancy.HUBADMIN_TENANT, null))
            .isInstanceOf(UnitsStore.Refused.class).hasMessageStartingWith("spec.units: the shared Units manifest");
    }

    /**
     * Two applies never both read the units before either writes: the second waits for the first's turn, then reads
     * what it wrote. Here the first, held open, writes a unit; the second, a display without it, is then refused.
     */
    @Test
    void appliesTakeTurns() throws Exception {
        CompletableFuture<Integer> second;
        try (var c = adminDs.getConnection()) {
            c.setAutoCommit(false);
            UnitsStore.takeTurn(c, 1L);
            int holder = Jdbc.queryOne(c, "UnitsDoorsIT.holder", "SELECT pg_backend_pid()", ps -> {}, rs -> rs.getInt(1))
                .orElseThrow();
            second = CompletableFuture.supplyAsync(() -> apply(integrator(), US).then().extract().statusCode(),
                TestThreads.OWN);
            await().atMost(30, SECONDS).until(() -> Jdbc.queryOne(adminDs, "UnitsDoorsIT.waiting",
                "SELECT count(*) FROM pg_stat_activity WHERE ? = ANY (pg_blocking_pids(pid))", ps -> ps.setInt(1, holder),
                rs -> rs.getInt(1)).orElseThrow() > 0);   // the second apply waits for this turn
            String first = cellar(TONNEAU);
            Jdbc.update(c, "UnitsDoorsIT.first", "INSERT INTO core.units_manifest (name, yaml_text, owner_tenant_id) "
                + "VALUES ('cellar', ?, 1)", ps -> ps.setString(1, first));
            c.commit();
        }
        assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(409);
        user(1L).get("/api/units").then().body("name", equalTo("cellar"));
    }
}

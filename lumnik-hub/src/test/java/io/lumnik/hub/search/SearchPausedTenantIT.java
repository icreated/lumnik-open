package io.lumnik.hub.search;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.tenant.Caller;
import io.lumnik.hub.search.mark.SearchProjectionMarkStore;
import io.lumnik.hub.testsupport.TenantPause;
import io.lumnik.hub.testsupport.YamlBody;
import io.lumnik.testkit.auth.TestIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;
import java.util.Set;

import static io.lumnik.hub.search.SearchIndexItSupport.entity;
import static io.lumnik.hub.search.SearchIndexItSupport.indexRows;
import static io.lumnik.hub.search.SearchIndexItSupport.purgeRows;
import static io.lumnik.hub.search.SearchIndexItSupport.searchIndex;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/** #2869: a tenant deactivated keeps its search indexes, and nothing projects into them until it comes back. */
@QuarkusTest
class SearchPausedTenantIT {

    private static final long TENANT = 2_869_101L;

    @Inject SearchProjectionMarkStore markStore;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @AfterEach
    void forget() {
        TenantPause.forget(adminDs, TENANT);
    }

    @Test
    void the_indexes_stay_and_wait() throws Exception {
        String n = String.valueOf(System.nanoTime());
        String index = "paused-" + n;
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(entity(adminDs, TENANT, "Paused" + n, "t_paused_" + n, List.of(), "code", "name"))
            .post("/api/entities/apply").then().statusCode(200);
        given().config(YamlBody.CONFIG).headers(TestIdentity.tenantAndUser(TENANT)).contentType("application/yaml")
            .body(searchIndex(index, "Paused" + n, "name")).post("/api/search-indexes/apply").then().statusCode(200);
        assertThat(projected()).isTrue();
        TenantPause.pause(adminDs, TENANT);
        TenantPause.forget(adminDs, TENANT);   // the row exists: the door below pauses it

        new Caller(null, null, Set.of("lm_superadmin")).run(() ->
            given().delete("/api/tenants/" + TENANT).then().statusCode(204));

        assertThat(indexRows(adminDs, TENANT, index)).as("kept").isEqualTo(1);
        assertThat(purgeRows(adminDs, TENANT, index)).as("nothing to erase").isZero();
        assertThat(projected()).as("no scan, no build").isFalse();
        TenantPause.resume(adminDs, TENANT);
        assertThat(projected()).isTrue();
    }

    private boolean projected() throws Exception {
        try (Connection c = adminDs.getConnection()) {
            boolean swept = markStore.tenantsWithValidIndex(c).contains(TENANT);
            assertThat(markStore.validIndexNamesByEntityAndTenantAdmin().containsKey(TENANT)).isEqualTo(swept);
            return swept;
        }
    }
}

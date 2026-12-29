package io.lumnik.hub.search.mark;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.searchIndex;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.unique;
import static io.lumnik.hub.search.mark.SearchProjectionMarkItSupport.yaml;
import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/** #2789: a row whose key is only spaces is no row of the view, so no document: a run marks no key for it. */
@QuarkusTest
class SearchProjectionBlankMatchKeyIT {

    @Inject SearchProjectionRunHook hook;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @Test
    void aBlankKeyIsNeverMarked() throws Exception {
        long tenant = 2_789_000_001L;
        String entity = "SearchBlank" + System.nanoTime();
        String table = "t_search_blank_" + System.nanoTime();
        execSql(adminDs, "CREATE TABLE connector." + table + " (tenant_id bigint NOT NULL, "
            + "_ingested_at timestamptz NOT NULL DEFAULT now(), code text, label text)");
        execSql(adminDs, "GRANT SELECT ON connector." + table + " TO lumnik_app");
        RegisteredTables.register(adminDs, tenant, table);
        yaml(tenant).body("kind: Entity\nname: " + entity + "\nmatch: [code]\nscopes: [sales]\nsources:\n  - table: " + table
            + "\n    map: { code: code, label: label }\n").post("/api/entities/apply").then().statusCode(200);
        String index = unique("mark-blank");
        yaml(tenant).body(searchIndex(index, entity, "label")).post("/api/search-indexes/apply").then().statusCode(200);
        execSql(adminDs, "INSERT INTO connector." + table + " (tenant_id, code, label) VALUES (" + tenant + ", 'A', 'x'), ("
            + tenant + ", '   ', 'x'), (" + tenant + ", '', 'x')");

        hook.processTenant(tenant);

        List<String> keys = Jdbc.query(adminDs, "keys", "SELECT DISTINCT canonical_key FROM core.search_projection_mark "
            + "WHERE tenant_id = ? AND search_index = ? AND mark_kind = 'KEY'", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, index);
            }, rs -> rs.getString(1));
        assertThat(keys).containsExactly("1|1:A");
    }
}

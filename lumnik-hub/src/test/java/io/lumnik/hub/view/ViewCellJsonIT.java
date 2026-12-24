package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.testsupport.YamlBody;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Pattern;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The exact JSON text of each cell type a view serves (#2499), over the column types a connector table holds.
 * The PWA and {@code lm} read these texts: a date stays a date, an instant keeps its form, a {@code jsonb} is its text
 * as PostgreSQL writes it (#2555). A Jackson or Quarkus upgrade that changes one breaks here, not on their screens.
 * Asserted on the body's text, never on a parse of it, which would read {@code 1234.50} as {@code 1234.5}.
 */
@QuarkusTest
class ViewCellJsonIT {

    @Inject SchemaCardStore store;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    @BeforeEach
    void seed() {
        execSql(adminDs, "CREATE TABLE IF NOT EXISTS connector.t_view_cell_json (id BIGSERIAL PRIMARY KEY, "
           + "code text, on_day date, at_ts timestamptz, amount numeric, qty bigint, n integer, flag boolean, "
           + "extra jsonb)");
        execSql(adminDs, "TRUNCATE connector.t_view_cell_json");
        execSql(adminDs, "INSERT INTO connector.t_view_cell_json (code, on_day, at_ts, amount, qty, n, flag, extra) "
           + "VALUES ('K-1', DATE '2024-01-15', TIMESTAMPTZ '2024-12-14 09:53:20.123456+00', 1234.50, 42, 7, true, "
           + "'{\"a\": 1.50, \"b\": [1, 2]}')");

        store.save(1L, "registry", new SchemaCard("cells", List.of(
            new SchemaCard.Table("connector.t_view_cell_json", "Cells", List.of(
                new SchemaCard.Column("code", "text", "Code"),
                new SchemaCard.Column("on_day", "date", "Day"),
                new SchemaCard.Column("at_ts", "timestamptz", "At"),
                new SchemaCard.Column("amount", "numeric", "Amount"),
                new SchemaCard.Column("qty", "bigint", "Qty"),
                new SchemaCard.Column("n", "integer", "N"),
                new SchemaCard.Column("flag", "boolean", "Flag"),
                new SchemaCard.Column("extra", "jsonb", "Extra"))))));
    }

    private static final String MANIFEST = """
        apiVersion: apps.lumnik.io/v1
        kind: View
        metadata: { name: cell-json-view }
        spec:
          scope: cells
          table: connector.t_view_cell_json
          title: Cells
          columns: [code, on_day, at_ts, amount, qty, n, flag, extra]
        """;

    /** Each cell of the row as a rendered row writes it, a column name and its value's text. */
    private static final String[] ROW_CELLS = {
        "\"code\":\"K-1\"", "\"on_day\":\"2024-01-15\"", "\"at_ts\":\"2024-12-14T09:53:20.123456Z\"",
        "\"amount\":1234.50", "\"qty\":42", "\"n\":7", "\"flag\":true",
        "\"extra\":\"{\\\"a\\\": 1.50, \\\"b\\\": [1, 2]}\""};

    /** Each text, then the end of its value: {@code "qty":42} must not pass for {@code "qty":420}. */
    private static void assertHolds(String body, String... texts) {
        for (String text : texts) assertThat(body).containsPattern(Pattern.quote(text) + "[,}]");
    }

    @Test
    void render_serves_each_cell_type_as_today() {
        String body = given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .body(MANIFEST)
        .when().post("/api/views/render")
        .then().statusCode(200).extract().asString();

        assertHolds(body, ROW_CELLS);
    }

    @Test
    void a_paged_render_serves_each_cell_type_as_today() {
        String body = given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .queryParam("pageSize", 10).body(MANIFEST)
        .when().post("/api/views/render")
        .then().statusCode(200).extract().asString();

        assertHolds(body, ROW_CELLS);
    }

    @Test
    void detail_serves_each_cell_type_as_today() {
        String body = given().config(YamlBody.CONFIG).header("X-Tenant-Id", "1").contentType("application/yaml")
            .queryParam("key", "K-1").body(MANIFEST)
        .when().post("/api/views/detail")
        .then().statusCode(200).extract().asString();

        assertHolds(body,
            "\"name\":\"on_day\",\"label\":\"Day\",\"value\":\"2024-01-15\"",
            "\"name\":\"at_ts\",\"label\":\"At\",\"value\":\"2024-12-14T09:53:20.123456Z\"",
            "\"name\":\"amount\",\"label\":\"Amount\",\"value\":1234.50",
            "\"name\":\"qty\",\"label\":\"Qty\",\"value\":42",
            "\"name\":\"n\",\"label\":\"N\",\"value\":7",
            "\"name\":\"flag\",\"label\":\"Flag\",\"value\":true",
            "\"name\":\"extra\",\"label\":\"Extra\",\"value\":\"{\\\"a\\\": 1.50, \\\"b\\\": [1, 2]}\"");
    }
}

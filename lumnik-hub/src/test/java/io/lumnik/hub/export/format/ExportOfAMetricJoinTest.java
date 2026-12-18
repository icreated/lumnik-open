package io.lumnik.hub.export.format;

import io.lumnik.common.unit.Vocabulary;
import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.export.ExportDefinitionCheck;
import io.lumnik.hub.export.ExportDefinitionCheck.Problem;
import io.lumnik.hub.export.ExportManifestParser;
import io.lumnik.hub.testsupport.ExportManifestFixture;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #2288: an Export writes a column joined from a metric, and filters on one, as on the Entity's own: its run records the
 * result it read (EntitySnapshotOnAMetricJoinIT).
 */
class ExportOfAMetricJoinTest {

    private static final EntityManifest ORDERS = new EntityManifest("Entity", "Order", null, List.of("code"),
        List.of(new EntityManifest.Source("t_orders", Map.of("code", "code", "customer", "customer"))), List.of("credit"),
        null, Map.of(), null, List.of(), null, List.of(),
        List.of(new EntityManifest.MetricJoin("overdue", Map.of("customer", "customer"), Map.of("total", "overdue"))));

    private static ExportDefinitionCheck.Verdict resolve(String columns) {
        return resolveYaml(ExportManifestFixture.sftpManifest("orders-out", "credit", "Order", columns));
    }

    private static ExportDefinitionCheck.Verdict resolveYaml(String yaml) {
        return ExportDefinitionCheck.resolve(new ExportManifestParser().parse(yaml), ORDERS, Map.of(),
            new ColumnFormatterRegistry(List.<ColumnFormatterFactory>of()),
            () -> new ExportDefinitionCheck.Vocabularies(Vocabulary.CATALOGUE,
                Vocabulary.CATALOGUE));   // no formatter named
    }

    @Test
    void aColumnJoinedFromAMetricIsWritten() {
        assertThat(resolve("code, overdue")).isInstanceOf(ExportDefinitionCheck.Holds.class);
    }

    @Test
    void aColumnJoinedFromAMetricIsFilteredOn() {
        String yaml = ExportManifestFixture.sftpManifest("orders-out", "credit", "Order", "code")
            .replace("  mode: snapshot\n", "  mode: snapshot\n  filter:\n    - column: overdue\n      equals: \"0\"\n");
        assertThat(yaml).contains("column: overdue");
        assertThat(resolveYaml(yaml)).isInstanceOf(ExportDefinitionCheck.Holds.class);
    }

    @Test
    void aColumnTheEntityDoesNotHaveIsStillRefused() {
        assertThat(resolve("code, nowhere")).isInstanceOfSatisfying(Problem.class, p ->
            assertThat(p.sentence()).contains("'nowhere'"));
    }

    @Test
    void theEntitysOwnColumnsStillExport() {
        assertThat(resolve("code, customer")).isInstanceOf(ExportDefinitionCheck.Holds.class);
    }
}

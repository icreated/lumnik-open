package io.lumnik.hub.process;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProcessManifestParserTest {

    private static final String YAML = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata:
          name: gold-client-arrive
        spec:
          scope: clients
          on:
            event: data.row.changed
            table: connector.t_cust_csv
          when:
            - segment=GOLD
          emit:
            type: decision.gold-client-arrive
            message: "Nouveau client GOLD"
        """;

    /** #2212: a Process on a materialised metric's publications. */
    private static final String ON_METRIC = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata:
          name: low-coverage
        spec:
          scope: supply
          on:
            event: metric.published
            metric: coverage_by_article
          when:
            - coverage_days < 15
          emit:
            type: decision.low-coverage
            message: "{article}: {coverage_days}"
        """;

    private static void refused(String yaml, String message) {
        assertThatThrownBy(() -> new ProcessManifestParser().parse(yaml))
            .isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }

    @Test
    void a_process_on_a_metric_parses() {
        ProcessManifest m = new ProcessManifestParser().parse(ON_METRIC);
        assertThat(m.onMetric()).isEqualTo("coverage_by_article");
        assertThat(m.onTable()).isNull();
        assertThat(m.onEvent()).isEqualTo("metric.published");
        assertThat(m.when()).containsExactly("coverage_days < 15");
    }

    @Test
    void metric_published_needs_a_metric() {
        refused(ON_METRIC.replace("    metric: coverage_by_article\n", ""),
            "spec.on.metric is required with metric.published (the materialised metric whose publications trigger)");
    }

    @Test
    void a_metric_process_names_no_table() {
        refused(ON_METRIC.replace("    metric: coverage_by_article\n",
                "    metric: coverage_by_article\n    table: connector.t_stock\n"),
            "spec.on.table is for data.row.changed; with metric.published the Process names spec.on.metric");
    }

    @Test
    void a_row_process_names_no_metric() {
        refused(YAML.replace("    table: connector.t_cust_csv\n",
                "    table: connector.t_cust_csv\n    metric: coverage_by_article\n"),
            "spec.on.metric is for metric.published; with data.row.changed the Process names spec.on.table");
    }

    @Test
    void a_metric_process_has_no_key() {
        refused(ON_METRIC.replace("    message: \"{article}: {coverage_days}\"\n",
                "    message: \"{article}: {coverage_days}\"\n    key: code\n"),
            "spec.emit.key is refused with spec.on.metric: the decision's subject is the metric's group");
    }

    @Test
    void the_trigger_is_one_of_two() {
        refused(YAML.replace("data.row.changed", "row.deleted"),
            "spec.on.event must be 'data.row.changed' or 'metric.published', got: row.deleted");
    }

    @Test
    void on_metric_is_honoured() {
        assertThat(new ProcessManifestParser().unknownKeys(ON_METRIC)).isEmpty();
    }

    @Test
    void parsesANotifyProcess() {
        ProcessManifest m = new ProcessManifestParser().parse(YAML);
        assertThat(m.name()).isEqualTo("gold-client-arrive");
        assertThat(m.scope()).isEqualTo("clients");
        assertThat(m.onEvent()).isEqualTo("data.row.changed");
        assertThat(m.onTable()).isEqualTo("connector.t_cust_csv");
        assertThat(m.when()).containsExactly("segment=GOLD");
        assertThat(m.emitType()).isEqualTo("decision.gold-client-arrive");
        assertThat(m.emitMessage()).isEqualTo("Nouveau client GOLD");
    }

    /** #1365: what an automation reads, apart from what a human reads. */
    @Test
    void emitFieldsAreKept_absentIsEmpty_blankOrRepeatedIsRefused() {
        String withFields = YAML.replace("message: \"Nouveau client GOLD\"",
            "message: \"Nouveau client GOLD\"\n    fields: [iban, segment]");
        assertThat(new ProcessManifestParser().parse(withFields).emitFields()).containsExactly("iban", "segment");
        assertThat(new ProcessManifestParser().parse(YAML).emitFields()).isEmpty();
        assertThatThrownBy(() -> new ProcessManifestParser().parse(withFields.replace("[iban, segment]", "[iban, iban]")))
            .hasMessageContaining("spec.emit.fields");
        assertThatThrownBy(() -> new ProcessManifestParser().parse(withFields.replace("[iban, segment]", "[\"  \"]")))
            .hasMessageContaining("spec.emit.fields");
        assertThatThrownBy(() -> new ProcessManifestParser().parse(withFields.replace("[iban, segment]", "iban")))
            .hasMessageContaining("spec.emit.fields");
    }

    @Test
    void emitKeyIsKept_absentIsNull_blankOrNotTextIsRefused() {
        String withKey = YAML.replace("message: \"Nouveau client GOLD\"",
            "message: \"Nouveau client GOLD\"\n    key: code");
        assertThat(new ProcessManifestParser().parse(withKey).emitKey()).isEqualTo("code");
        assertThat(new ProcessManifestParser().parse(YAML).emitKey()).isNull();
        assertThatThrownBy(() -> new ProcessManifestParser().parse(withKey.replace("key: code", "key: \"  \"")))
            .hasMessageContaining("spec.emit.key");
        assertThatThrownBy(() -> new ProcessManifestParser().parse(withKey.replace("key: code", "key: [code]")))
            .hasMessageContaining("spec.emit.key");
    }

    @Test
    void refusesWrongKind() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse(YAML.replace("kind: Process", "kind: View")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Process");
    }

    @Test
    void refusesAnUnsupportedTriggerEvent() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse(
                YAML.replace("data.row.changed", "connector.run.completed")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("data.row.changed");
    }

    @Test
    void refusesAnEmitTypeOutsideTheDecisionTaxonomy() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse(
                YAML.replace("decision.gold-client-arrive", "platform.secret.read")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("decision.");
    }

    @Test
    void refusesMissingWhenAndMissingMessage() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse(
                YAML.replace("  when:\n    - segment=GOLD\n", "")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("when");
        assertThatThrownBy(() -> new ProcessManifestParser().parse(
                YAML.replace("message: \"Nouveau client GOLD\"", "")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("message");
    }

    @Test
    void refusesANonSimpleName() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse(
                YAML.replace("name: gold-client-arrive", "name: \"gold client!\"")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("name");
    }

    @Test
    void refusesABlankNameSeparatelyFromAMalformedOne() {
        // Before the split: both a blank name and "gold client!" produced the SAME fused sentence
        // ("...is required and must be a simple identifier..."). After it, a blank name gets ONLY
        // the "is required" half — the malformed-but-present case is refusesANonSimpleName above.
        assertThatThrownBy(() -> new ProcessManifestParser().parse(
                YAML.replace("  name: gold-client-arrive\n", "")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("metadata.name is required")
            .hasMessageNotContaining("simple identifier");
    }

    /** A scope tag becomes the case-sensitive Keycloak role {@code scope:<tag>}, so a name no
     *  role could carry declares a process visible to unscoped users and permanently invisible
     *  to every bound one — see #577. */
    @Test
    void refusesAScopeNameNoRoleCouldCarry() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse(YAML.replace("scope: clients", "scope: CRM")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.scope")
            .hasMessageContaining("lowercase");
    }

    @Test
    void refusesANullBody() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse((String) null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("invalid kind:Process manifest");
    }

    @Test
    void refusesSyntacticallyMalformedYaml() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse("kind: [unclosed"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("invalid kind:Process manifest");
    }

    @Test
    void anEmptyOrBlankDocumentIsRefusedAsAWrongKindNotAsUnparsable() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse(""))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Process'");
        assertThatThrownBy(() -> new ProcessManifestParser().parse("   \n  \n"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Process'");
    }

    @Test
    void aBareDocumentMarkerIsRefusedAsAWrongKindNotAsUnparsable() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse("---\n"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Process'");
    }
}

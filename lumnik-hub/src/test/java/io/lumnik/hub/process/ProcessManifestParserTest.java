package io.lumnik.hub.process;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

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

    /** #2304: {@code roll} is exactly rearm or continue; absent is no roll, anything else is refused naming both. */
    @Test
    void rollIsRearmOrContinue() {
        ProcessManifestParser parser = new ProcessManifestParser();
        String rolled = ON_METRIC.replace("  when:", "  roll: ROLL\n  when:");
        assertThat(parser.parse(ON_METRIC).roll()).isNull();
        assertThat(parser.parse(rolled.replace("ROLL", "rearm")).roll()).isEqualTo(Roll.REARM);
        assertThat(parser.parse(rolled.replace("ROLL", "continue")).roll()).isEqualTo(Roll.CONTINUE);
        assertThat(parser.parse(rolled.replace("ROLL", "null")).roll()).isNull();
        assertThat(parser.unknownKeys(rolled.replace("ROLL", "rearm"))).isEmpty();
        for (String bad : new String[] {"\"\"", "\"   \"", "\" rearm \"", "REARM", "later"})
            refused(rolled.replace("ROLL", bad), "spec.roll must be rearm or continue");
        assertThat(Roll.parse(null, "spec.roll")).isNull();
        assertThat(Roll.REARM.stored()).isEqualTo("rearm");
        assertThat(Roll.CONTINUE.stored()).isEqualTo("continue");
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

    // ── #2301: a table of bands in place of one when ─

    /** The spec's manifest (« Part 3 — The manifest »). */
    private static final String TABLE = """
        apiVersion: apps.lumnik.io/v1
        kind: Process
        metadata:
          name: bonus-commercial-a
        spec:
          scope: bonus-a
          on: { event: data.row.changed, table: connector.v_scenariocommerciala }
          bands:
            - name: palier-2
              when: [ca>=120000, taux_marge>=25, taux_avoirs<=3, taux_encaisse>=90]
              message: "{commercial} entre au palier 2 (2 %) — CA {ca} €, encaissé {taux_encaisse} %"
            - name: palier-1
              when: [ca>=80000, taux_marge>=22, taux_avoirs<=5, taux_encaisse>=70]
              message: "{commercial} entre au palier 1 (1 %) — CA {ca} €, encaissé {taux_encaisse} %"
              fields: [ca, taux_marge]
          default: { name: hors-palier }
          descent: decide
          emit:
            type: decision.bonus-commercial-a
            key: commercial
        """;

    /** {@link #TABLE} as {@code silent}, with a default that has words: what the refusals below start from. */
    private static final String SILENT_TABLE = TABLE.replace("descent: decide", "descent: silent")
        .replace("default: { name: hors-palier }", "default: { name: hors-palier, message: \"{commercial} sort\" }");

    @Test
    void parsesTheSpecExample() {
        ProcessManifest m = new ProcessManifestParser().parse(TABLE.replace("default: { name: hors-palier }",
            "default: { name: hors-palier, message: \"{commercial} sort des paliers\", fields: [ca] }"));
        assertThat(m.when()).isNull();
        assertThat(m.emitMessage()).isNull();
        assertThat(m.emitFields()).isEmpty();
        assertThat(m.emitKey()).isEqualTo("commercial");
        assertThat(m.emitType()).isEqualTo("decision.bonus-commercial-a");
        BandTable t = m.bands();
        assertThat(t.declared()).isTrue();
        assertThat(t.descent()).isEqualTo(BandTable.Descent.DECIDE);
        assertThat(t.bands()).containsExactly(
            new BandTable.Band("palier-2", List.of("ca>=120000", "taux_marge>=25", "taux_avoirs<=3", "taux_encaisse>=90"),
                "{commercial} entre au palier 2 (2 %) — CA {ca} €, encaissé {taux_encaisse} %", List.of()),
            new BandTable.Band("palier-1", List.of("ca>=80000", "taux_marge>=22", "taux_avoirs<=5", "taux_encaisse>=70"),
                "{commercial} entre au palier 1 (1 %) — CA {ca} €, encaissé {taux_encaisse} %",
                List.of("ca", "taux_marge")));
        assertThat(t.otherwise()).isEqualTo(
            new BandTable.Band("hors-palier", List.of(), "{commercial} sort des paliers", List.of("ca")));
        assertThat(new ProcessManifestParser().unknownKeys(TABLE)).isEmpty();
    }

    @Test
    void aTableIsSilentWhenItSaysNothing_andItsDefaultMayHaveNoWords() {
        BandTable t = new ProcessManifestParser().parse(TABLE.replace("  descent: decide\n", "")).bands();
        assertThat(t.descent()).isEqualTo(BandTable.Descent.SILENT);
        assertThat(t.otherwise()).isEqualTo(new BandTable.Band("hors-palier", List.of(), null, List.of()));
    }

    @Test
    void aWhenProcessDeclaresNoTable() {
        assertThat(new ProcessManifestParser().parse(YAML).bands()).isNull();
    }

    @Test
    void whenAndBandsAreExclusive() {
        refused(TABLE.replace("  bands:", "  when: [ca>=1]\n  bands:"),
            "spec.when and spec.bands are exclusive: a table declares its lines in each band");
    }

    @Test
    void neitherWhenNorBandsIsTheWhensOwnRefusal() {
        refused(YAML.replace("  when:\n    - segment=GOLD\n", ""), "spec.when must declare at least one condition");
        refused(YAML.replace("  when:\n    - segment=GOLD\n", "  when: []\n"), "spec.when must declare at least one condition");
    }

    @ParameterizedTest
    @ValueSource(strings = {"bands: []", "bands: palier", "bands: { name: p }"})
    void bandsListAtLeastOneBand(String bands) {
        refused(TABLE.replaceAll("(?s)  bands:.*?  default:", "  " + bands + "\n  default:"),
            "spec.bands must list at least one band");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "      when: []\n"})
    void aBandDeclaresAtLeastOneLine(String when) {
        refused(TABLE.replace("      when: [ca>=120000, taux_marge>=25, taux_avoirs<=3, taux_encaisse>=90]\n", when),
            "spec.bands[0].when must declare at least one condition");
    }

    @Test
    void aBandHasAMessage() {
        refused(TABLE.replace("      message: \"{commercial} entre au palier 2 (2 %) — CA {ca} €, encaissé {taux_encaisse} %\"\n",
            ""), "spec.bands[0].message is required");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"   \""})
    void aBlankBandMessageIsRefused(String message) {
        refused(TABLE.replace("\"{commercial} entre au palier 2 (2 %) — CA {ca} €, encaissé {taux_encaisse} %\"", message),
            "spec.bands[0].message is required");
    }

    /** A padded message is text: kept as written, as {@code spec.emit.message} is. */
    @Test
    void aPaddedBandMessageIsKeptAsWritten() {
        ProcessManifest m = new ProcessManifestParser().parse(
            SILENT_TABLE.replace("\"{commercial} entre au palier 2 (2 %) — CA {ca} €, encaissé {taux_encaisse} %\"", "\" p \""));
        assertThat(m.bands().bands().getFirst().message()).isEqualTo(" p ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"Palier 2\"", "\"\"", "\"   \"", "\" p \"", "-p", "_p", "null"})
    void aBandsNameFollowsTheTierRule(String name) {
        refused(TABLE.replace("name: palier-2", "name: " + name),
            "spec.bands[0].name: lower-case letters, digits, - and _ (at most 63)");
    }

    @Test
    void aBandsNameIsAtMost63() {
        String longest = "p" + "_".repeat(62);
        assertThat(new ProcessManifestParser().parse(SILENT_TABLE.replace("name: palier-2", "name: " + longest))
            .bands().bands().getFirst().name()).isEqualTo(longest);
        refused(TABLE.replace("name: palier-2", "name: " + longest + "x"),
            "spec.bands[0].name: lower-case letters, digits, - and _ (at most 63)");
    }

    @Test
    void aBandWithoutANameIsRefused() {
        refused(TABLE.replace("    - name: palier-2\n      when:", "    - when:"),
            "spec.bands[0].name: lower-case letters, digits, - and _ (at most 63)");
    }

    @Test
    void aBandIsNamedOnce() {
        refused(TABLE.replace("name: palier-2", "name: p").replace("name: palier-1", "name: p"),
            "spec.bands[1].name: band p is named twice");
    }

    @Test
    void bandsRequireADefault() {
        refused(TABLE.replace("  default: { name: hors-palier }\n", ""),
            "spec.default is required with spec.bands: it names the subjects in no band");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"Hors palier\"", "\"\"", "\"   \"", "\" p \""})
    void theDefaultsNameFollowsTheTierRule(String name) {
        refused(TABLE.replace("name: hors-palier", "name: " + name),
            "spec.default.name: lower-case letters, digits, - and _ (at most 63)");
    }

    @Test
    void theDefaultIsNoBand() {
        refused(TABLE.replace("name: hors-palier", "name: palier-1"),
            "spec.default.name: palier-1 is also a band; the default is the band of none");
    }

    @Test
    void defaultAndDescentAreForBands() {
        refused(YAML.replace("  emit:", "  default: { name: hors-palier }\n  emit:"), "spec.default is for spec.bands");
        refused(YAML.replace("  emit:", "  descent: silent\n  emit:"), "spec.descent is for spec.bands");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"   \"", "\" decide \"", "Decide", "later"})
    void descentIsSilentOrDecide(String descent) {
        refused(SILENT_TABLE.replace("descent: silent", "descent: " + descent), "spec.descent must be silent or decide");
    }

    @ParameterizedTest
    @ValueSource(strings = {"default: { name: hors-palier }", "default: { name: hors-palier, message: \"\" }",
        "default: { name: hors-palier, message: \"   \" }"})
    void aDescentThatDecidesNeedsTheDefaultsWords(String declared) {
        refused(TABLE.replace("default: { name: hors-palier }", declared),
            "spec.default.message is required with descent: decide — a descent into no band needs words");
    }

    @Test
    void aBandTableCarriesNoEmitMessageNorFields() {
        refused(SILENT_TABLE.replace("    key: commercial", "    key: commercial\n    message: \"x\""),
            "spec.emit.message is for spec.when: with spec.bands each band carries its message");
        refused(SILENT_TABLE.replace("    key: commercial", "    key: commercial\n    fields: [ca]"),
            "spec.emit.fields is for spec.when: with spec.bands each band carries its fields");
    }

    /** {@link #TABLE} on a metric (#2301 PR 2): the group is the key, so the emit carries its type only. */
    private static final String METRIC_TABLE = TABLE.replace(
            "on: { event: data.row.changed, table: connector.v_scenariocommerciala }",
            "on: { event: metric.published, metric: ca_commercial }")
        .replace("default: { name: hors-palier }", "default: { name: hors-palier, message: \"{commercial} sort\" }")
        .replace("    key: commercial\n", "");

    @Test
    void aTableOnAMetricParses() {
        ProcessManifest m = new ProcessManifestParser().parse(METRIC_TABLE);
        assertThat(m.onMetric()).isEqualTo("ca_commercial");
        assertThat(m.onTable()).isNull();
        assertThat(m.when()).isNull();
        assertThat(m.emitKey()).isNull();
        assertThat(m.emitType()).isEqualTo("decision.bonus-commercial-a");
        BandTable t = m.bands();
        assertThat(t.descent()).isEqualTo(BandTable.Descent.DECIDE);
        assertThat(t.bands()).extracting(BandTable.Band::name).containsExactly("palier-2", "palier-1");
        assertThat(t.otherwise()).isEqualTo(new BandTable.Band("hors-palier", List.of(), "{commercial} sort", List.of()));
    }

    @Test
    void aTableOnAMetricKeepsRefusingEmitKey() {
        refused(METRIC_TABLE.replace("    type: decision.bonus-commercial-a\n",
                "    type: decision.bonus-commercial-a\n    key: commercial\n"),
            "spec.emit.key is refused with spec.on.metric: the decision's subject is the metric's group");
    }

    @Test
    void aBandsFieldsAreColumnNames() {
        refused(TABLE.replace("fields: [ca, taux_marge]", "fields: [ca, ca]"), "spec.bands[1].fields names ca twice");
        refused(TABLE.replace("fields: [ca, taux_marge]", "fields: [\"  \"]"),
            "spec.bands[1].fields holds a blank or non-text entry");
        refused(SILENT_TABLE.replace("message: \"{commercial} sort\" }", "message: \"{commercial} sort\", fields: ca }"),
            "spec.default.fields must be a list of column names");
    }

    // ── #2401: a band decides only from the bands its from names ─

    /** {@link #SILENT_TABLE} with {@code palier-2} restricted to {@code from}, written as is. */
    private static String palier2From(String from) {
        return SILENT_TABLE.replace("    - name: palier-2\n", "    - name: palier-2\n      from: " + from + "\n");
    }

    @Test
    void aBandsFromNamesBandsOrTheDefault() {
        BandTable t = new ProcessManifestParser().parse(palier2From("[palier-1, hors-palier]")).bands();
        assertThat(t.bands().get(0).from()).containsExactly("palier-1", "hors-palier");
        assertThat(t.bands().get(1).from()).as("absent: any band").isEmpty();
        assertThat(t.otherwise().from()).isEmpty();
        assertThat(new ProcessManifestParser().unknownKeys(palier2From("[palier-1]"))).isEmpty();
    }

    @Test
    void aBandsFromMayNameABandDeclaredAfterIt() {
        assertThat(new ProcessManifestParser().parse(palier2From("[palier-1]")).bands().bands().get(0).from())
            .containsExactly("palier-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"palier-1", "~", "\"\"", "{ band: palier-1 }"})
    void aBandsFromIsAList(String from) {
        refused(palier2From(from), "band palier-2: spec.bands[0].from must be a list of band names");
    }

    @Test
    void aBandsFromListsAtLeastOneBand() {
        refused(palier2From("[]"), "band palier-2: spec.bands[0].from must list at least one band");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[~]", "[\"\"]", "[\"   \"]", "[\" palier-1 \"]", "[Palier-1]", "[3]", "[[palier-1]]"})
    void aBandsFromNamesFollowTheTierRule(String from) {
        refused(palier2From(from),
            "band palier-2: spec.bands[0].from[0]: lower-case letters, digits, - and _ (at most 63)");
    }

    @Test
    void aBandsFromNamesBandsOfTheTable() {
        refused(palier2From("[palier-1, palier-9]"),
            "band palier-2: spec.bands[0].from names palier-9: neither a band of the table nor the default");
    }

    @Test
    void aBandsFromNeverNamesItself() {
        refused(palier2From("[palier-1, palier-2]"),
            "band palier-2: spec.bands[0].from names the band itself: a row in it does not move into it");
    }

    @Test
    void aBandsFromNamesEachBandOnce() {
        refused(palier2From("[palier-1, palier-1]"), "band palier-2: spec.bands[0].from names palier-1 twice");
    }

    @Test
    void theDefaultTakesNoFrom() {
        String yaml = SILENT_TABLE.replace("default: { name: hors-palier,", "default: { from: [palier-1], name: hors-palier,");
        refused(yaml, "spec.default.from is refused: a descent into no band decides as spec.descent says");
        assertThat(new ProcessManifestParser().unknownKeys(yaml)).as("the refusal only, never an unknown key too")
            .isEmpty();
    }

    /** {@link #SILENT_TABLE} with {@code palier-1}, the lower band, restricted to {@code from}. */
    private static String palier1From(String table, String from) {
        return table.replace("    - name: palier-1\n", "    - name: palier-1\n      from: " + from + "\n");
    }

    /** Under {@code descent: silent}, a band entered only from above is entered by a descent only: it never decides. */
    @Test
    void underSilentAFromNamingOnlyBandsAboveIsRefused() {
        refused(palier1From(SILENT_TABLE, "[palier-2]"), "band palier-1: spec.bands[1].from names only bands above it: "
            + "a move from them is a descent, and a descent decides only under descent: decide");
    }

    @Test
    void underSilentAFromNamingABandBelowOrTheDefaultIsKept() {
        assertThat(new ProcessManifestParser().parse(palier1From(SILENT_TABLE, "[palier-2, hors-palier]")).bands()
            .bands().get(1).from()).containsExactly("palier-2", "hors-palier");
        assertThat(new ProcessManifestParser().parse(palier2From("[palier-1]")).bands().bands().get(0).from())
            .containsExactly("palier-1");
    }

    @Test
    void underDecideAFromNamingOnlyBandsAboveIsKept() {
        assertThat(new ProcessManifestParser().parse(palier1From(
                SILENT_TABLE.replace("descent: silent", "descent: decide"), "[palier-2]")).bands().bands().get(1).from())
            .containsExactly("palier-2");
    }

    @Test
    void aBareDocumentMarkerIsRefusedAsAWrongKindNotAsUnparsable() {
        assertThatThrownBy(() -> new ProcessManifestParser().parse("---\n"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Process'");
    }

    // #2435: spec.hold — the when held continuously for a duration, a constant or a column of the row

    private static String held(String hold) {
        return YAML.replace("  when:", "  hold: " + hold + "\n  when:");
    }

    @Test
    void holdIsADurationOrAColumnOfMinutesHoursOrDays() {
        assertThat(new ProcessManifestParser().parse(YAML).hold()).isNull();
        assertThat(new ProcessManifestParser().parse(held("\"{hold_minutes}m\"")).hold()).isEqualTo("{hold_minutes}m");
        assertThat(new ProcessManifestParser().parse(held("30m")).hold()).isEqualTo("30m");
        assertThat(new ProcessManifestParser().parse(held("2h")).hold()).isEqualTo("2h");
        assertThat(new ProcessManifestParser().unknownKeys(held("30m"))).isEmpty();
    }

    @Test
    void aHoldThatIsNotADurationIsRefused() {
        for (String bad : new String[] {"\"\"", "\"   \"", "\" 30m \"", "0m", "45s", "thirty", "\"{ x }m\""})
            refused(held(bad), "spec.hold must be a duration: 30m, 2h, 1d or {column}m — minutes, hours or days");
    }

    @Test
    void aHoldIsForAWhen() {
        String banded = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: bonus }
            spec:
              scope: desk
              hold: 30m
              on: { event: data.row.changed, table: connector.t_sales }
              bands:
                - { name: palier-1, when: [ "ca>100" ], message: "palier 1" }
              default: { name: hors-palier }
              emit: { type: decision.bonus }
            """;
        refused(banded, "spec.hold is for spec.when: a table of bands decides on each rise");
    }

    @Test
    void aHoldIsForAProcessOnRows() {
        refused(ON_METRIC.replace("  when:", "  hold: 30m\n  when:"),
            "spec.hold is for a Process on rows: a metric's group is judged at each publication");
    }

    // #2426: emit.members — the members of the row's group that put it there, read when it decides

    private static String members(String members) {
        return YAML.replace("    message: \"Nouveau client GOLD\"",
            "    message: \"Nouveau client GOLD\"\n    members:\n" + members.indent(6).stripTrailing());
    }

    private static final String SILENT = """
        entity: FireDetector
        on: { zone: zone }
        when: [ "last_heartbeat_at<now-{heartbeat_minutes}m" ]
        fields: [detector, last_heartbeat_at]
        order: last_heartbeat_at
        limit: 5
        """;

    @Test
    void membersNameTheEntityTheirKeyTheirLinesFieldsOrderAndLimit() {
        DecisionMembers m = new ProcessManifestParser().parse(members(SILENT)).members();
        assertThat(m).isEqualTo(new DecisionMembers("FireDetector", "zone", "zone",
            List.of("last_heartbeat_at<now-{heartbeat_minutes}m"), List.of("detector", "last_heartbeat_at"),
            "last_heartbeat_at", 5));
        assertThat(m.view()).isEqualTo("connector.v_firedetector");
        assertThat(new ProcessManifestParser().unknownKeys(members(SILENT))).isEmpty();
        DecisionMembers plain = new ProcessManifestParser().parse(members("""
            entity: FireDetector
            on: { zone_code: zone }
            fields: [detector]
            """)).members();
        assertThat(plain.when()).as("no line: every member of the group").isEmpty();
        assertThat(plain.order()).isNull();
        assertThat(plain.limit()).isEqualTo(DecisionMembers.DEFAULT_LIMIT);
        assertThat(plain.memberColumn()).isEqualTo("zone_code");
        assertThat(new ProcessManifestParser().parse(YAML).members()).isNull();
        assertThat(new ProcessManifestParser().unknownKeys(members(SILENT + "door: open\n")))
            .containsExactly("spec.emit.members.door");
    }

    @Test
    void membersRefusedNameWhatTheyMiss() {
        refused(members(SILENT.replace("entity: FireDetector\n", "")), "spec.emit.members.entity is required");
        refused(members(SILENT.replace("FireDetector", "Fire-Detector")),
            "spec.emit.members.entity must be an Entity's name (letters, digits, _): Fire-Detector");
        refused(members(SILENT.replace("on: { zone: zone }", "on: { zone: zone, site: site }")),
            "spec.emit.members.on must pair one column of the members with one of the row: { zone: zone }");
        refused(members(SILENT.replace("on: { zone: zone }\n", "")),
            "spec.emit.members.on must pair one column of the members with one of the row: { zone: zone }");
        refused(members(SILENT.replace("fields: [detector, last_heartbeat_at]", "fields: []")),
            "spec.emit.members.fields must name at least one column of the members");
        for (String bad : List.of("0", "101", "two", "1.5"))
            refused(members(SILENT.replace("limit: 5", "limit: " + bad)),
                "spec.emit.members.limit must be a whole number from 1 to 100");
        refused(members(SILENT.replace("when: [ \"last_heartbeat_at<now-{heartbeat_minutes}m\" ]", "when: []")),
            "spec.emit.members.when must declare at least one condition");
        String onMetric = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: grp }
            spec:
              scope: desk
              on: { event: metric.published, metric: zones }
              when: [ "silent>0" ]
              emit:
                type: decision.grp
                message: "m"
                members: { entity: FireDetector, on: { zone: zone }, fields: [detector] }
            """;
        refused(onMetric, "spec.emit.members is for a Process on rows: a metric's group decision cites its metric");
    }

    // #2425: spec.held_by — a parent Process in its condition holds this one's decisions for its key

    private static String heldBy(String heldBy) {
        return YAML.replace("  when:", "  held_by:\n" + heldBy.indent(4).stripTrailing() + "\n  when:");
    }

    @Test
    void heldByNamesTheParentProcessAndTheColumnHoldingItsKey() {
        HeldBy h = new ProcessManifestParser().parse(heldBy("process: firecov-site-dark\nkey: site")).heldBy();
        assertThat(h).isEqualTo(new HeldBy("firecov-site-dark", "site"));
        assertThat(new ProcessManifestParser().parse(YAML).heldBy()).isNull();
        assertThat(new ProcessManifestParser().unknownKeys(heldBy("process: p\nkey: site"))).isEmpty();
        assertThat(new ProcessManifestParser().unknownKeys(heldBy("process: p\nkey: site\nwhile: open")))
            .containsExactly("spec.held_by.while");
    }

    @Test
    void heldByRefusedNamesWhatItMisses() {
        refused(heldBy("key: site"), "spec.held_by.process is required");
        refused(heldBy("process: p"), "spec.held_by.key is required");
        refused(heldBy("process: Site Dark\nkey: site"),
            "spec.held_by.process must be a Process's name (a-z, 0-9, -): Site Dark");
        refused(heldBy("process: gold-client-arrive\nkey: site"),
            "spec.held_by.process names this Process: a Process cannot hold itself");
        refused(ON_METRIC.replace("  when:", "  held_by: { process: p, key: site }\n  when:"),
            "spec.held_by is for a Process on rows: a metric's group is judged at each publication");
    }
}

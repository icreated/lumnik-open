package io.lumnik.hub.workflow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.stream.Stream;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class WorkflowManifestParserTest {

    private final WorkflowManifestParser parser = new WorkflowManifestParser();

    private static final String VALID = """
        apiVersion: apps.lumnik.io/v1
        kind: Workflow
        metadata:
          name: commande-lifecycle
        spec:
          scope: magasin
          provenance: declared
          on:
            table: connector.t_commandes_csv
            column: statut
          states:
            - code: BROUILLON
              initial: true
            - code: EN_COURS
              label: "En préparation"
              aliases: [en cours, encours, ip]
            - code: TERMINE
              aliases: [fini, ok, co]
              terminal: true
          transitions:
            - { from: [BROUILLON], to: EN_COURS }
            - { from: [EN_COURS], to: TERMINE }
        """;


    /**
     * The refusals this parser can raise that no test named. Characterization, not discovery: they
     * pass on today's code by construction. Their job is to JUDGE the decomposition that follows —
     * parse() is a catalogue of rules, and a catalogue is only safe to split when every rule in it
     * is pinned. Six of the twenty-one had no test: metadata.name, spec.scope, a state without a
     * code, an empty state list, a transition missing from/to, and a transition FROM an undeclared
     * state (only `to` was covered).
     */
    static Stream<Arguments> refusals() {
        return Stream.of(
            Arguments.of("metadata.name must be a simple identifier",
                VALID.replace("name: commande-lifecycle", "name: Commande Lifecycle"),
                "metadata.name must be a simple identifier"),
            Arguments.of("spec.scope is required",
                VALID.replace("  scope: magasin\n", ""),
                "spec.scope is required"),
            Arguments.of("every state needs a code",
                VALID.replace("- code: BROUILLON", "- label: sans-code"),
                "every state needs a code"),
            Arguments.of("at least one state must be declared", NO_STATES,
                "spec.states must declare at least one state"),
            Arguments.of("a transition needs both from and to",
                VALID.replace("- { from: [BROUILLON], to: EN_COURS }", "- { to: EN_COURS }"),
                "every transition needs from"),
            Arguments.of("a transition cannot start from an undeclared state",
                VALID.replace("from: [BROUILLON]", "from: [INCONNU]"),
                "transition from undeclared state")
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    void refusesAMalformedManifest(String rule, String manifest, String expected) {
        assertThatThrownBy(() -> parser.parse(manifest))
            .as(rule)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(expected);
    }

    @Test
    void refusesABlankNameSeparatelyFromAMalformedOne() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("  name: commande-lifecycle\n", "")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("metadata.name is required")
            .hasMessageNotContaining("simple identifier");
    }

    @Test
    void refusesANullBody() {
        assertThatThrownBy(() -> parser.parse((String) null))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("invalid kind:Workflow manifest");
    }

    @Test
    void refusesSyntacticallyMalformedYaml() {
        assertThatThrownBy(() -> parser.parse("kind: [unclosed"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("invalid kind:Workflow manifest");
    }

    @Test
    void anEmptyOrBlankDocumentIsRefusedAsAWrongKindNotAsUnparsable() {
        assertThatThrownBy(() -> parser.parse(""))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Workflow'");
        assertThatThrownBy(() -> parser.parse("   \n  \n"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Workflow'");
    }

    @Test
    void aBareDocumentMarkerIsRefusedAsAWrongKindNotAsUnparsable() {
        assertThatThrownBy(() -> parser.parse("---\n"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Workflow'");
    }

    private static final String NO_STATES = """
        apiVersion: apps.lumnik.io/v1
        kind: Workflow
        metadata:
          name: sans-etats
        spec:
          scope: magasin
          provenance: declared
          on:
            table: connector.t_commandes_csv
            column: statut
          states: []
        """;

    @Test
    void parses_the_nominal_manifest() {
        WorkflowManifest m = parser.parse(VALID);
        assertThat(m.name()).isEqualTo("commande-lifecycle");
        assertThat(m.scope()).isEqualTo("magasin");
        assertThat(m.provenance()).isEqualTo("declared");
        assertThat(m.table()).isEqualTo("connector.t_commandes_csv");
        assertThat(m.column()).isEqualTo("statut");
        assertThat(m.states()).hasSize(3);
        assertThat(m.initialState()).isEqualTo("BROUILLON");
        assertThat(m.states().get(2).terminal()).isTrue();
        assertThat(m.transitions()).hasSize(2);
    }

    /** #1489: a legacy status written OFF or NO is a state code, not a boolean — YAML 1.2's words. */
    @Test
    void yaml_1_1_boolean_words_are_state_codes_and_aliases() {
        WorkflowManifest m = parser.parse(VALID.replace("TERMINE", "OFF").replace("[fini, ok, co]", "[NO, yes]"));
        assertThat(m.states().get(2).code()).isEqualTo("OFF");
        assertThat(m.states().get(2).aliases()).containsExactly("NO", "yes");
        assertThat(m.states().get(2).terminal()).isTrue();   // true stays a boolean
    }

    @Test
    void rejects_wrong_kind() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("kind: Workflow", "kind: Process")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Workflow'");
    }

    /** A scope tag becomes the case-sensitive Keycloak role {@code scope:<tag>}, so a name no
     *  role could carry declares a lifecycle visible to unscoped users and permanently invisible
     *  to every bound one — see #577. */
    @Test
    void rejects_scope_name_no_role_could_carry() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("scope: magasin", "scope: CRM")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.scope")
            .hasMessageContaining("lowercase");
    }

    @Test
    void rejects_non_declared_provenance() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("provenance: declared", "provenance: observed")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not yet supported");
    }

    @Test
    void rejects_missing_provenance() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("  provenance: declared\n", "")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.provenance is required");
    }

    @Test
    void rejects_duplicate_state_codes() {
        String yaml = VALID.replace("- code: EN_COURS", "- code: BROUILLON");
        assertThatThrownBy(() -> parser.parse(yaml))
            .hasMessageContaining("duplicate state code");
    }

    @Test
    void rejects_ambiguous_alias_across_states() {
        String yaml = VALID.replace("aliases: [fini, ok, co]", "aliases: [fini, ip]"); // ip already on EN_COURS
        assertThatThrownBy(() -> parser.parse(yaml))
            .hasMessageContaining("alias 'ip'");
    }

    @Test
    void alias_uniqueness_is_checked_on_the_normalized_form() {
        String yaml = VALID.replace("aliases: [fini, ok, co]", "aliases: [fini, \" IP \"]");
        assertThatThrownBy(() -> parser.parse(yaml))
            .hasMessageContaining("alias");
    }

    @Test
    void rejects_alias_colliding_with_a_code() {
        String yaml = VALID.replace("aliases: [fini, ok, co]", "aliases: [brouillon]");
        assertThatThrownBy(() -> parser.parse(yaml))
            .hasMessageContaining("collides with state code");
    }

    @Test
    void rejects_zero_or_two_initials() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("initial: true", "initial: false")))
            .hasMessageContaining("exactly one state must be initial");
        assertThatThrownBy(() -> parser.parse(
                VALID.replace("label: \"En préparation\"", "initial: true")))
            .hasMessageContaining("exactly one state must be initial");
    }

    @Test
    void rejects_transition_to_undeclared_code() {
        String yaml = VALID.replace("to: TERMINE }", "to: LIVRE }");
        assertThatThrownBy(() -> parser.parse(yaml))
            .hasMessageContaining("undeclared state 'LIVRE'");
    }

    @Test
    void rejects_outgoing_transition_from_terminal_state() {
        String yaml = VALID + "    - { from: [TERMINE], to: EN_COURS }\n";
        assertThatThrownBy(() -> parser.parse(yaml))
            .hasMessageContaining("terminal state 'TERMINE' has an outgoing transition");
    }

    /**
     * The names an ingest really lands — each one a column {@code DynamicTableWriter} creates
     * {@code quoteIdent}-ed from a source's own key. The old grammar ({@code [a-z_][a-z0-9_]*})
     * made a lifecycle undeclarable over every one of them, for a reason the integrator cannot act
     * on: the hub chose the name. See {@code docs/apps/workflows.md#names-the-source-chose}.
     */
    @ParameterizedTest(name = "a column really named {0} can be declared")
    @ValueSource(strings = {"Statut Commande", "MONTANT_€", "c_bpartner.id", "Statut", "état"})
    void a_column_the_source_named_is_declarable(String name) {
        WorkflowManifest m = parser.parse(VALID.replace("column: statut", "column: \"" + name + "\""));
        assertThat(m.column()).isEqualTo(name);
    }

    /**
     * The table half. {@code "t_" + name} is composed under {@code SqlIdentifiers.isPlainIdentifier},
     * which accepts a capital, so {@code connector.t_Orders} is a table the hub creates and the old
     * grammar refused. A fused entity view is watchable too — a taxonomy over a fused status column
     * is the same knowledge one level up (it cannot carry DORMANCY, having no {@code _ingested_at},
     * but nothing else about it differs).
     *
     * <p>The two prefixes do not share an alphabet, and that is not a detail: ingestion gates its
     * target table with {@code isPlainIdentifier} (no leading digit) BEFORE composing, while
     * {@code EntityManifestParser} admits {@code [A-Za-z0-9_]+} — a digit included — and the view
     * compiler folds it to lower case. So {@code connector.v_1customer} is a view the hub really
     * creates, and {@code connector.t_1foo} is a table it never can.
     */
    @ParameterizedTest(name = "a table the hub owns, {0}, can be watched")
    @ValueSource(strings = {"connector.t_Orders", "connector.v_customer",
                            "connector.t_x",           // the shortest name a composition produces
                            "connector.v_1customer",   // an ENTITY may start with a digit
                            "ext.senaite_a"})          // a REST connector's hybrid table (#1816)
    void a_table_the_hub_created_can_be_declared(String table) {
        assertThat(parser.parse(VALID.replace("connector.t_commandes_csv", table)).table())
            .isEqualTo(table);
    }

    /**
     * #1816: a Workflow watches hybrid tables in {@code ext} only (#1820). The bound stays one schema:
     * {@code public}, the hub's own schemas and a malformed {@code ext} name are refused, and the sentence names the
     * three forms.
     */
    @ParameterizedTest(name = "spec.on.table {0} is refused with the three forms")
    @ValueSource(strings = {"ext.", "ext.bad name", "ext.1foo", "ext.a.b", "Ext.x",
                            "core.x", "identity.app_user", "public.x"})
    void a_refused_table_is_told_the_three_forms(String table) {
        assertThatThrownBy(() -> parser.parse(
                VALID.replace("connector.t_commandes_csv", "\"" + table + "\"")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.on.table")
            .hasMessageContaining("connector.t_<table>")
            .hasMessageContaining("connector.v_<entity>")
            .hasMessageContaining("ext.<table>");
    }

    /**
     * A hostile name is no longer this door's business: it is refused by QUOTING, one layer down.
     * Measured against a real PostgreSQL in {@code WorkflowDataTruthIT} (SQLSTATE 42703, not
     * 42601) — the only place it CAN be measured, since a string assertion here would pin my own
     * escaping against itself.
     */
    @Test
    void a_hostile_name_is_no_longer_the_parsers_business() {
        String hostile = "x\"; DROP TABLE connector.t_commandes_csv; --";
        WorkflowManifest m = parser.parse(     // single-quoted YAML: the double quote is literal
            VALID.replace("column: statut", "column: '" + hostile + "'"));
        assertThat(m.column()).isEqualTo(hostile);
    }

    /**
     * The one thing the grammar did that quoting cannot — see {@code requireWatchedTable} for why a
     * privileged reader makes this a security rule rather than a style one. Structural, not
     * grammatical: the schema is the literal {@code connector} and the name carries the hub's own
     * prefix, whatever comes after it.
     *
     * <p>The three {@code connector.*} rows are the sharp ones, and they were accepted before this
     * PR: the schema holds twelve HUB-INTERNAL tables next to the ingest ones, and
     * {@code lumnik_readonly} is granted SELECT on all of them. Watching {@code connector_credential}
     * applied with a clean 200 and the data-truth report handed back up to 200 distinct values of
     * whatever column was named. Watching is for the data the hub ingested, never for the hub.
     */
    @ParameterizedTest(name = "spec.on.table {0} is refused")
    @ValueSource(strings = {"identity.app_user", "core.secret", "t_commandes_csv",
                            "connector.", "Connector.t_x", "xconnector.t_x",
                            "connector.connector_credential", "connector.schema_card",
                            "connector.saved_view",
                            // the PREFIX alone: `isPlainIdentifier("t_")` is true, so the shape
                            // check alone lets it through — the boundary my own row moved
                            "connector.t_", "connector.v_",
                            // a fused view is ALWAYS lowercased at composition
                            // (EntityViewCompiler.viewName), so a capital here can only be a typo —
                            // while `connector.t_Orders` above is a table the hub really creates
                            "connector.v_Customer",
                            // ingestion gates its target table with `plainIdentifier` BEFORE
                            // composing "t_" + it (SourceBlockValidator, KafkaConnectorValidator;
                            // CSV slugs), so no ingest table can start with a digit
                            "connector.t_1foo",
                            // a typo, always: see the javadoc on the asymmetry below
                            "connector.t_commandes_csv ", " connector.t_commandes_csv",
                            "connector.t_commandes csv", "connector.t_commandes\u00A0csv"})
    void refuses_a_table_the_hub_does_not_ingest_into(String table) {
        assertThatThrownBy(() -> parser.parse(
                VALID.replace("connector.t_commandes_csv", "\"" + table + "\"")))
            .hasMessageContaining("spec.on.table");
    }

    @Test
    void refuses_a_column_that_names_nothing() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("column: statut", "column: \"   \"")))
            .hasMessageContaining("spec.on.column");
        assertThatThrownBy(() -> parser.parse(VALID.replace("    column: statut\n", "")))
            .hasMessageContaining("spec.on.column");
    }

    @Test
    void transitions_are_optional_a_taxonomy_alone_is_knowledge() {
        String yaml = VALID.substring(0, VALID.indexOf("  transitions:"));
        assertThat(parser.parse(yaml).transitions()).isEmpty();
    }

    @Test
    void unknown_keys_are_reported_as_dotted_paths() {
        String yaml = VALID.replace("scope: magasin", "scope: magasin\n  scop: typo");
        assertThat(parser.unknownKeys(yaml)).containsExactly("spec.scop");
        assertThat(parser.unknownKeys(VALID)).isEmpty();
    }

    private static final String WITH_DORMANCY = VALID
        .replace("column: statut", "column: statut\n    key: num")
        .replace("provenance: declared", "provenance: declared\n  dormancy:\n    after: 30d");

    @Test
    void parses_key_and_dormancy() {
        WorkflowManifest m = parser.parse(WITH_DORMANCY);
        assertThat(m.key()).isEqualTo("num");
        assertThat(m.dormancy().after()).isEqualTo("30d");
        assertThat(m.dormancy().duration()).isEqualTo(Duration.ofDays(30));
    }

    @Test
    void key_and_dormancy_are_optional_and_absent_by_default() {
        WorkflowManifest m = parser.parse(VALID);
        assertThat(m.key()).isNull();
        assertThat(m.dormancy()).isNull();
    }

    /**
     * #2895: taken at the apply, it then logged an error at every sweep and alerted nobody. One stored before is still read:
     * the tenant's list of Workflows would fail with it.
     */
    @ParameterizedTest
    @ValueSource(strings = { "100000000000000000000d", "1000000000d", "1000000000m" })
    void a_dormancy_too_long_to_count_is_refused(String after) {
        String yaml = WITH_DORMANCY.replace("after: 30d", "after: " + after);
        assertThatThrownBy(() -> strictly(yaml))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.dormancy.after")
            .hasMessageContaining("at most nine digits")
            .hasMessageContaining(after);
        assertThat(parser.parse(yaml).dormancy().after()).isEqualTo(after);
    }

    @ParameterizedTest
    @ValueSource(strings = { "999999999d", "999999999h", "999999999m" })
    void the_longest_dormancy_still_gives_a_date(String after) {
        WorkflowManifest m = strictly(WITH_DORMANCY.replace("after: 30d", "after: " + after));

        assertThat(Instant.now().plus(m.dormancy().duration())).isAfter(Instant.now());
    }

    @Test
    void dormancy_without_key_is_refused() {
        String yaml = VALID.replace("provenance: declared",
            "provenance: declared\n  dormancy:\n    after: 30d");
        assertThatThrownBy(() -> parser.parse(yaml))
            .hasMessageContaining("spec.dormancy requires spec.on.key");
    }

    /**
     * A fused view has no ingest order: the sweep cannot tell a document's latest version on its own (#1588).
     * Dormancy on one therefore needs {@code spec.on.order}, the column that orders a document's versions.
     * Without it the declaration could never fire, and that never resolves, so it is refused rather than
     * reported.
     */
    @Test
    void dormancy_on_a_fused_view_without_an_order_is_refused() {
        assertThatThrownBy(() -> parser.parse(
                WITH_DORMANCY.replace("connector.t_commandes_csv", "connector.v_commandes")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.dormancy on a fused view needs spec.on.order");
    }

    @Test
    void dormancy_on_a_fused_view_with_an_order_is_declarable() {
        WorkflowManifest m = parser.parse(WITH_DORMANCY.replace("connector.t_commandes_csv", "connector.v_commandes")
            .replace("key: num", "key: num\n    order: occurred_at"));
        assertThat(m.dormancy().after()).isEqualTo("30d");
        assertThat(m.order()).isEqualTo("occurred_at");
    }

    /** #1588: the column that orders a document's versions, declared or absent. */
    @Test
    void order_is_read_when_declared() {
        String ordered = VALID.replace("column: statut", "column: statut\n    key: num\n    order: occurred_at");
        assertThat(parser.parse(VALID).order()).isNull();
        assertThat(parser.parse(ordered).order()).isEqualTo("occurred_at");
        assertThat(WorkflowGraph.from(parser.parse(ordered)).order()).isEqualTo("occurred_at");
        assertThat(parser.unknownKeys(ordered)).isEmpty();
    }

    /** An order orders the versions of one document, which the key names: without one it would do nothing. */
    @Test
    void an_order_without_a_key_is_refused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("column: statut", "column: statut\n    order: occurred_at")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.on.order requires spec.on.key");
    }

    @Test
    void a_blank_order_names_nothing() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("column: statut", "column: statut\n    order: \" \"")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.on.order must name a column");
    }

    /** …and the same view without dormancy stays declarable: the taxonomy is the point. */
    @Test
    void a_taxonomy_on_a_fused_view_is_still_declarable() {
        assertThat(parser.parse(VALID.replace("connector.t_commandes_csv", "connector.v_commandes"))
            .dormancy()).isNull();
    }

    /**
     * The asymmetry this PR turns on, and the reason whitespace is refused above but kept here:
     * <b>who chose the name</b>.
     *
     * <p>The TABLE is composed by the hub — {@code "t_" + name} under
     * {@code SqlIdentifiers.isPlainIdentifier}, or {@code "v_" + name} under the entity parser's
     * {@code [A-Za-z0-9_]+}. Neither alphabet holds a space, so whitespace in {@code spec.on.table}
     * cannot be a real name: it is a typo, and accepting it reports {@code tableMissing}, which the
     * page phrases as the LEGITIMATE "declared before ingesting" case. The wrong errand.
     *
     * <p>The COLUMN is copied from the source. A kafka JSON key really can end in a space, and
     * {@code DynamicTableWriter} creates that column verbatim — so stripping or refusing it here
     * would be this door second-guessing a name it did not choose, which is the whole defect this
     * PR exists to remove. A column that does not resolve is honest anyway: the report comes back
     * {@code checkUnavailable} carrying SQLSTATE 42703, not a "not yet ingested" flag.
     */
    @Test
    void a_column_keeps_its_whitespace_because_the_source_chose_it_and_the_table_does_not() {
        assertThat(parser.parse(VALID.replace("column: statut", "column: \"Statut Commande \""))
            .column()).isEqualTo("Statut Commande ");
        assertThatThrownBy(() -> parser.parse(
                VALID.replace("connector.t_commandes_csv", "\"connector.t_commandes_csv \"")))
            .hasMessageContaining("spec.on.table");
    }

    /**
     * The one character a PostgreSQL identifier can NEVER hold — and the whole of that set.
     *
     * <p>Everything else survives quoting, which is why this door stopped filtering names. NUL does
     * not: PostgreSQL cannot store it in any text value, so no column can ever carry it, and a name
     * containing one can never resolve. By the same rule this PR applies to the fused-view dormancy,
     * a condition that can never resolve is a REFUSAL, not a report — the alternative is a manifest
     * that applies with a clean 200 and a probe that fails forever on a character the integrator
     * cannot see in their own YAML.
     *
     * <p>Not a grammar coming back: the complement of "any name at all" has exactly one member.
     * It reaches us only through YAML's {@code \0} escape — a literal NUL is not valid in a YAML
     * stream at all.
     */
    @Test
    void a_name_carrying_the_one_character_postgres_cannot_hold_is_refused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("column: statut", "column: \"a\\0b\"")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.on.column");
        assertThatThrownBy(() -> parser.parse(WITH_DORMANCY.replace("key: num", "key: \"n\\0m\"")))
            .hasMessageContaining("spec.on.key");
    }

    /** The key is a column like any other — same door, same widening, same single refusal left. */
    @Test
    void the_key_is_a_column_name_too() {
        assertThat(parser.parse(WITH_DORMANCY.replace("key: num", "key: \"N° Commande\"")).key())
            .isEqualTo("N° Commande");
        assertThatThrownBy(() -> parser.parse(WITH_DORMANCY.replace("key: num", "key: \"  \"")))
            .hasMessageContaining("spec.on.key");
    }

    @Test
    void after_grammar_is_strict() {
        for (String ok : new String[]{"30d", "2m", "12h"}) {
            assertThat(parser.parse(WITH_DORMANCY.replace("after: 30d", "after: " + ok))
                .dormancy().after()).isEqualTo(ok);
        }
        for (String bad : new String[]{"30", "30 d", "1w", "-5d", "d30"}) {
            assertThatThrownBy(() -> parser.parse(
                    WITH_DORMANCY.replace("after: 30d", "after: \"" + bad + "\"")))
                .hasMessageContaining("spec.dormancy.after");
        }
    }

    /**
     * #1363: the workflow writes its own dormancy sentence, over what the sweep knows. #1588: a name that is not
     * reserved is a column of the watched relation, checked at apply against the relation, not here.
     */
    @Test
    void a_declared_dormancy_message_is_kept_and_may_cite_columns() {
        String withMessage = WITH_DORMANCY.replace("after: 30d",
            "after: 30d\n    message: \"{doc_key} attend en {state_label} depuis le {since}\"");
        assertThat(parser.parse(withMessage).dormancy().message())
            .isEqualTo("{doc_key} attend en {state_label} depuis le {since}");
        assertThat(parser.parse(WITH_DORMANCY).dormancy().message()).isNull();
        assertThat(parser.parse(withMessage.replace("{since}", "{laboratory}")).dormancy().message())
            .contains("{laboratory}");
        assertThatThrownBy(() -> parser.parse(WITH_DORMANCY.replace("after: 30d", "after: 30d\n    message: \"  \"")))
            .hasMessageContaining("spec.dormancy.message");
    }

    /** #1588: columns sent in the payload, never in the sentence — a list of names, empty when absent. */
    @Test
    void dormancy_and_due_declare_fields() {
        assertThat(parser.parse(WITH_DORMANCY.replace("after: 30d", "after: 30d\n    fields: [owner_email, contents]"))
            .dormancy().fields()).containsExactly("owner_email", "contents");
        assertThat(parser.parse(WITH_DORMANCY).dormancy().fields()).isEmpty();
        assertThat(parser.parse(WITH_DUE.replace("states: [en_cours]", "states: [en_cours]\n    fields: [owner]"))
            .due().fields()).containsExactly("owner");
        assertThat(parser.parse(WITH_DUE).due().fields()).isEmpty();
        assertThat(parser.unknownKeys(WITH_DORMANCY.replace("after: 30d", "after: 30d\n    fields: [owner]"))).isEmpty();
    }

    /** Read as a Process reads spec.emit.fields: a list of distinct, non-blank names. */
    @Test
    void fields_is_read_as_a_process_reads_emit_fields() {
        assertThatThrownBy(() -> parser.parse(WITH_DORMANCY.replace("after: 30d", "after: 30d\n    fields: owner")))
            .hasMessageContaining("spec.dormancy.fields must be a list of column names");
        assertThatThrownBy(() -> parser.parse(WITH_DORMANCY.replace("after: 30d", "after: 30d\n    fields: [\" \"]")))
            .hasMessageContaining("spec.dormancy.fields holds a blank or non-text entry");
        assertThatThrownBy(() -> parser.parse(WITH_DUE.replace("states: [en_cours]", "states: [en_cours]\n    fields: [42]")))
            .hasMessageContaining("spec.due.fields holds a blank or non-text entry");
        assertThatThrownBy(() -> parser.parse(WITH_DORMANCY.replace("after: 30d", "after: 30d\n    fields: [owner, owner]")))
            .hasMessageContaining("spec.dormancy.fields names owner twice");
    }

    @Test
    void unknown_keys_under_dormancy_are_reported() {
        String yaml = WITH_DORMANCY.replace("after: 30d", "after: 30d\n    afterr: 1d");
        assertThat(parser.unknownKeys(yaml)).containsExactly("spec.dormancy.afterr");
    }

    @Test
    void duration_units_map_correctly() {
        assertThat(new WorkflowManifest.DormancyDef("2m", null, List.of()).duration())
            .isEqualTo(Duration.ofMinutes(2));
        assertThat(new WorkflowManifest.DormancyDef("12h", null, List.of()).duration())
            .isEqualTo(Duration.ofHours(12));
    }

    /** #1448: a watched due date, on the fused view where a multi-flow lifecycle lives. */
    private static final String WITH_DUE = VALID
        .replace("connector.t_commandes_csv", "connector.v_commandes")
        .replace("column: statut", "column: statut\n    key: num")
        .replace("provenance: declared", "provenance: declared\n  due:\n    column: date_confirmee\n    states: [en_cours]");

    @Test
    void parses_a_due_date_with_its_states_as_declared_codes_and_utc_by_default() {
        WorkflowManifest.DueDef due = parser.parse(WITH_DUE).due();
        assertThat(due.column()).isEqualTo("date_confirmee");
        assertThat(due.states()).containsExactly("EN_COURS");
        assertThat(due.zone()).isNull();
        assertThat(due.zoneId()).isEqualTo(ZoneOffset.UTC);
        assertThat(due.message()).isNull();
        assertThat(parser.parse(VALID).due()).isNull();
    }

    @Test
    void a_declared_zone_is_kept() {
        WorkflowManifest.DueDef due = parser.parse(WITH_DUE.replace("states: [en_cours]",
            "states: [en_cours]\n    zone: Europe/Paris")).due();
        assertThat(due.zone()).isEqualTo("Europe/Paris");
        assertThat(due.zoneId()).isEqualTo(ZoneId.of("Europe/Paris"));
    }

    /** Blank is no zone, as {@code Zones} reads it: the record says absent, not "  ". */
    @Test
    void a_blank_zone_is_no_zone() {
        WorkflowManifest.DueDef due = parser.parse(WITH_DUE.replace("states: [en_cours]",
            "states: [en_cours]\n    zone: \"  \"")).due();
        assertThat(due.zone()).isNull();
        assertThat(due.zoneId()).isEqualTo(ZoneOffset.UTC);
    }

    @Test
    void a_due_date_is_declarable_on_an_ingest_table_too() {
        assertThat(parser.parse(WITH_DUE.replace("connector.v_commandes", "connector.t_commandes_csv"))
            .due().column()).isEqualTo("date_confirmee");
    }

    static Stream<Arguments> dueRefusals() {
        return Stream.of(
            Arguments.of("a due date is per document", WITH_DUE.replace("\n    key: num", ""),
                "spec.due requires spec.on.key"),
            Arguments.of("the column is required", WITH_DUE.replace("    column: date_confirmee\n", ""),
                "spec.due.column"),
            Arguments.of("the column cannot hold a NUL", WITH_DUE.replace("column: date_confirmee", "column: \"a\\0b\""),
                "spec.due.column"),
            Arguments.of("the states are required", WITH_DUE.replace("\n    states: [en_cours]", ""),
                "spec.due.states"),
            Arguments.of("the states cannot be empty", WITH_DUE.replace("[en_cours]", "[]"),
                "spec.due.states"),
            Arguments.of("a state must be declared", WITH_DUE.replace("[en_cours]", "[LIVRE]"),
                "spec.due.states names an undeclared state 'LIVRE'"),
            Arguments.of("an alias is not a state", WITH_DUE.replace("[en_cours]", "[encours]"),
                "spec.due.states names an undeclared state 'encours'"),
            Arguments.of("a terminal state is never overdue", WITH_DUE.replace("[en_cours]", "[TERMINE]"),
                "spec.due.states names the terminal state 'TERMINE'"),
            Arguments.of("a state is named once", WITH_DUE.replace("[en_cours]", "[EN_COURS, en_cours]"),
                "spec.due.states names 'en_cours' twice"),
            Arguments.of("an unknown zone", WITH_DUE.replace("states: [en_cours]", "states: [en_cours]\n    zone: Mars/Olympus"),
                "spec.due: 'zone' is not a time zone: \"Mars/Olympus\""),
            Arguments.of("a blank message", WITH_DUE.replace("states: [en_cours]", "states: [en_cours]\n    message: \"  \""),
                "spec.due.message must not be blank"),
            Arguments.of("due is a map", WITH_DUE.replace("due:\n    column: date_confirmee\n    states: [en_cours]", "due: tomorrow"),
                "spec.due must be a map"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("dueRefusals")
    void refuses_a_malformed_due_date(String rule, String manifest, String expected) {
        assertThatThrownBy(() -> parser.parse(manifest))
            .as(rule)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(expected);
    }

    @Test
    void a_due_message_may_name_what_the_sweep_knows() {
        String yaml = WITH_DUE.replace("states: [en_cours]",
            "states: [en_cours]\n    message: \"Ligne {doc_key} : due le {due}, toujours {state_label} ({state}, {workflow})\"");
        assertThat(parser.parse(yaml).due().message()).startsWith("Ligne {doc_key}");
    }

    @Test
    void unknown_keys_under_due_are_reported() {
        assertThat(parser.unknownKeys(WITH_DUE.replace("states: [en_cours]", "states: [en_cours]\n    zones: UTC")))
            .containsExactly("spec.due.zones");
    }

    private static final String CHECKED = VALID.replace("  states:", "  check:\n    trigger: ingestion\n  states:");

    /** #1589: the check after each import is asked for, never assumed. */
    @Test
    void the_check_runs_after_each_import_only_when_declared() {
        assertThat(parser.parse(VALID).checkOnIngestion()).isFalse();
        assertThat(parser.parse(CHECKED).checkOnIngestion()).isTrue();
        assertThat(parser.unknownKeys(CHECKED)).isEmpty();
        assertThat(parser.unknownKeys(CHECKED.replace("trigger:", "triggr:"))).containsExactly("spec.check.triggr");
    }

    /** #2164: a run reports the REST tables it wrote too, so the check after each import watches an ext table. */
    @Test
    void the_check_after_each_import_watches_an_ext_table() {
        assertThat(parser.parse(CHECKED.replace("connector.t_commandes_csv", "ext.x")).checkOnIngestion()).isTrue();
        assertThat(parser.parse(CHECKED.replace("connector.t_commandes_csv", "connector.t_x")).checkOnIngestion())
            .isTrue();
    }

    static Stream<Arguments> checkRefusals() {
        return Stream.of(
            Arguments.of("the apply always checks", CHECKED.replace("trigger: ingestion", "trigger: apply"),
                "spec.check.trigger must be 'ingestion'"),
            Arguments.of("an unknown trigger", CHECKED.replace("trigger: ingestion", "trigger: schedule"),
                "spec.check.trigger must be 'ingestion'"),
            Arguments.of("a boolean is not a trigger", CHECKED.replace("trigger: ingestion", "trigger: true"),
                "spec.check.trigger must be a string"),
            Arguments.of("a trigger is required", CHECKED.replace("    trigger: ingestion\n", "    {}\n"),
                "spec.check.trigger is required"),
            Arguments.of("check is a map", CHECKED.replace("check:\n    trigger: ingestion", "check: ingestion"),
                "spec.check must be a map {trigger}"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("checkRefusals")
    void refuses_a_malformed_check(String rule, String manifest, String expected) {
        assertThatThrownBy(() -> parser.parse(manifest))
            .as(rule)
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(expected);
    }

    // ── spec.entries (#2232, export-on-workflow-entry spec §5) ───────────────────────────────────

    private static final String LOADING = """
        apiVersion: apps.lumnik.io/v1
        kind: Workflow
        metadata:
          name: loading
        spec:
          scope: logistics
          provenance: declared
          on:
            table: connector.t_loading
            column: status
            key: loading_no
          states:
            - { code: PREPARING, initial: true }
            - { code: READY, aliases: [Prêt] }
            - { code: SHIPPED, terminal: true }
          transitions:
            - { from: [PREPARING], to: READY }
            - { from: [READY], to: SHIPPED }
          entries:
            - name: ready-to-ship
              states: [" ready ", shipped]
        """;

    @Test
    void entries_keep_declared_codes() {
        WorkflowManifest m = parser.parse(LOADING);
        assertThat(m.entries()).containsExactly(
            new WorkflowManifest.EntryDef("ready-to-ship", List.of("READY", "SHIPPED")));
        assertThat(WorkflowGraph.from(m).entries()).isEqualTo(m.entries());
    }

    @Test
    void no_entries_is_an_empty_list() {
        assertThat(parser.parse(VALID).entries()).isEmpty();
    }

    static Stream<Arguments> entryRefusals() {
        String entries = "    - name: ready-to-ship\n      states: [\" ready \", shipped]\n";
        StringBuilder seventeen = new StringBuilder();
        for (int i = 0; i < 17; i++) seventeen.append("    - { name: e").append(i).append(", states: [READY] }\n");
        return Stream.of(
            Arguments.of(LOADING.replace(entries, "").replace("  entries:\n", "  entries: x\n"),
                "spec.entries must be a list of {name, states}"),
            Arguments.of(LOADING.replace(entries, seventeen.toString()),
                "spec.entries holds 17 entries — at most 16"),
            Arguments.of(LOADING.replace("name: ready-to-ship", "name: \" Ready \""),
                "spec.entries[0].name must match [a-z0-9-]+"),
            Arguments.of(LOADING.replace(entries, entries + entries),
                "spec.entries[1].name 'ready-to-ship' is declared twice"),
            Arguments.of(LOADING.replace("states: [\" ready \", shipped]", "states: []"),
                "spec.entries[0].states must name at least one state"),
            Arguments.of(LOADING.replace("states: [\" ready \", shipped]", "states: [Prêt]"),
                "spec.entries[0].states names 'Prêt', an alias of READY — name the code"),
            Arguments.of(LOADING.replace("states: [\" ready \", shipped]", "states: [LOADED]"),
                "spec.entries[0].states names an undeclared state 'LOADED' — name a state code"),
            Arguments.of(LOADING.replace("states: [\" ready \", shipped]", "states: [READY, ready]"),
                "spec.entries[0].states names READY twice"),
            Arguments.of(LOADING.replace("    key: loading_no\n", ""),
                "spec.entries requires spec.on.key: a document needs an identity"),
            Arguments.of(LOADING.replace("connector.t_loading", "connector.v_loading"),
                "spec.entries is not supported on a fused view (connector.v_*) yet"),
            Arguments.of(LOADING.replace("    key: loading_no\n", "    key: loading_no\n    order: loaded_at\n"),
                "spec.entries is not supported with spec.on.order yet: an entry reads a document's versions in the "
                    + "order they were written"),
            Arguments.of(LOADING.replace("name: ready-to-ship", "name: " + "r".repeat(96)),
                "spec.entries[0].name: its event type workflow.entered.loading." + "r".repeat(96)
                    + " is 121 characters — at most 120: shorten the entry or the workflow name"));
    }

    @ParameterizedTest
    @MethodSource("entryRefusals")
    void an_entry_is_refused_with_the_fix(String yaml, String expected) {
        assertThatThrownBy(() -> parser.parse(yaml))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(expected);
    }

    @Test
    void an_unknown_entry_key_is_named_and_the_surface_lists_entries() {
        String yaml = LOADING.replace("name: ready-to-ship", "name: ready-to-ship\n      when: x");
        assertThat(parser.unknownKeys(yaml)).hasSize(1).first().asString().contains("entries").endsWith("when");
        assertThat(WorkflowManifestParser.honoredSurface()).contains("entries[] {name, states}");
    }

    private WorkflowManifest strictly(String yaml) {
        return parser.parseStrictly(parser.readTree(yaml));
    }

    /**
     * #2744: at the apply door, a flag that is no boolean and a list that is no list are refused by their path. Read
     * leniently they were left out: a finished document raised dormancy decisions, with « Applied » as the answer.
     */
    static Stream<Arguments> writtenOtherwise() {
        Stream<Arguments> flags = Stream.of("yes", "\"true\"", "'false'", "1", "[true]", "{a: true}").flatMap(v -> Stream.of(
            Arguments.of(VALID.replace("initial: true", "initial: " + v), "spec.states[0].initial must be true or false, without quotes"),
            Arguments.of(VALID.replace("terminal: true", "terminal: " + v), "spec.states[2].terminal must be true or false, without quotes")));
        Stream<Arguments> lists = Stream.of("en cours", "{a: en cours}", "1", "true", "\"\"").map(v ->
            Arguments.of(VALID.replace("[en cours, encours, ip]", v), "spec.states[1].aliases must be a list of aliases"));
        Stream<Arguments> items = Stream.of("[a]", "{a: b}", "null", "\"\"", "\"  \"").map(v ->
            Arguments.of(VALID.replace("[en cours, encours, ip]", "[ok1, " + v + "]"), "spec.states[1].aliases[1] must be one of the aliases"));
        String edges = VALID.substring(VALID.indexOf("  transitions:"));
        return Stream.of(flags, lists, items, Stream.of(
            Arguments.of(VALID.replace(edges, "  transitions: BROUILLON -> EN_COURS\n"), "spec.transitions must be a list of transitions"),
            Arguments.of(VALID.replace(edges, "  transitions: { from: [BROUILLON], to: EN_COURS }\n"), "spec.transitions must be a list of transitions"),
            Arguments.of(VALID.replace("from: [EN_COURS]", "from: EN_COURS"), "spec.transitions[1].from must be a list of state codes"),
            Arguments.of(VALID.replace(VALID.substring(VALID.indexOf("  states:"), VALID.indexOf("  transitions:")),
                "  states: { a: { code: BROUILLON, initial: true } }\n"), "spec.states must be a list of states")
        )).flatMap(s -> s);
    }

    @ParameterizedTest
    @MethodSource("writtenOtherwise")
    void theApplyDoorRefusesAFlagOrAListWrittenOtherwise(String yaml, String refusal) {
        assertThat(yaml).isNotEqualTo(VALID);
        assertThatThrownBy(() -> strictly(yaml)).isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith(refusal);
    }

    /** Absent, null, an empty list, a code written as a number: read as before. */
    @Test
    void whatIsLeftOutOrEmptyPassesTheApplyDoor() {
        assertThat(strictly(VALID)).isEqualTo(parser.parse(VALID));
        String loose = VALID.replace("terminal: true", "terminal: null").replace("[fini, ok, co]", "[]")
            .replace("[en cours, encours, ip]", "[10, true]");
        assertThat(strictly(loose)).isEqualTo(parser.parse(loose));
        String noEdges = VALID.substring(0, VALID.indexOf("  transitions:")) + "  transitions:\n";
        assertThat(strictly(noEdges).transitions()).isEmpty();
    }

    /** A manifest applied before #2744 is still read, as it was. */
    @Test
    void aStoredManifestIsReadAsItWasApplied() {
        WorkflowManifest stored = parser.parse(VALID.replace("terminal: true", "terminal: yes").replace("[fini, ok, co]", "fini"));
        assertThat(stored.states().get(2).terminal()).isFalse();
        assertThat(stored.states().get(2).aliases()).isEmpty();
    }
}

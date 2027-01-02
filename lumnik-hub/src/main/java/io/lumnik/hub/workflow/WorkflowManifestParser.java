package io.lumnik.hub.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.mapping.MappingValidationException;
import io.lumnik.hub.connector.mapping.Zones;
import io.lumnik.hub.event.EventPatterns;
import io.lumnik.hub.manifest.ManifestKeys;
import io.lumnik.hub.manifest.ManifestSurface;
import io.lumnik.hub.sql.SqlIdentifiers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Parses a kind:Workflow YAML manifest — the declarative document lifecycle. Structural
 * refusals only; the data-truth confrontation (values actually present in the table) is
 * WorkflowDataTruth's job at apply time. An ambiguous alias is a contradiction in the
 * declaration and is refused; an undeclared VALUE in the data is reality and is reported,
 * never refused.
 */
public class WorkflowManifestParser {

    private static final String METADATA = "metadata";

    private static final Set<String> ROOT_KEYS = Set.of("apiVersion", "kind", METADATA, "spec");
    private static final Set<String> METADATA_KEYS = Set.of("name");
    private static final Set<String> SPEC_KEYS =
        Set.of("scope", "provenance", "on", "check", "states", "transitions", "dormancy", "due", "entries");
    private static final Set<String> ON_KEYS = Set.of("table", "column", "key", "order");
    private static final Set<String> CHECK_KEYS = Set.of("trigger");
    private static final Set<String> STATE_KEYS = Set.of("code", "label", "aliases", "initial", "terminal");
    private static final Set<String> TRANSITION_KEYS = Set.of("from", "to");
    private static final Set<String> DORMANCY_KEYS = Set.of("after", "message", "fields");
    private static final Set<String> DUE_KEYS = Set.of("column", "states", "zone", "message", "fields");
    private static final Set<String> ENTRY_KEYS = Set.of("name", "states");

    private static final ManifestSurface SURFACE = ManifestSurface.builder()
        .group("", "root", ROOT_KEYS)
        .group(METADATA, "metadata", METADATA_KEYS)
        .group("spec", "spec", SPEC_KEYS)
        .group("spec.on", "spec.on", ON_KEYS)
        .group("spec.check", "spec.check", CHECK_KEYS)
        .group("spec.dormancy", "spec.dormancy", DORMANCY_KEYS)
        .group("spec.due", "spec.due", DUE_KEYS)
        .group("spec.states[]", "states[]", STATE_KEYS)
        .group("spec.transitions[]", "transitions[]", TRANSITION_KEYS)
        .group("spec.entries[]", "entries[]", ENTRY_KEYS)
        .build();

    /** What a workflow may watch — see {@link #requireWatchedTable}. {@code t_} is
     *  DynamicTableRegistry's ingest convention, and {@code v_} an EntityViewCompiler fused view. */
    private static final String SCHEMA = "connector";
    private static final String SCHEMA_PREFIX = SCHEMA + ".";
    private static final String INGEST_PREFIX = SCHEMA_PREFIX + "t_";
    private static final String FUSED_VIEW_PREFIX = SCHEMA_PREFIX + "v_";
    /** {@code ext}: the Workflow's allowlist choice (#1816). The sweep reads on the admin datasource, so the schemas
     *  it accepts are an explicit list. */
    static final String HYBRID_PREFIX = "ext.";
    private static final List<String> WATCHABLE = List.of(INGEST_PREFIX, FUSED_VIEW_PREFIX, HYBRID_PREFIX);
    /** {@code EntityManifestParser} admits {@code [A-Za-z0-9_]+} and {@code EntityViewCompiler}
     *  folds it — so the composed suffix is exactly that alphabet, lower-cased. A leading DIGIT is
     *  legal here and illegal under {@code t_}: the two prefixes do not share an alphabet. */
    private static final String FUSED_VIEW_NAME_RX = "[a-z0-9_]+";
    private static final String AFTER_RX = "[0-9]+[mhd]";
    /** What the apply door takes: nine digits, as the filters' clocks read. More could not be added to a date (#2895). */
    private static final String COUNTABLE_RX = "[0-9]{1,9}[mhd]";
    /** The one trigger {@code spec.check} knows besides the apply, which always checks. */
    private static final String INGESTION_TRIGGER = "ingestion";
    /** A Workflow's {@code metadata.name}; an Export naming one in {@code spec.on} checks it the same way (#2233). */
    public static final String NAME_RX = "[a-z0-9-]+";
    /** An entry's name becomes a segment of its event type: the same alphabet as {@code metadata.name}. */
    public static final String ENTRY_NAME_RX = NAME_RX;
    private static final int MAX_ENTRIES = 16;
    /** An entry's event type, {@code workflow.entered.<workflow>.<entry>}, fits core.event_outbox.event_type. */
    public static final String ENTERED_PREFIX = EventPatterns.ENTERED_PREFIX;
    private static final int MAX_EVENT_TYPE = 120;

    /** Alias/code matching normalization — trim + lowercase. Excel reality is dirty input, not error. */
    public static String norm(String s) {
        return s.trim().toLowerCase(Locale.ROOT);
    }

    /** {@code expression}, text, trimmed as {@link #norm} trims: SQL's own {@code btrim} takes the space alone (#2838). */
    public static String trimmedSql(String expression) {
        return "btrim(" + expression + ", " + TRIMMED + ")";
    }

    /** Every character {@link String#trim} takes off, as an SQL literal: 1 to 32, PostgreSQL's text holding no NUL. */
    private static final String TRIMMED = IntStream.rangeClosed(1, ' ').mapToObj("\\%03o"::formatted)
        .collect(Collectors.joining("", "E'", "'"));

    /**
     * A manifest is a CATALOGUE of rules, not a knot: an envelope, the column it watches, the states,
     * the transitions. Each movement is named for what it requires, so this method reads as the table
     * of contents it always was. All 21 refusals are pinned one-for-one by WorkflowManifestParserTest,
     * which is what makes the split safe.
     */
    public WorkflowManifest parse(String yaml) {
        return parse(readTree(yaml));
    }

    /**
     * {@link #parse(JsonNode)} for the apply door: a flag or a list written otherwise is refused, where a stored manifest
     * reads it as absent (#2744). A finished document whose {@code terminal: yes} is left out raises dormancy decisions. So is
     * a dormancy too long to count, which a stored one may hold: refused there, it would take the tenant's other Workflows along.
     */
    public WorkflowManifest parseStrictly(JsonNode root) {
        JsonNode spec = root.path("spec");
        ManifestKeys.requireList(spec, "states", "spec.states", "states");
        int i = 0;
        for (JsonNode s : spec.path("states")) {
            String at = "spec.states[" + i++ + "]";
            ManifestKeys.requireBoolean(s, "initial", at + ".initial");
            ManifestKeys.requireBoolean(s, "terminal", at + ".terminal");
            ManifestKeys.requireValues(s, "aliases", at + ".aliases", "aliases");
        }
        ManifestKeys.requireList(spec, "transitions", "spec.transitions", "transitions {from, to}");
        i = 0;
        for (JsonNode t : spec.path("transitions")) {
            ManifestKeys.requireValues(t, "from", "spec.transitions[" + i++ + "].from", "state codes");
        }
        WorkflowManifest m = parse(root);
        if (m.dormancy() != null && !m.dormancy().after().matches(COUNTABLE_RX)) throw new IllegalArgumentException(
            "spec.dormancy.after takes a number of at most nine digits, then m, h or d (e.g. 30d): " + m.dormancy().after());
        return m;
    }

    public WorkflowManifest parse(JsonNode root) {
        requireWorkflowKind(root);
        JsonNode meta = root.path(METADATA);
        JsonNode spec = root.path("spec");

        String name = requireSimpleName(meta);
        String scope = requireScope(spec);
        String provenance = requireDeclaredProvenance(spec);

        Watched watched = requireWatchedColumn(spec);
        WorkflowManifest.DormancyDef dormancy = optionalDormancy(spec, watched);

        Declared declared = requireStates(spec);
        List<WorkflowManifest.TransitionDef> transitions = requireTransitions(spec, declared);
        WorkflowManifest.DueDef due = optionalDue(spec, watched, declared);
        List<WorkflowManifest.EntryDef> entries = optionalEntries(spec, name, watched, declared);

        return new WorkflowManifest(name, scope, provenance, watched.table(), watched.column(),
            watched.key(), checkOnIngestion(spec), watched.order(), dormancy, due,
            List.copyOf(declared.states()), List.copyOf(transitions), entries);
    }

    /** The column this workflow watches, the optional business key linking a document's versions, and the
     *  optional column ordering those versions (#1588). */
    private record Watched(String table, String column, String key, String order) {}

    /** The declared states, with their codes normalized once for every later membership test. */
    private record Declared(List<WorkflowManifest.StateDef> states, Set<String> codes) {}

    /**
     * Parses once, catching broadly (SnakeYAML/Jackson raise a mix of checked and unchecked
     * failures for a null or malformed body — the existing message must fire for both; an empty
     * or blank-only body does not throw here at all, {@link #parse(JsonNode)} refuses it with its
     * ordinary "kind must be 'Workflow'" check instead). Package-visible so the door can call it
     * once and reuse the node for both parse() and unknownKeys().
     */
    JsonNode readTree(String yaml) {
        return SURFACE.readTree(yaml, "Workflow");
    }

    private static void requireWorkflowKind(JsonNode root) {
        if (!"Workflow".equals(ManifestKeys.text(root, "kind")))
            throw new IllegalArgumentException("kind must be 'Workflow'");
    }

    /**
     * Split from the formerly-fused "metadata.name is required and must be a simple
     * identifier..." sentence — a blank name and a malformed one are different rules and now get
     * different messages (#579's message-drift table).
     */
    private static String requireSimpleName(JsonNode meta) {
        String name = ManifestKeys.requiredText(meta, "name", "metadata.name");
        if (!name.matches(NAME_RX))
            throw new IllegalArgumentException(
                "metadata.name must be a simple identifier (a-z, 0-9, -): " + name);
        return name;
    }

    private static String requireScope(JsonNode spec) {
        return ManifestKeys.scopeTag(ManifestKeys.requiredText(spec, "scope", "spec.scope"));
    }

    private static String requireDeclaredProvenance(JsonNode spec) {
        String provenance = ManifestKeys.text(spec, "provenance");
        if (Text.blank(provenance))
            throw new IllegalArgumentException("spec.provenance is required ('declared')");
        if (!"declared".equals(provenance))
            throw new IllegalArgumentException("spec.provenance '" + provenance
                + "' not yet supported (v1 accepts only 'declared')");
        return provenance;
    }

    /**
     * The identifiers that ride into SQL. They ride QUOTED — {@code SqlIdentifiers.quoteIdent} at
     * every builder (WorkflowDataTruth, WorkflowDormancySweep) — so escaping, not a character
     * grammar, is what stops an injection: a hostile name resolves to a column that does not exist.
     * This is the same defence kind:View has used since it shipped, and the reason the name itself
     * is free: ingestion lands a source's keys VERBATIM (DynamicTableWriter quotes each one), so
     * {@code Statut Commande}, {@code MONTANT_€} and {@code c_bpartner.id} are columns a customer
     * really has, and a grammar here would make their lifecycle undeclarable for a reason the
     * integrator cannot act on — the hub chose the name.
     *
     * <p>One refusal is NOT grammatical and stays: the watched table must be one ingestion owns
     * (see {@link #requireWatchedTable}). The dormancy sweep reads on the admin (BYPASSRLS)
     * datasource, so a workflow declared over {@code identity.app_user} would read every tenant's
     * rows and copy the watched values into {@code core.event_outbox} payloads. Quoting confines
     * nothing; that check does.
     */
    private static Watched requireWatchedColumn(JsonNode spec) {
        JsonNode on = spec.path("on");
        String table = requireWatchedTable(ManifestKeys.text(on, "table"));
        String column = requireNamed(ManifestKeys.text(on, "column"), "spec.on.column");
        String key = ManifestKeys.text(on, "key");
        if (key != null) requireNamed(key, "spec.on.key");
        String order = ManifestKeys.text(on, "order");
        if (order != null) {
            requireNamed(order, "spec.on.order");
            if (key == null)
                throw new IllegalArgumentException("spec.on.order requires spec.on.key: it orders the versions of one "
                    + "document, and the key names the document");
        }
        return new Watched(table, column, key, order);
    }

    /**
     * When the declaration is confronted with the data besides the apply, which always does it (#1589).
     * {@code spec.check} says WHEN; {@code spec.on} says WHAT is watched. A trigger is a word, so a new
     * one is a new value rather than a new switch, and an unknown one is refused, never ignored.
     *
     * <p>A REST table may be watched: a run reports the hybrid tables it wrote as the {@code t_*} ones (#2164).
     */
    private static boolean checkOnIngestion(JsonNode spec) {
        JsonNode check = spec.path("check");
        if (check.isMissingNode() || check.isNull()) return false;
        if (!check.isObject())
            throw new IllegalArgumentException("spec.check must be a map {trigger} (got "
                + MappingValidationException.typeName(check) + ")");
        String trigger = ManifestKeys.strictRequiredText(check, "trigger", "spec.check.trigger");
        if (!INGESTION_TRIGGER.equals(trigger))
            throw new IllegalArgumentException("spec.check.trigger must be '" + INGESTION_TRIGGER + "' (got '"
                + trigger + "'): the apply always checks, and 'ingestion' re-checks after each completed run");
        return true;
    }

    /**
     * WHERE a workflow may watch — the one refusal quoting cannot make, per the javadoc above.
     *
     * <p>The schema alone is not enough, and that is not a detail: {@code connector} holds twelve
     * HUB-INTERNAL tables beside the ingested ones ({@code connector_credential}, {@code schema_card},
     * {@code saved_view}, …). They are never data, whatever the grants say: watching one would make the data-truth
     * report hand its column's values back in the apply response.
     * The prefixes are the hub's own conventions for "a table ingestion created" — the same
     * blast-radius bound {@code DynamicTableRegistry.isHubDynamicTable} draws for purge, and the
     * reason this is an allowlist rather than a list of internal tables to keep up to date.
     *
     * <p>The SHAPE is checked with {@link SqlIdentifiers#isPlainIdentifier} — not a grammar invented
     * here, but the very predicate the hub COMPOSES these names under ({@code "t_" + name} in every
     * connector type, {@code "v_" + name} over the entity parser's {@code [A-Za-z0-9_]+}). It is the
     * one place a character rule is honest, because this name is ours and not the source's: it
     * accepts the capital in {@code t_Orders}, and refuses the trailing space in
     * {@code t_orders␠}, which cannot be a real table and would otherwise be reported as
     * {@code tableMissing} — the flag the page phrases as the legitimate "declared before ingesting"
     * case, so the typo would be answered with the wrong errand. A COLUMN is the opposite and keeps
     * its whitespace: the source chose that name, not us.
     *
     * <p>The length test is not redundant with the shape one: {@code isPlainIdentifier("t_")} is
     * TRUE, so the prefix alone would satisfy a shape check and apply as a table the hub can never
     * have created. Both halves are needed — the prefix must be a prefix OF something. See
     * {@link #composedAs} for the per-prefix clauses.
     */
    private static String requireWatchedTable(String table) {
        if (table == null || WATCHABLE.stream().noneMatch(p -> composedAs(table, p)))
            throw new IllegalArgumentException("spec.on.table is required and must name a table "
                + "ingestion owns (" + INGEST_PREFIX + "<table> or " + HYBRID_PREFIX + "<table>) or a "
                + "fused entity view (" + FUSED_VIEW_PREFIX + "<entity>, always lower-case), spelled the way "
                + "the hub created it (letters, digits and underscores — a space is a typo): " + table);
        return table;
    }

    /**
     * Does this name look like what the hub COMPOSES under that prefix? Each clause mirrors one step
     * of a real composition, which is why none of them is a grammar of our invention:
     * {@code isPlainIdentifier} is the predicate ingestion gates its target table with BEFORE
     * composing {@code "t_" + name} (SourceBlockValidator, KafkaConnectorValidator; the CSV door
     * slugs), and {@link #FUSED_VIEW_NAME_RX} is the entity parser's alphabet after
     * {@code EntityViewCompiler}'s fold. An {@code ext} name gets the {@code t_} clause.
     *
     * <p>It tests the COMPONENT, never the composed token: {@code isPlainIdentifier("t_1foo")} is
     * true while {@code isPlainIdentifier("1foo")} is false, so validating the whole thing would
     * admit a table no ingest can create. And the two prefixes do NOT share an alphabet — an entity
     * may be named {@code 1customer}, so {@code connector.v_1customer} is real where
     * {@code connector.t_1foo} is not. Likewise {@code t_Orders} exists (a connector's target table
     * is never folded) while {@code v_Customer} cannot. Each accepted typo would come back as
     * {@code tableMissing}, the flag the page phrases as the legitimate "declared before ingesting"
     * case — the wrong errand.
     */
    private static boolean composedAs(String table, String prefix) {
        if (!table.startsWith(prefix) || table.length() == prefix.length()) return false;
        String name = table.substring(prefix.length());          // the COMPONENT, not the composed token
        return FUSED_VIEW_PREFIX.equals(prefix)
            ? name.matches(FUSED_VIEW_NAME_RX)
            : SqlIdentifiers.isPlainIdentifier(name);
    }

    /** A name that names nothing is the one column-shaped refusal left — everything else is a name.
     *  Worded for both callers: {@code column} is required, {@code key} is optional but, once
     *  written, must say something. */
    private static String requireNamed(String name, String path) {
        if (Text.blank(name))
            throw new IllegalArgumentException(path + " must name a column (got: " + name + ")");
        if (name.indexOf('\0') >= 0)
            throw new IllegalArgumentException(path + " contains a NUL, which no PostgreSQL "
                + "identifier can hold — the column it names cannot exist, now or ever. It is "
                + "invisible in the manifest: look for a \\0 escape in a double-quoted scalar");
        return name;
    }

    /**
     * Dormancy is the WATCHED half of a workflow, and not every watchable target can carry it.
     *
     * <p>A fused entity view carries no ingest order, and may hold several rows per key (one per event,
     * say): the sweep cannot tell a document's latest version on its own. Dormancy on a view therefore
     * needs {@code spec.on.order}, the column that orders a document's versions (#1588); the ties and the
     * unreadable keys are the sweep's business. Without it the declaration could never fire, which never
     * resolves, so it is a refusal, not a report.
     *
     * <p>It is checked BEFORE the key: sending someone to add {@code spec.on.key} when no key can
     * help is the wrong errand. (An entity manifest could in principle map a canonical column
     * literally named {@code _ingested_at} — {@code RESERVED} only holds {@code _conflicts},
     * {@code _src}, {@code _ord} — but all three would have to be mapped, as text, for the ordering
     * to mean anything. Not a use case; the refusal says what it wants instead.)
     */
    private static WorkflowManifest.DormancyDef optionalDormancy(JsonNode spec, Watched watched) {
        JsonNode dorm = spec.path("dormancy");
        if (dorm.isMissingNode() || dorm.isNull()) return null;
        if (watched.table().startsWith(FUSED_VIEW_PREFIX) && watched.order() == null)
            throw new IllegalArgumentException("spec.dormancy on a fused view needs spec.on.order: a view has "
                + "no ingest order, so name the column that orders a document's versions ("
                + watched.table() + ")");
        String key = watched.key();
        if (key == null)
            throw new IllegalArgumentException(
                "spec.dormancy requires spec.on.key (dormancy is per-document; "
                    + "the key links a document's versions)");
        String after = ManifestKeys.text(dorm, "after");
        if (after == null || !after.matches(AFTER_RX))
            throw new IllegalArgumentException(
                "spec.dormancy.after is required and must match " + AFTER_RX
                    + " (e.g. 30d, 12h, 2m): " + after);
        String message = ManifestKeys.text(dorm, "message");
        if (message != null) requireSaysSomething(message, "spec.dormancy.message");
        return new WorkflowManifest.DormancyDef(after, message,
            ManifestKeys.columnNames(dorm.path("fields"), "spec.dormancy.fields"));
    }

    /**
     * A watched due date (#1448) — the clock is a date the DATA carries, where dormancy's is our
     * first sighting. It is admitted on a fused view without {@code spec.on.order}, read row by row as
     * before #1588: the view is where a lifecycle spread over several flows lives. A view holding several
     * rows per key needs the order to pick one, and the apply report counts the keys concerned.
     *
     * <p>Its states must be declared codes (an alias is a raw value, not a state) and non-terminal:
     * a terminal document can never be late, so naming one is a contradiction, not a wish. Whether
     * the column exists, and is a date, is the data's business and is reported, never refused here:
     * declaring before ingesting is a legitimate order.
     */
    private static WorkflowManifest.DueDef optionalDue(JsonNode spec, Watched watched, Declared declared) {
        JsonNode due = spec.path("due");
        if (due.isMissingNode() || due.isNull()) return null;
        if (!due.isObject())
            throw new IllegalArgumentException("spec.due must be a map {column, states, zone, message, fields} (got "
                + MappingValidationException.typeName(due) + ")");
        if (watched.key() == null)
            throw new IllegalArgumentException(
                "spec.due requires spec.on.key (a due date is per document; the key names the document)");
        String column = requireNamed(ManifestKeys.text(due, "column"), "spec.due.column");
        List<String> states = requireDueStates(due.path("states"), declared);
        String zone = ManifestKeys.text(due, "zone");
        Zones.whyNot(zone).ifPresent(why -> { throw new IllegalArgumentException("spec.due: " + why); });
        if (Text.blank(zone)) zone = null;   // blank is no zone, as Zones reads it
        String message = ManifestKeys.text(due, "message");
        if (message != null) requireSaysSomething(message, "spec.due.message");
        return new WorkflowManifest.DueDef(column, states, zone, message,
            ManifestKeys.columnNames(due.path("fields"), "spec.due.fields"));
    }

    /**
     * {@code spec.entries[]} (#2232): named sets of declared states. A document needs an identity to enter, so the key
     * is required; a fused view is not watched this way yet. A state is named by its code: an alias is the data's
     * spelling, resolved before the set is read.
     */
    private static List<WorkflowManifest.EntryDef> optionalEntries(JsonNode spec, String workflowName, Watched watched,
                                                                   Declared declared) {
        JsonNode node = spec.path("entries");
        if (node.isMissingNode() || node.isNull()) return List.of();
        if (!node.isArray()) throw new IllegalArgumentException("spec.entries must be a list of {name, states}");
        if (node.size() > MAX_ENTRIES)
            throw new IllegalArgumentException("spec.entries holds " + node.size() + " entries — at most " + MAX_ENTRIES);
        if (watched.key() == null)
            throw new IllegalArgumentException("spec.entries requires spec.on.key: a document needs an identity");
        if (watched.table().startsWith(FUSED_VIEW_PREFIX))
            throw new IllegalArgumentException("spec.entries is not supported on a fused view (connector.v_*) yet");
        // a declared order says the versions do not arrive in the order they are written: an entry reads them so
        if (watched.order() != null)
            throw new IllegalArgumentException("spec.entries is not supported with spec.on.order yet: an entry reads "
                + "a document's versions in the order they were written");
        List<WorkflowManifest.EntryDef> entries = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < node.size(); i++) {
            String at = "spec.entries[" + i + "]";
            JsonNode e = node.get(i);
            String name = e.path("name").isTextual() ? e.path("name").asText() : "";
            if (!name.matches(ENTRY_NAME_RX))
                throw new IllegalArgumentException(at + ".name must match " + ENTRY_NAME_RX);
            if (!names.add(name))
                throw new IllegalArgumentException(at + ".name '" + name + "' is declared twice");
            String type = ENTERED_PREFIX + workflowName + "." + name;
            if (type.length() > MAX_EVENT_TYPE)
                throw new IllegalArgumentException(at + ".name: its event type " + type + " is " + type.length()
                    + " characters — at most " + MAX_EVENT_TYPE + ": shorten the entry or the workflow name");
            entries.add(new WorkflowManifest.EntryDef(name, requireEntryStates(e.path("states"), at, declared)));
        }
        return List.copyOf(entries);
    }

    private static List<String> requireEntryStates(JsonNode node, String at, Declared declared) {
        if (!node.isArray() || node.isEmpty())
            throw new IllegalArgumentException(at + ".states must name at least one state");
        List<String> states = new ArrayList<>();
        for (JsonNode n : node) {
            String named = n.asText();
            WorkflowManifest.StateDef state = declared.states().stream()
                .filter(s -> norm(s.code()).equals(norm(named))).findFirst()
                .orElseThrow(() -> aliasOrUndeclared(at, named, declared));
            if (states.contains(state.code()))
                throw new IllegalArgumentException(at + ".states names " + state.code() + " twice");
            states.add(state.code());
        }
        return List.copyOf(states);
    }

    private static IllegalArgumentException aliasOrUndeclared(String at, String named, Declared declared) {
        return declared.states().stream()
            .filter(s -> s.aliases().stream().anyMatch(a -> norm(a).equals(norm(named)))).findFirst()
            .map(s -> new IllegalArgumentException(
                at + ".states names '" + named + "', an alias of " + s.code() + " — name the code"))
            .orElseGet(() -> new IllegalArgumentException(
                at + ".states names an undeclared state '" + named + "' — name a state code"));
    }

    private static List<String> requireDueStates(JsonNode node, Declared declared) {
        if (!node.isArray() || node.isEmpty())
            throw new IllegalArgumentException("spec.due.states must list the non-terminal states whose "
                + "documents are due on spec.due.column, e.g. [CONFIRMED]");
        List<String> states = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode n : node) {
            String named = n.asText();
            WorkflowManifest.StateDef state = declared.states().stream()
                .filter(s -> norm(s.code()).equals(norm(named))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                    "spec.due.states names an undeclared state '" + named + "' — name a state code"));
            if (state.terminal())
                throw new IllegalArgumentException("spec.due.states names the terminal state '" + named
                    + "': a document that has reached it can never be late");
            if (!seen.add(state.code()))
                throw new IllegalArgumentException("spec.due.states names '" + named + "' twice");
            states.add(state.code());
        }
        return List.copyOf(states);
    }

    /**
     * A declared sentence must say something. A name in it that is not reserved is a column of the watched relation
     * (#1588): whether the relation has it is the apply door's question, asked of the catalog, since declaring before
     * ingesting is legitimate.
     */
    private static void requireSaysSomething(String message, String path) {
        if (message.isBlank())
            throw new IllegalArgumentException(path + " must not be blank — omit it for the default sentence");
    }

    /** {@code fields}: columns of the watched relation sent in the payload, never in the sentence (#1588). */
    private static Declared requireStates(JsonNode spec) {
        List<WorkflowManifest.StateDef> states = new ArrayList<>();
        Set<String> codes = new HashSet<>();
        int initials = 0;
        for (JsonNode s : spec.path("states")) {
            String code = ManifestKeys.text(s, "code");
            if (Text.blank(code))
                throw new IllegalArgumentException("every state needs a code");
            if (!codes.add(norm(code)))
                throw new IllegalArgumentException("duplicate state code: " + code);
            boolean initial = s.path("initial").asBoolean(false);
            if (initial) initials++;
            List<String> aliases = new ArrayList<>();
            for (JsonNode a : s.path("aliases")) aliases.add(a.asText());
            states.add(new WorkflowManifest.StateDef(code, ManifestKeys.text(s, "label"),
                List.copyOf(aliases), initial, s.path("terminal").asBoolean(false)));
        }
        if (states.isEmpty())
            throw new IllegalArgumentException("spec.states must declare at least one state");
        if (initials != 1)
            throw new IllegalArgumentException("exactly one state must be initial: true (found " + initials + ")");
        refuseAmbiguousAliases(states, codes);
        return new Declared(states, codes);
    }

    /** An alias must name exactly one state, and must not shadow a code — dirty legacy values depend on it. */
    private static void refuseAmbiguousAliases(List<WorkflowManifest.StateDef> states, Set<String> codes) {
        Map<String, String> aliasOwner = new HashMap<>(); // normalized alias -> state code
        for (WorkflowManifest.StateDef s : states) {
            for (String a : s.aliases()) {
                String n = norm(a);
                if (codes.contains(n))
                    throw new IllegalArgumentException(
                        "alias '" + a + "' on state " + s.code() + " collides with state code");
                String owner = aliasOwner.putIfAbsent(n, s.code());
                if (owner != null && !owner.equals(s.code()))
                    throw new IllegalArgumentException("alias '" + a + "' is ambiguous: declared on both "
                        + owner + " and " + s.code());
            }
        }
    }

    private static List<WorkflowManifest.TransitionDef> requireTransitions(JsonNode spec, Declared declared) {
        Set<String> terminals = new HashSet<>();
        declared.states().stream().filter(WorkflowManifest.StateDef::terminal)
            .forEach(s -> terminals.add(norm(s.code())));

        List<WorkflowManifest.TransitionDef> transitions = new ArrayList<>();
        for (JsonNode t : spec.path("transitions")) {
            transitions.add(requireTransition(t, declared, terminals));
        }
        return transitions;
    }

    /**
     * One edge. Every refusal here is about the edge itself, which is why it reads at this level and
     * not inside the loop that collects them: an edge needs both ends, both ends must name declared
     * states, and a terminal state has no way out — that last one is the whole point of declaring a
     * state terminal.
     */
    private static WorkflowManifest.TransitionDef requireTransition(JsonNode t, Declared declared,
                                                                    Set<String> terminals) {
        List<String> from = new ArrayList<>();
        for (JsonNode f : t.path("from")) from.add(f.asText());
        String to = ManifestKeys.text(t, "to");
        if (from.isEmpty() || to == null)
            throw new IllegalArgumentException("every transition needs from: [..] and to:");
        for (String f : from) {
            if (!declared.codes().contains(norm(f)))
                throw new IllegalArgumentException("transition from undeclared state '" + f + "'");
            if (terminals.contains(norm(f)))
                throw new IllegalArgumentException(
                    "terminal state '" + f + "' has an outgoing transition");
        }
        if (!declared.codes().contains(norm(to)))
            throw new IllegalArgumentException("transition to undeclared state '" + to + "'");
        return new WorkflowManifest.TransitionDef(List.copyOf(from), to);
    }

    /** Unknown keys as dotted paths — reporting only; the apply door refuses. Mirror of kind:Process C3. */
    public List<String> unknownKeys(String yaml) {
        return SURFACE.unknownKeys(yaml);
    }

    public List<String> unknownKeys(JsonNode root) {
        return SURFACE.unknownKeys(root);
    }

    public static String honoredSurface() {
        return SURFACE.honoredSurface();
    }
}

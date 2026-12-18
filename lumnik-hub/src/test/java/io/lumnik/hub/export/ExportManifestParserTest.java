package io.lumnik.hub.export;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExportManifestParserTest {

    private final ExportManifestParser parser = new ExportManifestParser();

    private static final String VALID = """
        apiVersion: apps.lumnik.io/v1
        kind: Export
        metadata:
          name: customers-nightly
        spec:
          scope: sales
          source:
            entity: AcmeCustomer
          columns: [code, name, city, email]
          order: [code]
          format:
            kind: csv
            delimiter: ";"
            encoding: UTF-8
            header: true
          destination:
            kind: sftp
            host: exchange.example.com
            port: 22
            user: lumnik
            path: /out/customers/customers-${date}.csv
            key_env: CUSTOMER_EXPORT_SFTP_KEY
            host_key_fingerprint: "SHA256:AAAA"
          mode: snapshot
          schedule: "0 2 * * *"
        """;

    @Test
    void aValidManifestParsesAndPreservesDeclaredOrder() {
        ExportManifest m = parser.parse(VALID);
        assertThat(m.name()).isEqualTo("customers-nightly");
        assertThat(m.scope()).isEqualTo("sales");
        assertThat(m.entity()).isEqualTo("AcmeCustomer");
        assertThat(m.columns()).containsExactly("code", "name", "city", "email");
        assertThat(m.order()).containsExactly("code");
        assertThat(m.format().kind()).isEqualTo("csv");
        assertThat(m.format().delimiter()).isEqualTo(';');
        assertThat(m.format().encoding()).isEqualTo("UTF-8");
        assertThat(m.format().header()).isTrue();
        assertThat(m.destination()).isInstanceOf(ExportManifest.Destination.Sftp.class);
        assertThat(m.mode()).isEqualTo("snapshot");
        assertThat(m.schedule()).isEqualTo("0 2 * * *");
    }

    @Test
    void unknownKeysAreReportedNotRefusedByTheParser() {
        JsonNode root = parser.readTree(VALID.replace("mode: snapshot", "mode: snapshot\n  bogus: 1"));
        assertThat(parser.unknownKeys(root)).containsExactly("spec.bogus");
    }

    @Test
    void wrongApiVersionIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("apps.lumnik.io/v1", "apps.lumnik.io/v2")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("apiVersion must be 'apps.lumnik.io/v1'");
    }

    @Test
    void wrongKindIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("kind: Export", "kind: View")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("kind must be 'Export'");
    }

    @Test
    void missingNameIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("name: customers-nightly", "")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("metadata.name is required");
    }

    @Test
    void reservedInternalColumnIsRefusedByName() {
        assertThatThrownBy(() -> parser.parse(
            VALID.replace("columns: [code, name, city, email]", "columns: [code, _entity_id]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("'_entity_id' is an internal column and cannot be exported");
    }

    @Test
    void theConflictHandleColumnIsRefusedByName() {
        assertThatThrownBy(() -> parser.parse(
            VALID.replace("columns: [code, name, city, email]", "columns: [code, _handle]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("'_handle' is an internal column and cannot be exported");
    }

    @Test
    void duplicateColumnIsRefused() {
        assertThatThrownBy(() -> parser.parse(
            VALID.replace("columns: [code, name, city, email]", "columns: [code, code]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("duplicate column 'code'");
    }

    /**
     * EntityViewCompiler quotes every canonical column via SqlIdentifiers.quoteIdent — its own
     * class javadoc states the principle directly: "Quoting is the escaping defence, NOT a
     * character allowlist — an allowlist wrongly rejects valid Postgres identifiers (e.g. names
     * containing '-')". A canonical column named "customer-id" is a legitimate, real column an
     * entity can declare and the compiled view can serve; the parser must not refuse it on shape
     * alone — only the apply door's cross-check against the entity's actual canonicalColumns()
     * (plus the explicit reserved-internal-column block, still enforced above) decides whether a
     * declared column is real.
     */
    @Test
    void aHyphenatedColumnNameIsNotRefusedByShapeAlone() {
        ExportManifest m = parser.parse(
            VALID.replace("columns: [code, name, city, email]", "columns: [code, customer-id]"));
        assertThat(m.columns()).containsExactly("code", "customer-id");
    }

    @Test
    void orderEntryAbsentFromColumnsIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("order: [code]", "order: [zzz]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("'zzz' must also appear in spec.columns");
    }

    @Test
    void unsupportedFormatKindIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("kind: csv", "kind: tsv")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unsupported format kind 'tsv'");
    }

    @Test
    void unsupportedEncodingIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("encoding: UTF-8", "encoding: ISO-8859-1")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.format.encoding must be 'UTF-8' or 'UTF-8-BOM'");
    }

    /** #2379: a file Excel on Windows opens right on a double-click. */
    @Test
    void utf8WithABomIsAccepted() {
        ExportManifest.Format format = parser.parse(VALID.replace("encoding: UTF-8", "encoding: UTF-8-BOM")).format();
        assertThat(format.encoding()).isEqualTo("UTF-8-BOM");
        assertThat(format.bom()).isTrue();
        assertThat(parser.parse(VALID).format().bom()).isFalse();
    }

    /** The two values are literals: never a charset name looked up, never trimmed nor folded. */
    @ParameterizedTest
    @ValueSource(strings = {"utf-8-bom", " UTF-8-BOM", "UTF-8-BOM ", "UTF-8 BOM", "UTF8-BOM", "\"\"", "\"   \""})
    void anyOtherSpellingOfTheBomIsRefused(String encoding) {
        assertThatThrownBy(() -> parser.parse(VALID.replace("encoding: UTF-8", "encoding: " + quoted(encoding))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.format.encoding");
    }

    /** A value with a space at either end, quoted so YAML keeps it; one already quoted as is. */
    private static String quoted(String encoding) {
        return encoding.startsWith("\"") ? encoding : "\"" + encoding + "\"";
    }

    @Test
    void quoteCharDelimiterIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("delimiter: \";\"", "delimiter: '\"'")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be '\"'");
    }

    @Test
    void lineBreakDelimiterIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("delimiter: \";\"", "delimiter: \"\\n\"")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void multiCharDelimiterIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("delimiter: \";\"", "delimiter: \"::\"")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must be exactly one character");
    }

    @Test
    void blankHostKeyFingerprintIsRefused() {
        assertThatThrownBy(() -> parser.parse(
            VALID.replace("host_key_fingerprint: \"SHA256:AAAA\"", "host_key_fingerprint: \"\"")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.destination.host_key_fingerprint is required");
    }

    @Test
    void outOfRangePortIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("port: 22", "port: 70000")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("port must be between 1 and 65535");
    }

    @Test
    void neitherKeyEnvNorPasswordEnvIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("key_env: CUSTOMER_EXPORT_SFTP_KEY", "")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("SFTP transport requires key_env or password_env");
    }

    @Test
    void bothKeyEnvAndPasswordEnvIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace(
            "key_env: CUSTOMER_EXPORT_SFTP_KEY",
            "key_env: CUSTOMER_EXPORT_SFTP_KEY\n    password_env: CUSTOMER_EXPORT_SFTP_PW")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("specify only one of key_env or password_env");
    }

    @Test
    void blankKeyEnvIsRefused() {
        assertThatThrownBy(() -> parser.parse(
            VALID.replace("key_env: CUSTOMER_EXPORT_SFTP_KEY", "key_env: \"\"")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("key_env must not be blank");
    }

    private static final String S3_SPEC = """
        spec:
          scope: sales
          source:
            entity: AcmeCustomer
          columns: [code, name]
          order: [code]
          format:
            kind: csv
          destination:
            kind: s3
            bucket: partner-exchange
            filename: customers-${timestamp}.csv
            access_key_env: ""
          mode: snapshot
        """;

    @Test
    void explicitlyBlankAccessKeyEnvOnS3IsRefused() {
        assertThatThrownBy(() -> parser.parse(
            "apiVersion: apps.lumnik.io/v1\nkind: Export\nmetadata:\n  name: s3-export\n" + S3_SPEC))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("access_key_env must not be blank when given");
    }

    @Test
    void s3RegionDefaultsMatchIngestion() {
        String yaml = "apiVersion: apps.lumnik.io/v1\nkind: Export\nmetadata:\n  name: s3-export\n"
            + S3_SPEC.replace("    access_key_env: \"\"\n", "");
        ExportManifest m = parser.parse(yaml);
        ExportManifest.Destination.S3 s3 = (ExportManifest.Destination.S3) m.destination();
        assertThat(s3.region()).isEqualTo("eu-west-3");
        assertThat(s3.accessKeyEnv()).isEqualTo("AWS_ACCESS_KEY_ID");
        assertThat(s3.secretKeyEnv()).isEqualTo("AWS_SECRET_ACCESS_KEY");
    }

    private static String s3Manifest(String destinationExtra) {
        return "apiVersion: apps.lumnik.io/v1\nkind: Export\nmetadata:\n  name: s3-export\n"
            + S3_SPEC.replace("    access_key_env: \"\"\n", destinationExtra);
    }

    /**
     * The cross-kind half of the surface, which {@code unknownKeys} structurally cannot see: its
     * allowed-key set is one flat surface over both destination kinds, so an SFTP-only name on an
     * s3 destination passes it and {@code parseS3} then never reads the field. The sharp case is
     * {@code key_env}: accepted silently, ignored, and the manifest falls back to
     * {@code AWS_ACCESS_KEY_ID} — a different credential than the one the integrator wrote.
     */
    @Test
    void anSftpOnlyFieldOnAnS3DestinationIsRefusedByName() {
        assertThat(parser.unknownKeys(parser.readTree(s3Manifest("    key_env: MY_S3_KEY\n"))))
            .as("the flat key surface accepts it — which is exactly why parseS3 has to refuse it")
            .isEmpty();

        assertThatThrownBy(() -> parser.parse(s3Manifest("    key_env: MY_S3_KEY\n")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("'key_env' is not a field of an s3 destination");
    }

    @Test
    void anS3OnlyFieldOnAnSftpDestinationIsRefusedByName() {
        String yaml = VALID.replace("    host: exchange.example.com",
            "    host: exchange.example.com\n    bucket: partner-exchange");

        assertThat(parser.unknownKeys(parser.readTree(yaml))).isEmpty();

        assertThatThrownBy(() -> parser.parse(yaml))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("'bucket' is not a field of an sftp destination");
    }

    /** The negative control: each kind's OWN fields stay accepted, so the refusal above is not a wall. */
    @Test
    void eachKindStillAcceptsItsOwnFields() {
        assertThat(parser.parse(VALID).destination())
            .isInstanceOf(ExportManifest.Destination.Sftp.class);
        assertThat(parser.parse(s3Manifest("    region: eu-west-1\n")).destination())
            .isInstanceOf(ExportManifest.Destination.S3.class);
    }

    /** prefix is the other half of the final object key, so it carries filename's token rule. */
    @Test
    void aBadSubstitutionTokenInS3PrefixIsRefused() {
        assertThatThrownBy(() -> parser.parse(s3Manifest("    prefix: out/${bogus}/\n")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.destination.prefix: unrecognized substitution token");
    }

    @Test
    void unrecognizedClosedTokenIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("${date}", "${bogus}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unrecognized substitution token '${bogus}'");
    }

    @Test
    void unterminatedTokenIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("${date}", "${dat")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unterminated '${'");
    }

    @Test
    void unsupportedModeIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("mode: snapshot", "mode: incremental")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unsupported mode 'incremental'");
    }

    @Test
    void invalidCronSyntaxIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("\"0 2 * * *\"", "\"not a cron\"")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.schedule:");
    }

    @Test
    void absentScheduleIsFine() {
        ExportManifest m = parser.parse(VALID.replace("  schedule: \"0 2 * * *\"\n", ""));
        assertThat(m.schedule()).isNull();
        assertThat(parser.unknownKeys(parser.readTree(METRIC))).isEmpty();
    }

    // ---- strict typing: a mapping/scalar/boolean coerced into the wrong shape must be refused,
    // not silently accepted via Jackson's own asText()/asBoolean()/asInt() coercion. kind:Export
    // is the one manifest kind that promises strict validation, unlike its lenient siblings. ----

    @Test
    void columnsAsAMappingIsRefusedNotSilentlyIteratedAsAList() {
        // JsonNode's iterator() walks an ObjectNode's field VALUES the same way it walks an
        // ArrayNode's elements — without an explicit isArray() check, {x: code} silently becomes
        // the one-element list [code].
        assertThatThrownBy(() -> parser.parse(
            VALID.replace("columns: [code, name, city, email]", "columns: {x: code}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.columns must be a list");
    }

    @Test
    void nonTextualColumnEntryIsRefused() {
        assertThatThrownBy(() -> parser.parse(
            VALID.replace("columns: [code, name, city, email]", "columns: [code, 123]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.columns[1] must be a column name or a mapping {name, as, format, unit}");
    }

    @Test
    void nonBooleanHeaderIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("header: true", "header: nonsense")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.format.header must be a boolean");
    }

    @Test
    void quotedPortIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("port: 22", "port: \"22\"")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.destination.port must be an integer");
    }

    @Test
    void decimalPortIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("port: 22", "port: 22.5")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.destination.port must be an integer");
    }

    @Test
    void portOverflowingIntRangeIsRefused() {
        // 4294967318 == 2^32 + 22. A bare isIntegralNumber() check lets this through as a LongNode,
        // and JsonNode.asInt() truncates it to 22 — an in-range "valid" port that was never the
        // value declared. Must be refused before the 1..65535 range check ever sees a truncated int.
        assertThatThrownBy(() -> parser.parse(VALID.replace("port: 22", "port: 4294967318")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.destination.port must be an integer");
    }

    @Test
    void negativePortIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("port: 22", "port: -1")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("port must be between 1 and 65535");
    }

    @Test
    void nonTextualNameIsRefused() {
        assertThatThrownBy(() -> parser.parse(
            VALID.replace("name: customers-nightly", "name: 123")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("metadata.name must be a string");
    }

    @Test
    void nonTextualScopeIsRefused() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("scope: sales", "scope: [sales]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("spec.scope must be a string");
    }

    // ---- an empty/null/non-object YAML document must be refused cleanly, not turn into a null
    // JsonNode that later code (ExportApplyResource.refuseInlineCredentials, in particular)
    // dereferences and crashes on with a 500. ----

    @Test
    void emptyDocumentIsRefused() {
        assertThatThrownBy(() -> parser.parse(""))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void explicitNullDocumentIsRefused() {
        assertThatThrownBy(() -> parser.parse("null"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rootArrayIsRefused() {
        assertThatThrownBy(() -> parser.parse("- one\n- two\n"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rootScalarIsRefused() {
        assertThatThrownBy(() -> parser.parse("just a string"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    // ── #2233: spec.on, an Export that delivers when a document enters a Workflow entry ─────────

    private static final String ON_ENTRY = """
        apiVersion: apps.lumnik.io/v1
        kind: Export
        metadata:
          name: carrier-parcels
        spec:
          scope: logistics
          on:
            event: workflow.entered
            workflow: loading
            entry: ready-to-ship
          source:
            entity: Parcel
          columns: [parcel_no, loading_no, weight_kg, consignee]
          filter:
            - column: loading_no
              equals: ${doc_key}
          order: [parcel_no]
          format: { kind: csv }
          mode: snapshot
          destination:
            kind: sftp
            host: sftp.carrier.example
            user: lumnik
            path: /inbound/loading-${doc_key}-${entry_seq}.csv
            key_env: CARRIER_SFTP_KEY
            host_key_fingerprint: "SHA256:AAAA"
        """;

    private void refusedOnEntry(String from, String to, String message) {
        String yaml = ON_ENTRY.replace(from, to);
        assertThat(yaml).as("the replacement applies").isNotEqualTo(ON_ENTRY);
        assertThatThrownBy(() -> parser.parse(yaml))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(message);
    }

    @Test
    void anExportSubscribesToAWorkflowEntry() {
        ExportManifest m = parser.parse(ON_ENTRY);
        assertThat(m.on()).isEqualTo(new ExportManifest.On("loading", "ready-to-ship"));
        assertThat(m.schedule()).isNull();
        assertThat(m.filter()).containsExactly(new ExportManifest.Filter("loading_no", List.of("${doc_key}")));
        assertThat(parser.parse(VALID).on()).isNull();
    }

    @Test
    void anEntryAndACronAreExclusive() {
        refusedOnEntry("  mode: snapshot\n", "  mode: snapshot\n  schedule: \"0 2 * * *\"\n",
            "spec.on and spec.schedule are exclusive: an Export runs on an entry or on a cron");
    }

    @Test
    void onlyAWorkflowEntryIsAnEvent() {
        refusedOnEntry("event: workflow.entered", "event: workflow.left",
            "spec.on.event: only 'workflow.entered' or 'metric.published' is supported");
    }

    @Test
    void theWorkflowAndTheEntryAreNames() {
        refusedOnEntry("workflow: loading", "workflow: \" loading\"",
            "spec.on.workflow: ' loading' is not a workflow name");
        refusedOnEntry("entry: ready-to-ship", "entry: Ready To Ship",
            "spec.on.entry: 'Ready To Ship' is not an entry name");
        assertThatThrownBy(() -> parser.parse(ON_ENTRY.replace("entry: ready-to-ship", "entry: \"  \"")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("spec.on.entry");
        assertThatThrownBy(() -> parser.parse(ON_ENTRY.replace("    workflow: loading\n", "")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("spec.on.workflow");
    }

    @Test
    void anUnknownKeyUnderOnIsReported() {
        JsonNode root = parser.readTree(ON_ENTRY.replace("entry: ready-to-ship", "entry: ready-to-ship\n    when: now"));
        assertThat(parser.unknownKeys(root)).containsExactly("spec.on.when");
    }

    @Test
    void anEntryNameCarriesItsDocumentAndItsSequence() {
        refusedOnEntry("-${entry_seq}.csv", ".csv",
            "spec.destination: an Export with spec.on must carry both ${doc_key} and ${entry_seq} in its artifact "
                + "name — one name per entry");
    }

    @Test
    void theSubjectTokensBelongToAnEntry() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("customers-${date}.csv", "customers-${doc_key}.csv")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.destination.path: ${doc_key} is accepted only on an Export with spec.on");
    }

    /** An entry's file is one document's rows: without its filter, every document's rows would leave under its name. */
    @Test
    void anEntryExportFiltersItsRowsByTheDocument() {
        refusedOnEntry("  filter:\n    - column: loading_no\n      equals: ${doc_key}\n", "",
            "spec.filter: an Export with spec.on must keep its document's rows only — declare "
                + "{column: <the document's column>, equals: ${doc_key}}");
    }

    @Test
    void theDocumentKeyFiltersOnlyAsAWholeEqualsValue() {
        refusedOnEntry("equals: ${doc_key}", "equals: L-${doc_key}",
            "spec.filter[0].equals: ${doc_key} must be the whole value");
        refusedOnEntry("equals: ${doc_key}", "in: [\"${doc_key}\"]",
            "spec.filter[0].in: ${doc_key} is accepted only as the whole value of an equals");
        String scheduled = VALID.replace("  order: [code]", "  filter:\n    - column: code\n      equals: ${doc_key}\n  order: [code]");
        assertThatThrownBy(() -> parser.parse(scheduled))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.filter[0].equals: ${doc_key} is accepted only on an Export with spec.on");
    }

    // ── #2242: an Export of a metric's newest result, sent by hand ─────────────────────────────────────────────────

    private static final String METRIC = VALID
        .replace("entity: AcmeCustomer", "metric: coverage")
        .replace("columns: [code, name, city, email]", "columns: [article, warehouse, coverage]")
        .replace("order: [code]", "order: [article]")
        .replace("path: /out/customers/customers-${date}.csv", "path: /inbound/coverage-${generation}.csv")
        .replace("  schedule: \"0 2 * * *\"\n", "");

    @Test
    void aMetricSourceParses() {
        ExportManifest m = parser.parse(METRIC);
        assertThat(m.source()).isEqualTo(new ExportManifest.Source.Metric("coverage"));
        assertThat(m.metric()).isEqualTo("coverage");
        assertThat(m.entity()).isNull();
        assertThat(m.schedule()).isNull();
    }

    @Test
    void bothSourcesAreRefused() {
        assertThatThrownBy(() -> parser.parse(METRIC.replace("metric: coverage", "metric: coverage\n    entity: X")))
            .hasMessageContaining("spec.source takes exactly one of entity, metric or decisions");
        assertThatThrownBy(() -> parser.parse(METRIC.replace("source:\n    metric: coverage", "source: {}")))
            .hasMessageContaining("spec.source takes exactly one of entity, metric or decisions");
    }

    @Test
    void aMetricRefusesASchedule() {
        assertThatThrownBy(() -> parser.parse(METRIC.replace("mode: snapshot", "mode: snapshot\n  schedule: \"0 2 * * *\"")))
            .hasMessage("spec.source.metric refuses spec.schedule: an Export of a metric sends its newest result "
                + "by hand or on spec.on");
    }

    // ── #2243: an Export of a metric on its publication ─────────────────────────────────────────────────────────────

    private static String metricOn(String on) {
        return METRIC.replace("mode: snapshot", "mode: snapshot\n  on: " + on);
    }

    @Test
    void metricPublishedSubscribesToTheSourceMetric() {
        ExportManifest m = parser.parse(metricOn("{event: metric.published, metric: coverage}"));
        assertThat(m.onMetric()).isEqualTo("coverage");
        assertThat(m.on()).isNull();
    }

    @Test
    void aMetricExportWithoutOnIsSentByHand() {
        assertThat(parser.parse(METRIC).onMetric()).isNull();
        assertThat(parser.parse(ON_ENTRY).onMetric()).isNull();
    }

    @Test
    void onMetricMustBeTheSource() {
        assertThatThrownBy(() -> parser.parse(metricOn("{event: metric.published, metric: other}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.on.metric: 'other' must be spec.source.metric 'coverage'");
        assertThatThrownBy(() -> parser.parse(metricOn("{event: metric.published, metric: \" coverage \"}")))
            .hasMessage("spec.on.metric: ' coverage ' must be spec.source.metric 'coverage'");
    }

    @Test
    void metricPublishedNeedsAMetricSource() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("  schedule: \"0 2 * * *\"\n",
                "  on: {event: metric.published, metric: coverage}\n")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.on.event: metric.published needs spec.source.metric");
    }

    @Test
    void workflowEnteredNeedsAnEntitySource() {
        assertThatThrownBy(() -> parser.parse(metricOn("{event: workflow.entered, workflow: loading, entry: ready}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.on.event: workflow.entered needs spec.source.entity");
    }

    @Test
    void metricPublishedTakesNoWorkflowOrEntry() {
        assertThatThrownBy(() -> parser.parse(metricOn("{event: metric.published, metric: coverage, workflow: loading}")))
            .hasMessage("spec.on.workflow: not accepted with metric.published");
        assertThatThrownBy(() -> parser.parse(metricOn("{event: metric.published, metric: coverage, entry: ready}")))
            .hasMessage("spec.on.entry: not accepted with metric.published");
    }

    @Test
    void workflowEnteredTakesNoMetric() {
        refusedOnEntry("entry: ready-to-ship", "entry: ready-to-ship\n    metric: coverage",
            "spec.on.metric: not accepted with workflow.entered");
    }

    @Test
    void anUnknownEventNamesBoth() {
        assertThatThrownBy(() -> parser.parse(metricOn("{event: metric.changed, metric: coverage}")))
            .hasMessage("spec.on.event: only 'workflow.entered' or 'metric.published' is supported");
    }

    @Test
    void blankOnMetricIsRefused() {
        for (String blank : new String[] {"\"\"", "\"   \""})
            assertThatThrownBy(() -> parser.parse(metricOn("{event: metric.published, metric: " + blank + "}")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("spec.on.metric");
        assertThatThrownBy(() -> parser.parse(metricOn("{event: metric.published}")))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("spec.on.metric");
    }

    @Test
    void metricIsAKeyOfOn() {
        assertThat(parser.unknownKeys(parser.readTree(metricOn("{event: metric.published, metric: coverage}"))))
            .isEmpty();
    }

    @Test
    void disputedIsRefusedOnAMetric() {
        assertThatThrownBy(() -> parser.parse(METRIC.replace("[article, warehouse, coverage]",
                "[article, warehouse, coverage, _disputed]")))
            .hasMessageContaining("spec.columns: '_disputed' is an internal column and cannot be exported");
    }

    @Test
    void aMetricNamesEachResult() {
        assertThatThrownBy(() -> parser.parse(METRIC.replace("coverage-${generation}.csv", "coverage.csv")))
            .hasMessageContaining("an Export of a metric must carry ${generation} in its artifact name");
    }

    @Test
    void generationBelongsToAMetric() {
        assertThatThrownBy(() -> parser.parse(VALID.replace("customers-${date}.csv", "customers-${generation}.csv")))
            .hasMessageContaining("${generation} is accepted only on an Export of a metric");
    }

    @Test
    void aMetricStillNeedsAnOrder() {
        assertThatThrownBy(() -> parser.parse(METRIC.replace("order: [article]", "order: []")))
            .hasMessageContaining("spec.order must declare at least one column");
    }

    // ── #2294: an Export of a scope's open decisions ────────────────────────────────────────────────────────────────

    private static final String DECISIONS = """
        apiVersion: apps.lumnik.io/v1
        kind: Export
        metadata:
          name: portfolio-decisions
        spec:
          scope: sales
          source:
            decisions:
              processes: [revenue-vip, revenue-dormant]
          format:
            kind: csv
          destination:
            kind: sftp
            host: exchange.example.com
            user: lumnik
            path: /out/decisions-${timestamp}.csv
            key_env: DECISIONS_SFTP_KEY
            host_key_fingerprint: "SHA256:AAAA"
          mode: snapshot
          schedule: "0 6 * * *"
        """;

    private static String decisionsWith(String processes) {
        return DECISIONS.replace("processes: [revenue-vip, revenue-dormant]", processes);
    }

    private static String decisionsWithSpec(String line) {
        return DECISIONS.replace("  mode: snapshot", line + "\n  mode: snapshot");
    }

    @Test
    void aDecisionsSourceParses() {
        ExportManifest m = parser.parse(DECISIONS);
        assertThat(m.source()).isEqualTo(new ExportManifest.Source.Decisions(List.of("revenue-vip", "revenue-dormant")));
        assertThat(m.decisions()).containsExactly("revenue-vip", "revenue-dormant");
        assertThat(m.entity()).isNull();
        assertThat(m.metric()).isNull();
        assertThat(m.columns()).isEqualTo(DecisionColumns.ALL);
        assertThat(m.columns()).containsExactly("decision_id", "occurred_at", "process", "band", "subject", "message",
            "evidence");
        assertThat(m.output()).allSatisfy(c -> {
            assertThat(c.header()).isEqualTo(c.name());
            assertThat(c.format()).isEmpty();
        });
        assertThat(m.order()).isEmpty();
        assertThat(m.filter()).isEmpty();
        assertThat(m.schedule()).isEqualTo("0 6 * * *");
        assertThat(m.on()).isNull();
        assertThat(m.onMetric()).isNull();
        assertThat(parser.unknownKeys(parser.readTree(DECISIONS))).isEmpty();

        ExportManifest chosen = parser.parse(decisionsWithSpec("  columns: [subject, band, decision_id]"));
        assertThat(chosen.columns()).containsExactly("subject", "band", "decision_id");
        ExportManifest named = parser.parse(decisionsWithSpec("  columns: [{name: subject}, message]"));
        assertThat(named.columns()).containsExactly("subject", "message");

        assertThat(parser.parse(DECISIONS.replace("  schedule: \"0 6 * * *\"\n", "")).schedule()).isNull();
        assertThat(parser.unknownKeys(parser.readTree(decisionsWith("processes: [a]\n      bogus: 1"))))
            .containsExactly("spec.source.decisions.bogus");
    }

    @Test
    void aDecisionsSourceNeedsProcesses() {
        assertThatThrownBy(() -> parser.parse(decisionsWith("processes: []")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.source.decisions.processes must list at least one process");
        assertThatThrownBy(() -> parser.parse(DECISIONS.replace("decisions:\n      processes: [revenue-vip, revenue-dormant]",
                "decisions: {}")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.source.decisions.processes must list at least one process");
        assertThatThrownBy(() -> parser.parse(DECISIONS.replace("decisions:\n      processes: [revenue-vip, revenue-dormant]",
                "decisions: revenue-vip")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.source.decisions must be a mapping {processes}");
        assertThatThrownBy(() -> parser.parse(decisionsWith("processes: revenue-vip")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.source.decisions.processes must be a list");
        assertThatThrownBy(() -> parser.parse(decisionsWith("processes: [revenue-vip, revenue-vip]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.source.decisions.processes: duplicate process 'revenue-vip'");
        for (String bad : List.of("", "   ", " revenue-vip ", "Revenue"))
            assertThatThrownBy(() -> parser.parse(decisionsWith("processes: [\"" + bad + "\"]")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("spec.source.decisions.processes: '" + bad + "' is not a process name");
        assertThatThrownBy(() -> parser.parse(DECISIONS.replace("decisions:", "entity: X\n    decisions:")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.source takes exactly one of entity, metric or decisions");
    }

    @Test
    void aDecisionsColumnMustBeOneOfTheSeven() {
        for (String bad : List.of("amount", "", "   ", " subject "))
            assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  columns: [subject, \"" + bad + "\"]")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("spec.columns: '" + bad + "' is not a decisions column — one of decision_id, occurred_at, "
                    + "process, band, subject, message, evidence");
        assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  columns: [subject, subject]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.columns: duplicate column 'subject'");
        assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  columns: []")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.columns must declare at least one column");
        assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  columns: [{name: subject, as: Client}]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.columns[0].as: not accepted with spec.source.decisions");
        assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  columns: [band, {name: subject, format: [{upper: {}}]}]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.columns[1].format: not accepted with spec.source.decisions");
        assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  columns: [{name: subject, unit: kg}]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.columns[0].unit: not accepted with spec.source.decisions");
    }

    @Test
    void orderAndFilterAreRefusedWithDecisions() {
        assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  order: [occurred_at]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.order: not accepted with spec.source.decisions — the order is fixed: occurred_at, "
                + "then decision_id");
        assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  order: []")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("spec.order: not accepted with spec.source.decisions");
        assertThatThrownBy(() -> parser.parse(decisionsWithSpec("  filter: [{column: band, equals: vip}]")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.filter: not accepted with spec.source.decisions");
    }

    @Test
    void onIsRefusedWithDecisions() {
        assertThatThrownBy(() -> parser.parse(DECISIONS.replace("  schedule: \"0 6 * * *\"\n",
                "  on: {event: metric.published, metric: coverage}\n")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.on: not accepted with spec.source.decisions — an Export of decisions runs by hand or on "
                + "spec.schedule");
        assertThatThrownBy(() -> parser.parse(DECISIONS.replace("  schedule: \"0 6 * * *\"\n",
                "  on: {event: workflow.entered, workflow: loading, entry: ready}\n")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("spec.on: not accepted with spec.source.decisions");
    }

    @Test
    void aDecisionsDestinationNeedsTimestamp() {
        assertThatThrownBy(() -> parser.parse(DECISIONS.replace("decisions-${timestamp}.csv", "decisions-${date}.csv")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.destination: an Export of decisions must carry ${timestamp} in its artifact name "
                + "— one name per run");
        assertThatThrownBy(() -> parser.parse(DECISIONS.replace("decisions-${timestamp}.csv", "decisions.csv")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must carry ${timestamp}");
    }

    @Test
    void generationAndSubjectTokensAreRefusedWithDecisions() {
        assertThatThrownBy(() -> parser.parse(DECISIONS.replace("decisions-${timestamp}.csv",
                "decisions-${timestamp}-${generation}.csv")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("spec.destination.path: ${generation} is accepted only on an Export of a metric");
        for (String token : List.of("doc_key", "entry_seq"))
            assertThatThrownBy(() -> parser.parse(DECISIONS.replace("decisions-${timestamp}.csv",
                    "decisions-${timestamp}-${" + token + "}.csv")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("spec.destination.path: ${" + token + "} is accepted only on an Export with spec.on");
    }
}

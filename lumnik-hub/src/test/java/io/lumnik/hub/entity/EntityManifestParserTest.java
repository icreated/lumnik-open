package io.lumnik.hub.entity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

class EntityManifestParserTest {

  private static final String CUSTOMER_YAML = """
      kind: Entity
      name: Customer
      match: [id]
      sources:
        - table: t_cust_src
          map:
            ROW_ID: id
            NAME: name
            OU_TYPE_CD: segment
      """;

  @Test
  void parses_a_single_source_customer_manifest() {
    EntityManifest m = new EntityManifestParser().parse(CUSTOMER_YAML);
    assertThat(m.kind()).isEqualTo("Entity");
    assertThat(m.name()).isEqualTo("Customer");
    assertThat(m.match()).containsExactly("id");
    assertThat(m.sources()).hasSize(1);
    assertThat(m.sources().get(0).table()).isEqualTo("t_cust_src");
    assertThat(m.sources().get(0).map()).containsExactly(
        entry("ROW_ID", "id"), entry("NAME", "name"), entry("OU_TYPE_CD", "segment"));
    assertThat(m.canonicalColumns()).containsExactly("id", "name", "segment");
  }

  /** #2670: a key of the wrong shape is named in words, and its line, never by Jackson's text (a Java type, a class). */
  @Test
  void a_key_of_the_wrong_shape_is_named_in_words_and_its_line() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(CUSTOMER_YAML.replace("match: [id]", "match: {id: 1}")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid Entity manifest: line 3: \"match\" has the wrong type");
  }

  /** An empty manifest, or one of comments only, says so: not a value of the wrong type. */
  @ParameterizedTest
  @ValueSource(strings = {"", "# draft\n"})
  void an_empty_manifest_says_so(String text) {
    assertThatThrownBy(() -> new EntityManifestParser().parse(text))
        .isInstanceOf(IllegalArgumentException.class).hasMessage("the manifest is empty");
  }

  /**
   * A syntax error names the line SnakeYAML marks: an unterminated quote's own line, not the end of the text where it
   * stopped; a tab's line, not the value Jackson read before it (measured: line 9 and line 6 otherwise).
   */
  @Test
  void a_syntax_error_names_the_line_of_the_problem() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(CUSTOMER_YAML.replace("    map:\n", "    map: \"unterminated\n")))
        .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid Entity manifest: line 6: it is not well-formed");
    assertThatThrownBy(() -> new EntityManifestParser().parse(CUSTOMER_YAML.replace("      ROW_ID: id", "\tROW_ID: id")))
        .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid Entity manifest: line 7: it is not well-formed");
  }

  /** SnakeYAML reads a \\U escape with Integer.parseInt: past 0x7FFFFFFF the JDK's refusal quotes it, never served. */
  @Test
  void a_text_that_is_not_well_formed_names_its_line_never_the_jdks_words() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(CUSTOMER_YAML.replace("name: Customer", "name: \"\\UFFFFFFFF\"")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Invalid Entity manifest: line ")
        .hasMessageEndingWith(": it is not well-formed")
        .message().doesNotContain("FFFFFFFF", "radix");
  }

  /** #1489: a column named no or on is text — YAML 1.1's boolean words are not booleans here. */
  @Test
  void yaml_1_1_boolean_words_are_column_names() {
    EntityManifest m = new EntityManifestParser().parse("""
        kind: Entity
        name: Order
        match: [no]
        sources:
          - table: t_order_src
            map: { no: no, ON: on }
        """);
    assertThat(m.match()).containsExactly("no");
    assertThat(m.sources().get(0).map()).containsExactly(entry("no", "no"), entry("ON", "on"));
  }

  @Test
  void parses_column_metadata_and_table_description() {
    EntityManifest m = new EntityManifestParser().parse("""
        kind: Entity
        name: Customer
        description: "A customer."
        match: [customer_code]
        columns:
          segment:
            description: "Commercial segment."
            values: [GOLD, SILVER, BRONZE]
          city:
            example: "Lyon"
        sources:
          - table: t_a
            map: { code: customer_code, seg: segment, ville: city }
        """);
    assertThat(m.description()).isEqualTo("A customer.");
    assertThat(m.columns()).containsKeys("segment", "city");
    assertThat(m.columns().get("segment").values()).containsExactly("GOLD", "SILVER", "BRONZE");
    assertThat(m.columns().get("city").example()).isEqualTo("Lyon");
  }

  @Test
  void parses_a_per_column_label() {
    EntityManifest m = new EntityManifestParser().parse("""
        kind: Entity
        name: Customer
        match: [customer_code]
        columns:
          customer_code:
            label: "Code client"
        sources:
          - table: t_a
            map: { code: customer_code }
        """);
    assertThat(m.columns().get("customer_code").label()).isEqualTo("Code client");
  }

  @Test
  void columns_absent_yields_empty_map_and_null_description() {
    EntityManifest m = new EntityManifestParser().parse(CUSTOMER_YAML);
    assertThat(m.columns()).isEmpty();
    assertThat(m.description()).isNull();
  }

  // #1379: each system is the reference for its own fields — a column names the source that goes first for it.
  private static String preferring(String column, String table) {
    return """
        kind: Entity
        name: Member
        match: [member_no]
        columns:
          %s:
            prefer: %s
        sources:
          - table: t_gestion
            map: { no: member_no, formule: plan, rue: street }
          - table: t_portail
            map: { no: member_no, formule: plan, rue: street, mail: email }
        """.formatted(column, table);
  }

  @Test
  void prefer_names_the_source_that_goes_first_for_one_column() {
    EntityManifest m = new EntityManifestParser().parse(preferring("street", "t_portail"));
    assertThat(m.columns().get("street").prefer()).isEqualTo("t_portail");
  }

  @Test
  void prefer_refuses_a_table_that_is_not_a_source() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(preferring("street", "t_crm")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'street' prefers 't_crm', which is not one of sources[] (t_gestion, t_portail)");
  }

  @Test
  void prefer_refuses_a_source_that_does_not_map_the_column() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(preferring("email", "t_gestion")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'email' prefers 't_gestion', which does not map it");
  }

  @Test
  void prefer_refuses_a_match_column() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(preferring("member_no", "t_portail")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'member_no' is a match column: every source holds the same value, there is nothing to prefer");
  }

  // #1449: a stage stamped by each flow progresses across sources; it is not a disagreement.
  private static String uncompared(String column) {
    return """
        kind: Entity
        name: OrderLine
        match: [line_id]
        columns:
          %s:
            conflicts: false
        sources:
          - table: t_bl
            map: { line_id: line_id, stage: stage }
          - table: t_cc
            map: { line_id: line_id, stage: stage, order_no: order_no }
        joins:
          - table: t_ca
            from: order_no
            to: order_no
            map: { po: acknowledged_po }
        """.formatted(column);
  }

  @Test
  void conflicts_false_marks_a_column_the_sources_do_not_dispute() {
    EntityManifest m = new EntityManifestParser().parse(uncompared("stage"));
    assertThat(m.columns().get("stage").conflicts()).isFalse();
  }

  @Test
  void conflicts_false_is_refused_on_a_match_column() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(uncompared("line_id")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'line_id' is a match column: every source holds the same value, there is nothing to compare");
  }

  @Test
  void conflicts_false_is_refused_on_a_joined_column() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(uncompared("acknowledged_po")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'acknowledged_po' is mapped by no source: only fused columns are compared, conflicts: false says nothing");
  }

  // #2411: a value's unit and the instant it was measured, which a decision citing it carries beside it.
  private static String reading(String unit, String observedAt) {
    return """
        kind: Entity
        name: Basin
        match: [basin]
        columns:
          free_chlorine:
            unit: %s
            observed_at: %s
        sources:
          - table: t_reading
            map: { basin: basin, free_chlorine: free_chlorine, free_chlorine_unit: free_chlorine_unit, seen: seen }
        """.formatted(unit, observedAt);
  }

  @Test
  void a_column_names_its_unit_and_when_it_was_observed() {
    EntityManifest m = new EntityManifestParser().parse(reading("\"{free_chlorine_unit}\"", "seen"));
    assertThat(m.columns().get("free_chlorine").unit()).isEqualTo("{free_chlorine_unit}");
    assertThat(m.columns().get("free_chlorine").observedAt()).isEqualTo("seen");
    assertThat(new EntityManifestParser().parse(reading("mg/L", "seen")).columns().get("free_chlorine").unit())
        .isEqualTo("mg/L");
  }

  @Test
  void observed_at_must_name_another_column_of_the_entity() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(reading("mg/L", "measured")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'free_chlorine' is observed at 'measured', not a column of the Entity");
    assertThatThrownBy(() -> new EntityManifestParser().parse(reading("mg/L", "free_chlorine")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'free_chlorine' is observed at itself: observed_at names the column holding when it was measured");
    assertThatThrownBy(() -> new EntityManifestParser().parse(reading("mg/L", "\"   \"")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'free_chlorine' has a blank observed_at");
  }

  @Test
  void a_unit_is_a_text_or_one_column_in_braces() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(reading("\"{unit_of_chlorine}\"", "seen")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'free_chlorine' reads its unit from 'unit_of_chlorine', not a column of the Entity");
    for (String bad : List.of("\"{free_chlorine_unit\"", "\"mg/{L}\"", "\"{}\"", "\"{ free_chlorine_unit }\""))
      assertThatThrownBy(() -> new EntityManifestParser().parse(reading(bad, "seen")))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageStartingWith("column 'free_chlorine' has the unit '")
          .hasMessageEndingWith("': a text such as mg/L, or one column in braces such as {unit}");
    assertThatThrownBy(() -> new EntityManifestParser().parse(reading("\"  \"", "seen")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'free_chlorine' has a blank unit");
    assertThatThrownBy(() -> new EntityManifestParser().parse(reading("\" mg/L\"", "seen")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'free_chlorine' has the unit ' mg/L' with leading or trailing spaces");
  }

  // #2419: how long a reading stays attested, counted from its observed_at.
  private static String valid(String validFor, String observedAt) {
    return """
        kind: Entity
        name: Basin
        match: [basin]
        columns:
          free_chlorine:
            %s
            valid_for: %s
        sources:
          - table: t_reading
            map: { basin: basin, free_chlorine: free_chlorine, seen: seen, hours: hours }
        """.formatted(observedAt == null ? "label: Chlore" : "observed_at: " + observedAt, validFor);
  }

  @Test
  void a_reading_is_valid_for_a_duration_written_or_read_from_a_column() {
    assertThat(new EntityManifestParser().parse(valid("12h", "seen")).columns().get("free_chlorine").validFor())
        .isEqualTo("12h");
    assertThat(new EntityManifestParser().parse(valid("\"{hours}h\"", "seen")).columns().get("free_chlorine").validFor())
        .isEqualTo("{hours}h");
    for (String ok : List.of("90m", "2d")) new EntityManifestParser().parse(valid(ok, "seen"));
  }

  @Test
  void valid_for_is_refused_out_of_its_grammar_without_observed_at_or_on_an_unknown_column() {
    for (String bad : List.of("12", "1.5h", "12 h", "now-12h", "\"{hours}\"", "12w", "\"{ hours }h\"", "0h", "000m"))
      assertThatThrownBy(() -> new EntityManifestParser().parse(valid(bad, "seen")))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageStartingWith("column 'free_chlorine' is valid for '")
          .hasMessageEndingWith("': write a duration such as 12h, 90m, 2d or {column}h (units m, h, d)");
    assertThatThrownBy(() -> new EntityManifestParser().parse(valid("\"{days}h\"", "seen")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'free_chlorine' is valid for a duration read from 'days', not a column of the Entity");
    assertThatThrownBy(() -> new EntityManifestParser().parse(valid("12h", null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("column 'free_chlorine' declares valid_for without observed_at: its age is counted from when it was measured");
  }

  // #2410: a stream of observations, of which the source keeps, per match key, the latest by event time.
  private static String latest(String latestBy, String extra) {
    return """
        kind: Entity
        name: Room
        match: [room]
        sources:
          - table: t_co2
            latest_by: %s
            map: { room: room, co2_ppm: co2_ppm, observed_at: co2_observed_at }
        %s""".formatted(latestBy, extra);
  }

  @Test
  void a_source_keeps_the_latest_row_by_one_of_its_columns() {
    EntityManifest m = new EntityManifestParser().parse(latest("observed_at", ""));
    assertThat(m.sources().get(0).latestBy()).isEqualTo("observed_at");
    assertThat(new EntityManifestParser().parse(CUSTOMER_YAML).sources().get(0).latestBy()).isNull();
  }

  /** #2720: one word says yes; anything else, a yes written another way included, is refused rather than guessed. */
  @Test
  void rows_without_key_is_accepted_in_one_word_or_left_out() {
    String manifest = """
        kind: Entity
        name: Invoice
        match: [no]
        sources:
          - table: t_invoices
            map: { no: no }
        """;
    assertThat(new EntityManifestParser().parse(manifest).sources().get(0).acceptsRowsWithoutKey()).isFalse();
    assertThat(new EntityManifestParser().parse(manifest + "    rows_without_key: accepted\n").sources().get(0)
        .acceptsRowsWithoutKey()).isTrue();
    for (String other : List.of("true", "yes", "Accepted", "\"\"", "\"   \"", "\" accepted \"", "refused"))
      assertThatThrownBy(() -> new EntityManifestParser().parse(manifest + "    rows_without_key: " + other + "\n"))
          .as(other).isInstanceOf(IllegalArgumentException.class)
          .hasMessage("source 't_invoices': rows_without_key must be accepted, or left out");
  }

  @Test
  void latest_by_names_a_column_the_source_maps_and_reads_a_table() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(latest("seen_at", "")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 't_co2' keeps its latest row by 'seen_at', a column it does not map (room, co2_ppm, observed_at)");
    assertThatThrownBy(() -> new EntityManifestParser().parse(latest("\"  \"", "")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 't_co2' has a blank latest_by");
    assertThatThrownBy(() -> new EntityManifestParser().parse(latest("\" observed_at \"", "")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 't_co2' has the latest_by ' observed_at ' with leading or trailing spaces");
    assertThatThrownBy(() -> new EntityManifestParser().parse("""
        kind: Entity
        name: Room
        match: [room]
        sources:
          - table: v_otherroom
            latest_by: observed_at
            map: { room: room, observed_at: observed_at }
        """))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 'v_otherroom' is another Entity's view: latest_by keeps the latest row of a table a connector writes");
  }

  // #2436: a stream keeps, beside its latest reading, the one taken a window before it — each column it maps, _before
  private static String previous(String latestBy, String previous, String map) {
    return """
        kind: Entity
        name: Pump
        match: [asset]
        sources:
          - table: t_register
            map: { asset: asset, window_minutes: window_minutes }
          - table: t_telemetry
        %s    previous: %s
            map: %s
        """.formatted(latestBy == null ? "" : "    latest_by: " + latestBy + "\n", previous, map);
  }

  private static final String TELEMETRY = "{ asset: asset, pressure_bar: pressure_bar, observed_at: reading_observed_at }";

  @Test
  void a_stream_keeps_the_reading_a_window_before_its_latest() {
    EntityManifest m = new EntityManifestParser().parse(previous("observed_at", "\"{window_minutes}m\"", TELEMETRY));
    assertThat(m.sources().get(1).previous()).isEqualTo("{window_minutes}m");
    assertThat(m.previousColumns()).as("every column it maps but the match key")
        .containsExactly("pressure_bar_before", "reading_observed_at_before");
    assertThat(m.canonicalColumns()).as("a value the row holds")
        .containsSubsequence("pressure_bar", "reading_observed_at", "pressure_bar_before", "reading_observed_at_before");
    assertThat(new EntityManifestParser().parse(previous("observed_at", "10m", TELEMETRY)).sources().get(1).previous())
        .isEqualTo("10m");
    assertThat(new EntityManifestParser().parse(CUSTOMER_YAML).previousColumns()).isEmpty();
  }

  @Test
  void a_reading_before_carries_its_columns_unit_and_is_observed_at_the_reading_before() {
    EntityManifest m = new EntityManifestParser().parse(previous("observed_at", "10m", TELEMETRY) + """
        columns:
          pressure_bar: { label: Pressure, unit: bar, observed_at: reading_observed_at }
          window_minutes: { unit: "{asset}" }
        """);
    EntityManifest.ColumnMeta before = m.columns().get("pressure_bar_before");
    assertThat(before.unit()).isEqualTo("bar");
    assertThat(before.observedAt()).isEqualTo("reading_observed_at_before");
    assertThat(before.label()).as("what it says of a reading only").isNull();
    EntityManifest declared = new EntityManifestParser().parse(previous("observed_at", "10m", TELEMETRY) + """
        columns:
          pressure_bar: { unit: bar }
          pressure_bar_before: { unit: hPa }
        """);
    assertThat(declared.columns().get("pressure_bar_before").unit()).as("its own declaration wins").isEqualTo("hPa");
  }

  @Test
  void previous_needs_latest_by_and_a_duration() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(previous(null, "10m", TELEMETRY)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 't_telemetry' keeps a previous reading without latest_by: the reading before is counted "
            + "back from the latest by event time");
    for (String bad : List.of("10", "1.5h", "10 m", "0m", "\"\"", "\" 10m\"", "now-10m", "\"{ window_minutes }m\""))
      assertThatThrownBy(() -> new EntityManifestParser().parse(previous("observed_at", bad, TELEMETRY)))
          .as(bad)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageStartingWith("source 't_telemetry' keeps the reading '")
          .hasMessageEndingWith("' before its latest: write a duration such as 12h, 90m, 2d or {column}h (units m, h, d)");
    assertThatThrownBy(() -> new EntityManifestParser().parse(previous("observed_at", "36526d", TELEMETRY)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 't_telemetry' keeps the reading '36526d' before its latest: a window of at most a century");
    assertThat(new EntityManifestParser().parse(previous("observed_at", "36525d", TELEMETRY)).sources().get(1).previous())
        .isEqualTo("36525d");
    assertThatThrownBy(() -> new EntityManifestParser().parse(previous("observed_at", "\"{minutes}m\"", TELEMETRY)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 't_telemetry' keeps the reading a duration read from 'minutes' before its latest, not a "
            + "column of the Entity");
  }

  @Test
  void a_previous_column_collides_with_no_other() {
    assertThatThrownBy(() -> new EntityManifestParser().parse(previous("observed_at", "10m",
        "{ asset: asset, pressure_bar: pressure_bar, old: Pressure_Bar_Before, observed_at: reading_observed_at }")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 't_telemetry' keeps its previous pressure_bar as 'pressure_bar_before', which collides "
            + "(case-insensitively) with another column of the entity");
    String longName = "p".repeat(57);
    assertThatThrownBy(() -> new EntityManifestParser().parse(previous("observed_at", "10m",
        "{ asset: asset, x: " + longName + ", observed_at: reading_observed_at }")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("source 't_telemetry' keeps its previous " + longName + " as '" + longName
            + "_before', longer than the 63 bytes a column name may hold");
  }

  // #2439: how long a stream of readings in another table spent in a condition within the row's interval
  private static String span(String span) {
    return """
        kind: Entity
        name: ColdLot
        match: [lot]
        sources:
          - table: t_lots
            map: { lot: lot, asset: asset, loaded_at: loaded_at, unloaded_at: unloaded_at, max_c: max_c }
        formulas:
          max_k: { formula: "max_c + 273", unit: K }
        spans:
          exposed:
        %s""".formatted(span.indent(4));
  }

  private static final String EXPOSED = """
      readings: t_room_temp
      on: { asset: asset }
      at: measured_at
      at_most: 15m
      from: loaded_at
      to: unloaded_at
      when: "temperature_c>{max_c}"
      """;

  @Test
  void a_span_adds_its_four_columns_and_follows_its_readings() {
    EntityManifest m = new EntityManifestParser().parse(span(EXPOSED));
    EntityManifest.Span exposed = m.spans().get("exposed");
    assertThat(exposed.readings()).isEqualTo("t_room_temp");
    assertThat(exposed.atMost()).isEqualTo("15m");
    assertThat(exposed.to()).isEqualTo("unloaded_at");
    assertThat(m.spanColumns())
        .containsExactly("exposed_minutes", "exposed_from", "exposed_to", "exposed_gap_minutes");
    assertThat(m.computedColumns()).as("the view computes them").containsAll(m.spanColumns());
    assertThat(m.canonicalColumns()).doesNotContainAnyElementsOf(m.spanColumns());
    assertThat(m.spanJoins()).as("a lookup for whoever follows a table's changes, joining nothing")
        .containsExactly(new EntityManifest.Join("t_room_temp", "asset", "asset", Map.of()));
    assertThat(m.joins()).isEmpty();
    assertThat(new EntityManifestParser().parse(span(EXPOSED.replace("to: unloaded_at\n", ""))).spans().get("exposed")
        .to()).as("to the end of the last reading").isNull();
    assertThat(new EntityManifestParser().parse(span(EXPOSED.replace("{max_c}", "{max_k}"))).spans()).as("a formula: "
        + "the span is computed after it").hasSize(1);
    assertThat(new EntityManifestParser().parse(span(EXPOSED.replace("{max_c}", "-2.5"))).spans()).hasSize(1);
  }

  /** #2453: an Entity with joins is rebuilt at parse, to file its metric joins apart: its spans stay. */
  @Test
  void a_span_beside_joins_is_kept() {
    EntityManifest m = new EntityManifestParser().parse(span(EXPOSED).replace("formulas:", """
        joins:
          - table: t_products
            from: asset
            to: asset
            map: { label: product_label }
          - metric: room_hours
            on: { asset: asset }
            map: { hours: hours }
        formulas:"""));
    assertThat(m.joins()).hasSize(1);
    assertThat(m.metricJoins()).hasSize(1);
    assertThat(m.spans()).containsOnlyKeys("exposed");
    assertThat(m.spanColumns()).contains("exposed_minutes");
  }

  @Test
  void a_span_is_refused_by_name_of_what_it_misses() {
    Map<String, String> refused = new LinkedHashMap<>();
    refused.put(EXPOSED.replace("readings: t_room_temp", "readings: v_coldroom"),
        "spans.exposed.readings: 'v_coldroom' is another Entity's view — a span reads a table a connector writes");
    refused.put(EXPOSED.replace("on: { asset: asset }", "on: { site: asset }"),
        "spans.exposed.on: 'site' is not a column the sources fuse");
    refused.put(EXPOSED.replace("on: { asset: asset }", "on: { asset: asset, lot: lot }"),
        "spans.exposed.on: one column of the row, equal to one of the readings");
    refused.put(EXPOSED.replace("at_most: 15m", "at_most: \"{minutes}m\""),
        "spans.exposed.at_most: '{minutes}m' — write a duration such as 15m, 2h or 1d");
    refused.put(EXPOSED.replace("at_most: 15m", "at_most: 0m"),
        "spans.exposed.at_most: '0m' — write a duration such as 15m, 2h or 1d");
    refused.put(EXPOSED.replace("from: loaded_at", "from: loaded"),
        "spans.exposed.from: 'loaded' is not a column of the entity");
    refused.put(EXPOSED.replace("to: unloaded_at", "to: loaded_at"), "spans.exposed: from and to are the same column");
    refused.put(EXPOSED.replace("temperature_c>{max_c}", "temperature_c > max_c"),
        "spans.exposed.when: 'temperature_c > max_c' is not a condition on a reading — write column>number or "
            + "column>{column of the row} (>, >=, <, <=, =)");
    refused.put(EXPOSED.replace("{max_c}", "{exposed_minutes}"),
        "spans.exposed.when: 'exposed_minutes' is not a column of the row");
    refused.put(EXPOSED.replace("at: measured_at\n", ""),
        "spans.exposed is required to carry readings, on, at, at_most, from and when — at is missing");
    refused.forEach((yaml, message) -> assertThatThrownBy(() -> new EntityManifestParser().parse(span(yaml)))
        .as(message).isInstanceOf(IllegalArgumentException.class).hasMessage(message));
    assertThatThrownBy(() -> new EntityManifestParser().parse(span(EXPOSED).replace("  exposed:", "  Exposed:")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("spans: 'Exposed' is not a span name (lower-case letters, digits and _, start with a letter, "
            + "at most 51 characters)");
    assertThatThrownBy(() -> new EntityManifestParser().parse(span(EXPOSED).replace("max_k:", "exposed_minutes:")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("spans.exposed: 'exposed_minutes' collides (case-insensitively) with another column of the entity");
    assertThatThrownBy(() -> new EntityManifestParser().parse(span(EXPOSED + "door: open\n")))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("spans.exposed.door");
  }

  @Test
  void tolerates_a_column_key_with_no_metadata() {
    // `columns: { customer_code: }` deserializes to a null ColumnMeta — must not NPE; it's just a
    // declared key with no grounding (harmless).
    EntityManifest m = new EntityManifestParser().parse("""
        kind: Entity
        name: Customer
        match: [customer_code]
        columns:
          customer_code:
        sources:
          - table: t_a
            map: { code: customer_code }
        """);
    assertThat(m.columns()).containsKey("customer_code");
  }

  @Test
  void rejects_allowed_value_with_surrounding_whitespace() {
    // 'GOLD ' would never exact-match the model's 'GOLD' → a silent false-refusal trap. Fail fast.
    assertThatThrownBy(() -> new EntityManifestParser().parse("""
        kind: Entity
        name: Customer
        match: [customer_code]
        columns:
          segment:
            values: ["GOLD "]
        sources:
          - table: t_a
            map: { code: customer_code, seg: segment }
        """)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejects_columns_key_that_is_not_a_canonical_column() {
    assertThatThrownBy(() -> new EntityManifestParser().parse("""
        kind: Entity
        name: Customer
        match: [customer_code]
        columns:
          nonexistent:
            description: "oops"
        sources:
          - table: t_a
            map: { code: customer_code }
        """)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejects_name_that_needs_sql_quoting() {
    // The name becomes the unquoted SQL view identifier v_<name> advertised to the chat;
    // a dash/space/dot would make it unqueryable.
    String bad = CUSTOMER_YAML.replace("name: Customer", "name: my-customer");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejects_wrong_kind() {
    String bad = CUSTOMER_YAML.replace("kind: Entity", "kind: Connector");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejects_empty_sources() {
    String bad = "kind: Entity\nname: Customer\nmatch: [id]\nsources: []\n";
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejects_blank_name() {
    String bad = CUSTOMER_YAML.replace("name: Customer", "name: \"\"");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static final String FUSED_YAML = """
      kind: Entity
      name: Customer
      match: [customer_code]
      sources:
        - table: t_cust_erp
          map:
            cust_id: customer_code
            cust_name: name
        - table: t_cust_csv
          map:
            code: customer_code
            email: email
      """;

  @Test
  void parses_a_two_source_manifest() {
    EntityManifest m = new EntityManifestParser().parse(FUSED_YAML);
    assertThat(m.sources()).hasSize(2);
    assertThat(m.canonicalColumns()).containsExactly("customer_code", "name", "email");
  }

  @Test
  void rejects_empty_match() {
    String bad = FUSED_YAML.replace("match: [customer_code]", "match: []");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("match");
  }

  @Test
  void rejects_match_key_absent_from_a_source() {
    // csv maps 'code' -> customer_code; drop it so csv no longer produces the match key
    String bad = FUSED_YAML.replace("      code: customer_code\n", "");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("match column");
  }

  @Test
  void rejects_duplicate_match_columns() {
    // match: [customer_code, CUSTOMER_CODE] — case-insensitive duplicate → redundant/ambiguous GROUP BY
    String bad = FUSED_YAML.replace("match: [customer_code]", "match: [customer_code, CUSTOMER_CODE]");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate");
  }

  @Test
  void rejects_match_key_with_mismatched_canonical_case() {
    // The source maps to "CUSTOMER_CODE" but match is "customer_code". Quoted identifiers are
    // case-SENSITIVE in the generated SQL, so a case-insensitive coverage check would pass yet the
    // view's GROUP BY "customer_code" would not resolve against the projected "CUSTOMER_CODE".
    String bad = """
        kind: Entity
        name: Customer
        match: [customer_code]
        sources:
          - table: t_cust_erp
            map:
              cust_id: CUSTOMER_CODE
              cust_name: name
        """;
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("match column");
  }

  @Test
  void rejects_a_null_source_entry() {
    // A null list element must be a clean 400, not an NPE-500 on s.table().
    String bad = """
        kind: Entity
        name: Customer
        match: [customer_code]
        sources:
          - table: t_cust_erp
            map:
              cust_id: customer_code
          - null
        """;
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("null");
  }

  @Test
  void rejects_cross_source_canonical_case_mismatch() {
    // erp maps -> "email", csv maps -> "Email". Case-sensitive SQL would emit TWO separate columns,
    // almost always an accidental casing typo; reject it so a canonical name is one column.
    String bad = """
        kind: Entity
        name: Customer
        match: [customer_code]
        sources:
          - table: t_cust_erp
            map:
              cust_id: customer_code
              mail: email
          - table: t_cust_csv
            map:
              code: customer_code
              addr: Email
        """;
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("case");
  }

  @Test
  void rejects_reserved_canonical_name() {
    String bad = FUSED_YAML.replace("email: email", "email: _conflicts");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reserved");
  }

  /** #2523: the Entity's read writes each row's display under _display — a column of that name would be overwritten. */
  @Test
  void rejects_the_name_the_display_is_read_under() {
    String bad = FUSED_YAML.replace("email: email", "email: _display");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reserved");
  }

  @Test
  void rejects_reserved_canonical_names_the_resolved_projection_now_emits() {
    // #618: the resolved projection exposes _entity_id/_resolution alongside every canonical
    // column, and each source branch carries its identity value under _source_id — a manifest
    // colliding with any of those would silently corrupt the view's own columns.
    for (String reserved : new String[] {"_entity_id", "_resolution", "_source_id", "_handle"}) {
      String bad = FUSED_YAML.replace("email: email", "email: " + reserved);
      assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
          .as("canonical name '%s' must be reserved", reserved)
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reserved");
    }
  }

  @Test
  void rejects_duplicate_canonical_within_a_source() {
    String bad = FUSED_YAML.replace("cust_name: name", "cust_name: customer_code");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate");
  }

  @Test
  void rejects_blank_match_element() {
    String bad = FUSED_YAML.replace("match: [customer_code]", "match: [\"\"]");
    assertThatThrownBy(() -> new EntityManifestParser().parse(bad))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("blank");
  }

  private final EntityManifestParser parser = new EntityManifestParser();

  @Test
  void parses_scopes_list() {
    EntityManifest m = parser.parse("""
        kind: Entity
        name: Customer
        match: [customer_code]
        scopes: [clients, ventes]
        sources:
          - table: t_a
            map: { code: customer_code }
        """);
    assertThat(m.scopes()).containsExactly("clients", "ventes");
  }

  @Test
  void scopes_absent_defaults_to_empty() {
    EntityManifest m = parser.parse("""
        kind: Entity
        name: Customer
        match: [customer_code]
        sources:
          - table: t_a
            map: { code: customer_code }
        """);
    assertThat(m.scopes()).isEmpty();
  }

  @Test
  void rejects_blank_scope() {
    assertThatThrownBy(() -> parser.parse("""
        kind: Entity
        name: Customer
        match: [customer_code]
        scopes: ["", clients]
        sources:
          - table: t_a
            map: { code: customer_code }
        """)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejects_non_simple_scope() {
    assertThatThrownBy(() -> parser.parse("""
        kind: Entity
        name: Customer
        match: [customer_code]
        scopes: ["a b"]
        sources:
          - table: t_a
            map: { code: customer_code }
        """)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void canonical_columns_are_the_fused_columns_then_the_joined_ones() {
    EntityManifest m = new EntityManifest("Entity", "Product", null, List.of("product_id"),
        List.of(new EntityManifest.Source("t_p", new LinkedHashMap<>(
            Map.of("pid", "product_id")))),
        List.of(), null, Map.of(), null,
        List.of(new EntityManifest.Join("t_c", "category_id", "cid",
            new LinkedHashMap<>(Map.of("cname", "category_name")))));
    assertThat(m.fusedColumns()).containsExactly("product_id");
    assertThat(m.joinedColumns()).containsExactly("category_name");
    assertThat(m.canonicalColumns()).containsExactly("product_id", "category_name");
  }

  @Test
  void a_manifest_without_joins_has_the_same_canonical_and_fused_columns() {
    EntityManifest m = new EntityManifestParser().parse(CUSTOMER_YAML);
    assertThat(m.joins()).isEmpty();
    assertThat(m.canonicalColumns()).isEqualTo(m.fusedColumns());
  }
}

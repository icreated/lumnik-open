package io.lumnik.hub.unit;

import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.lux.VitalManifestParser;
import io.lumnik.hub.metric.EntityColumns;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.metric.StoredCitation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static io.lumnik.hub.testsupport.TestUnits.DEPOT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2474: every unit an apply reads is looked up in the catalogue, and only a near miss or an ambiguous symbol is said —
 * as a warning, never a refusal; the unit is kept as written. A unit the hub does not know says nothing: it is
 * legitimate, and a warning on every apply would teach people to skip them.
 */
class UnitWarningsTest {

    private static final String NEAR_MISS = "unit \"Kg\" is not one the hub knows; did you mean \"kg\"? "
        + "It is compared as written and will never be converted.";

    private static String metric(String unit) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: stock
            spec:
              scope: ventes
              title: Stock
              source: { entity: lot }
              materialize: true
              measures:
                weight: { sum: poids, unit: "%s" }
                lots: { count: rows }
              periods:
                trimestre: { on: date_lot, period: quarter, compare: to_date, measures: [weight],
                             formulas: { now: { formula: weight_current, unit: "%s" } } }
            """.formatted(unit, unit);
    }

    private static String entity(String unit) {
        return """
            kind: Entity
            name: Lot
            match: [lot]
            scopes: [ventes]
            columns:
              poids: { unit: "%s" }
              chlore: { unit: "{chlore_unite}" }
            formulas:
              net: { formula: "poids - tare", unit: "%s" }
            sources:
              - table: t_lots
                map: { lot: lot, poids: poids, tare: tare, chlore: chlore, chlore_unite: chlore_unite }
            """.formatted(unit, unit);
    }

    /** The warnings, every unit read in the catalogue alone. */
    private static List<String> warnings(EntityManifest m) {
        return UnitWarnings.of(m, Vocabulary.CATALOGUE);
    }

    private static List<String> warnings(MetricManifest m) {
        return UnitWarnings.of(m, Vocabulary.CATALOGUE);
    }

    @Test
    void aMetricSaysANearMissOfEveryUnitItDeclares() {
        assertThat(warnings(MetricManifestParser.INSTANCE.parse(metric("Kg")))).containsExactly(
            "spec.measures.weight.unit: " + NEAR_MISS,
            "spec.periods.trimestre.formulas.now.unit: " + NEAR_MISS);
    }

    @Test
    void anEntitySaysANearMissOfAColumnAndOfAFormula() {
        assertThat(warnings(new EntityManifestParser().parse(entity("Kg")))).containsExactly(
            "columns.poids.unit: " + NEAR_MISS,
            "formulas.net.unit: " + NEAR_MISS);
    }

    /** #2489: a reading before carries its reading's unit: a mistake in it is said once, under the key written. */
    @Test
    void aReadingBeforeIsNotSaidAgain() {
        EntityManifest m = new EntityManifestParser().parse("""
            kind: Entity
            name: Pump
            match: [asset]
            columns:
              pressure_bar: { unit: Kg }
            sources:
              - table: t_telemetry
                latest_by: observed_at
                previous: 10m
                map: { asset: asset, pressure_bar: pressure_bar, observed_at: reading_observed_at }
            """);
        assertThat(m.columns()).as("the reading before, its unit carried").containsKey("pressure_bar_before");
        assertThat(warnings(m)).containsExactly("columns.pressure_bar.unit: " + NEAR_MISS);
    }

    /**
     * #2542: a near miss of an owner's unit is said as one of the catalogue's, in its owner's units — a word elsewhere.
     */
    @Test
    void aNearMissOfAnOwnersUnitIsSaid() {
        String said = "unit \"Sacs\" is not one the hub knows; did you mean \"sac\"? It is compared as written and "
            + "will never be converted.";
        assertThat(UnitWarnings.of(new EntityManifestParser().parse(entity("Sacs")), DEPOT))
            .containsExactly("columns.poids.unit: " + said, "formulas.net.unit: " + said);
        assertThat(UnitWarnings.of(MetricManifestParser.INSTANCE.parse(metric("Sacs")), DEPOT)).first()
            .isEqualTo("spec.measures.weight.unit: " + said);
        assertThat(warnings(new EntityManifestParser().parse(entity("Sacs")))).isEmpty();
    }

    /** #2490: a no-break space looks like a space — the suggestion says what differs. */
    @Test
    void aNearMissBySpacesOnlySaysSo() {
        assertThat(warnings(new EntityManifestParser().parse(entity("US\u00a0gal"))).getFirst())
            .isEqualTo("columns.poids.unit: unit \"US\u00a0gal\" is not one the hub knows; did you mean \"US gal\" "
                + "(mind the spaces)? It is compared as written and will never be converted.");
    }

    @Test
    void anAmbiguousSymbolNamesItsReadings() {
        assertThat(warnings(MetricManifestParser.INSTANCE.parse(metric("gal")))).first().isEqualTo(
            "spec.measures.weight.unit: unit \"gal\" reads several ways (US gal or UK gal); "
                + "it is compared as written and will never be converted.");
    }

    /** A known unit, an alias, an opaque unit and a unit read from the row say nothing. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"kg", "lbs", "m3/h", "lots", "pièces/semaine"})
    void aKnownOrAnOpaqueUnitSaysNothing(String unit) {
        assertThat(warnings(MetricManifestParser.INSTANCE.parse(metric(unit)))).isEmpty();
        assertThat(warnings(new EntityManifestParser().parse(entity(unit)))).isEmpty();
    }

    // #2476: what the entity's declared units say of each measure. poids is in kg, nb in lots, temp in °C, prix in EUR,
    // tare has no unit, chlore's unit is read from each row (chlore_unite).

    private static final EntityColumns LOT = new EntityColumns("lot", Set.of("ventes"),
        Map.of("poids", "numeric", "nb", "numeric", "temp", "numeric", "tare", "numeric", "chlore", "numeric",
            "chlore_unite", "text", "date_lot", "date", "prix", "numeric"),
        Map.of(), Set.of(), "UTC", null,
        Map.of("poids", UnitRef.of("kg"), "nb", UnitRef.of("lots"), "temp", UnitRef.of("°C"),
            "chlore", UnitRef.of("{chlore_unite}"), "prix", UnitRef.of("EUR")), null, null);

    /** A metric over LOT with one measure, {@code extra} written under {@code spec} (a where, a by). */
    private static List<String> said(String measure, String extra) {
        return UnitWarnings.of(MetricManifestParser.INSTANCE.parse(metricOf(measure, extra)), LOT);
    }

    private static String metricOf(String measure, String extra) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: stock
            spec:
              scope: ventes
              title: Stock
              source: { entity: lot }
            %s
              measures:
                %s
            """.formatted(extra.isEmpty() ? "" : "  " + extra, measure);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        'w: { sum: nb, unit: u }'             | spec.measures.w.unit: the measure declares u, and its column nb holds lots.
        'c: { sum: chlore, unit: mg/L }'      | spec.measures.c.sum: chlore's unit is read from each row (chlore_unite), and a sum adds the numbers whatever their unit. Pin it with where: [chlore_unite=…], or add chlore_unite to by. Or let the Entity convert it: one unit in columns.chlore.unit, each source's in its units.
        'c: { avg: "chlore * 2", unit: mg/L }'| spec.measures.c.avg: chlore's unit is read from each row (chlore_unite), and an avg averages the numbers whatever their unit. Pin it with where: [chlore_unite=…], or add chlore_unite to by. Or let the Entity convert it: one unit in columns.chlore.unit, each source's in its units.
        'c: { max: chlore, unit: mg/L }'      | spec.measures.c.max: chlore's unit is read from each row (chlore_unite), and a max compares the numbers whatever their unit. Pin it with where: [chlore_unite=…], or add chlore_unite to by. Or let the Entity convert it: one unit in columns.chlore.unit, each source's in its units.
        't: { sum: temp, unit: °C }'          | spec.measures.t.sum: °C has no « none » at its zero: a sum of readings means nothing. avg, min and max do.
        't: { sum: tare, unit: °F }'          | spec.measures.t.sum: °F has no « none » at its zero: a sum of readings means nothing. avg, min and max do.
        """)
    void aMeasureSaysWhatItsColumnsUnitMeans(String measure, String warning) {
        assertThat(said(measure, "")).containsExactly(warning);
    }

    /**
     * #2483: a known unit the column holds, and another the measure declares, that the hub cannot convert into each other
     * — another dimension, two currencies, a sum across two zeros (#2507) — is no warning: the metric waits, invalid,
     * until they agree, as a figure in one unit labelled with the other would be a lie.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        'w: { sum: poids, unit: L }'          | spec.measures.w.unit: the measure declares L, and its column poids holds kg — kg is a mass and L a volume: one cannot become the other; the metric waits, invalid, until they agree
        'p: { sum: prix, unit: USD }'         | spec.measures.p.unit: the measure declares USD, and its column prix holds EUR — EUR and USD are two currencies, and the hub never converts one: read the amount your source already converted, or keep each currency apart; the metric waits, invalid, until they agree
        't: { sum: temp, unit: °F }'          | spec.measures.t.unit: the measure declares °F, and its column temp holds °C — °C and °F do not share their zero: a sum in one is no sum in the other; the metric waits, invalid, until they agree
        't: { sum: temp, unit: K }'           | spec.measures.t.unit: the measure declares K, and its column temp holds °C — °C and K do not share their zero: a sum in one is no sum in the other; the metric waits, invalid, until they agree
        """)
    void aKnownUnitTheHubCannotConvertIntoWaitsInvalid(String measure, String reason) {
        assertThat(said(measure, "")).doesNotContain(reason);
        assertThat(waits(measure, ""))
            .contains(reason);
        assertThat(conversion(measure, "")).isEmpty();
    }

    /**
     * #2507: a known unit the column holds, converted into the known one the measure declares — the aggregate's result,
     * whatever expression keeps the column's unit; a temperature's offset too, but for a sum. No warning, no wait.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
        'w: { sum: poids, unit: t }'          | kg | t
        'w: { sum: "abs(poids)", unit: t }'   | kg | t
        'w: { avg: "-poids", unit: g }'       | kg | g
        'w: { max: "coalesce(poids, 0)", unit: lb }' | kg | lb
        't: { avg: temp, unit: °F }'          | °C | °F
        't: { min: temp, unit: K }'           | °C | K
        """)
    void aKnownUnitOfTheSameDimensionIsConverted(String measure, String from, String to) {
        assertThat(said(measure, "")).isEmpty();
        assertThat(waits(measure, "")).isEmpty();
        assertThat(conversion(measure, "")).contains(UnitCatalogue.conversion(known(from), known(to)));
    }

    /**
     * #2489: a unit read per row that a where holds to one value is that value — the figure is in it, so a measure
     * declaring another known unit is converted from it (#2507), and an opaque one is said.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
        'c: { sum: chlore, unit: mg/L }'                             | 'where: [chlore_unite=g/L]'
        'c: { sum: chlore, unit: mg/L, where: [chlore_unite=g/L] }'  | ''
        """)
    void aUnitPinnedByAWhereIsTheFiguresUnit(String measure, String extra) {
        assertThat(said(measure, extra)).isEmpty();
        assertThat(waits(measure, extra))
            .isEmpty();
        assertThat(conversion(measure, extra)).contains(UnitCatalogue.conversion(known("g/L"), known("mg/L")));
        // #2489 review: a pin to a value the hub does not know (an ERP's KG, a code) pins, as before — it says nothing
        assertThat(said("c: { sum: chlore, unit: mg/L }", "where: [chlore_unite=lots]")).isEmpty();
        assertThat(said("c: { sum: chlore, unit: mg/L }", "where: [chlore_unite=G/L]")).isEmpty();
        assertThat(conversion("c: { sum: chlore, unit: mg/L }", "where: [chlore_unite=lots]")).isEmpty();
    }

    /** Nothing to convert: one unit, a unit the hub does not know, none on the column, one read per row, a count. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"w: { sum: poids, unit: kg }", "w: { sum: nb, unit: u }", "w: { sum: tare, unit: t }",
        "c: { sum: chlore, unit: mg/L }", "n: { count: rows }", "w: { sum: \"poids * 2\", unit: t }",
        "w: { sum: poids, unit: Kg }"})
    void aKnownUnitItsColumnHoldsOrAnyOtherCaseDoesNotWait(String measure) {
        assertThat(waits(measure, "")).isEmpty();
        assertThat(conversion(measure, "")).isEmpty();
    }

    /** Why a metric over LOT with the one measure {@code measure} waits, invalid; empty when it does not. */
    private static Optional<String> waits(String measure, String extra) {
        return UnitWarnings.measureUnits(MetricManifestParser.INSTANCE.parse(metricOf(measure, extra)), LOT).waits();
    }

    /** The conversion of the one measure {@code measure} declares, over LOT. */
    private static Optional<Conversion> conversion(String measure, String extra) {
        MetricManifest m = MetricManifestParser.INSTANCE.parse(metricOf(measure, extra));
        return Optional.ofNullable(UnitWarnings.measureUnits(m, LOT).conversions().get(m.measures().keySet().iterator().next()))
            .map(UnitWarnings.Converted::conversion);
    }

    private static Unit known(String symbol) {
        return ((UnitRef.Known) UnitRef.of(symbol)).unit();
    }

    /** Each warning's silent twin: the same unit, an alias of it, no unit on the column, the unit pinned or grouped. */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
        'w: { sum: poids, unit: kg }'                                       | ''
        'w: { sum: tare, unit: t }'                                         | ''
        'c: { sum: chlore, unit: mg/L }'                                    | 'where: [chlore_unite=mg/L]'
        'c: { sum: chlore, unit: mg/L }'                                    | 'by: [chlore_unite]'
        'c: { sum: chlore, unit: mg/L, where: [chlore_unite=mg/L] }'        | ''
        't: { avg: temp, unit: °C }'                                        | ''
        't: { min: temp, unit: °C }'                                        | ''
        'n: { count: rows }'                                                | ''
        """)
    void aMeasureWhoseUnitHoldsSaysNothing(String measure, String extra) {
        assertThat(said(measure, extra)).isEmpty();
    }

    /** A where that does not pin the unit — another column, or not an equality — leaves the warning. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"where: [date_lot>=2026-01-01]", "where: [chlore_unite~mg]"})
    void aWhereThatPinsNothingLeavesTheWarning(String extra) {
        assertThat(said("c: { sum: chlore, unit: mg/L }", extra)).hasSize(1);
    }

    // #2476: a Process condition over a unit read per row, or two columns of different known units.

    private static final String BASIN = """
        kind: Entity
        name: Basin
        match: [basin]
        scopes: [desk]
        columns:
          free_chlorine: { unit: "{free_chlorine_unit}" }
          chlorine_min: { unit: mg/L }
          chlorine_max: { unit: "{free_chlorine_unit}" }
          combined_chlorine: { unit: "{combined_unit}" }
          temp_c: { unit: °C }
          temp_f: { unit: °F }
        sources:
          - table: t_basins
            map: { basin: basin, free_chlorine: free_chlorine, free_chlorine_unit: free_chlorine_unit,
                   chlorine_min: chlorine_min, chlorine_max: chlorine_max, combined_chlorine: combined_chlorine,
                   combined_unit: combined_unit, temp_c: temp_c, temp_f: temp_f }
        """;

    private static List<String> when(String path, String... conditions) {
        return UnitWarnings.of(path, List.of(conditions), UnitWarnings.unitsOf(new EntityManifestParser().parse(BASIN),
            Vocabulary.CATALOGUE), Vocabulary.CATALOGUE);
    }

    @Test
    void aConditionOverAUnitReadPerRowNamesThePinThatHoldsIt() {
        assertThat(when("when", "free_chlorine<{chlorine_min}")).containsExactly("when: 'free_chlorine<{chlorine_min}' "
            + "compares free_chlorine as a number, whatever its unit, read from each row (free_chlorine_unit). Add the "
            + "condition free_chlorine_unit=mg/L. Or let the Entity convert it: one unit in columns.free_chlorine.unit, each source's in its units.");
        assertThat(when("spec.bands[1].when", "free_chlorine<0.5")).containsExactly("spec.bands[1].when: "
            + "'free_chlorine<0.5' compares free_chlorine as a number, whatever its unit, read from each row "
            + "(free_chlorine_unit). Add the condition free_chlorine_unit=…. Or let the Entity convert it: one unit in columns.free_chlorine.unit, each source's in its units.");
    }

    @Test
    void anEqualityReadsTheTextAsWritten() {
        assertThat(when("when", "free_chlorine=0.5")).containsExactly("when: 'free_chlorine=0.5' reads free_chlorine as "
            + "written, whatever its unit, read from each row (free_chlorine_unit). Add the condition "
            + "free_chlorine_unit=…. Or let the Entity convert it: one unit in columns.free_chlorine.unit, each source's in its units.");
    }

    /** #2477 review: two columns whose units one column gives, row by row, compare in one unit: nothing to say. */
    @Test
    void twoColumnsOfOneUnitReadPerRowSayNothing() {
        assertThat(when("when", "free_chlorine>{chlorine_max}")).isEmpty();
    }

    /** Two columns whose units two columns give: each side is said, with its own pin. */
    @Test
    void twoColumnsOfTwoUnitsReadPerRowAreEachSaid() {
        assertThat(when("when", "free_chlorine>{combined_chlorine}")).containsExactly(
            "when: 'free_chlorine>{combined_chlorine}' compares free_chlorine as a number, whatever its unit, read from "
                + "each row (free_chlorine_unit). Add the condition free_chlorine_unit=…. Or let the Entity convert it: one unit in columns.free_chlorine.unit, each source's in its units.",
            "when: 'free_chlorine>{combined_chlorine}' compares combined_chlorine as a number, whatever its unit, read "
                + "from each row (combined_unit). Add the condition combined_unit=…. Or let the Entity convert it: one unit in columns.combined_chlorine.unit, each source's in its units.");
        assertThat(when("when", "free_chlorine>{combined_chlorine}", "combined_unit=mg/L")).hasSize(1);
    }

    /** #2483: two columns of known, different units are no warning — refused, as the hub converts no condition. */
    @Test
    void twoColumnsOfDifferentKnownUnitsAreRefused() {
        assertThat(when("when", "temp_c>{temp_f}")).isEmpty();
        assertThat(UnitWarnings.refusal("spec.bands[0].when", List.of("basin=B1", "temp_c>{temp_f}"),
            UnitWarnings.unitsOf(new EntityManifestParser().parse(BASIN), Vocabulary.CATALOGUE), Vocabulary.CATALOGUE))
            .contains("spec.bands[0].when: 'temp_c>{temp_f}' compares temp_c "
            + "(°C) with temp_f (°F); the hub converts no condition: compare two columns of one unit");
        assertThat(UnitWarnings.refusal("when", List.of("temp_c>30", "free_chlorine<{chlorine_min}"),
            UnitWarnings.unitsOf(new EntityManifestParser().parse(BASIN), Vocabulary.CATALOGUE), Vocabulary.CATALOGUE))
            .as("a literal, a unit read per row: no refusal").isEmpty();
    }

    /** #2489: a pinned unit is the side's unit — another known one on the other side is refused, an opaque one said. */
    @Test
    void aPinnedUnitIsComparedWithTheOtherSide() {
        Map<String, UnitRef> basin = UnitWarnings.unitsOf(new EntityManifestParser().parse(BASIN),
            Vocabulary.CATALOGUE);
        assertThat(UnitWarnings.refusal("when", List.of("free_chlorine<{chlorine_min}", "free_chlorine_unit=g/L"),
            basin, Vocabulary.CATALOGUE))
            .contains("when: 'free_chlorine<{chlorine_min}' compares free_chlorine (g/L) with chlorine_min (mg/L); the hub "
                + "converts no condition: compare two columns of one unit");
        assertThat(when("when", "free_chlorine<{chlorine_min}", "free_chlorine_unit=g/L")).as("refused, not said").isEmpty();
        assertThat(when("when", "free_chlorine<{chlorine_min}", "free_chlorine_unit=lots")).as("a pin the hub does not "
            + "know pins, and says nothing").isEmpty();
    }

    /** The pin, a literal on a known unit, a column with no unit, a clock: nothing to say. */
    @Test
    void aConditionWhoseUnitHoldsSaysNothing() {
        assertThat(when("when", "free_chlorine<{chlorine_min}", "free_chlorine_unit=mg/L")).isEmpty();
        assertThat(when("when", "temp_c>30")).isEmpty();
        assertThat(when("when", "basin=B1")).isEmpty();
        assertThat(UnitWarnings.of("when", List.of("free_chlorine<0.5"), Map.of(),
            Vocabulary.CATALOGUE)).as("no Entity, no unit").isEmpty();
    }

    // #2476: a Vital's spec.unit, against the unit of the measure it reads.

    private static List<String> vital(String unitLine, String measure) {
        String vital = """
            apiVersion: apps.lumnik.io/v1
            kind: Vital
            metadata:
              name: cold
            spec:
              metric: stock
              measure: m
            %s
              above: { watch: 6, critical: 8 }
            """.formatted(unitLine.isEmpty() ? "" : "  " + unitLine);
        String metric = """
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: stock
            spec:
              scope: ventes
              title: Stock
              source: { entity: lot }
              materialize: true
              measures:
                m: %s
            """.formatted(measure);
        return UnitWarnings.of(VitalManifestParser.INSTANCE.parse(vital), MetricManifestParser.INSTANCE.parse(metric),
            Vocabulary.CATALOGUE, Vocabulary.CATALOGUE);
    }

    @Test
    void aVitalReadInAnotherUnitThanItsMeasureIsSaid() {
        assertThat(vital("unit: °F", "{ avg: temp, unit: °C }")).as("two known units: VitalFit refuses (#2483)").isEmpty();
        assertThat(vital("unit: \"%\"", "{ count: rows }")).containsExactly("spec.unit: the vital reads %, and the "
            + "measure holds no unit. The thresholds are compared with the measure's number.");
        assertThat(vital("unit: gal", "{ sum: v, unit: L }")).first().asString()
            .startsWith("spec.unit: unit \"gal\" reads several ways");
    }

    /** #2489: a near miss is one mistake, said once — not again as a unit the measure does not hold. */
    @Test
    void aNearMissIsSaidOnce() {
        assertThat(vital("unit: Kg", "{ sum: poids, unit: kg }")).containsExactly("spec.unit: " + NEAR_MISS);
        assertThat(said("w: { sum: poids, unit: Kg }", "")).containsExactly("spec.measures.w.unit: " + NEAR_MISS);
        // #2489 review: only the same mistake — a near miss of another unit than the one held is a second one, said
        assertThat(said("w: { sum: nb, unit: Kg }", "")).containsExactly("spec.measures.w.unit: " + NEAR_MISS,
            "spec.measures.w.unit: the measure declares Kg, and its column nb holds lots.");
        assertThat(vital("unit: Kg", "{ sum: poids, unit: t }")).containsExactly("spec.unit: " + NEAR_MISS,
            "spec.unit: the vital reads Kg, and the measure holds t. The thresholds are compared with the measure's number.");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"unit: °C", "unit: degC", ""})
    void aVitalInItsMeasuresUnitOrInNoneSaysNothing(String unitLine) {
        assertThat(vital(unitLine, "{ avg: temp, unit: °C }")).isEmpty();
    }

    // #2515: a column an Entity joins from a metric holds its measure's unit, never one the Entity writes for it.

    private static final EntityManifest JOINING = new EntityManifestParser().parse("""
        kind: Entity
        name: Commande
        scopes: [ventes]
        match: [commande]
        sources:
          - table: t_commandes
            map: { commande: commande, client: client, poids: poids }
        joins:
          - metric: ventes
            on: { client: client }
            map: { ca: ca_client, nb: nb_commandes }
        columns:
          poids: { unit: kg }
          ca_client: { unit: USD }
          nb_commandes: { unit: pcs }
        """);

    private static final StoredCitation VENTES = StoredCitation.parse("ventes", """
        {"measures": [{"column": "ca", "unit": "EUR", "definition": "sum(montant)"},
                      {"column": "nb", "definition": "count(*)"}]}""");

    private static Map<String, String> written(Map<String, UnitRef> units) {
        Map<String, String> written = new TreeMap<>();
        units.forEach((column, unit) -> written.put(column, unit.written()));
        return written;
    }

    @Test
    void aJoinedColumnHoldsItsMeasuresUnitNeverTheOneTheEntityWrites() {
        assertThat(written(UnitWarnings.unitsOf(JOINING, Vocabulary.CATALOGUE))).as("the Entity's own columns only")
            .isEqualTo(Map.of("poids", "kg"));
        assertThat(written(UnitWarnings.unitsOf(JOINING, metric -> Optional.of(VENTES), Vocabulary.CATALOGUE)))
            .as("a count holds none").isEqualTo(Map.of("poids", "kg", "ca_client", "EUR"));
        assertThat(written(UnitWarnings.unitsOf(JOINING, metric -> Optional.empty(), Vocabulary.CATALOGUE)))
            .as("a metric not read gives none").isEqualTo(Map.of("poids", "kg"));
    }

    @Test
    void aUnitWrittenForAJoinedColumnOtherThanItsMeasuresIsSaid() {
        assertThat(UnitWarnings.joinedApart(JOINING, metric -> Optional.of(VENTES),
            Vocabulary.CATALOGUE)).containsExactly(
            "columns.ca_client.unit: USD, but ca_client is joined from measure ca of metric ventes, in EUR: the column "
                + "holds EUR — remove the unit, or write EUR",
            "columns.nb_commandes.unit: pcs, but nb_commandes is joined from measure nb of metric ventes, which has no "
                + "unit: the column holds none — remove the unit");
    }
}

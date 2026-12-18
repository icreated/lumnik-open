package io.lumnik.hub.export;

import io.lumnik.common.unit.Conversion;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.metric.MetricManifest;
import io.lumnik.hub.metric.MetricManifestParser;
import io.lumnik.hub.unit.UnitWarnings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2508: a column of an Export may say its receiver's unit; the hub converts into it from the unit the column holds, or
 * refuses the Export in words before anything is delivered.
 */
class ExportUnitsTest {

    private static final EntityManifest PARCEL = new EntityManifestParser().parse("""
        kind: Entity
        name: Parcel
        match: [code]
        scopes: [sales]
        columns:
          weight: { unit: kg }
          temp: { unit: °C }
          chlore: { unit: "{chlore_unite}" }
          lots: { unit: lots }
        sources:
          - table: t_parcels
            map: { code: code, weight: weight, temp: temp, chlore: chlore, chlore_unite: chlore_unite, lots: lots,
                   label: label }
        """);

    private static ExportManifest export(String column, String filter) {
        return new ExportManifestParser().parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: parcels
            spec:
              scope: sales
              source:
                entity: Parcel
              columns:
                - code
                - %s
            %s
              order: [code]
              format:
                kind: csv
              destination:
                kind: s3
                bucket: out
                filename: parcels.csv
              mode: snapshot
            """.formatted(column, filter.isEmpty() ? "" : "  filter: " + filter));
    }

    private static Map<String, Conversion> conversions(String column, String filter) {
        ExportManifest m = export(column, filter);
        return ExportUnits.conversions(m, UnitWarnings.unitsOf(PARCEL, Vocabulary.CATALOGUE),
            Map.of("joined", "joined from metric tonnage"), Vocabulary.CATALOGUE, Vocabulary.CATALOGUE);
    }

    private static Unit unit(String symbol) {
        return ((UnitRef.Known) UnitRef.of(symbol)).unit();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
        '{ name: weight, unit: lb }'     | ''                                          | kg   | lb
        '{ name: weight, unit: t }'      | ''                                          | kg   | t
        '{ name: temp, unit: °F }'       | ''                                          | °C   | °F
        '{ name: chlore, unit: mg/L }'   | '[{ column: chlore_unite, equals: g/L }]'   | g/L  | mg/L
        """)
    void aColumnIsConvertedIntoItsReceiversUnit(String column, String filter, String from, String to) {
        assertThat(conversions(column, filter)).containsExactly(Map.entry(nameOf(column),
            UnitCatalogue.conversion(unit(from), unit(to))));
    }

    /** The column's own unit, under any of its names, converts nothing; a column with no receiver's unit neither. */
    @Test
    void aColumnInItsOwnUnitOrWithoutOneConvertsNothing() {
        assertThat(conversions("{ name: weight, unit: kg }", "")).isEmpty();
        assertThat(conversions("weight", "")).isEmpty();
        assertThat(conversions("{ name: lots, unit: lots }", "")).isEmpty();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
        '{ name: label, unit: kg }'      | '' | spec.columns[1].unit: label holds no unit: there is nothing to convert from
        '{ name: lots, unit: kg }'       | '' | spec.columns[1].unit: the hub does not convert lots into kg
        '{ name: chlore, unit: mg/L }'   | '' | spec.columns[1].unit: chlore's unit is read from each row (chlore_unite): hold it to one unit with a filter on chlore_unite
        '{ name: weight, unit: m }'      | '' | spec.columns[1].unit: weight holds kg — kg is a mass and m a length: one cannot become the other
        '{ name: weight, unit: Lb }'     | '' | spec.columns[1].unit: Lb is not a unit the hub knows; did you mean lb?
        '{ name: weight, unit: gal }'    | '' | spec.columns[1].unit: gal reads several ways (US gal or UK gal): write one of them
        '{ name: weight, unit: furlongs }' | '' | spec.columns[1].unit: the hub does not convert kg into furlongs
        '{ name: weight, unit: "{u}" }'  | '' | spec.columns[1].unit: a receiver's unit is one unit, never one read from each row
        '{ name: chlore, unit: "{chlore_unite}" }' | '' | spec.columns[1].unit: a receiver's unit is one unit, never one read from each row
        '{ name: joined, unit: kg }'     | '' | spec.columns[1].unit: joined is joined from metric tonnage: an Export converts no such column
        """)
    void whatCannotBeConvertedIsRefusedInWords(String column, String filter, String refusal) {
        assertThatThrownBy(() -> conversions(column, filter)).isInstanceOf(IllegalArgumentException.class)
            .hasMessage(refusal);
    }

    /** An Export of a metric converts a measure from the unit the metric declares for it; a count holds none. */
    @Test
    void aMetricsMeasureIsConvertedFromTheUnitItDeclares() {
        MetricManifest metric = MetricManifestParser.INSTANCE.parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Metric
            metadata:
              name: tonnage
            spec:
              scope: sales
              title: Tonnage
              source: { entity: Parcel }
              materialize: true
              by: [code]
              measures:
                tonnes: { sum: weight, unit: t }
                n: { count: rows }
            """);
        ExportManifest m = new ExportManifestParser().parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: tonnage-out
            spec:
              scope: sales
              source:
                metric: tonnage
              columns: [code, { name: tonnes, unit: kg }, n]
              order: [code]
              format:
                kind: csv
              destination:
                kind: s3
                bucket: out
                filename: tonnage-${generation}.csv
              mode: snapshot
            """);
        assertThat(ExportUnits.conversions(m, UnitWarnings.unitsOf(metric, Vocabulary.CATALOGUE), Map.of(),
            Vocabulary.CATALOGUE, Vocabulary.CATALOGUE))
            .containsExactly(Map.entry("tonnes", UnitCatalogue.conversion(unit("t"), unit("kg"))));
        ExportManifest count = new ExportManifestParser().parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: tonnage-out
            spec:
              scope: sales
              source:
                metric: tonnage
              columns: [code, { name: n, unit: kg }]
              order: [code]
              format:
                kind: csv
              destination:
                kind: s3
                bucket: out
                filename: tonnage-${generation}.csv
              mode: snapshot
            """);
        assertThatThrownBy(() -> ExportUnits.conversions(count, UnitWarnings.unitsOf(metric, Vocabulary.CATALOGUE),
            Map.of(), Vocabulary.CATALOGUE, Vocabulary.CATALOGUE))
            .hasMessage("spec.columns[1].unit: n holds no unit: there is nothing to convert from");
    }

    private static String nameOf(String column) {
        return column.substring(column.indexOf("name: ") + 6, column.indexOf(','));
    }
}

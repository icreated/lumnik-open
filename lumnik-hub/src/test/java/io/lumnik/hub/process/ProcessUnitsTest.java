package io.lumnik.hub.process;

import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.lumnik.hub.testsupport.TestUnits.DEPOT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2484: the units a row Process's conditions were written against, by meaning, and what an Entity's units now say of
 * them. Pure: what the doors record and compare.
 */
class ProcessUnitsTest {

    private static EntityManifest basin(String pressure, String temperature) {
        return new EntityManifestParser().parse("""
            kind: Entity
            name: Pump
            match: [asset]
            columns:
              pressure: { unit: %s }
              temperature: { unit: %s }
              reading: { unit: "{reading_unit}" }
              valid_hours: { unit: h }
            sources:
              - table: t_pump
                map: { asset: asset, pressure: pressure, limit: limit, temperature: temperature, reading: reading,
                       reading_unit: reading_unit, seen: seen, valid_hours: valid_hours }
            """.formatted(pressure, temperature));
    }

    private static ProcessManifestStore.StoredProcess process(String when) {
        return ProcessManifestStore.stored(new ProcessManifestParser().parse("""
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: pump-high }
            spec:
              scope: plant
              on: { event: data.row.changed, table: connector.v_pump }
              when: %s
              emit: { type: decision.pump-high, message: "{asset}" }
            """.formatted(when)), true);
    }

    private static Map<String, String> written(Map<String, UnitRef> snapshot) {
        Map<String, String> written = new LinkedHashMap<>();
        snapshot.forEach((column, unit) -> written.put(column, unit == null ? null : unit.written()));
        return written;
    }

    /** What {@code p}'s apply records over {@code entity}: the units it declares. */
    private static Map<String, UnitRef> snapshot(ProcessManifestStore.StoredProcess p, EntityManifest entity) {
        return ProcessUnits.snapshot(ProcessUnits.conditions(p), UnitWarnings.unitsOf(entity, Vocabulary.CATALOGUE),
            Vocabulary.CATALOGUE);
    }

    /** What {@code when}, written over {@code was}, says of {@code now}'s units. */
    private static Optional<String> change(String when, EntityManifest was, EntityManifest now) {
        ProcessManifestStore.StoredProcess p = process(when);
        return ProcessUnits.changed(p, snapshot(p, was), UnitWarnings.unitsOf(now, Vocabulary.CATALOGUE),
            Vocabulary.CATALOGUE)
            .map(ProcessUnits.Changed::sentence);
    }

    /** Both sides of a comparison, a clock line's columns too; a column without a unit is recorded as none. */
    @Test
    void theSnapshotHoldsTheUnitOfEveryColumnTheConditionsReadAsWritten() {
        Map<String, UnitRef> snapshot = snapshot(process("[ \"pressure>{limit}\", \"temperature<80\", "
            + "\"reading>2\", \"seen<now-{valid_hours}h\" ]"), basin("bar", "°C"));
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("pressure", "bar");
        expected.put("limit", null);
        expected.put("temperature", "°C");
        expected.put("reading", "{reading_unit}");
        expected.put("seen", null);
        expected.put("valid_hours", "h");
        assertThat(written(snapshot)).containsExactlyEntriesOf(expected);
    }

    /** #2489: a formula carries a unit as a column does: recorded, and its move is a change. */
    @Test
    void aFormulasUnitIsRecordedAndItsMoveIsAChange() {
        String yaml = """
            kind: Entity
            name: Pump
            match: [asset]
            sources:
              - table: t_pump
                map: { asset: asset, pressure: pressure }
            formulas:
              head: { formula: "pressure * 10", unit: %s }
            """;
        EntityManifest was = new EntityManifestParser().parse(yaml.formatted("m"));
        assertThat(written(snapshot(process("[ \"head>3\" ]"), was))).containsEntry("head", "m");
        assertThat(change("[ \"head>3\" ]", was, new EntityManifestParser().parse(yaml.formatted("km"))))
            .contains("head: written against m, now km");
    }

    /**
     * #2489: a Process holding a per-row unit to one value reads that unit — an Entity now converting the column into
     * it changes no number the Process compares.
     */
    @Test
    void aUnitAProcessPinsIsTheUnitItReads() {
        String yaml = """
            kind: Entity
            name: Pump
            match: [asset]
            columns:
              reading: { unit: %s }
            sources:
              - table: t_pump
                map: { asset: asset, reading: reading, reading_unit: reading_unit }
            """;
        EntityManifest perRow = new EntityManifestParser().parse(yaml.formatted("\"{reading_unit}\""));
        EntityManifest converted = new EntityManifestParser().parse(yaml.formatted("bar"));
        assertThat(written(snapshot(process("[ \"reading>2\", \"reading_unit=bar\" ]"), perRow)))
            .containsEntry("reading", "bar");
        assertThat(change("[ \"reading>2\", \"reading_unit=bar\" ]", perRow, converted)).isEmpty();
        assertThat(change("[ \"reading>2\", \"reading_unit=bar\" ]", converted,
            new EntityManifestParser().parse(yaml.formatted("kPa")))).contains("reading: written against bar, now kPa");
        // #2489 review: a record holding the raw per-row unit (an Entity's fill, or one written before the pins) is read
        // through the same pins — nothing moved
        assertThat(ProcessUnits.changed(process("[ \"reading>2\", \"reading_unit=bar\" ]"),
            Map.of("reading", UnitRef.of("{reading_unit}")), UnitWarnings.unitsOf(converted, Vocabulary.CATALOGUE),
            Vocabulary.CATALOGUE)).isEmpty();
        // two pins that disagree, or one the hub does not know, pin nothing: the unit stays read from each row
        assertThat(written(snapshot(process("[ \"reading>2\", \"reading_unit=bar\", \"reading_unit=kPa\" ]"),
            perRow))).containsEntry("reading", "{reading_unit}");
        assertThat(written(snapshot(process("[ \"reading>2\", \"reading_unit=KG\" ]"), perRow)))
            .containsEntry("reading", "{reading_unit}");
    }

    /** #2541: a pin naming a unit of its Entity's owner pins it, read in that owner's units — not the catalogue's. */
    @Test
    void aPinInTheTenantsOwnUnitIsTheUnitItReads() {
        EntityManifest perRow = new EntityManifestParser().parse("""
            kind: Entity
            name: Silo
            match: [bin]
            columns:
              weight: { unit: "{weight_unit}" }
            sources:
              - table: t_silo
                map: { bin: bin, weight: weight, weight_unit: weight_unit }
            """);
        List<ViewFilter> conds = ProcessUnits.conditions(process("[ \"weight>2\", \"weight_unit=sacs\" ]"));
        assertThat(written(ProcessUnits.snapshot(conds, UnitWarnings.unitsOf(perRow, DEPOT), DEPOT)))
            .containsEntry("weight", "sacs");
        assertThat(written(ProcessUnits.snapshot(conds, UnitWarnings.unitsOf(perRow, Vocabulary.CATALOGUE),
            Vocabulary.CATALOGUE))).containsEntry("weight", "{weight_unit}");
    }

    @Test
    void aSnapshotRoundTripsThroughItsJson() {
        Map<String, UnitRef> snapshot = snapshot(
            process("[ \"pressure>{limit}\", \"reading>2\" ]"), basin("m3/h", "°C"));
        assertThat(ProcessUnits.json(snapshot))
            .isEqualTo("{\"pressure\":\"m3/h\",\"limit\":null,\"reading\":\"{reading_unit}\"}");
        assertThat(ProcessUnits.read(ProcessUnits.json(snapshot), Vocabulary.CATALOGUE)).isEqualTo(snapshot);
    }

    /** By meaning: the same unit, another name of it — no change. */
    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', textBlock = """
        bar   | bar
        m3/h  | m³/h
        """)
    void theSameUnitIsNoChange(String was, String now) {
        assertThat(change("[ \"pressure>1\" ]", basin(was, "°C"), basin(now, "°C"))).isEmpty();
    }

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource(delimiter = '|', textBlock = """
        bar   | kPa   | pressure: written against bar, now kPa
        bar   | lots  | pressure: written against bar, now lots
        lots  | u     | pressure: written against lots, now u
        """)
    void anotherUnitIsAChange(String was, String now, String said) {
        assertThat(change("[ \"pressure>1\" ]", basin(was, "°C"), basin(now, "°C"))).contains(said);
    }

    /** Two columns one condition compares: moved together, no number is read in another unit; one alone, it is. */
    @ParameterizedTest(name = "{0}, {1} → {2}, {3}")
    @CsvSource(delimiter = '|', textBlock = """
        bar | bar | kPa | kPa |
        bar | bar | kPa | bar | pressure: written against bar, now kPa
        bar | bar | bar | kPa | temperature: written against bar, now kPa
        """)
    void twoColumnsComparedMovingTogetherAreNoChange(String wasLeft, String wasRight, String nowLeft, String nowRight,
                                                    String said) {
        assertThat(change("[ \"pressure>{temperature}\" ]", basin(wasLeft, wasRight), basin(nowLeft, nowRight)))
            .isEqualTo(Optional.ofNullable(said));
    }

    @Test
    void aUnitDroppedIsAChangeAndOneGivenIsNot() {
        EntityManifest noUnit = new EntityManifestParser().parse("""
            kind: Entity
            name: Pump
            match: [asset]
            sources:
              - table: t_pump
                map: { asset: asset, pressure: pressure, limit: limit }
            """);
        assertThat(change("[ \"limit>1\", \"pressure>1\" ]", basin("bar", "°C"), noUnit))
            .contains("pressure: written against bar, now no unit");
        assertThat(change("[ \"pressure>1\" ]", noUnit, basin("bar", "°C"))).as("a unit given where there was none")
            .isEmpty();
    }
}

package io.lumnik.hub.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.unit.UnitRef;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.metric.MetricColumns;
import io.lumnik.hub.metric.MetricValidator.Validated;
import io.lumnik.hub.process.watch.WatchFingerprint;
import io.lumnik.hub.tenant.ManifestOwner;
import io.lumnik.hub.unit.EntityUnits;
import io.lumnik.hub.unit.UnitWarnings;
import io.lumnik.hub.view.ViewFilter;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * #2484: the units a row Process's conditions were written against. A threshold ({@code weight>100}) carries no unit:
 * it was written in the unit its column held when the Process was applied. Its apply records the unit of each column its
 * conditions read, as written, none (null) for a column without one; an Entity's apply and the Process's enable compare
 * it by meaning with the units now, so the same numbers are never read in another unit in silence. A unit given to a
 * column that held none changes no number already written: the Entity's apply fills it in ({@link #give}), and a later
 * move of it is a change like any other. #2512: a Process on a metric records the units of the measures it compares the
 * same way; its evaluation compares them ({@code MetricProcessFit}) and fills in a unit given since ({@link #fill}).
 */
final class ProcessUnits {

    private ProcessUnits() {}

    /** A column whose unit is no longer the one written against; {@code now} null: it holds none. */
    record Changed(String column, UnitRef was, UnitRef now) {

        String sentence() {
            return column + ": written against " + was.written() + ", now " + (now == null ? "no unit" : now.written());
        }
    }

    /** {@code p}'s conditions, every band's: what it reads, parsed once for {@link #snapshot} and {@link #changed}. */
    static List<ViewFilter> conditions(ProcessManifestStore.StoredProcess p) {
        return ProcessConsumer.Rule.of(p).conds();
    }

    /**
     * #2512: the unit of each column a Process on a metric reads, as the metric's row holds it — a measure's, an across,
     * over_time or periods column's; null: none. Its conditions name columns of the row only, as its fit checked.
     */
    static Map<String, UnitRef> snapshot(List<ViewFilter> conds, Validated v) {
        Map<String, UnitRef> read = new LinkedHashMap<>();
        for (String column : WatchFingerprint.columnsRead(conds)) {
            String unit = MetricColumns.column(v, column).unit();
            read.put(column, unit == null ? null : UnitRef.of(unit, v.e().vocabulary()));
        }
        return read;
    }

    /** The unit {@code units}, an Entity's ({@link EntityUnits#of}), give each column {@code conds} read; null: none. */
    static Map<String, UnitRef> snapshot(List<ViewFilter> conds, Map<String, UnitRef> units, Vocabulary vocabulary) {
        Map<String, UnitRef> read = new LinkedHashMap<>();
        Map<String, UnitRef> declared = UnitWarnings.pinnedTo(units, conds, vocabulary);   // #2489: its pins
        for (String column : WatchFingerprint.columnsRead(conds)) read.put(column, declared.get(column));
        return read;
    }

    /** A unit that {@code was} declared, {@code now} declares otherwise, by meaning; none given where there was none. */
    /**
     * The first column {@code p}'s conditions read whose unit moved from {@code was}, what it recorded, to
     * {@code declared}, an Entity's units — both as {@code p} reads them (its pins, #2489); or none. Two columns one condition compares, one unit before and one unit after, moved together: no number written in
     * the Process is read in another unit.
     */
    static Optional<Changed> changed(ProcessManifestStore.StoredProcess p, Map<String, UnitRef> was,
                                     Map<String, UnitRef> declared, Vocabulary vocabulary) {
        return changed(conditions(p), was, declared, vocabulary);
    }

    static Optional<Changed> changed(List<ViewFilter> conds, Map<String, UnitRef> recorded,
                                     Map<String, UnitRef> declared, Vocabulary vocabulary) {
        // a unit it pins is the one it reads, on both sides: a record holding the raw per-row unit (an Entity's fill, one
        // written before #2489) reads as the pin does (#2489 review)
        Map<String, UnitRef> was = UnitWarnings.pinnedTo(recorded, conds, vocabulary);
        Map<String, UnitRef> now = UnitWarnings.pinnedTo(declared, conds, vocabulary);
        for (ViewFilter f : conds) {
            if (f.operandColumn() != null && oneUnit(was, f) && oneUnit(now, f)) continue;
            for (String column : WatchFingerprint.columnsRead(List.of(f)))
                if (UnitWarnings.moved(was.get(column), now.get(column)))
                    return Optional.of(new Changed(column, was.get(column), now.get(column)));
        }
        return Optional.empty();
    }

    private static boolean oneUnit(Map<String, UnitRef> units, ViewFilter f) {
        UnitRef left = units.get(f.column());
        return left != null && left.sameAs(units.get(f.operandColumn()));
    }

    /** {@code snapshot} as stored: each column's unit as written. */
    static String json(Map<String, UnitRef> snapshot) {
        Map<String, String> written = new LinkedHashMap<>();
        snapshot.forEach((column, unit) -> written.put(column, unit == null ? null : unit.written()));
        try {
            return JsonNodes.mapper().writeValueAsString(written);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a units snapshot is plain strings", e);
        }
    }

    static Map<String, UnitRef> read(String json, Vocabulary vocabulary) {
        Map<String, UnitRef> snapshot = new LinkedHashMap<>();
        JsonNodes.readStored(json, "core.process_manifest.read_units is not a units snapshot").properties()
            .forEach(e -> snapshot.put(e.getKey(), e.getValue().isNull() ? null
                : UnitRef.of(e.getValue().asText(), vocabulary)));
        return snapshot;
    }

    /** Records {@code snapshot} for {@code tenant}'s Process {@code name}, on {@code c}: its apply's transaction. */
    static void record(Connection c, long tenant, String name, Map<String, UnitRef> snapshot) {
        Jdbc.update(c, "ProcessUnits.record", "UPDATE core.process_manifest SET read_units = ?::jsonb "
            + "WHERE tenant_id = ? AND name = ?", ps -> {
                ps.setString(1, json(snapshot));
                ps.setLong(2, tenant);
                ps.setString(3, name);
            });
    }

    /**
     * #2512: the units {@code now} gives to columns {@code recorded} holds none for, filled into {@code tenant}'s
     * Process {@code name} — a Process on a metric, whose metric's apply never reaches it. Each only where the row still
     * holds none, and never waiting on the row (#2514 review): an evaluation holds the Process's watch, and an apply
     * locks the row before the watch — the row an apply holds is left as it is, as the apply records the units itself,
     * and a later evaluation fills in what is still none.
     */
    static void fill(Connection c, long tenant, String name, Map<String, UnitRef> recorded, Map<String, UnitRef> now) {
        recorded.forEach((column, was) -> {
            UnitRef given = now.get(column);
            if (was != null || given == null) return;
            Jdbc.update(c, "ProcessUnits.fill", "UPDATE core.process_manifest SET read_units = jsonb_set(read_units, "
                + "ARRAY[?], to_jsonb(?::text)) WHERE ctid = (SELECT ctid FROM core.process_manifest WHERE tenant_id = ? "
                + "AND name = ? FOR UPDATE SKIP LOCKED) AND read_units -> ? = 'null'::jsonb", ps -> {
                    ps.setString(1, column);
                    ps.setString(2, given.written());
                    ps.setLong(3, tenant);
                    ps.setString(4, name);
                    ps.setString(5, column);
                });
        });
    }

    /**
     * {@code given}, by column, filled into every Process on {@code view} that recorded none for one of them, enabled or
     * not — of each tenant that reads the Entity, as
     * {@link ProcessManifestStore#enabledOn} takes them: {@code owner}'s, every tenant's for a shared one (null). On
     * {@code c}: the apply's transaction.
     */
    static void give(Connection c, String view, Long owner, Map<String, UnitRef> given) {
        given.forEach((column, unit) -> Jdbc.update(c, "ProcessUnits.give", "UPDATE core.process_manifest "
            + "SET read_units = jsonb_set(read_units, ARRAY[?], to_jsonb(?::text)) "
            + "WHERE on_table = ? AND (?::bigint IS NULL OR tenant_id = ?) AND read_units -> ? = 'null'::jsonb", ps -> {
                ps.setString(1, column);
                ps.setString(2, unit.written());
                ps.setString(3, view);
                ManifestOwner.bind(ps, 4, owner);
                ManifestOwner.bind(ps, 5, owner);
                ps.setString(6, column);
            }));
    }

    /**
     * What {@code tenant}'s Process {@code name} was written against, read in {@code vocabulary} — its Entity's
     * owner's, or its metric's (#2541); empty when not recorded (applied before V151).
     */
    static Optional<Map<String, UnitRef>> recorded(Connection c, long tenant, String name, Vocabulary vocabulary) {
        return Jdbc.queryOne(c, "ProcessUnits.recorded", "SELECT read_units::text FROM core.process_manifest "
            + "WHERE tenant_id = ? AND name = ? AND read_units IS NOT NULL", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
            }, rs -> read(rs.getString(1), vocabulary));
    }
}

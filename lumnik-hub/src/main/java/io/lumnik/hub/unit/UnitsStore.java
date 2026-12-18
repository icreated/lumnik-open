package io.lumnik.hub.unit;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.unit.Unit;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.tenant.ManifestOwner;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * The stored kind: Units, {@code core.units_manifest} (#2522): one per tenant, NULL the hub's shared default. Direct SQL
 * over the admin datasource, the {@code VitalStore} shape. The units a tenant defines are append only (#2539): its
 * applies and deletes take turns, and none drops or changes one.
 */
@ApplicationScoped
public class UnitsStore {

    private static final String COLUMNS = "name, yaml_text, owner_tenant_id, revision, applied_at";
    private static final String OWN = "SELECT yaml_text FROM core.units_manifest WHERE " + ManifestOwner.OWNED_BY;

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler views;

    /** What a tenant reads; {@code owner} null: the shared one. The units are those the manifest defines. */
    public record StoredUnits(String name, UnitsManifest.Display display, List<UnitsManifest.Defined> units, Long owner,
                              long revision, Instant appliedAt) {}

    /** An apply or a delete refused, with its status — {@code 400} or {@code 409} — and its words; nothing was written. */
    public static final class Refused extends IllegalStateException {
        private final int status;

        Refused(int status, String words) {
            super(words);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /**
     * The tenant's own, else the shared one; empty: neither, today's. One this hub no longer reads — applied by a hub
     * that read it otherwise — is passed over, as if it were not there.
     */
    public Optional<StoredUnits> find(long tenant) {
        return Jdbc.query(adminDs, "UnitsStore.find", "SELECT " + COLUMNS + " FROM core.units_manifest WHERE "
            + ManifestOwner.READS + " ORDER BY owner_tenant_id IS NULL", ps -> ps.setLong(1, tenant), rs -> {
                UnitsManifest m = parsed(rs.getString(2));
                return m == null ? null : new StoredUnits(rs.getString(1), m.display(), m.units(), (Long) rs.getObject(3),
                    rs.getLong(4), Jdbc.instant(rs, 5));
            }).stream().filter(Objects::nonNull).findFirst();
    }

    /** The display a tenant reads: {@link #find}'s, else today's. */
    public UnitsManifest.Display display(long tenant) {
        return find(tenant).map(StoredUnits::display).orElse(UnitsManifest.DEFAULT);
    }

    /**
     * The units {@code owner}'s manifests read: the catalogue, and the units its own kind: Units defines — never the
     * shared one's, which defines none. {@code owner} null, a manifest every tenant shares: the catalogue alone.
     */
    public Vocabulary vocabulary(Long owner) {
        return owner == null ? Vocabulary.CATALOGUE
            : readable(Jdbc.queryOne(adminDs, "UnitsStore.vocabulary", OWN, ps -> ManifestOwner.bind(ps, 1, owner),
                rs -> rs.getString(1)));
    }

    /**
     * {@link #vocabulary(Long)} read on {@code c}, inside its transaction (#2540: an Entity's compile). Units this hub
     * cannot read are none: a unit they named is then judged unknown at apply, and converts into none at a rebuild.
     */
    public static Vocabulary vocabulary(Connection c, Long owner) {
        return owner == null ? Vocabulary.CATALOGUE
            : readable(Jdbc.queryOne(c, "UnitsStore.vocabulary", OWN, ps -> ManifestOwner.bind(ps, 1, owner),
                rs -> rs.getString(1)));
    }

    /**
     * {@link #vocabulary(Connection, Long)} of each owner asked, read once on {@code c}: a pass over the readers of an
     * Entity many tenants read — their Processes, their Exports (#2541).
     */
    public static Function<Long, Vocabulary> perOwner(Connection c) {
        Map<Long, Vocabulary> read = new HashMap<>();
        return owner -> read.computeIfAbsent(owner, o -> vocabulary(c, o));
    }

    /**
     * Each of {@code entities}' units, its owner's ({@link EntityUnits#vocabulary}), in one read (#2542): Search's
     * hits.
     */
    public Map<String, Vocabulary> ofEntities(Collection<String> entities) {
        return Jdbc.transaction(adminDs, "UnitsStore.ofEntities", c -> {
            Function<Long, Vocabulary> ofOwner = perOwner(c);
            Map<String, Vocabulary> read = new HashMap<>();
            for (String entity : entities) read.put(entity, ofOwner.apply(EntityViewCompiler.owner(c, entity)));
            return read;
        });
    }

    /**
     * The units a source owned by {@code sourceOwner} is read in by a reader whose own are {@code reader} (#2541): the
     * source owner's. A reader reads its own owner's sources, whose units are its own, or shared ones, which read the
     * catalogue only (#2526) — a vital's metric, an Export's.
     */
    public static Vocabulary ofSource(Long sourceOwner, Vocabulary reader) {
        return sourceOwner == null ? Vocabulary.CATALOGUE : reader;
    }

    private static Vocabulary readable(Optional<String> yaml) {
        return yaml.map(UnitsStore::readableUnits).orElse(Vocabulary.CATALOGUE);
    }

    /**
     * Writes {@code m} as the tenant's — the shared one from hubadmin — replacing what it held, as a new revision. Refused
     * ({@link Refused}): units in the shared one, since an Entity every tenant shares reads the catalogue only, or a new
     * name the catalogue reads ({@code 400}); a unit applied before, dropped or changed ({@code 409}). A name the
     * catalogue came to read after it was applied is kept. A stored manifest whose units this hub cannot read is
     * neither replaced nor deleted here ({@code 409}): what it would drop cannot be told. A name new to the owner reaches
     * the views of its Entities reading a unit per row in the same transaction (#2545 review): a row that wrote it
     * before reads it from now, the Entity never applied again.
     */
    public long apply(UnitsManifest m, String yaml, long tenant, Long appliedBy) {
        Long owner = ManifestOwner.of(tenant);
        if (owner == null && !m.units().isEmpty())
            throw new Refused(400, "spec.units: the shared Units manifest defines no units — an Entity every tenant "
                + "shares reads the catalogue only");
        return Jdbc.transaction(adminDs, "UnitsStore.apply", c -> {
            takeTurn(c, owner);
            Vocabulary before = own(c, owner);
            Vocabulary next = m.vocabulary();
            for (UnitsManifest.Defined d : m.units()) refuseTakenNames(d.unit(), before);
            next.drops(before).ifPresent(name -> {
                throw new Refused(409, "spec.units." + name + ": a unit once applied keeps its name and definition; "
                    + "apply it again as it was");
            });
            long revision = upsert(c, m, yaml, owner, appliedBy);
            if (before.drops(next).isPresent()) views.recompilePerRowUnits(c, owner);   // a name new to the owner
            return revision;
        });
    }

    /**
     * Drops the tenant's own; its name, or empty when it held none. Never the shared one, from a tenant; never one that
     * defines units ({@link Refused}, {@code 409}).
     */
    public Optional<String> delete(long tenant) {
        Long owner = ManifestOwner.of(tenant);
        return Jdbc.transaction(adminDs, "UnitsStore.delete", c -> {
            takeTurn(c, owner);
            if (!own(c, owner).units().isEmpty())
                throw new Refused(409, "the tenant's units are kept: a unit once applied is never removed; apply a "
                    + "display that defines them again instead");
            return Jdbc.queryOne(c, "UnitsStore.delete", "DELETE FROM core.units_manifest WHERE " + ManifestOwner.OWNED_BY
                + " RETURNING name", ps -> ManifestOwner.bind(ps, 1, owner), rs -> rs.getString(1));
        });
    }

    /** A name of {@code unit} new to the owner that the catalogue reads: the catalogue's, never the tenant's. */
    private static void refuseTakenNames(Unit unit, Vocabulary before) {
        List<String> names = new ArrayList<>(List.of(unit.symbol()));
        names.addAll(unit.aliases());
        for (String name : names) {
            if (before.defines(name)) continue;   // applied when the catalogue did not read it: kept
            Vocabulary.catalogueRefusal(name).ifPresent(why -> {
                throw new Refused(400, "spec.units." + unit.symbol() + (name.equals(unit.symbol()) ? "" : ".aliases")
                    + ": " + why);
            });
        }
    }

    private static long upsert(Connection c, UnitsManifest m, String yaml, Long owner, Long appliedBy) {
        return Jdbc.queryOne(c, "UnitsStore.upsert", "INSERT INTO core.units_manifest (name, yaml_text, "
            + "owner_tenant_id, applied_by) VALUES (?, ?, ?, ?) ON CONFLICT (owner_tenant_id) DO UPDATE "
            + "SET name = EXCLUDED.name, yaml_text = EXCLUDED.yaml_text, applied_by = EXCLUDED.applied_by, "
            + "revision = nextval('core.units_manifest_revision_seq'), applied_at = now() RETURNING revision", ps -> {
                ps.setString(1, m.name());
                ps.setString(2, yaml);
                ManifestOwner.bind(ps, 3, owner);
                ps.setObject(4, appliedBy, Types.BIGINT);
            }, rs -> rs.getLong(1)).orElseThrow();
    }

    /** One owner's applies and deletes, one at a time: two never both read its units before either writes. */
    static void takeTurn(Connection c, Long owner) {
        Jdbc.advisoryXactLock(c, "UnitsStore.takeTurn", turnKey(owner));
    }

    /**
     * #2545 review: {@code owner}'s turn, shared, until {@code c}'s transaction ends — taken by an Entity's apply before any
     * other lock (the hub's order: this turn, the metric-join graph, the definitions). It waits for a kind: Units apply in
     * flight, then compiles in the units it committed; the Units apply, which replaces the views reading a unit per row,
     * never misses one an apply made per-row meanwhile. A shared Entity reads the catalogue only: no turn.
     */
    public static void readTurn(Connection c, Long owner) {
        if (owner == null) return;
        Jdbc.queryOne(c, "UnitsStore.readTurn", "SELECT pg_advisory_xact_lock_shared(hashtextextended(?, 0))",
            ps -> ps.setString(1, turnKey(owner)), rs -> true);
    }

    static String turnKey(Long owner) {
        return "core.units_manifest:" + (owner == null ? "shared" : owner);
    }

    /**
     * For a write, what append only keeps: the units {@code owner}'s own manifest defines, its display aside; none when
     * there is no manifest. Units this hub cannot read are refused, closed ({@code 409}): never taken for none.
     */
    private static Vocabulary own(Connection c, Long owner) {
        return Jdbc.queryOne(c, "UnitsStore.own", OWN, ps -> ManifestOwner.bind(ps, 1, owner), rs -> rs.getString(1))
            .map(UnitsStore::keptUnits).orElse(Vocabulary.CATALOGUE);
    }

    private static Vocabulary keptUnits(String yaml) {
        try {
            return UnitsManifestParser.INSTANCE.storedUnits(yaml);
        } catch (IllegalArgumentException unreadable) {
            throw new Refused(409, "spec.units: the tenant's Units manifest, as stored, holds a unit this hub reads "
                + "otherwise; apply or delete it from a hub that reads it");
        }
    }

    /** For a read: the units it can read, its display aside; none when it cannot read them. */
    private static Vocabulary readableUnits(String yaml) {
        try {
            return UnitsManifestParser.INSTANCE.storedUnits(yaml);
        } catch (IllegalArgumentException unreadable) {
            return Vocabulary.CATALOGUE;
        }
    }

    private static UnitsManifest parsed(String yaml) {
        try {
            return UnitsManifestParser.INSTANCE.parse(yaml);
        } catch (IllegalArgumentException unreadable) {
            return null;   // applied by a hub that read it otherwise: passed over until applied again
        }
    }
}

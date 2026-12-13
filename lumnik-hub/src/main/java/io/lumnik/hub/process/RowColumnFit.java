package io.lumnik.hub.process;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.entity.WatcherRefusal;
import io.lumnik.hub.process.ProcessManifestStore.OfTenant;
import io.lumnik.hub.process.ProcessManifestStore.StoredProcess;
import io.lumnik.hub.process.RowRollFit.Elsewhere;
import io.lumnik.hub.process.RowRollFit.Judged;
import io.lumnik.hub.tenant.ManifestOwner;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;

/**
 * #2412: a row Process on an Entity's view reads columns the view returns — its condition's lines and the columns they
 * compare with, its messages, its fields, its key. Without one, every row reads it as empty: the Process would never
 * decide again, and still say it observes. One judgment for every door that can leave it so: the apply of the Entity,
 * which judges every enabled row Process on its view against the definition it writes, the Process's apply, against the
 * stored definition (the scope's card, which it is checked against first, is refreshed after an Entity's apply commits),
 * and its enable. Decided at those doors only: nothing is judged per row.
 */
public final class RowColumnFit {

    private RowColumnFit() {
    }

    /** A column the Process reads at {@code path} of its manifest that the Entity's view would not return. */
    record Gone(String path, String column) {

        /** What the Process's own doors answer, about {@code table}, its view. */
        String sentence(String table) {
            return path + " reads '" + column + "', not a column of " + table;
        }
    }

    /** The gesture of a Process left without a column: either side may bring the two together again. */
    static final String GESTURE = " — apply it again without it, or enable it once the entity holds it again";

    /**
     * The first column {@code p} reads, in the order its manifest cites them, that is not one of {@code held}, the
     * columns its Entity's view returns ({@link EntityManifest#viewColumnSet}).
     */
    static Optional<Gone> of(StoredProcess p, Set<String> held) {
        SequencedMap<String, List<String>> read = new LinkedHashMap<>(ProcessConsumer.Rule.of(p).readSources());
        if (p.emitKey() != null) read.put("spec.emit.key", List.of(p.emitKey()));
        for (Map.Entry<String, List<String>> part : read.entrySet())
            for (String column : part.getValue())
                if (!held.contains(column)) return Optional.of(new Gone(part.getKey(), column));
        return Optional.empty();
    }

    /**
     * Each enabled row Process on {@code entity}'s view, judged against {@code entity}, the definition the apply writes,
     * on the apply's transaction, which holds the definition exclusive. The rule {@link RowRollFit#judge} follows: one
     * of the caller's tenant refuses the apply, named when the caller holds its scope ({@code callerScopes}, null: all),
     * said once in structure when not; another tenant's — on a shared Entity, applied by the hub — never refuses it: it is
     * {@link Elsewhere}, disabled by the apply ({@link #disable}). A disabled Process is not judged: its enable is.
     */
    public static Judged judge(Connection c, EntityManifest entity, long caller, Set<String> callerScopes) {
        String view = EntityViewCompiler.VIEW_PREFIX + entity.name().toLowerCase(Locale.ROOT);
        Set<String> held = entity.viewColumnSet();
        List<String> named = new ArrayList<>();
        boolean unseen = false;
        List<Elsewhere> elsewhere = new ArrayList<>();
        for (OfTenant p : ProcessManifestStore.enabledOn(c, view, ManifestOwner.of(caller))) {
            Optional<Gone> gone = of(p.process(), held);
            if (gone.isEmpty()) continue;
            if (p.tenant() != caller)
                elsewhere.add(new Elsewhere(p.tenant(), p.process().name(), p.process().scope(), p.process().revision(),
                    "an apply of entity "
                    + entity.name() + " disabled it: " + gone.get().sentence(p.process().onTable()) + GESTURE));
            else if (callerScopes == null || callerScopes.contains(p.process().scope()))
                named.add("process " + p.process().name() + " reads '" + gone.get().column() + "' in " + gone.get().path());
            else unseen = true;
        }
        return new Judged(WatcherRefusal.of(RowRollFit.UNSEEN, new WatcherRefusal.Kind("entity " + entity.name()
            + " would not hold a column a row process reads", named, unseen, it -> " — keep the column in the entity, "
            + "or first apply " + it + " again without it, or disable " + it)), elsewhere);
    }

    /**
     * {@link RowRollFit#disable}: each of {@code elsewhere} disabled as judged, its reason kept until its enable. The
     * ones it disabled.
     */
    public static List<Elsewhere> disable(Connection c, List<Elsewhere> elsewhere) {
        return RowRollFit.disable(c, elsewhere, DISABLED);
    }

    /** What the reset of a Process an Entity's apply disables says caused it. */
    private static final String DISABLED = "an Entity's apply left it reading a column its view does not return";
}

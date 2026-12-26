package io.lumnik.hub.workflow.entry;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.TableScope;
import io.lumnik.hub.process.watch.WatchTransition.Watch.State;
import io.lumnik.hub.workflow.WorkflowGraph;
import io.lumnik.hub.workflow.WorkflowManifest.EntryDef;
import io.lumnik.hub.workflow.entry.EntryStore.Watch;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Where each entry of a Workflow stands against its declaration (#2232, export-on-workflow-entry spec §5, §8): a new
 * entry, or one whose fingerprint changed, starts an epoch — unknown, a silent baseline once the runs in flight end
 * (the sweep asks which, after the commit);
 * an entry no longer declared loses its watch and documents, never its counter. An apply and an enable call it in their
 * own transaction, so a consumer never reads a new manifest beside an old watch; the baseline sweep calls it too, for
 * a watch missing for any other reason.
 */
@ApplicationScoped
public class EntryEpochs {

    static final String NEW_ENTRY = "a new entry";
    static final String CHANGED = "the entry's definition changed";
    static final String WRITERS_BACK = "the table sees a document come back again";

    @Inject EntryWriters writers;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    /** Each new epoch's warning, for the apply's answer. */
    public List<String> reconcile(Connection c, long tenant, WorkflowGraph g) {
        List<String> warnings = new ArrayList<>();
        for (EntryDef e : g.entries()) {
            ObjectNode fingerprint = EntryFingerprint.of(g, e);
            Optional<Watch> w = EntryStore.lockWatch(c, tenant, g.name(), e.name());
            if (w.isPresent() && w.get().fingerprint().equals(fingerprint)) continue;
            EntryStore.start(c, tenant, g.name(), e.name(), fingerprint, w.isEmpty() ? NEW_ENTRY : CHANGED);
            warnings.add("entry " + e.name() + ": new definition — documents already inside are its starting point, "
                + "not news");
        }
        List<String> declared = g.entries().stream().map(EntryDef::name).toList();
        for (String gone : EntryStore.entriesOf(c, tenant, g.name()))
            if (!declared.contains(gone)) EntryStore.deleteEntry(c, tenant, g.name(), gone);
        return warnings;
    }

    /** Every entry starts again, silently: what happened while it was off was not observed. */
    public void restart(Connection c, long tenant, WorkflowGraph g, String cause) {
        for (EntryDef e : g.entries()) EntryStore.start(c, tenant, g.name(), e.name(), EntryFingerprint.of(g, e), cause);
    }

    /**
     * Whether the table can still see a document come back, decided with no event at all: a writer that cannot
     * suspends every entry of the Workflow; once none is left, a suspended entry starts a new epoch — moves may have
     * gone unseen meanwhile.
     */
    public void reconcileWriters(long tenant, WorkflowGraph g) {
        Optional<String> unseen = writers.blindness(tenant, g.table());
        Jdbc.transaction(adminDs, "EntryEpochs.reconcileWriters", c -> {
            Optional<String> blind = TableScope.carried(c, tenant, g.scope(), g.table()) ? unseen
                : Optional.of(TableScope.left(g.scope(), g.table()));   // #2729
            for (EntryDef e : g.entries()) {
                Optional<Watch> w = EntryStore.lockWatch(c, tenant, g.name(), e.name());
                if (w.isEmpty()) continue;
                if (blind.isPresent() && !blind.get().equals(w.get().reason())) {
                    EntryStore.suspend(c, tenant, g.name(), e.name(), blind.get());
                } else if (blind.isEmpty() && w.get().state() == State.SUSPENDED) {
                    EntryStore.start(c, tenant, g.name(), e.name(), EntryFingerprint.of(g, e), WRITERS_BACK);
                }
            }
        });
    }
}

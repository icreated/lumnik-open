package io.lumnik.hub.ask;

import io.lumnik.hub.ask.SchemaCardRefresher.EntityCardsStale;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.LinkedHashSet;
import java.util.List;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * #2315: a card stored before it kept an Entity formula reads back with none, so {@link DeclaredFormulaGuard} stays off
 * on an upgraded hub until something rebuilds that card. This sweep finds them once, after the hub has started, and
 * hands them to {@link SchemaCardRefresher}, which rebuilds each as its own tenant.
 *
 * <p>It never holds the start: it runs on a thread of its own, best effort, and a failure is logged (the card is then
 * rebuilt by the next run or {@code lm source rediscover}, as ever). It is idempotent: a rebuilt card carries its
 * formulas and is not found again. It is safe on several nodes: each finds the same cards and rebuilds them, and a card
 * rebuilt twice is the same card twice.
 */
@ApplicationScoped
public class FormulaCardSweep {

    private static final Logger LOG = Logger.getLogger(FormulaCardSweep.class);

    @Inject SchemaCardStore store;
    @Inject SchemaCardRefresher refresher;

    @ConfigProperty(name = "lumnik.ask.formula-card-sweep", defaultValue = "true")
    boolean enabled;

    void onStart(@Observes @Priority(100) StartupEvent ev) {   // after the migrations (priority 2)
        if (!enabled) return;
        Thread.ofVirtual().name("formula-card-sweep").start(() -> {
            try {
                sweep();
            } catch (RuntimeException e) {
                LOG.warnf(e, "FormulaCardSweep failed — `lm source rediscover` rebuilds a card by hand");
            }
        });
    }

    /** Rebuilds the cards stored without their formulas; how many were handed to the refresher. */
    public int sweep() {
        List<SchemaCardStore.Held> old = store.cardsWithoutAFormula();
        if (old.isEmpty()) return 0;
        LOG.infof("FormulaCardSweep: rebuilding %d card(s) stored before the Entity formula was kept on them", old.size());
        refresher.onEntityCardsStale(new EntityCardsStale("cards stored without their formula", new LinkedHashSet<>(old)));
        return old.size();
    }
}

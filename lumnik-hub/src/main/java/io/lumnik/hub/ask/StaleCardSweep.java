package io.lumnik.hub.ask;

import io.lumnik.hub.ask.SchemaCardRefresher.EntityCardsStale;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.LinkedHashSet;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * A card stored before it kept what the chat reads reads back without it until something rebuilds that card: an
 * Entity formula (#2315), so {@link DeclaredFormulaGuard} stays off; a column's unit (#2509), so the card says none
 * and {@link UnitConversionGuard} is off; the columns that name one row of a table (#2882), so {@link MultipliedSumGuard}
 * is off. This sweep finds them once, after the hub has started, and hands them to
 * {@link SchemaCardRefresher}, which rebuilds each as its own tenant.
 *
 * <p>It never holds the start: it runs on a thread of its own, best effort, and a failure is logged (the card is then
 * rebuilt by the next run or {@code lm source rediscover}, as ever). It is idempotent: a rebuilt card carries its
 * formulas, its units and its keys and is not found again. It is safe on several nodes: each finds the same cards and
 * rebuilds them, and a card rebuilt twice is the same card twice.
 */
@ApplicationScoped
public class StaleCardSweep {

    private static final Logger LOG = Logger.getLogger(StaleCardSweep.class);

    @Inject SchemaCardStore store;
    @Inject SchemaCardRefresher refresher;

    @ConfigProperty(name = "lumnik.ask.stale-card-sweep", defaultValue = "true")
    boolean enabled;

    void onStart(@Observes @Priority(100) StartupEvent ev) {   // after the migrations (priority 2)
        if (!enabled) return;
        Thread.ofVirtual().name("stale-card-sweep").start(() -> {
            try {
                sweep();
            } catch (RuntimeException e) {
                LOG.warnf(e, "StaleCardSweep failed — `lm source rediscover` rebuilds a card by hand");
            }
        });
    }

    /** Rebuilds the cards stored without their formulas, their units or their keys; how many were handed to the refresher. */
    public int sweep() {
        Set<SchemaCardStore.Held> old = new LinkedHashSet<>(store.cardsWithoutAFormula());
        old.addAll(store.cardsWithoutAUnit());
        old.addAll(store.cardsWithoutAKey());
        if (old.isEmpty()) return 0;
        LOG.infof("StaleCardSweep: rebuilding %d card(s) stored before an Entity formula, a unit or a key was kept on them",
            old.size());
        refresher.onEntityCardsStale(new EntityCardsStale("cards stored without their formula, their units or their keys", old));
        return old.size();
    }
}

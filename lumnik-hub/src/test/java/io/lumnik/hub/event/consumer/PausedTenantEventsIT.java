package io.lumnik.hub.event.consumer;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.event.EventOutboxRow;
import io.lumnik.hub.event.EventRetentionPurger;
import io.lumnik.hub.testsupport.TenantPause;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static io.lumnik.hub.testsupport.EventItSupport.scalar;
import static org.assertj.core.api.Assertions.assertThat;

/** #2869: a consumer that decides on an event leaves a paused tenant's for its return: once, in order, before any newer one. */
@QuarkusTest
@TestProfile(SchedulerPausedProfile.class)
class PausedTenantEventsIT {

    private static final long PAUSED = 2_869_011L;
    private static final long OTHER = 2_869_012L;
    private static final String CONSUMER = "held2869";

    @Inject OutboxSweeper sweeper;
    @Inject EventRetentionPurger purger;
    @Inject EntityManager em;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    private final List<String> read = new ArrayList<>();

    @BeforeEach
    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.event_outbox");
        execSql(adminDs, "DELETE FROM core.event_held");
        execSql(adminDs, "DELETE FROM core.event_dead_letter WHERE consumer_name = '" + CONSUMER + "'");
        execSql(adminDs, "DELETE FROM core.event_consumer WHERE consumer_name = '" + CONSUMER + "'");
        TenantPause.forget(adminDs, PAUSED);
    }

    @Test
    void what_waited_is_read_once_in_order_before_anything_newer() {
        TenantPause.pause(adminDs, PAUSED);
        event(PAUSED, "held.1");
        event(OTHER, "held.other");
        event(PAUSED, "held.2");
        event(PAUSED, "held.3");
        drain(2);
        drain(2);
        assertThat(read).as("the other tenant sees no difference").containsExactly("held.other");
        assertThat(held()).isEqualTo(3);

        TenantPause.resume(adminDs, PAUSED);
        event(PAUSED, "held.4");
        drain(2);

        assertThat(read).containsExactly("held.other", "held.1", "held.2", "held.3", "held.4");
        assertThat(held()).isZero();
    }

    /** The pause comes between two events of one batch, then between two that had waited: the rest waits for the next return. */
    @Test
    void a_pause_between_two_events_keeps_the_second() {
        event(PAUSED, "held.pauses");
        event(PAUSED, "held.2");
        event(OTHER, "held.other");
        drain(10);
        assertThat(read).containsExactly("held.pauses", "held.other");
        assertThat(held()).isEqualTo(1);

        event(PAUSED, "held.pauses");
        event(PAUSED, "held.3");
        drain(10);
        read.clear();
        TenantPause.resume(adminDs, PAUSED);
        drain(10);
        assertThat(read).as("paused again by the second of the three that waited").containsExactly("held.2", "held.pauses");
        assertThat(held()).isEqualTo(1);

        TenantPause.resume(adminDs, PAUSED);
        drain(10);
        assertThat(read).containsExactly("held.2", "held.pauses", "held.3");
        assertThat(held()).isZero();
    }

    /** A long backlog leaves the other tenants their turn at each batch. */
    @Test
    void a_tenant_back_with_a_backlog_holds_nobody_up() {
        TenantPause.pause(adminDs, PAUSED);
        for (int i = 0; i < 10; i++) event(PAUSED, "held." + i);
        drain(10);
        TenantPause.resume(adminDs, PAUSED);
        event(OTHER, "held.other");

        TenantContext.runAsSystem(() -> QuarkusTransaction.requiringNew().run(() -> sweeper.sweep(CONSUMER, 2, processor())));

        assertThat(read).containsExactly("held.0", "held.1", "held.other");
    }

    /** One that fails on its return is a dead letter, as any other: it does not come back at each pass. */
    @Test
    void an_event_that_fails_when_it_is_read_again_is_a_dead_letter() {
        TenantPause.pause(adminDs, PAUSED);
        event(PAUSED, "held.fails");
        drain(10);
        TenantPause.resume(adminDs, PAUSED);

        drain(10);
        drain(10);

        assertThat(held()).isZero();
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_dead_letter WHERE consumer_name = '" + CONSUMER + "'")).isEqualTo(1);
    }

    /** Back for longer than the retention, its backlog not read yet: the purge leaves what waits, and takes what does not. */
    @Test
    void the_purge_leaves_what_still_waits_after_the_return() {
        execSql(adminDs, "DELETE FROM core.event_consumer");   // the slowest one bounds the purge: this class's, alone
        event(PAUSED, "held.read");
        drain(10);
        TenantPause.pause(adminDs, PAUSED);
        event(PAUSED, "held.1");
        event(PAUSED, "held.2");
        event(PAUSED, "held.3");
        drain(10);
        TenantPause.resume(adminDs, PAUSED);
        TenantContext.runAsSystem(() -> QuarkusTransaction.requiringNew().run(() -> sweeper.sweep(CONSUMER, 1, processor())));
        assertThat(read).containsExactly("held.read", "held.1");
        execSql(adminDs, "UPDATE core.event_outbox SET created_at = now() - interval '60 days'");
        execSql(adminDs, "UPDATE identity.tenant SET resumed_at = now() - interval '45 days' WHERE id = " + PAUSED);

        TenantContext.runAsSystem(purger::purge);

        assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_outbox")).as("the two that wait, not the two read").isEqualTo(2);
        event(PAUSED, "held.4");
        drain(10);
        assertThat(read).containsExactly("held.read", "held.1", "held.2", "held.3", "held.4");
        assertThat(held()).isZero();

        TenantContext.runAsSystem(purger::purge);
        assertThat(scalar(adminDs, "SELECT count(*) FROM core.event_outbox")).as("read, they go with the retention").isEqualTo(1);
    }

    private void drain(int batch) {
        TenantContext.runAsSystem(() -> sweeper.drain(CONSUMER, batch, this::processor));
    }

    private BatchProcessor processor() {
        return new BatchProcessor() {
            @Override
            public boolean waitsForAPausedTenant() {
                return true;
            }

            @Override
            public void accept(EventOutboxRow row) {
                if (row.getEventType().equals("held.fails")) throw new IllegalStateException("no");
                read.add(row.getEventType());
                if (row.getEventType().equals("held.pauses")) TenantPause.pause(adminDs, PAUSED);
            }
        };
    }

    private long held() {
        return scalar(adminDs, "SELECT count(*) FROM core.event_held WHERE consumer_name = '" + CONSUMER + "'");
    }

    @Transactional
    void event(long tenant, String type) {
        em.createNativeQuery("SET LOCAL app.current_tenant = '0'").executeUpdate();
        em.persist(EventOutboxRow.of(tenant, type, Map.of("n", 1)));
    }
}

package io.lumnik.hub.flyway;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.event.ClusterMoveRepair;
import io.lumnik.hub.manifest.ModuleManifest;
import io.lumnik.hub.manifest.ModuleManifestRegistry;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduler;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The scheduler is started {@code halted} (application.properties) so that no {@code @Scheduled}
 * bean can race the migration loop on a fresh database — see the nightly-verify audit that found
 * WorkflowDormancySweep/ConnectorScheduler/AuditDispatcher querying tables Flyway hadn't created
 * yet. {@link PlatformFlywayRunner} calls {@link Scheduler#resume()} in a startup step of its own, the last one:
 * {@link SchedulerStartsLastIT} holds the order (#2950).
 */
class PlatformFlywayRunnerTest {

    @Test
    void the_migrations_leave_the_scheduler_halted_and_its_own_step_resumes_it() {
        ModuleManifestRegistry registry = mock(ModuleManifestRegistry.class);
        when(registry.all()).thenReturn(List.of());
        Scheduler scheduler = mock(Scheduler.class);
        ClusterMoveRepair repair = mock(ClusterMoveRepair.class);

        PlatformFlywayRunner runner = new PlatformFlywayRunner();
        runner.registry = registry;
        runner.scheduler = scheduler;
        runner.clusterMoveRepair = repair;

        runner.onStart(mock(StartupEvent.class));

        verify(repair).repair();   // #2277: a restored database is repaired before any consumer runs
        verifyNoInteractions(scheduler);

        runner.startScheduler(mock(StartupEvent.class));

        verify(scheduler).resume();
    }

    /**
     * {@code quarkus.scheduler.enabled=false} (e.g. the IT-only {@code SchedulerPausedProfile})
     * swaps in a no-op {@code Scheduler} whose every method, {@code resume()} included, throws
     * {@link UnsupportedOperationException}("Scheduler was not started") — there is simply
     * nothing to un-halt. That is not a boot failure: the app must keep starting.
     */
    @Test
    void a_scheduler_with_nothing_to_resume_does_not_fail_the_boot() {
        Scheduler scheduler = mock(Scheduler.class);
        doThrow(new UnsupportedOperationException("Scheduler was not started")).when(scheduler).resume();

        PlatformFlywayRunner runner = new PlatformFlywayRunner();
        runner.scheduler = scheduler;

        assertThatCode(() -> runner.startScheduler(mock(StartupEvent.class))).doesNotThrowAnyException();
    }

    /** #2658: a schema whose status cannot be read says so in a word, never by the failure's Java class. */
    @Test
    void a_schema_whose_status_cannot_be_read_says_so_in_a_word() throws Exception {
        ModuleManifest manifest = mock(ModuleManifest.class);
        when(manifest.schema()).thenReturn("core");
        when(manifest.flywayLocations()).thenReturn(List.of("classpath:db/migration/core"));
        ModuleManifestRegistry registry = mock(ModuleManifestRegistry.class);
        when(registry.all()).thenReturn(List.of(manifest));
        AgroalDataSource down = mock(AgroalDataSource.class);
        when(down.getConnection()).thenThrow(new SQLException("connection refused to db.internal:5432"));

        PlatformFlywayRunner runner = new PlatformFlywayRunner();
        runner.registry = registry;
        runner.dataSource = down;

        assertThat(runner.statusPerSchema().get("core").currentVersion()).isEqualTo("unreadable");
    }
}

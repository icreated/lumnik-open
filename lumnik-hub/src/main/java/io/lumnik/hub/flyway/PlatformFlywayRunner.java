package io.lumnik.hub.flyway;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.event.ClusterMoveRepair;
import io.lumnik.hub.manifest.ModuleManifest;
import io.lumnik.hub.manifest.ModuleManifestRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduler;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static jakarta.interceptor.Interceptor.Priority.PLATFORM_AFTER;

@ApplicationScoped
public class PlatformFlywayRunner {

    private static final Logger LOG = Logger.getLogger(PlatformFlywayRunner.class);

    /**
     * The two texts of core V33 (#2846): lumnik Pro's, then lumnik Open's, whose extraction rewrites one comment. The
     * same migration, so a database one edition created is the other's to open.
     */
    static final Set<Integer> V33_CHECKSUMS = Set.of(191783643, -847234022);

    @Inject
    @DataSource("admin")
    AgroalDataSource dataSource;
    @Inject ModuleManifestRegistry registry;
    @Inject Scheduler scheduler;
    @Inject ClusterMoveRepair clusterMoveRepair;

    // Priority(2) — runs after registry (Priority 1)
    void onStart(@Observes @Priority(2) StartupEvent ev) {
        for (ModuleManifest manifest : registry.all()) {
            List<String> locations = manifest.flywayLocations();
            if (locations.isEmpty()) continue;

            LOG.infof("Running Flyway for module '%s' (schema: %s, locations: %s)",
                manifest.id(), manifest.schema(), locations);

            Flyway flyway = migration(dataSource, manifest.schema(), locations);

            takeOwnV33(manifest.schema(), flyway);
            var result = flyway.migrate();
            LOG.infof("Module '%s': %d migration(s) applied", manifest.id(), result.migrationsExecuted);
            grantSchemaUsage(manifest.schema());
        }
        // #2277: a database restored into another PostgreSQL cluster keeps that cluster's transaction ids; renumbered
        // before any consumer reads the outbox.
        clusterMoveRepair.repair();
    }

    static Flyway migration(javax.sql.DataSource dataSource, String schema, List<String> locations) {
        return Flyway.configure()
            .dataSource(dataSource)
            .schemas(schema)
            .locations(locations.toArray(String[]::new))
            .baselineOnMigrate(false)
            .outOfOrder(true)        // allow filling gaps left by seed migrations (V4 after V100)
            .validateOnMigrate(true)
            .callbacks(new OneMigrationAtATime())
            .load();
    }

    /**
     * {@code quarkus.scheduler.start-mode=halted} keeps every {@code @Scheduled} bean off until this line, the last
     * startup step: a first tick runs on its own thread, and otherwise meets a table not migrated yet, or a bean whose
     * own startup step has not run (#2950).
     */
    void startScheduler(@Observes @Priority(PLATFORM_AFTER) StartupEvent ev) {
        // quarkus.scheduler.enabled=false (SchedulerPausedProfile and friends, IT-only) swaps in
        // a no-op Scheduler that throws on resume() — nothing to un-halt, not a boot failure.
        try {
            scheduler.resume();
        } catch (UnsupportedOperationException e) {
            LOG.debugf("No scheduler to resume: %s", e.getMessage());
        }
    }

    /** Records this edition's checksum of V33 on a database the other one created, before Flyway compares them (#2846). */
    private void takeOwnV33(String schema, Flyway flyway) {
        if (!"core".equals(schema)) return;
        for (MigrationInfo applied : flyway.info().applied()) {
            if (applied.getVersion() == null || !"33".equals(applied.getVersion().getVersion())) continue;
            Integer own = applied.getResolvedChecksum();
            if (applied.isChecksumMatching() || !V33_CHECKSUMS.contains(own)
                    || !V33_CHECKSUMS.contains(applied.getAppliedChecksum())) return;
            Jdbc.update(dataSource, "PlatformFlywayRunner.takeOwnV33", "UPDATE core.flyway_schema_history SET checksum = ? "
                + "WHERE version = '33' AND checksum = ?", ps -> {
                    ps.setInt(1, own);
                    ps.setInt(2, applied.getAppliedChecksum());
                });
            LOG.info("This database was created by the other edition of lumnik: migration V33, the same in both but for "
                + "a comment, is recorded as this edition's (#2846)");
            return;
        }
    }

    private void grantSchemaUsage(String schema) {
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("GRANT USAGE ON SCHEMA " + schema + " TO lumnik_app");
        } catch (SQLException e) {
            LOG.warnf(e, "Could not grant USAGE on schema '%s' to lumnik_app — may already exist", schema);
        }
    }

    /**
     * Returns Flyway status (version + pending count) per registered schema.
     * Used by /api/platform/migrations for the lm CLI / TUI.
     */
    public Map<String, SchemaStatus> statusPerSchema() {
        Map<String, SchemaStatus> out = new LinkedHashMap<>();
        for (ModuleManifest manifest : registry.all()) {
            if (manifest.flywayLocations().isEmpty()) continue;
            out.put(manifest.schema(), statusFor(manifest));
        }
        return out;
    }

    private SchemaStatus statusFor(ModuleManifest manifest) {
        try {
            Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .schemas(manifest.schema())
                .locations(manifest.flywayLocations().toArray(String[]::new))
                .baselineOnMigrate(false)
                .outOfOrder(true)
                .validateOnMigrate(false)
                .load();
            String current = "—";
            int pending = 0;
            Instant lastApplied = null;
            for (var inf : flyway.info().all()) {
                if (inf.getInstalledOn() != null) {
                    current = inf.getVersion() != null ? inf.getVersion().toString() : inf.getDescription();
                    lastApplied = inf.getInstalledOn().toInstant();
                }
                if ("PENDING".equals(inf.getState().name())) pending++;
            }
            return new SchemaStatus(current, pending, lastApplied);
        } catch (Exception e) {
            // lm reads a word (#2658); DEBUG, as the TUI asks every 30 s and the database's outage is said elsewhere
            LOG.debugf("the migration status of schema %s could not be read: %s", manifest.schema(), e);
            return new SchemaStatus("unreadable", 0, null);
        }
    }

    public record SchemaStatus(String currentVersion, int pending, Instant lastApplied) {}
}

package io.lumnik.hub.tenant;

import io.lumnik.testkit.sources.SourceTree;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2869: whatever the hub starts by itself answers for a paused tenant. Each class with a {@code @Scheduled}, or that observes the end of a run, is listed here:
 * with the class that asks {@link PausedTenants} for it, or with the reason it need not ask. A new one fails until it is.
 */
class PausedTenantInventoryTest {

    private static final Path MAIN = SourceTree.reactorRoot().resolve("lumnik-hub/src/main/java/io/lumnik/hub");

    /** The scheduled class, and the class whose statement picks the work: it must ask. */
    private static final Map<String, String> ASKS = Map.ofEntries(
        entry("export/run/ExportScheduler", "export/run/ExportScheduler"),
        entry("export/run/ExportRunDispatcher", "export/run/ExportRunDispatcher"),
        entry("export/run/ExportEntryDrainer", "export/run/ExportEntryDrainer"),
        entry("metric/MetricMaterializeScheduler", "metric/MetricRefreshStore"),
        entry("webhook/WebhookConsumer", "webhook/WebhookDeliveryRepository"),
        entry("webhook/WebhookDeliveryRetentionPurger", "webhook/WebhookDeliveryRetentionPurger"),
        entry("notify/EmailConsumer", "notify/NotificationDeliveries"),
        entry("event/EventRetentionPurger", "event/EventRetentionPurger"),
        entry("search/mark/SearchProjectionReconciler", "search/mark/SearchProjectionMarkStore"),
        entry("search/projection/SearchProjectionScheduler", "search/mark/SearchProjectionMarkStore"),
        entry("connector/runtime/ConnectorScheduler", "connector/runtime/ConnectorScheduler"),
        entry("connector/runtime/ConnectorRunDispatcher", "connector/runtime/ConnectorRunDispatcher"),
        entry("connector/delivery/ExpectedDeliverySweep", "connector/delivery/DeliveryObservations"),
        entry("process/ProcessConsumer", "event/consumer/OutboxSweeper"),
        entry("process/MetricProcessConsumer", "process/MetricProcessConsumer"),
        entry("process/ProcessClockSweep", "process/RowWatchStore"),
        entry("process/RowSubjectSweep", "process/RowSubjectSweep"),
        entry("process/LookupFanOut", "process/LookupFanOut"),
        entry("process/RowBaseline", "process/RowWatchStore"),
        entry("workflow/WorkflowDormancySweep", "workflow/WorkflowConditions"),
        entry("workflow/WorkflowDueSweep", "workflow/WorkflowConditions"),
        entry("connector/delivery/DeliveryRunHook", "connector/delivery/DeliveryObservations"),
        entry("workflow/entry/WorkflowEntryConsumer", "event/consumer/OutboxSweeper"),
        entry("workflow/entry/EntryBaseline", "workflow/entry/EntryBaseline"));

    private static final String KEEPS = "writes down what is owed, in the hub: it is sent by a class that asks";
    private static final String HOUSEKEEPING = "the hub's own upkeep: no tenant's work starts";

    private static final String ENDS = "the end of a run that was in flight: it ends its work, and decides nothing";

    private static final Map<String, String> NEED_NOT = Map.ofEntries(
        entry("workflow/WorkflowIngestionCheck", "it asks isPaused: the next run's check finds the same values"),
        entry("entity/resolution/EntityResolutionRunHook", ENDS),
        entry("ask/SchemaCardRefresher", ENDS),
        entry("search/mark/SearchProjectionRunHook", KEEPS),
        entry("metric/MetricMaterializeRunHook", KEEPS),
        entry("export/run/ExportEntryConsumer", KEEPS),
        entry("export/run/ExportMetricConsumer", KEEPS),
        entry("connector/runtime/RunCancelRequests", "a cancel somebody asked: it ends a run, and starts none"),
        entry("audit/AuditDispatcher", "moves audit lines already written, a pause's own included"),
        entry("audit/AuditRetentionPurger", "the audit log ages by its own retention, a promise of its own"),
        entry("event/EventHorizonWatch", HOUSEKEEPING),
        entry("entity/EntityRegistry", HOUSEKEEPING),
        entry("entity/StoredViewUpgrade", HOUSEKEEPING),
        entry("process/MatchIndexReconciler", HOUSEKEEPING),
        entry("connector/jdbc/HikariPoolRegistry", HOUSEKEEPING),
        entry("connector/rest/auth/OAuth2Tokens", HOUSEKEEPING),
        entry("connector/rest/auth/SessionCookies", HOUSEKEEPING));

    @Test
    void every_class_that_starts_work_answers_for_a_paused_tenant() throws IOException {
        Map<String, String> scheduled = new TreeMap<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                if (Files.readString(f).contains("@Scheduled(") || Files.readString(f).contains("@ObservesAsync")) {
                    scheduled.put(MAIN.relativize(f).toString().replace(".java", ""), "");
                }
            }
        }
        TreeSet<String> listed = new TreeSet<>(ASKS.keySet());
        listed.addAll(NEED_NOT.keySet());
        assertThat(scheduled.keySet()).as("list a new one in ASKS, or in NEED_NOT with its reason").isEqualTo(listed);
        assertThat(ASKS.keySet()).as("in one list only").doesNotContainAnyElementsOf(NEED_NOT.keySet());
        for (Map.Entry<String, String> e : ASKS.entrySet()) {
            assertThat(Files.readString(MAIN.resolve(e.getValue() + ".java")).lines().filter(l -> !l.startsWith("import ")))
                .as(e.getKey() + ": " + e.getValue() + " asks").anyMatch(l -> l.contains("PausedTenants."));
        }
    }
}

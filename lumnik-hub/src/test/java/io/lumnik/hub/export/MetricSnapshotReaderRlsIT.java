package io.lumnik.hub.export;

import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.export.format.ColumnFormatterRegistry;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2242: the published view of a metric names no tenant — its rows are the current generation of every tenant, and
 * only row-level security on the readonly role keeps each tenant to its own. Under the RLS-enforced harness, two
 * tenants publish their own result of one shared metric, and each file holds only its tenant's points.
 */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class MetricSnapshotReaderRlsIT {

    @Inject MetricExportFixture fixture;
    @Inject MetricSnapshotReader reader;
    @Inject ColumnFormatterRegistry formatters;

    @BeforeEach
    void metric() throws Exception {
        fixture.createShared();
        fixture.rows(1, "('1', 'SUP-A', 'A-1', 'LYON', 10)");
        fixture.rows(2, "('1', 'SUP-B', 'B-2', 'NANTES', 20)");
        fixture.publish(1);
        fixture.publish(2);
    }

    @AfterEach
    void clean() {
        fixture.clean();
    }

    String file(long tenant) {
        String yaml = """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: exp2242-rls
            spec:
              scope: purchasing
              source:
                metric: exp2242_coverage
              columns: [article, stock]
              order: [article]
              format:
                kind: csv
              destination:
                kind: sftp
                host: sftp.example
                user: lumnik
                path: /inbound/c-${generation}.csv
                key_env: K
                host_key_fingerprint: "SHA256:AAAA"
              mode: snapshot
            """;
        ExportManifest m = new ExportManifestParser().parse(yaml);
        return new String(reader.read(tenant, MetricExportFixture.METRIC, fixture.version(),
            SnapshotShape.of(m, formatters.compile(m), Map.of()),
            m.order(), List.of("supplier", "article", "warehouse"), m.format()).orElseThrow().bytes(),
            StandardCharsets.UTF_8);
    }

    @Test
    void eachTenantsFileHoldsOnlyItsOwnPoints() {
        assertThat(file(1)).isEqualTo("\"article\",\"stock\"\r\n\"A-1\",\"10\"\r\n");
        assertThat(file(2)).isEqualTo("\"article\",\"stock\"\r\n\"B-2\",\"20\"\r\n");
    }
}

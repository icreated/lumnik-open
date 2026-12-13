package io.lumnik.hub.export.run;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.export.ExportManifestStore;
import io.lumnik.hub.export.ExportManifestStore.Row;

import java.util.Optional;

/**
 * The Export a test's ledger reads and claims are about (#2394): a run is claimed only for an Export still stored under
 * the id it names, and the doors read only the runs of the Export stored now.
 */
final class StoredExports {

    private StoredExports() {}

    /** The Export as stored now, as the doors read it. */
    static Row row(AgroalDataSource adminDs, long tenant, String name) {
        return Jdbc.transaction(adminDs, "StoredExports.row",
                (Jdbc.TxFunction<Optional<Row>>) c -> ExportManifestStore.read(c, tenant, name))
            .orElseThrow(() -> new AssertionError("no export " + name + " is stored in tenant " + tenant));
    }

    /** A minimal Export stored under {@code name}, unless one is: for the ledger tests that claim without applying one. */
    static Row stored(AgroalDataSource adminDs, long tenant, String name) {
        Jdbc.update(adminDs, "StoredExports.stored", "INSERT INTO connector.export_manifest (tenant_id, name, scope, "
                + "entity_name, destination_kind, yaml_text) VALUES (?, ?, 'sales', 'Customer', 'sftp', 'kind: Export') "
                + "ON CONFLICT (tenant_id, name) DO NOTHING",
            ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
            });
        return row(adminDs, tenant, name);
    }
}

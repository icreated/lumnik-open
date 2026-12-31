package io.lumnik.hub.testsupport;

import io.agroal.api.AgroalDataSource;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;

/** A tenant paused and brought back (#2869), as its door does it. {@link #forget} leaves none behind for the next class. */
public final class TenantPause {

    private TenantPause() {}

    public static void pause(AgroalDataSource adminDs, long tenant) {
        execSql(adminDs, "INSERT INTO identity.tenant (id, code, name, created_at, updated_at) VALUES (" + tenant + ", 'pause-"
            + tenant + "', 'Pause', now(), now()) ON CONFLICT (id) DO NOTHING");
        execSql(adminDs, "UPDATE identity.tenant SET archived_at = now() WHERE id = " + tenant);
    }

    public static void resume(AgroalDataSource adminDs, long tenant) {
        execSql(adminDs, "UPDATE identity.tenant SET archived_at = NULL, resumed_at = now() WHERE id = " + tenant);
    }

    public static void forget(AgroalDataSource adminDs, long tenant) {
        execSql(adminDs, "UPDATE identity.tenant SET archived_at = NULL, resumed_at = NULL WHERE id = " + tenant);
    }
}

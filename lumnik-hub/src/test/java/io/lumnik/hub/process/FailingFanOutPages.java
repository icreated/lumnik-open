package io.lumnik.hub.process;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;

import io.agroal.api.AgroalDataSource;

/**
 * Every page of a fan-out fails while this is open (#2636): a trigger refuses the cursor's move, the page's last statement,
 * so the page rolls back whole and its failure is counted on the row. Close it to let the pages through again.
 */
final class FailingFanOutPages implements AutoCloseable {

    private final AgroalDataSource adminDs;

    private FailingFanOutPages(AgroalDataSource adminDs) {
        this.adminDs = adminDs;
        execSql(adminDs, "CREATE OR REPLACE FUNCTION core.it_fanout_page_fails() RETURNS trigger LANGUAGE plpgsql AS $f$ "
            + "BEGIN IF NEW.processed_count <> OLD.processed_count THEN RAISE EXCEPTION 'the page fails'; END IF; "
            + "RETURN NEW; END $f$");
        execSql(adminDs, "CREATE TRIGGER it_fanout_page_fails BEFORE UPDATE ON core.process_fanout FOR EACH ROW "
            + "EXECUTE FUNCTION core.it_fanout_page_fails()");
    }

    static FailingFanOutPages on(AgroalDataSource adminDs) {
        return new FailingFanOutPages(adminDs);
    }

    /** One pass per attempt up to the give-up, the back-off aged between them: the worker's own tick is off in the ITs. */
    void failEveryPass(LookupFanOut fanOut) {
        failAllButTheLast(fanOut);
        fanOut.drain(500);
    }

    /** Every attempt but the last, the back-off aged after each: the rows are one failure from their give-up. */
    void failAllButTheLast(LookupFanOut fanOut) {
        for (int pass = 1; pass < LookupFanOut.MAX_ATTEMPTS; pass++) {
            fanOut.drain(500);
            execSql(adminDs, "UPDATE core.process_fanout SET updated_at = now() - interval '1 hour'");
        }
    }

    @Override
    public void close() {
        execSql(adminDs, "DROP TRIGGER IF EXISTS it_fanout_page_fails ON core.process_fanout");
        execSql(adminDs, "DROP FUNCTION IF EXISTS core.it_fanout_page_fails()");
    }
}

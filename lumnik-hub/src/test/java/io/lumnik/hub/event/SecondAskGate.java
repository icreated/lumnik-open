package io.lumnik.hub.event;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The hub's row-event gate, whose second ask about one table is the test's (#2635): a writer asks it once per batch, so
 * that is the moment between a file's first batch and its second. Install it over the real gate, unwrapped from its proxy.
 */
public final class SecondAskGate extends RowEventGate {

    private final RowEventGate real;
    private final String table;
    private final Runnable second;
    private final AtomicInteger asked = new AtomicInteger();

    public SecondAskGate(RowEventGate real, String table, Runnable second) {
        this.real = real;
        this.table = table;
        this.second = second;
    }

    @Override
    public Emission emission(Long tenantId, String asking) {
        if (table.equals(asking) && asked.incrementAndGet() == 2) second.run();
        return real.emission(tenantId, asking);
    }

    /** What the gate throws when its pool runs dry: the one-shot door answers it with a 503. */
    public static RuntimeException unread(String table) {
        return RowEventGate.unread(table, new SQLException("Sorry, acquisition timeout!"));
    }
}

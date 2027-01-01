package io.lumnik.hub.event;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The hub's row-event gate, with a moment about one table that is the test's (#2635): its second ask, a writer asking once
 * per batch, is between a file's first batch and its second; right after its first answer, between an ask and its write
 * (#2876). Install it over the real gate, unwrapped from its proxy.
 */
public final class SecondAskGate extends RowEventGate {

    private final RowEventGate real;
    private final String table;
    private final Runnable then;
    private final boolean afterTheFirst;
    private final AtomicInteger asked = new AtomicInteger();

    public SecondAskGate(RowEventGate real, String table, Runnable second) {
        this(real, table, second, false);
    }

    private SecondAskGate(RowEventGate real, String table, Runnable then, boolean afterTheFirst) {
        this.real = real;
        this.table = table;
        this.then = then;
        this.afterTheFirst = afterTheFirst;
    }

    public static SecondAskGate afterTheFirstAnswer(RowEventGate real, String table, Runnable then) {
        return new SecondAskGate(real, table, then, true);
    }

    @Override
    public Emission emission(Long tenantId, String asking) {
        int ask = table.equals(asking) ? asked.incrementAndGet() : 0;
        if (ask == 2 && !afterTheFirst) then.run();
        Emission told = real.emission(tenantId, asking);
        if (ask == 1 && afterTheFirst) then.run();
        return told;
    }

    @Override
    public void hold(Connection tx, long tenantId, String asking, Emission told) {
        real.hold(tx, tenantId, asking, told);
    }

    /** What the gate throws when its pool runs dry: the one-shot door answers it with a 503. */
    public static RuntimeException unread(String table) {
        return RowEventGate.unread(table, new SQLException("Sorry, acquisition timeout!"));
    }
}

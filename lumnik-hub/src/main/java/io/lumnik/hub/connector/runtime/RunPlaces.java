package io.lumnik.hub.connector.runtime;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The places of this hub's scheduled runs, and a tenant's share of them (#2762). While several tenants schedule runs, one
 * holds all the places but one: a database that is reachable and never answers cannot be told from a slow query, so its runs
 * keep their places until someone cancels them, and one tenant's never stop every other's. A tenant alone on the hub may
 * hold them all. With one place there is none to keep.
 *
 * <p>First come, first served among those whose tenant is below its share: one at its share is passed over, and keeps its
 * turn.
 */
final class RunPlaces {

    private final int total;
    private int free;
    private boolean shared;
    private final Map<Long, Integer> held = new HashMap<>();
    private final Set<Waiter> waiting = new LinkedHashSet<>();

    /** One endpoint waiting; its identity is its turn. */
    private static final class Waiter {
        final long tenant;

        Waiter(long tenant) {
            this.tenant = tenant;
        }
    }

    RunPlaces(int total) {
        this.total = total;
        this.free = total;
    }

    /** Whether several tenants schedule runs here. A tenant that holds more than its share when it turns true keeps them. */
    synchronized void shared(boolean several) {
        if (shared == several) return;
        shared = several;
        notifyAll();
    }

    /** Waits for a place, holding nothing. A thread already interrupted asks for none, a free one included. */
    synchronized void take(long tenant) throws InterruptedException {
        if (Thread.interrupted()) throw new InterruptedException();
        Waiter turn = new Waiter(tenant);
        waiting.add(turn);
        try {
            while (next() != turn) wait();
            hold(tenant);
        } finally {
            waiting.remove(turn);
            notifyAll();   // the next turn, taken or given up
        }
    }

    enum Answer {
        TAKEN,
        /** The tenant holds its share: another tenant may have the place. */
        AT_ITS_SHARE,
        /** No place is free, or it is the turn of one that waits: nobody who asks now has it. */
        NOT_NOW
    }

    /** A place at once or none: never ahead of one waiting that may have it. */
    synchronized Answer tryTake(long tenant) {
        if (free == 0 || next() != null) return Answer.NOT_NOW;
        if (atItsShare(tenant)) return Answer.AT_ITS_SHARE;
        hold(tenant);
        return Answer.TAKEN;
    }

    synchronized void giveBack(long tenant) {
        held.computeIfPresent(tenant, (_, n) -> n == 1 ? null : n - 1);
        free++;
        notifyAll();
    }

    synchronized int freePlaces() {
        return free;
    }

    /** Whether an endpoint waits: what the tests of the runs wait for. */
    synchronized boolean anyWaiting() {
        return !waiting.isEmpty();
    }

    /** The tenants that may take no other place while they hold theirs. */
    synchronized Set<Long> atTheirShare() {
        return held.keySet().stream().filter(this::atItsShare).collect(Collectors.toSet());
    }

    /**
     * The tenants whose scheduled endpoints wait for their own runs to end: each with how many. A manual run in the queue
     * waits in its row, {@code Queued}, not here.
     */
    synchronized Map<Long, Integer> heldBack() {
        Map<Long, Integer> back = new TreeMap<>();
        waiting.stream().filter(w -> atItsShare(w.tenant)).forEach(w -> back.merge(w.tenant, 1, Integer::sum));
        return back;
    }

    int share() {
        return Math.max(1, total - 1);
    }

    int total() {
        return total;
    }

    private Waiter next() {
        if (free == 0) return null;
        return waiting.stream().filter(w -> !atItsShare(w.tenant)).findFirst().orElse(null);
    }

    private boolean atItsShare(long tenant) {
        return shared && held.getOrDefault(tenant, 0) >= share();
    }

    private void hold(long tenant) {
        free--;
        held.merge(tenant, 1, Integer::sum);
    }
}

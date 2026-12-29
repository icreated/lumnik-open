package io.lumnik.hub.connector.runtime;

import java.util.ArrayDeque;
import java.util.Deque;

import static io.lumnik.hub.connector.runtime.RunPlaces.Answer.TAKEN;

/** Every free place of the scheduled runs, held by a test so that the next run waits; a tenant each, so that none has a share. */
final class HeldPlaces {

    private final RunPlaces places;
    private final Deque<Long> holders = new ArrayDeque<>();

    HeldPlaces(RunPlaces places) {
        this.places = places;
        long holder = -1;
        while (places.tryTake(holder) == TAKEN) holders.push(holder--);
    }

    int count() {
        return holders.size();
    }

    void giveBack(int some) {
        for (int i = 0; i < some; i++) places.giveBack(holders.pop());
    }

    void giveBack() {
        giveBack(holders.size());
    }
}

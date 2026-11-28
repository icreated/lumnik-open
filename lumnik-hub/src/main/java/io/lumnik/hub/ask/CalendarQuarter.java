package io.lumnik.hub.ask;

import java.time.LocalDate;

/**
 * A calendar quarter a question names with its year (#2193): Q3 2026 is July to September 2026. Its bounds are computed
 * here, from {@link LocalDate}, never by the model: the fourth quarter ends on the next year's first day. What
 * {@link DateIntent} recognises and what the date rule states are this one record, so the two never disagree.
 */
record CalendarQuarter(int year, int quarter) {

    CalendarQuarter {
        if (quarter < 1 || quarter > 4) throw new IllegalArgumentException("a quarter is 1 to 4: " + quarter);
    }

    LocalDate start() {
        return LocalDate.of(year, 3 * (quarter - 1) + 1, 1);
    }

    LocalDate endExclusive() {
        return start().plusMonths(3);
    }

    /** Both bounds a PostgreSQL date literal, as a whole month's (#1976): not year 0, not past 9999. */
    static boolean representable(int year, int quarter) {
        return year >= 1 && year <= 9999 && new CalendarQuarter(year, quarter).endExclusive().getYear() <= 9999;
    }
}

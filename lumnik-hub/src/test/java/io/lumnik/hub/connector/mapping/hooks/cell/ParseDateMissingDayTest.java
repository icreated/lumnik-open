package io.lumnik.hub.connector.mapping.hooks.cell;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lumnik.hub.connector.mapping.MappingState;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #2700: a day its month does not have is refused, never moved to the month's last day. */
class ParseDateMissingDayTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ParseDateHook hook = new ParseDateHook();
    private final MappingState state = new MappingState();

    private Object parsed(String cell, String... formats) {
        ObjectNode params = JSON.createObjectNode().put("column", "v");
        for (String f : formats) params.withArray("formats").add(f);
        if (formats[0].matches("[^y]*yy[^y]*")) params.put("century-from", 1950);
        hook.validateParams(params);
        Map<String, Object> row = new HashMap<>(Map.of("v", cell));
        hook.apply(row, params, state);
        return row.get("v");
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
        31/02/2026,           dd/MM/yyyy
        30/02/2028,           dd/MM/yyyy
        29/02/2027,           dd/MM/yyyy
        31/04/2026,           dd/MM/yyyy
        31/11/26,             dd/MM/yy
        2026-02-29,           uuuu-MM-dd
        31/02/2026 10:30,     dd/MM/yyyy HH:mm
        31/02/2026 24:00,     dd/MM/yyyy HH:mm
        30/02/2026 24:00,     dd/MM/yyyy HH:mm
        le 31/06/2026,        'le' dd/MM/yyyy
        31/02/2026 10:30 +01, dd/MM/yyyy HH:mm X
        """, quoteCharacter = '`')
    void a_day_its_month_does_not_have_is_emptied_and_counted(String cell, String format) {
        assertThat(parsed(cell, format)).isNull();
        assertThat(state.counters().cellErrors().get()).isEqualTo(1);
        assertThat(state.cellRefusal()).isEqualTo("none of the declared formats");
    }

    /** What the pattern reads otherwise does not move: midnight written 24:00, and an hour 00 beside AM. */
    @ParameterizedTest
    @CsvSource(textBlock = """
        29/02/2028,           dd/MM/yyyy,          2028-02-29
        31/01/98,             dd/MM/yy,            1998-01-31
        28/02/2026,           dd/MM/yyyy,          2026-02-28
        2026-366,             yyyy-DDD,
        2028-366,             yyyy-DDD,            2028-12-31
        28/02/2026 24:00,     dd/MM/yyyy HH:mm,    2026-03-01T00:00
        31/12/2026 24:00,     dd/MM/yyyy HH:mm,    2027-01-01T00:00
        31/01/2026 00:15 AM,  dd/MM/yyyy hh:mm a,  2026-01-31T00:15
        31/01/2026 10:30 +01, dd/MM/yyyy HH:mm X,  2026-01-31T10:30
        """)
    void every_other_reading_stays(String cell, String format, String read) {
        assertThat(String.valueOf(parsed(cell, format))).isEqualTo(String.valueOf(read));
    }

    @ParameterizedTest
    @CsvSource({"04/31/2026", "31/04/2026"})
    void no_other_declared_format_reads_it_either(String cell) {
        assertThat(parsed(cell, "dd/MM/yyyy", "MM/dd/yyyy")).isNull();
    }
}

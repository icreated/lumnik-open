package io.lumnik.common.unit;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2474: {@code docs/units.md} lists what the catalogue holds, so the page and the code cannot drift. On a change to
 * the catalogue this test fails and writes the block to paste between the page's markers to {@code target/}.
 */
class UnitCatalogueDocTest {

    private static final Path PAGE = Path.of("..", "docs", "units.md");
    private static final String BEGIN = "<!-- units:begin -->";
    private static final String END = "<!-- units:end -->";
    private static final Path BLOCK = Path.of("target", "units-block.md");

    @Test
    void thePageListsWhatTheCatalogueHolds() throws Exception {
        String page = Files.readString(PAGE);
        String block = page.substring(page.indexOf(BEGIN) + BEGIN.length(), page.indexOf(END)).strip();
        String rendered = rendered();
        if (!block.equals(rendered)) Files.writeString(BLOCK, rendered + "\n");
        assertThat(block).as("docs/units.md, between its markers: paste %s", BLOCK).isEqualTo(rendered);
    }

    private static String rendered() {
        List<String> lines = new ArrayList<>();
        lines.add("| Measures | Base | Other units |");
        lines.add("|---|---|---|");
        for (Dimension d : Dimension.values()) {
            if (d == Dimension.CURRENCY) continue;
            Unit base = UnitCatalogue.base(d);
            String others = UnitCatalogue.all().stream().filter(u -> u.dimension() == d && u != base)
                .map(UnitCatalogueDocTest::named).collect(Collectors.joining(", "));
            lines.add("| " + d.name().toLowerCase(Locale.ROOT) + " | " + named(base) + " | " + (others.isEmpty() ? "—" : others) + " |");
        }
        lines.add("");
        lines.add("| Written | Reads as |");
        lines.add("|---|---|");
        UnitCatalogue.ambiguous().forEach((symbol, reads) -> lines.add("| `" + symbol + "` | " + reads + " |"));
        return String.join("\n", lines);
    }

    private static String named(Unit u) {
        String symbol = "`" + u.symbol() + "`";
        return u.aliases().isEmpty() ? symbol
            : symbol + " (" + u.aliases().stream().map(a -> "`" + a + "`").collect(Collectors.joining(", ")) + ")";
    }
}

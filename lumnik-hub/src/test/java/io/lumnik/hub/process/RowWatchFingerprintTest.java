package io.lumnik.hub.process;

import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.view.ViewFilter;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** #2287: what a row Process's baseline was taken under — its table and its condition, normalised by column kind. */
class RowWatchFingerprintTest {

    private static final SchemaCard.Table ORDERS = new SchemaCard.Table("connector.v_commande", "Orders", List.of(
        new SchemaCard.Column("statut", "text", "Status"),
        new SchemaCard.Column("code", "text", "Code"),
        new SchemaCard.Column("total_echu", "numeric", "Overdue")));

    private static String of(String table, String... when) {
        return RowWatchFingerprint.of(table, Stream.of(when).map(ViewFilter::parseProcessCondition).toList(), ORDERS);
    }

    @Test
    void anIdenticalApplyIsTheSameFingerprint() {
        assertThat(of("connector.v_commande", "statut=ACCEPTEE", "total_echu>15000"))
            .isEqualTo(of("connector.v_commande", "statut=ACCEPTEE", "total_echu>15000"));
    }

    @Test
    void fifteenAndFifteenPointZeroOnANumberColumnAreTheSame() {
        assertThat(of("connector.v_commande", "total_echu=15000.0")).isEqualTo(of("connector.v_commande", "total_echu=15000"));
        assertThat(of("connector.v_commande", "total_echu>15000.00")).isEqualTo(of("connector.v_commande", "total_echu>15000"));
    }

    @Test
    void fifteenAndFifteenPointZeroOnATextEqualityDiffer() {
        assertThat(of("connector.v_commande", "code=15.0")).isNotEqualTo(of("connector.v_commande", "code=15"));
    }

    @Test
    void conditionsInAnotherOrderAreTheSame() {
        assertThat(of("connector.v_commande", "total_echu>15000", "statut=ACCEPTEE"))
            .isEqualTo(of("connector.v_commande", "statut=ACCEPTEE", "total_echu>15000"));
    }

    @Test
    void aChangedOperatorOrValueDiffers() {
        String base = of("connector.v_commande", "total_echu>15000");
        assertThat(of("connector.v_commande", "total_echu>=15000")).isNotEqualTo(base);
        assertThat(of("connector.v_commande", "total_echu>20000")).isNotEqualTo(base);
    }

    @Test
    void anotherTableDiffers() {
        assertThat(of("connector.t_commandes", "statut=ACCEPTEE")).isNotEqualTo(of("connector.v_commande", "statut=ACCEPTEE"));
    }
}

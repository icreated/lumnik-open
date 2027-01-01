package io.lumnik.hub.ask;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.extraction.spi.ask.AskResult;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.llm.spi.Analytic;
import io.lumnik.llm.spi.ChatPort;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * #2882 through the agent, with a stubbed model: C1 has a limit of 1000 and two open orders. The query that joins the
 * orders adds it twice and is refused before it runs; the one that asks whether an order exists answers 1000.
 */
@QuarkusTest
class MultipliedSumAskIT {

    private static final String QUESTION = "Quel est l'encours total des clients qui ont des commandes en cours ?";
    private static final String JOINED = "SELECT SUM(c.encours) AS total FROM connector.t_multiplied_client c "
        + "JOIN connector.t_multiplied_commande o ON c.code = o.client WHERE o.statut = 'EN_COURS'";
    private static final String EXISTS = "SELECT SUM(c.encours) AS total FROM connector.t_multiplied_client c "
        + "WHERE EXISTS (SELECT 1 FROM connector.t_multiplied_commande o WHERE o.client = c.code AND o.statut = 'EN_COURS')";

    @Inject AskToSqlAgent agent;
    @Inject SchemaCardStore store;
    @InjectMock @Analytic ChatPort chatPort;
    @Inject @DataSource("admin") AgroalDataSource admin;

    @BeforeEach
    void seed() {
        agent.seedDdl("CREATE TABLE IF NOT EXISTS connector.t_multiplied_client (code text, encours numeric)");
        agent.seedDdl("CREATE TABLE IF NOT EXISTS connector.t_multiplied_commande (numero text, client text, statut text)");
        agent.seedDdl("TRUNCATE connector.t_multiplied_client, connector.t_multiplied_commande");
        agent.seedDdl("INSERT INTO connector.t_multiplied_client VALUES ('C1', 1000), ('C2', 2000)");
        agent.seedDdl("INSERT INTO connector.t_multiplied_commande VALUES ('SO-1', 'C1', 'EN_COURS'), "
            + "('SO-2', 'C1', 'EN_COURS'), ('SO-3', 'C2', 'LIVREE')");
        store.save(7L, "multiplied", new SchemaCard("multiplied", List.of(
            table("connector.t_multiplied_client", "Client", "code", new SchemaCard.Column("code", "text", "code"),
                new SchemaCard.Column("encours", "numeric", "encours")),
            table("connector.t_multiplied_commande", "Commande", "numero", new SchemaCard.Column("numero", "text", "numero"),
                new SchemaCard.Column("client", "text", "client"), new SchemaCard.Column("statut", "text", "statut")))));
    }

    private static SchemaCard.Table table(String name, String label, String key, SchemaCard.Column... columns) {
        return new SchemaCard.Table(name, label, List.of(columns), null, List.of(), false, List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), List.of(key));
    }

    @Test
    void aSumOverTheJoinedRowsIsRefusedNamingBothTables() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(JOINED);
        AskResult r = agent.ask(7L, "multiplied", QUESTION, "fr");
        assertThat(r.abstained()).isTrue();
        assertThat(r.sql()).startsWith(JOINED);
        assertThat(r.rowCount()).isZero();
        assertThat(r.answer()).contains("Je n'exécuterai pas", "« encours »", "« Client »", "« Commande »", "risque de compter certaines lignes plusieurs fois");
    }

    @Test
    void theSumOverTheCustomersWhoHaveOneRuns() {
        Mockito.when(chatPort.chat(Mockito.anyString())).thenReturn(EXISTS).thenReturn("Le total est de 1000.");
        AskResult r = agent.ask(7L, "multiplied", QUESTION, "fr");
        assertThat(r.abstained()).isFalse();
        assertThat(r.rows()).singleElement().satisfies(row -> assertThat(row.get("total").toString()).isEqualTo("1000"));
    }

    /** The guard knows these functions by name: one PostgreSQL adds would let a total be counted twice. */
    @Test
    void everyFunctionOfSeveralRowsOrComputedAgainForEachRowIsKnown() throws SQLException {
        assertThat(unknown("p.proretset AND p.proname !~ '^(pg_|_pg_|ts_|aclexplode)'", MultipliedSumGuard.ROWS)).isEmpty();
        assertThat(unknown("p.proretset", Pattern.compile(".^"))).isNotEmpty().noneMatch(MultipliedSumGuard::isOne);
        assertThat(unknown("p.provolatile = 'v' AND r.typtype <> 'p'", MultipliedSumGuard.VOLATILE)).isEmpty();
    }

    private List<String> unknown(String functions, Pattern known) throws SQLException {
        List<String> unknown = new ArrayList<>();
        try (Connection c = admin.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT DISTINCT p.proname FROM pg_proc p JOIN pg_type r ON r.oid = p.prorettype "
                 + "WHERE p.pronamespace = 'pg_catalog'::regnamespace AND " + functions)) {
            while (rs.next()) if (!known.matcher(rs.getString(1)).matches()) unknown.add(rs.getString(1));
        }
        return unknown;
    }
}

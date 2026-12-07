package io.lumnik.hub.entity;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #2288: an Entity joins a materialised metric — what the manifest alone can say. */
class EntityManifestMetricJoinTest {

    private static String yaml(String joins) {
        return """
            kind: Entity
            name: Commande
            match: [commande]
            scopes: [credit]
            sources:
              - table: t_commandes
                map: { commande: commande, client: client, nom: nom, statut: statut }
            joins:
            """ + joins;
    }

    private static EntityManifest parse(String joins) {
        return new EntityManifestParser().parse(yaml(joins));
    }

    @Test
    void aMetricJoinIsFiledApartFromTheTableJoins() {
        EntityManifest m = parse("""
              - metric: echu_par_client
                on: { client: client, nom: nom }
                map: { echu: echu_factures, factures: factures_en_retard }
            """);
        assertThat(m.joins()).isEmpty();
        assertThat(m.metricJoins()).containsExactly(new EntityManifest.MetricJoin("echu_par_client",
            Map.of("client", "client", "nom", "nom"), Map.of("echu", "echu_factures", "factures", "factures_en_retard")));
        assertThat(m.canonicalColumns()).as("what a row holds: the safe default of every reader")
            .containsExactly("commande", "client", "nom", "statut");
        assertThat(m.viewColumns()).containsExactly("commande", "client", "nom", "statut", "echu_factures",
            "factures_en_retard");
        assertThat(m.metricOf("echu_factures")).contains("echu_par_client");
        assertThat(m.metricOf("statut")).isEmpty();
    }

    @Test
    void aTableJoinBesideAMetricJoinKeepsItsPlace() {
        assertThatThrownBy(() -> parse("""
              - metric: echu_par_client
                on: { client: client }
                map: { echu: echu_factures }
              - table: t_balance
                from: nowhere
                to: client
                map: { total_echu: total_echu }
            """)).as("a table join is named at its place in joins[]").hasMessageContaining("joins[1].from");
        EntityManifest m = new EntityManifestParser().parse(yaml("""
              - metric: echu_par_client
                on: { client: client }
                map: { echu: echu_factures }
              - table: t_balance
                from: client
                to: client
                map: { total_echu: total_echu }
            """));
        assertThat(m.joins()).extracting(EntityManifest.Join::table).containsExactly("t_balance");
        assertThat(m.metricJoins()).extracting(EntityManifest.MetricJoin::metric).containsExactly("echu_par_client");
    }

    @Test
    void aJoinNamesATableOrAMetricNotBoth() {
        assertThatThrownBy(() -> parse("""
              - metric: echu_par_client
                table: t_balance
                on: { client: client }
                map: { echu: echu_factures }
            """)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("joins[0]")
            .hasMessageContaining("a table or a metric, not both");
    }

    @Test
    void onAndMapAreRequired() {
        assertThatThrownBy(() -> parse("""
              - metric: echu_par_client
                map: { echu: echu_factures }
            """)).hasMessageContaining("joins: metric 'echu_par_client': on");
        assertThatThrownBy(() -> parse("""
              - metric: echu_par_client
                on: { client: client }
            """)).hasMessageContaining("joins: metric 'echu_par_client': map");
    }

    @Test
    void onReadsCanonicalColumnsOfTheSources() {
        assertThatThrownBy(() -> parse("""
              - metric: echu_par_client
                on: { client: customer }
                map: { echu: echu_factures }
            """)).hasMessageContaining("joins: metric 'echu_par_client': on").hasMessageContaining("customer");
    }

    @Test
    void aMappedNameMayNotClashOrBeReserved() {
        assertThatThrownBy(() -> parse("""
              - metric: echu_par_client
                on: { client: client }
                map: { echu: statut }
            """)).hasMessageContaining("joins: metric 'echu_par_client'").hasMessageContaining("statut");
        assertThatThrownBy(() -> parse("""
              - metric: echu_par_client
                on: { client: client }
                map: { echu: _echu_par_client_generation }
            """)).hasMessageContaining("joins: metric 'echu_par_client'").hasMessageContaining("reserved");
    }

    @Test
    void aMetricIsJoinedOnce() {
        assertThatThrownBy(() -> parse("""
              - metric: echu_par_client
                on: { client: client }
                map: { echu: echu_a }
              - metric: echu_par_client
                on: { client: client }
                map: { echu: echu_b }
            """)).hasMessageContaining("joins: metric 'echu_par_client'").hasMessageContaining("more than once");
    }

    @Test
    void aPointIsNotDrawnFromAMetricsValues() {
        assertThatThrownBy(() -> new EntityManifestParser().parse(yaml("""
              - metric: echu_par_client
                on: { client: client }
                map: { lat: lat_moy, lon: lon_moy }
            """) + "points: [ { name: p, lat: lat_moy, lon: lon_moy } ]\n"))
            .hasMessageContaining("points[0].lat");
    }

    @Test
    void aTableJoinCarriesNoMetricKey() {
        assertThatThrownBy(() -> parse("""
              - table: t_balance
                from: client
                to: client
                on: { client: client }
                map: { total_echu: total_echu }
            """)).hasMessageContaining("joins[0]").hasMessageContaining("on");
    }

    @Test
    void aSourceColumnIsNotNamedLikeAMetricsMetadata() {
        assertThatThrownBy(() -> new EntityManifestParser().parse("""
            kind: Entity
            name: Commande
            match: [commande]
            scopes: [credit]
            sources:
              - table: t_commandes
                map: { commande: commande, client: client, asof: _echu_par_client_as_of }
            joins:
              - metric: echu_par_client
                on: { client: client }
                map: { echu: echu }
            """)).hasMessageContaining("_echu_par_client_as_of");
    }

    @Test
    void aValueWrittenLikeANumberKeepsItsText() {
        // what the reader reads as written, whatever else the manifest declares (HubYaml, #1489)
        EntityManifest m = new EntityManifestParser().parse(yaml("""
              - metric: echu_par_client
                on: { client: client }
                map: { echu: echu }
            """) + """
            columns:
              statut: { values: [01, 007, 1.50], example: 0123 }
            """);
        assertThat(m.columns().get("statut").values()).containsExactly("01", "007", "1.50");
        assertThat(m.columns().get("statut").example()).isEqualTo("0123");
    }

    @Test
    void anOnColumnWrittenLikeANumberKeepsItsText() {
        EntityManifest m = new EntityManifestParser().parse("""
            kind: Entity
            name: Commande
            match: [commande]
            scopes: [credit]
            sources:
              - table: t_commandes
                map: { commande: commande, code: 007 }
            joins:
              - metric: echu_par_client
                on: { client: 007 }
                map: { echu: echu }
            """);
        assertThat(m.metricJoins().getFirst().on()).containsEntry("client", "007");
    }

    @Test
    void aMetricNameFollowsTheMetricRule() {
        assertThatThrownBy(() -> parse("""
              - metric: Echu-Par-Client
                on: { client: client }
                map: { echu: echu }
            """)).hasMessageContaining("joins[].metric");
    }

    @Test
    void theReservedMetadataNamesFollowTheMetric() {
        assertThat(EntityManifest.MetricJoin.metadataColumns("echu_par_client")).isEqualTo(List.of(
            "_echu_par_client_generation", "_echu_par_client_definition_version", "_echu_par_client_as_of",
            "_echu_par_client_computed_at"));
    }
}

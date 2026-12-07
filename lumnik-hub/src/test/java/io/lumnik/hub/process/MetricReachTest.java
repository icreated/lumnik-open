package io.lumnik.hub.process;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.sql.JoinKeys;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * #2288: how a metric group's change reaches an Entity's rows — from each source giving the join's first {@code on}
 * column and the match key, that column compared by its kind as the point's key is, on the value as the view aligns it,
 * under an index the hub manages.
 */
class MetricReachTest {

    private static final EntityManifest ORDERS = new EntityManifestParser().parse("""
        kind: Entity
        name: Commande
        match: [commande]
        scopes: [credit]
        sources:
          - table: t_commandes
            map: { no: commande, cli: client, jour: jour }
          - table: t_autres
            map: { no: commande }
        joins:
          - metric: echu
            on: { client: client, echeance: jour }
            map: { total: total }
        """);

    private static final EntityViewCompiler.Sources TYPES = new EntityViewCompiler.Sources(Set.of(),
        Map.of("t_commandes", Map.of("jour", "date")));

    @Test
    void aMetricJoinIsReachedFromEachSourceMappingItsFirstKeyColumn() {
        List<MetricReach> reaches = MetricReach.of(ORDERS, TYPES);
        assertThat(reaches).singleElement().satisfies(r -> {
            assertThat(r.sourceTable()).isEqualTo("t_commandes");
            assertThat(r.target()).isEqualTo("Commande:t_commandes:metric:echu");
        });
    }

    @Test
    void aDateKeyIsComparedAsADateAndIndexed() {
        EntityManifest byDay = new EntityManifestParser().parse("""
            kind: Entity
            name: Commande
            match: [commande]
            scopes: [credit]
            sources:
              - table: t_commandes
                map: { no: commande, jour: jour }
            joins:
              - metric: echu
                on: { echeance: jour }
                map: { total: total }
            """);
        MetricReach r = MetricReach.of(byDay, TYPES).getFirst();
        assertThat(r.index().keys()).containsExactly("tenant_id", "\"jour\"");
        assertThat(r.pageSql(false)).contains("\"jour\" = ").contains("::date");
    }

    /**
     * A key fused from a date and a timestamp is an instant in the view (a date at its midnight in the Entity's zone):
     * the date source is compared as the view aligns it, never as a date against an instant's text.
     */
    @Test
    void aKeyFusedFromADateAndATimestampIsComparedAsTheViewAlignsIt() {
        EntityManifest mixed = new EntityManifestParser().parse("""
            kind: Entity
            name: Commande
            match: [commande]
            scopes: [credit]
            sources:
              - table: t_a
                map: { no: commande, jour: jour }
              - table: t_b
                map: { no: commande, jour: jour }
            joins:
              - metric: echu
                on: { echeance: jour }
                map: { total: total }
            """);
        EntityViewCompiler.Sources types = new EntityViewCompiler.Sources(Set.of(),
            Map.of("t_a", Map.of("jour", "date"), "t_b", Map.of("jour", "timestamptz")));
        MetricReach onDates = MetricReach.of(mixed, types).stream().filter(r -> r.sourceTable().equals("t_a")).findFirst()
            .orElseThrow();
        assertThat(onDates.column()).contains("AT TIME ZONE");
        assertThat(onDates.bound()).endsWith("::timestamptz");
    }

    /**
     * A key of several columns is reached by its first column only: the view fuses each column on its own (from several
     * sources, or several rows of one), so a row may read a pair no source row holds — but each of its values is one a
     * row holds. Every row whose first column meets the group is a candidate; the view's read decides.
     */
    @Test
    void aKeyOfSeveralColumnsIsReachedByItsFirstColumn() {
        MetricReach r = MetricReach.of(ORDERS, TYPES).getFirst();
        assertThat(r.index().keys()).containsExactly("tenant_id", JoinKeys.normalised("\"cli\""));
        assertThat(r.pageSql(false)).contains(JoinKeys.normalised("\"cli\"") + " = ").doesNotContain("\"jour\" = ");
    }

    /** Every source that gives the first column reaches its rows: the fused value is one of theirs. */
    @Test
    void eachSourceGivingTheFirstColumnReachesItsRows() {
        EntityManifest both = new EntityManifestParser().parse("""
            kind: Entity
            name: Commande
            match: [commande]
            scopes: [credit]
            sources:
              - table: t_a
                map: { no: commande, cli: client }
              - table: t_b
                map: { no: commande, cli: client, jour: jour }
            joins:
              - metric: echu
                on: { client: client, echeance: jour }
                map: { total: total }
            """);
        assertThat(MetricReach.of(both, TYPES)).extracting(MetricReach::sourceTable).containsExactly("t_a", "t_b");
    }

    @Test
    void anEntityWithoutAMetricJoinHasNoMetricReach() {
        EntityManifest plain = new EntityManifestParser().parse("""
            kind: Entity
            name: Commande
            match: [commande]
            scopes: [credit]
            sources:
              - table: t_commandes
                map: { no: commande, cli: client }
            """);
        assertThat(MetricReach.of(plain, TYPES)).isEmpty();
    }
}

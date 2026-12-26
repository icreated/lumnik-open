package io.lumnik.hub.process;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rls.RlsEnforcedProfile;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.testsupport.EntitySourceTableFixture;
import io.lumnik.hub.testsupport.RegisteredTables;
import io.lumnik.hub.testsupport.RowWatchFixture;
import io.lumnik.hub.unit.UnitsManifestParser;
import io.lumnik.hub.unit.UnitsStore;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;

/** #2719: what a row Process decides once the tenant names the unit a row was written in, no row written since. */
@QuarkusTest
@TestProfile(RlsEnforcedProfile.class)
class UnitNamedLaterDecisionIT {

    private static final String TABLE = "t_unitd2719";
    private static final String LOTS = "t_unitd2719lot";

    @Inject @DataSource("admin") AgroalDataSource adminDs;
    @Inject EntityViewCompiler entities;
    @Inject UnitsStore units;
    @Inject RowBaseline baseline;

    @BeforeEach
    void rowsInAUnitNobodyNamed() throws Exception {
        clean();
        EntitySourceTableFixture.create(adminDs, TABLE, "v_unitd2719", "sku", "v numeric", "vu");
        EntitySourceTableFixture.create(adminDs, LOTS, "v_unitdover2719", "lot", "sku");
        RegisteredTables.register(adminDs, 1L, TABLE);
        RegisteredTables.register(adminDs, 1L, LOTS);
        row("INSIDE", "60", "kg");
        row("SEEN", "90000", "KGS.");
        entity("""
            kind: Entity
            name: UnitD2719
            scopes: [desk]
            match: [sku]
            columns:
              weight: { unit: kg }
            sources:
              - table: t_unitd2719
                map: { sku: sku, v: weight, vu: weight_unit }
                units: { weight: "{weight_unit}" }
            """);
        entity("""
            kind: Entity
            name: UnitDOver2719
            scopes: [desk]
            match: [lot]
            sources:
              - table: t_unitd2719lot
                map: { lot: lot, sku: sku }
            joins:
              - table: v_unitd2719
                from: sku
                to: sku
                map: { weight: weight }
            """);
    }

    @AfterEach
    void clean() {
        execSql(adminDs, "DELETE FROM core.process_manifest WHERE name = 'unitd2719'");
        execSql(adminDs, "DELETE FROM core.event_outbox WHERE event_type = 'decision.unitd2719'");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_unitdover2719");
        execSql(adminDs, "DROP VIEW IF EXISTS connector.v_unitd2719");
        execSql(adminDs, "DELETE FROM connector.entity_manifest WHERE name IN ('unitd2719', 'unitdover2719')");
        execSql(adminDs, "DELETE FROM core.units_manifest WHERE owner_tenant_id = 1");
        execSql(adminDs, "DROP TABLE IF EXISTS connector." + TABLE + ", connector." + LOTS);
        execSql(adminDs, "DELETE FROM connector.dynamic_table WHERE table_name IN ('" + TABLE + "', '" + LOTS + "')");
    }

    private void entity(String yaml) {
        entities.apply(new EntityManifestParser().parse(yaml), yaml, null, 1L);
    }

    private void row(String sku, String v, String unit) {
        execSql(adminDs, "INSERT INTO connector." + TABLE + " (tenant_id, sku, v, vu) VALUES (1, '" + sku + "', " + v + ", '"
            + unit + "')");
        execSql(adminDs, "INSERT INTO connector." + LOTS + " (tenant_id, lot, sku) VALUES (1, 'L-" + sku + "', '" + sku + "')");
    }

    /** On the Entity itself, and on one that joins it. */
    @ParameterizedTest
    @ValueSource(strings = {"v_unitd2719", "v_unitdover2719"})
    void aRowLoadedSinceTheProcessStartedDecidesAndOneItHadSeenWithoutAValueDoesNot(String view) {
        String process = """
            apiVersion: apps.lumnik.io/v1
            kind: Process
            metadata: { name: unitd2719 }
            spec:
              scope: desk
              on: { event: data.row.changed, table: connector.%s }
              when: [ "weight>50" ]
              emit: { type: decision.unitd2719, message: "{sku}", key: sku }
            """.formatted(view);
        execSql(adminDs, "INSERT INTO core.process_manifest (tenant_id, name, yaml_text, scope, on_table, emit_type) VALUES "
            + "(1, 'unitd2719', '" + process + "', 'desk', 'connector." + view + "', 'decision.unitd2719')");
        RowWatchFixture.baselining(adminDs, 1, "unitd2719");
        baseline.runAll();
        row("SINCE", "90000", "KGS.");

        String kgs = "apiVersion: apps.lumnik.io/v1\nkind: Units\nmetadata: { name: depot2719 }\nspec:\n"
            + "  units:\n    \"KGS.\": { is: 1 kg }\n";
        units.apply(UnitsManifestParser.INSTANCE.parse(kgs), kgs, 1L, null);
        assertThat(decisions()).isEmpty();
        baseline.runAll();

        assertThat(decisions()).as("INSIDE was: nothing forgotten").containsExactly("SINCE");
    }

    private List<String> decisions() {
        return Jdbc.query(adminDs, "decisions", "SELECT entity_key FROM core.event_outbox WHERE event_type = "
            + "'decision.unitd2719' ORDER BY id", _ -> {}, rs -> rs.getString(1));
    }
}

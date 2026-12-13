package io.lumnik.hub.process;

import static org.assertj.core.api.Assertions.assertThat;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * #2391: the tables whose processes evaluate a run's table as the consumer reads it — what its evaluation is about. The
 * table itself, and the view of each Entity that fuses it: the consumer's own rule.
 */
class EntityProcessTargetsReadersTest {

    private final EntityProcessTargets targets = new EntityProcessTargets();

    EntityProcessTargetsReadersTest() {
        List<EntityManifest> all = List.of(
            entity("""
                kind: Entity
                name: Result
                match: [result_id]
                scopes: [lf]
                sources:
                  - table: t_results
                    map: { result_id: result_id, instrument_id: instrument_id }
                joins:
                  - table: t_instruments
                    from: instrument_id
                    to: instrument
                    map: { calib: calib }
                """),
            entity("""
                kind: Entity
                name: Other
                match: [code]
                scopes: [lf]
                sources:
                  - table: t_elsewhere
                    map: { code: code }
                """),
            entity("""
                kind: Entity
                name: Resolved
                scopes: [lf]
                sources:
                  - table: t_results
                    map: { code: code }
                  - table: t_elsewhere
                    map: { code: code }
                resolution:
                  identity:
                    t_results: code
                    t_elsewhere: code
                  cascade:
                    - id: by-code
                      exact: { fields: [code] }
                """));
        targets.entities = new EntityRegistry() {
            @Override public List<EntityManifest> all(long tenant) { return all; }
        };
    }

    private static EntityManifest entity(String yaml) {
        return new EntityManifestParser().parse(yaml);
    }

    @Test
    void aSourceTableIsReadByItselfAndTheViewOfEachEntityFusingIt() {
        assertThat(targets.readersOf(1L, "connector.t_results"))
            .as("a resolution: Entity is not evaluated, so its view reads nothing of a run")
            .containsExactly("connector.t_results", "connector.v_result");
    }

    @Test
    void anEntityJoiningALookupTableIsNotOneOfItsReaders() {
        assertThat(targets.readersOf(1L, "connector.t_instruments"))
            .as("its processes are evaluated by the lookup fan-out, after the consumer's cursor has passed the change")
            .containsExactly("connector.t_instruments");
    }

    @Test
    void aTableNoEntityReadsIsReadByItselfOnly() {
        assertThat(targets.readersOf(1L, "connector.t_alone")).containsExactly("connector.t_alone");
    }
}

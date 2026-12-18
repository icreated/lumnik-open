package io.lumnik.hub.ask;

import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** #2509: a column of the card carries the unit its Entity declares — one read per row names its column. */
class EntitySchemaBuilderUnitsTest {

    private static final EntityManifest PARCEL = new EntityManifestParser().parse("""
        kind: Entity
        name: Parcel
        match: [code]
        scopes: [s]
        columns:
          weight: { unit: kg, label: Poids }
          amount: { unit: "{currency}" }
        sources:
          - table: t_parcel
            map: { code: code, weight: weight, amount: amount, currency: currency }
        """);

    @Test
    void aColumnCarriesTheUnitItsEntityDeclares() {
        assertThat(EntitySchemaBuilder.column("weight", PARCEL.columns().get("weight"), "numeric"))
            .extracting(c -> c.label(), c -> c.unit()).containsExactly("Poids", "kg");
        assertThat(EntitySchemaBuilder.column("amount", PARCEL.columns().get("amount"), "numeric").unit())
            .isEqualTo("{currency}");
        assertThat(EntitySchemaBuilder.column("code", PARCEL.columns().get("code"), "text").unit()).isNull();
    }
}

package io.lumnik.hub.entity;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2412: what an Entity's view returns, as a Process or a Workflow on it reads it — its own columns, those it joins and
 * computes, the hidden ones beside a metric's values, and the hub's own; any other name, or one written in another case
 * or with spaces, is not. Of the hub's own, only those its shape selects: a {@code match:} view's key, or a
 * {@code resolution:} view's, and the ledger; {@code _src}, {@code _ord} and {@code _source_id} stay inside its fusion.
 */
class EntityManifestViewColumnSetTest {

    private static final String YAML = """
        kind: Entity
        name: Client
        match: [client]
        scopes: [credit]
        sources:
          - table: t_clients
            map: { client: client, remise: remise, ouvert_le: ouvert_le, ferme_le: ferme_le }
        joins:
          - metric: ca_par_client
            on: { client: client }
            map: { ca: ca }
        formulas:
          ca_net: { formula: "ca * 2", unit: EUR }
        durations:
          anciennete: { from: ouvert_le, to: ferme_le }
        """;

    private static final EntityManifest CLIENT = new EntityManifestParser().parse(YAML);

    private static final EntityManifest RESOLVED = new EntityManifestParser().parse("""
        kind: Entity
        name: Contact
        sources:
          - table: t_erp
            map: { CUSTOMER_ID: customer_id, NAME_COL: name }
          - table: t_crm
            map: { CONTACT_ID: contact_id }
        resolution:
          identity:
            t_erp: customer_id
            t_crm: contact_id
          cascade:
            - id: erp-key
              exact: { fields: [customer_id] }
        """);

    @ParameterizedTest
    @CsvSource(nullValues = "NULL", value = {
        "client, true", "remise, true", "ca, true", "ca_net, true", "anciennete, true",
        "_canonical_key, true", "_conflicts, true", "_ca_par_client_generation, true",
        "_ca_par_client_definition_version, true", "_ca_par_client_as_of, true", "_ca_par_client_computed_at, true",
        "_ca_par_client_windows, true", "_autre_as_of, false",
        "_src, false", "_ord, false", "_source_id, false", "_entity_id, false", "_resolution, false", "_handle, false",
        "nowhere, false", "Remise, false", "' remise ', false", "'', false", "'   ', false", "NULL, false"})
    void itHoldsWhatItsViewReturns(String column, boolean held) {
        assertThat(CLIENT.viewColumnSet().contains(column)).isEqualTo(held);
    }

    @ParameterizedTest
    @CsvSource({"_entity_id, true", "_resolution, true", "_handle, true", "_conflicts, true", "name, true",
        "_canonical_key, false", "_src, false", "_ord, false", "_source_id, false"})
    void aResolvedViewHoldsItsOwnKey(String column, boolean held) {
        assertThat(RESOLVED.viewColumnSet().contains(column)).isEqualTo(held);
    }
}

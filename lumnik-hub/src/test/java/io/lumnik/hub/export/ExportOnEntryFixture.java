package io.lumnik.hub.export;

/**
 * The manifests the #2233 ITs share: a loading Workflow with entries, the parcels entity that reads its documents, and
 * an Export subscribed to one entry. Its tenant and names are its own, so a leftover of another test never decides one.
 */
public final class ExportOnEntryFixture {

    public static final long TENANT = 7341L;
    public static final String ENTITY_NAME = "ExportOnEntryParcel";
    public static final String EXPORT = "carrier-parcels";

    private ExportOnEntryFixture() {}

    public static String entity(String scopes) {
        return """
            kind: Entity
            name: %s
            match: [parcel_no]
            scopes: [%s]
            sources:
              - table: t_eoe_parcels
                map: { parcel_no: parcel_no, loading_no: loading_no, weight_kg: weight_kg }
            """.formatted(ENTITY_NAME, scopes);
    }

    public static String workflow(String entries) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Workflow
            metadata: { name: loading }
            spec:
              scope: logistics
              provenance: declared
              on: { table: connector.t_eoe_loadings, column: status, key: loading_no }
              states:
                - { code: PREPARING, initial: true }
                - { code: READY }
                - { code: SHIPPED, terminal: true }
              transitions:
                - { from: [PREPARING], to: READY }
                - { from: [READY], to: SHIPPED }
            %s""".formatted(entries);
    }

    public static final String TWO_ENTRIES = """
              entries:
                - { name: ready-to-ship, states: [READY, SHIPPED] }
                - { name: shipped, states: [SHIPPED] }
            """;

    public static String export(String scope, String on) {
        return export(EXPORT, scope, on);
    }

    public static String export(String name, String scope, String on) {
        return export(name, scope, on, """
                kind: sftp
                host: sftp.carrier.example
                user: lumnik
                path: /inbound/loading-${doc_key}-${entry_seq}.csv
                key_env: CARRIER_SFTP_KEY
                host_key_fingerprint: "SHA256:AAAA"
            """);
    }

    /** {@code destination}: the lines under {@code spec.destination}, indented four spaces. */
    public static String export(String name, String scope, String on, String destination) {
        return """
            apiVersion: apps.lumnik.io/v1
            kind: Export
            metadata:
              name: %s
            spec:
              scope: %s
            %s
              source:
                entity: %s
              columns: [parcel_no, loading_no, weight_kg]
              filter:
                - column: loading_no
                  equals: ${doc_key}
              order: [parcel_no]
              format: { kind: csv }
              mode: snapshot
              destination:
            %s
            """.formatted(name, scope, on, ENTITY_NAME, destination.stripTrailing());
    }

    public static String on(String workflow, String entry) {
        return "  on: { event: workflow.entered, workflow: " + workflow + ", entry: " + entry + " }";
    }
}

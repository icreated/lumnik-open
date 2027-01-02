package io.lumnik.hub.connector.mapping.spec;

import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.mapping.writer.HybridJsonbSpec;
import io.lumnik.hub.sql.SqlIdentifiers;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Discriminated union of write targets for a mapping.
 * Any combination of (rag, table, jpa, hybridJsonb) may be populated.
 *
 * <p>Legacy: a bare string target is interpreted as {@code jpa: { entity: ... }}.
 */
public record MappingTarget(
    Rag rag,
    Table table,
    Jpa jpa,
    HybridJsonb hybridJsonb
) {

  public record Rag(
      String corpus,
      String chunkTemplate,
      Map<String, String> metadata,
      String embeddingModel       // optional override
  ) {}

  /**
   * @param marksSeen the run reads its whole source (#1195): its rows are staged and published whole at the end of the
   *                  stream, the rows it did not see removed, or discarded when refused (#2268). Set by the
   *                  connector type, never by a manifest: only a type knows its source is a state.
   * @param key       the columns that identify one source row (#1196): the table then holds one row per
   *                  key, and a changed row replaces its previous version. {@code null}: one row per
   *                  content, every version kept. Set by the connector type from the source's declared key.
   * @param file      the file each chunk comes from, for a source that is a folder of them (#2856): the table then says the
   *                  most recent file of each row. {@code null} for any other source.
   */
  public record Table(
      String schema,
      String name,
      boolean autoSchema,
      OnConflict onConflict,
      List<Index> indexes,
      boolean marksSeen,
      List<String> key,
      Supplier<SourceFile> file
  ) {
    public Table {
      // A key upserts on it: no other conflict rule applies, and none may be read as one.
      if (key != null && onConflict != OnConflict.SKIP) {
        throw new IllegalArgumentException("a keyed table upserts on its key; on-conflict " + onConflict + " does not apply");
      }
      // whoever builds it (#2893): a door refuses the name first, and a connector stored before it did, or through another
      // one, was created under the cut name and never found again
      SqlIdentifiers.cut(name).ifPresent(why -> {
        throw new ConfigValidationException("the hub table " + schema + "." + name + " " + why + " — give it a shorter name");
      });
    }

    public Table(String schema, String name, boolean autoSchema, OnConflict onConflict, List<Index> indexes) {
      this(schema, name, autoSchema, onConflict, indexes, false, null);
    }

    public Table(String schema, String name, boolean autoSchema, OnConflict onConflict, List<Index> indexes,
                 boolean marksSeen, List<String> key) {
      this(schema, name, autoSchema, onConflict, indexes, marksSeen, key, null);
    }

    public Table(String schema, String name, boolean autoSchema, OnConflict onConflict, List<Index> indexes,
                 boolean marksSeen) {
      this(schema, name, autoSchema, onConflict, indexes, marksSeen, null);
    }
  }

  public record Jpa(String entity) {}

  public record Index(List<String> columns, boolean unique) {}

  public enum OnConflict { SKIP, UPDATE, ERROR }

  /**
   * Hybrid JSONB write target: promoted typed columns + raw JSONB payload,
   * stored in a tenant-isolated Postgres table managed by {@link io.lumnik.hub.connector.mapping.writer.HybridJsonbWriter}.
   *
   * @param table         Fully-qualified target table, e.g. {@code ext.stripe_charges}
   * @param uniqueKeyPath JsonPath to extract the external idempotency key from each item; {@code null}: its content
   * @param promote       Columns to extract and store in typed Postgres columns
   * @param endpointId    REST endpoint lineage (stored in each row)
   */
  public record HybridJsonb(
      String table,
      String uniqueKeyPath,
      List<HybridJsonbSpec.PromotedColumn> promote,
      UUID endpointId,
      Optional<HybridJsonbSpec.Transform> uniqueKeyTransform
  ) {
    public HybridJsonb(String table, String uniqueKeyPath, List<HybridJsonbSpec.PromotedColumn> promote, UUID endpointId) {
      this(table, uniqueKeyPath, promote, endpointId, Optional.empty());
    }
  }

  public static MappingTarget jpaOnly(String entity) {
    return new MappingTarget(null, null, new Jpa(entity), null);
  }
}

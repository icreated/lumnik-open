package io.lumnik.hub.testsupport;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.Arc;

import java.sql.Types;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An Entity every tenant reads, as one applied from the hub's own tenant is (#2050). A test proving that rows stay with
 * their tenant reads one definition from two tenants: it applies the Entity as a tenant whose sources it can read, then
 * shares it here.
 */
public final class SharedEntities {

  /** An Entity manifest's top-level name. */
  private static final Pattern NAME = Pattern.compile("(?m)^name:\\s*(\\S+)\\s*$");

  private SharedEntities() {
  }

  /**
   * Stores the Entity of this manifest and gives it to this node, without compiling its view. One put in the registry alone is
   * gone at the next reading of the table, whoever asks for it: an Entity another test misses, or a search worker. Its view is
   * of no earlier form, so {@code StoredViewUpgrade} never compiles one over what the test wrote by hand.
   *
   * @param owner the tenant it belongs to, {@code null} when shared
   */
  public static EntityManifest store(String yaml, Long owner) {
    EntityManifest m = new EntityManifestParser().parse(yaml);
    Jdbc.update(admin(), "SharedEntities.store", "INSERT INTO connector.entity_manifest (name, yaml_text, scopes, "
        + "owner_tenant_id, view_form, view_form_at, updated_at) VALUES (?, ?, ?, ?, " + Integer.MAX_VALUE + ", now(), now()) "
        + "ON CONFLICT (name) DO UPDATE SET yaml_text = EXCLUDED.yaml_text, scopes = EXCLUDED.scopes, "
        + "owner_tenant_id = EXCLUDED.owner_tenant_id, view_form = EXCLUDED.view_form, view_form_at = now(), updated_at = now()", ps -> {
          ps.setString(1, m.name().toLowerCase(Locale.ROOT));
          ps.setString(2, yaml);
          ps.setArray(3, ps.getConnection().createArrayOf("text", m.scopes().toArray()));
          ps.setObject(4, owner, Types.BIGINT);
        });
    registry().put(m, owner);
    return m;
  }

  /** Takes away the Entities a test stored: their tables go with it, and the registry is the whole run's. */
  public static void remove(String... names) {
    for (String name : names) {
      Jdbc.update(admin(), "SharedEntities.remove", "DELETE FROM connector.entity_manifest WHERE name = ?",
          ps -> ps.setString(1, name.toLowerCase(Locale.ROOT)));
      registry().remove(name);
    }
  }

  /** {@link #share} the Entity this manifest names; nothing when it names none (a refused manifest). */
  public static void shareApplied(String manifest) {
    Matcher m = NAME.matcher(manifest);
    if (m.find()) share(m.group(1));
  }

  /** Makes the stored Entity {@code name} shared, in the table and in this node's registry. */
  public static void share(String name) {
    Jdbc.update(admin(), "SharedEntities.share", "UPDATE connector.entity_manifest SET owner_tenant_id = NULL WHERE name = ?",
        ps -> ps.setString(1, name.toLowerCase(Locale.ROOT)));
    EntityManifest m = registry().findReloadingIfMissingHubwide(name);
    if (m != null) registry().put(m, null);
  }

  private static AgroalDataSource admin() {
    return Arc.container().select(AgroalDataSource.class, new DataSource.DataSourceLiteral("admin")).get();
  }

  private static EntityRegistry registry() {
    return Arc.container().instance(EntityRegistry.class).get();
  }
}

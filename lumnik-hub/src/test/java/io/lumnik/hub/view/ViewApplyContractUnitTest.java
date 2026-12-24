package io.lumnik.hub.view;

import io.lumnik.common.security.RequiresPermission;
import io.lumnik.common.tenant.Caller;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.api.ScopeGuardedUpsert;
import io.lumnik.hub.ask.SchemaCardStore;
import io.lumnik.hub.audit.AuditRecorder;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Curated writes: apply = validate-then-upsert. A view that cannot render is not
 * saved — the same parser + card gate as render. Integrator door, scope-bound too.
 */
class ViewApplyContractUnitTest {

  private static final String GOOD = """
      apiVersion: apps.lumnik.io/v1
      kind: View
      metadata:
        name: Clients-Desk
      spec:
        scope: clients
        table: connector.v_customer
        title: "Clients"
        columns: [customer_code]
      """;

  static final class RecordingStore extends SavedViewStore {
    String name, scope, title, yaml;
    /** The grants the door carried into the write's own WHERE — null means an unscoped caller. */
    Set<String> callerScopes;
    /** Who already owns the name apply is about to write — empty means it is free. */
    String storedScope;
    @Override public ScopeGuardedUpsert upsert(long tenant, String name, String scope, String title, String yaml,
                                               Set<String> callerScopes) {
      this.name = name; this.scope = scope; this.title = title; this.yaml = yaml;
      this.callerScopes = callerScopes;
      return new ScopeGuardedUpsert.Applied();
    }
    @Override public Optional<String> findScope(long tenant, String name) { return Optional.ofNullable(storedScope); }
  }

  private final SchemaCardStore emptyCards = new SchemaCardStore() {
    @Override public Optional<SchemaCard> load(long tenantId, String scope) { return Optional.empty(); }
  };

  private final Caller integrator = callerHolding("lm_integrator", "lm_user");

  private static Caller callerHolding(String... roles) {
    return new Caller(1L, null, Set.of(roles));
  }

  @Test
  void door_contract_integrator_and_own_path() {
    Path p = ViewApplyResource.class.getAnnotation(Path.class);
    assertThat(p.value()).isEqualTo("/api/views/apply");
    RequiresPermission perm = ViewApplyResource.class.getAnnotation(RequiresPermission.class);
    assertThat(perm.value()).containsExactly("lm_integrator");
  }

  @Test
  void invalid_yaml_is_400_and_nothing_saved() {
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    // Thrown since #1293 (ApiErrors.orBadRequest); JAX-RS serves the attached response.
    assertThatThrownBy(() -> integrator.call(() -> res.apply("kind: Nonsense")))
        .isInstanceOfSatisfying(WebApplicationException.class,
            e -> assertThat(e.getResponse().getStatus()).isEqualTo(400));
    assertThat(store.name).isNull();
  }

  /**
   * C3: an undeclared key used to no-op in silence — a misspelled {@code titel:} was accepted,
   * saved, and the title simply never appeared. The curated door refuses it and names it. The
   * refusal lands BEFORE the card lookup, so it is reachable without a SchemaCard.
   */
  @Test
  void an_unknown_key_is_400_named_and_nothing_saved() throws Exception {
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.cards = emptyCards;

    Response r = integrator.call(() -> res.apply(GOOD.replace("title: \"Clients\"", "titel: \"Clients\"")));

    assertThat(r.getStatus()).isEqualTo(400);
    assertThat(r.getEntity().toString())
        .as("the refusal must name the offending key, not just refuse")
        .contains("spec.titel");
    assertThat(r.getEntity().toString())
        .as("and it must name apiVersion as accepted — a teaching message that omits an "
            + "honored key is the same lie by omission this PR refuses in the YAML")
        .contains("apiVersion");
    assertThat(store.name).isNull();
  }

  static final class RecordingAudit extends AuditRecorder {
    String entityType, entityKey, operation;
    Map<String, Object> snapshot;
    @Override public void record(String entityType, String entityKey, String operation, Map<String, Object> snapshot) {
      this.entityType = entityType; this.entityKey = entityKey; this.operation = operation; this.snapshot = snapshot;
    }
  }

  private static final SchemaCardStore CLIENTS_CARD = new SchemaCardStore() {
    @Override public Optional<SchemaCard> load(long tenantId, String scope) {
      return Optional.of(new SchemaCard("clients", List.of(
          new SchemaCard.Table("connector.v_customer", "Clients", List.of(
              new SchemaCard.Column("customer_code", "text", "Code client"))))));
    }
  };

  @Test
  void a_successful_apply_is_recorded_in_the_audit_trail() throws Exception {
    // Audit P4: 'who changed which scope's screen when' was unrecoverable — SavedViewStore
    // upserts through raw JDBC, outside every Hibernate listener, and nothing recorded the
    // apply. The recorder must capture actor-attributable facts: name, scope, manifest hash.
    RecordingStore store = new RecordingStore();
    RecordingAudit audit = new RecordingAudit();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.cards = CLIENTS_CARD;
    res.audit = audit;

    Response r = integrator.call(() -> res.apply(GOOD));

    assertThat(r.getStatus()).isEqualTo(200);
    assertThat(audit.entityType).as("the apply must be audited").isEqualTo("SavedView");
    assertThat(audit.entityKey).isEqualTo("clients-desk");
    assertThat(audit.operation).isEqualTo("APPLY");
    assertThat(audit.snapshot).containsEntry("scope", "clients")
        .containsKey("manifest_sha256");
  }

  @Test
  void the_shipped_apiVersion_envelope_is_still_accepted() throws Exception {
    // GOOD already carries `apiVersion: apps.lumnik.io/v1` — the house envelope the parser ignores.
    // If closing the root block ever refuses it, every manifest the project ships stops applying.
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.cards = emptyCards;

    Response r = integrator.call(() -> res.apply(GOOD));

    assertThat(r.getStatus()).as("404 = it got past the key check to the card lookup").isEqualTo(404);
  }

  @Test
  void unknown_scope_card_is_404_and_nothing_saved() throws Exception {
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.cards = emptyCards;
    Response r = integrator.call(() -> res.apply(GOOD));
    assertThat(r.getStatus()).isEqualTo(404);
    assertThat(store.name).isNull();
  }

  @Test
  void bound_integrator_foreign_scope_is_403() throws Exception {
    Caller caller = callerHolding("lm_integrator", "lm_user", "scope:stock");
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    Response r = caller.call(() -> res.apply(GOOD));
    assertThat(r.getStatus()).isEqualTo(403);
    assertThat(((Map<String,Object>) r.getEntity()).get("error")).isEqualTo("scope not granted");
    assertThat(store.name).isNull();
  }

  @Test
  void unsafe_name_is_400_and_nothing_saved() throws Exception {
    // the name becomes a URL path segment in GET /api/views/{name} — a slash or space
    // would save a row that can never be fetched. Refuse loudly at the door.
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    Response r = integrator.call(() -> res.apply(GOOD.replace("name: Clients-Desk", "name: \"clients/desk\"")));
    assertThat(r.getStatus()).isEqualTo(400);
    assertThat(store.name).isNull();
  }

  @Test
  void reserved_name_is_400_and_nothing_saved() throws Exception {
    // apply/render/detail/generate are sibling endpoint literals under /api/views —
    // a view named 'apply' would list but never fetch (routing shadows the template).
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    Response r = integrator.call(() -> res.apply(GOOD.replace("name: Clients-Desk", "name: Apply")));
    assertThat(r.getStatus()).isEqualTo(400);
    assertThat(store.name).isNull();
  }

  @Test
  void valid_view_upserts_lowercased_with_resolved_title() throws Exception {
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.audit = new RecordingAudit();
    res.cards = new SchemaCardStore() {
      @Override public Optional<SchemaCard> load(long tenantId, String scope) {
        return Optional.of(new SchemaCard(scope, List.of(new SchemaCard.Table(
            "connector.v_customer", "v_customer",
            List.of(new SchemaCard.Column("customer_code", "text", "Code client", null, null, null))))));
      }
    };
    Response r = integrator.call(() -> res.apply(GOOD));
    assertThat(r.getStatus()).isEqualTo(200);
    assertThat(store.name).isEqualTo("clients-desk");       // lowercased, entity_manifest rule
    assertThat(store.scope).isEqualTo("clients");
    assertThat(store.title).isEqualTo("Clients");
    assertThat(store.yaml).isEqualTo(GOOD);
    assertThat(store.callerScopes)
        .as("no scope: role — null is what the store reads as 'unscoped, every scope'")
        .isNull();
    assertThat(((Map<String,Object>) r.getEntity())).containsEntry("name", "clients-desk");
  }

  @Test
  void a_bound_integrator_carries_its_grants_into_the_write() throws Exception {
    // The door passes ScopeGrants.granted() to the store, and the store puts it in the write's own
    // WHERE (#582). Nothing else pins that wiring: the store ITs call upsert directly, so a door
    // that regressed to passing null would disarm the guard for every bound caller and stay green.
    Caller caller = callerHolding("lm_integrator", "lm_user", "scope:clients");
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.audit = new RecordingAudit();
    res.cards = new SchemaCardStore() {
      @Override public Optional<SchemaCard> load(long tenantId, String scope) {
        return Optional.of(new SchemaCard(scope, List.of(new SchemaCard.Table(
            "connector.v_customer", "v_customer",
            List.of(new SchemaCard.Column("customer_code", "text", "Code client", null, null, null))))));
      }
    };

    assertThat(caller.call(() -> res.apply(GOOD)).getStatus()).isEqualTo(200);
    assertThat(store.callerScopes).containsExactly("clients");
  }

  // ---- the STORED scope: an apply may not re-home what the caller does not hold (#509) ----

  @Test
  void apply_may_not_rehome_a_view_that_lives_in_a_scope_the_caller_does_not_hold() {
    // Holding magasin passes the incoming check. `clients-desk` is taken by clients, and
    // SavedViewStore.upsert conflicts on (name) setting scope = EXCLUDED.scope: the clients desk
    // would become a magasin view, and the scope that owned it would stop seeing its own screen.
    Caller caller = callerHolding("lm_integrator", "scope:magasin");
    RecordingStore store = new RecordingStore();
    store.storedScope = "clients";
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.cards = emptyCards;

    // The boundary THROWS rather than handing back a refusal a door could drop; JAX-RS serves the
    // attached response, so the wire is the same 403 (ApplyScopeBoundary's javadoc names where that
    // last claim is measured).
    assertThatThrownBy(() -> caller.call(() -> res.apply(GOOD.replace("scope: clients", "scope: magasin"))))
        .isInstanceOfSatisfying(WebApplicationException.class, e -> {
          assertThat(e.getResponse().getStatus()).isEqualTo(403);
          assertThat(((Map<?, ?>) e.getResponse().getEntity()).get("error")).isEqualTo("scope not granted");
        });
    assertThat(store.name).as("nothing was written").isNull();
  }

  @Test
  void apply_updates_a_view_of_a_scope_the_caller_does_hold() throws Exception {
    Caller caller = callerHolding("lm_integrator", "scope:clients");
    RecordingStore store = new RecordingStore();
    store.storedScope = "clients";
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.cards = emptyCards;

    assertThat(caller.call(() -> res.apply(GOOD)).getStatus())
        .as("its own view: past both gates, then the honest no-schema").isEqualTo(404);
  }

  @Test
  void apply_of_a_free_name_is_not_refused() throws Exception {
    Caller caller = callerHolding("lm_integrator", "scope:magasin");
    RecordingStore store = new RecordingStore();   // storedScope stays null: the name is free
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.cards = emptyCards;

    assertThat(caller.call(() -> res.apply(GOOD.replace("scope: clients", "scope: magasin"))).getStatus())
        .as("nothing is stored under this name — creating it is not re-homing").isEqualTo(404);
  }

  @Test
  void an_unknown_key_refusal_body_matches_the_shared_helper_exactly() throws Exception {
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;
    res.cards = emptyCards;

    Response r = integrator.call(() -> res.apply(GOOD.replace("title: \"Clients\"", "titel: \"Clients\"")));

    assertThat(r.getStatus()).isEqualTo(400);
    assertThat(((Map<String, Object>) r.getEntity()).get("error")).isEqualTo(
        "unknown key(s) in the manifest: spec.titel — kind:View honors "
            + ViewManifestParser.honoredSurface());
  }

  @Test
  void a_reserved_name_refusal_body_matches_the_shared_helper_exactly() throws Exception {
    RecordingStore store = new RecordingStore();
    ViewApplyResource res = new ViewApplyResource();
    res.store = store;

    Response r = integrator.call(() -> res.apply(GOOD.replace("name: Clients-Desk", "name: Apply")));

    assertThat(r.getStatus()).isEqualTo(400);
    assertThat(((Map<String, Object>) r.getEntity()).get("error")).isEqualTo(
        "metadata.name must be a URL-safe slug ([a-z0-9_-], starting with a letter or digit) "
            + "and not one of " + ViewApplyResource.RESERVED_NAMES);
  }
}

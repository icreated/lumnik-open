package io.lumnik.hub.entity.resolution;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.mapping.writer.RunMutations;
import io.lumnik.hub.entity.EntityManifest;
import io.lumnik.hub.entity.EntityManifestParser;
import io.lumnik.hub.entity.EntityRegistry;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2857: a row that left its source leaves its place in the resolution. It holds no entity, is nobody's candidate and is
 * not to review; its history and its corrections stay, and it finds its entity again if it comes back.
 */
@QuarkusTest
class GoneRowResolutionIT {

  private static final String ERP = "t_gone2857_erp";
  private static final String CRM = "t_gone2857_crm";
  private static final String TYPE = "gone2857";
  private static final AtomicLong TENANTS = new AtomicLong(285_700);

  @Inject EntityResolutionPass pass;
  @Inject CascadeResolver resolver;
  @Inject EntityIdentityRepository identities;
  @Inject EntityRegistry registry;
  @Inject @DataSource("admin") AgroalDataSource adminDs;

  private final long tenant = TENANTS.getAndIncrement();

  @BeforeEach
  void setUp() {
    clean();
    for (String table : List.of(ERP, CRM)) {
      sql("CREATE TABLE connector." + table + " (id BIGSERIAL PRIMARY KEY, tenant_id bigint NOT NULL, _run_id uuid, "
          + "no text, email text)");
    }
    declare(ERP, CRM);
  }

  @AfterEach
  void clean() {
    registry.remove("Gone2857");
    for (String table : List.of(ERP, CRM)) sql("DROP TABLE IF EXISTS connector." + table);
    sql("DELETE FROM core.entity_assertion WHERE entity_type = '" + TYPE + "'");
    sql("DELETE FROM core.entity_identity WHERE entity_type = '" + TYPE + "'");
    sql("DELETE FROM connector.connector WHERE tenant_id = " + tenant);
  }

  /** The CRM deletes contact 9001 and creates it again as 9101: the same customer, in the one run that saw both. */
  @Test
  void a_row_created_in_the_place_of_another_joins_its_customer() {
    file(ERP, "C-001", "a@x");
    file(CRM, "9001", "a@x");
    UUID customer = entity(ERP, "C-001");
    assertThat(entity(CRM, "9001")).isEqualTo(customer);

    file(CRM, "9101", "a@x");

    assertThat(entity(CRM, "9101")).isEqualTo(customer);
    assertThat(state(CRM, "9001")).isEqualTo("gone");
    assertThat(outcomes(CRM, "9001")).as("its history stays, and ends").containsExactly("resolved", "gone");
    assertThat(ambiguous()).isEmpty();
  }

  /** The two seen by two runs: the new one was kept off the customer, and the freed place makes it a question to review. */
  @Test
  void a_row_kept_off_by_one_that_leaves_later_comes_to_review() {
    file(ERP, "C-001", "a@x");
    file(CRM, "9001", "a@x");
    file(CRM, "9001", "a@x", "9101", "a@x");
    assertThat(entity(CRM, "9101")).isNotEqualTo(entity(ERP, "C-001"));

    file(CRM, "9101", "a@x");

    assertThat(ambiguous()).containsExactly("9101");
    assertThat(state(ERP, "C-001")).as("the customer keeps its id").isEqualTo("resolved");
  }

  @Test
  void an_ambiguous_row_that_leaves_its_source_leaves_the_review() {
    file(ERP, "C-001", "a@x", "C-002", "a@x");
    file(CRM, "9001", "a@x");
    assertThat(ambiguous()).containsExactly("9001");

    file(CRM, "9002", "b@x");

    assertThat(ambiguous()).isEmpty();
  }

  /** The duplicate removed where it was made, in the ERP: the contact has one customer left, and joins it by itself. */
  @Test
  void a_duplicate_removed_from_its_source_ends_the_ambiguity() {
    file(ERP, "C-001", "a@x", "C-002", "a@x");
    file(CRM, "9001", "a@x");

    file(ERP, "C-001", "a@x");

    assertThat(ambiguous()).isEmpty();
    assertThat(entity(CRM, "9001")).isEqualTo(entity(ERP, "C-001"));
  }

  @Test
  void a_row_that_comes_back_finds_its_customer_again() {
    file(ERP, "C-001", "a@x", "C-002", "b@x");
    UUID one = entity(ERP, "C-001");
    UUID two = entity(ERP, "C-002");
    file(CRM, "9001", "a@x");

    file(ERP);
    assertThat(state(ERP, "C-001")).isEqualTo("gone");
    file(ERP, "C-001", "a@x", "C-002", "b@x");

    assertThat(entity(ERP, "C-001")).as("beside its contact, which stayed").isEqualTo(one);
    assertThat(entity(ERP, "C-002")).as("alone on its entity: the same id, not a new customer").isEqualTo(two);
    assertThat(ambiguous()).isEmpty();
  }

  /**
   * The rules keep their order for a row that comes back (#2934 review): the email it kept does not outweigh the external id
   * it changed, which names another customer now. What it finds is what it would have found had it never left.
   */
  @ParameterizedTest(name = "external id {0}, email {1}: {2}")
  @CsvSource({"X1, a@x, resolved", "X1, b@x, resolved", "X9, a@x, resolved", "X2, a@x, ambiguous", ", a@x, resolved"})
  void a_row_that_comes_back_is_decided_in_the_order_of_the_rules(String ext, String email, String state) {
    UUID one = decide(ERP, "C-001", "X1", "a@x").entityId();
    UUID two = decide(ERP, "C-002", "X2", "b@x").entityId();
    assertThat(two).isNotEqualTo(one);
    assertThat(decide(CRM, "9001", "X1", "a@x").entityId()).isEqualTo(one);
    assertThat(decide(CRM, "9002", "X1", "a@x").entityId()).as("kept off, as a second row of its source").isNotEqualTo(one);
    resolver.release(tenant, TYPE, null, c -> List.of(new EntityIdentityRepository.Address(CRM, "9001"),
        new EntityIdentityRepository.Address(CRM, "9002")));

    ResolutionResult back = decide(CRM, "9001", ext, email);

    assertThat(back.state().sqlValue()).isEqualTo(state);
    assertThat(back.entityId()).isEqualTo("resolved".equals(state) ? one : null);
  }

  private ResolutionResult decide(String source, String no, String ext, String email) {
    Map<String, String> fields = new LinkedHashMap<>(Map.of("email", email));
    if (ext != null) fields.put("ext", ext);
    return resolver.resolve(tenant, TYPE, source, no, List.of(rule("ext"), rule("email")), fields, null);
  }

  private static EntityManifest.CascadeRule rule(String field) {
    return new EntityManifest.CascadeRule(field, new EntityManifest.Exact(List.of(field), List.of()), null);
  }

  @Test
  void a_row_that_comes_back_to_a_place_taken_is_a_new_customer() {
    file(ERP, "C-001", "a@x");
    file(CRM, "9001", "a@x");
    file(CRM, "9101", "a@x");

    file(CRM, "9001", "a@x", "9101", "a@x");

    assertThat(entity(CRM, "9101")).isEqualTo(entity(ERP, "C-001"));
    assertThat(entity(CRM, "9001")).isNotNull().isNotEqualTo(entity(ERP, "C-001"));
  }

  /** The order rows come back in says nothing of them: C-002, first, finds P1 free of its source, and is not P1's. */
  @Test
  void two_duplicates_that_come_back_find_each_its_own_customer() {
    file(ERP, "C-001", "a@x", "C-002", "a@x");
    UUID one = entity(ERP, "C-001");
    UUID two = entity(ERP, "C-002");
    file(CRM, "9001", "z@x");
    sql("UPDATE core.entity_identity SET entity_id = '" + one + "' WHERE tenant_id = " + tenant + " AND source_id = '9001'");
    sql("UPDATE core.entity_identity_key k SET key_fingerprint = o.key_fingerprint FROM core.entity_identity_key o WHERE "
        + "k.tenant_id = " + tenant + " AND k.source_id = '9001' AND o.tenant_id = k.tenant_id AND o.source_id = 'C-001'");
    file(ERP);

    file(ERP, "C-002", "a@x", "C-001", "a@x");

    assertThat(entity(ERP, "C-002")).isEqualTo(two);
    assertThat(entity(ERP, "C-001")).isEqualTo(one);
  }

  /** Its place taken, then ambiguous as a new row: once the ambiguity ends it joins, the entity it had long ago forgotten. */
  @Test
  void a_row_whose_place_was_taken_is_a_new_row_for_good() {
    file(ERP, "C-001", "a@x", "C-005", "s@x", "C-006", "s@x");
    file(CRM, "9001", "a@x");
    file(CRM, "9101", "a@x");
    file(CRM, "9101", "a@x", "9001", "s@x");
    assertThat(ambiguous()).containsExactly("9001");

    file(ERP, "C-001", "a@x", "C-005", "s@x");

    assertThat(ambiguous()).isEmpty();
    assertThat(entity(CRM, "9001")).isEqualTo(entity(ERP, "C-005"));
  }

  /** The correction had moved C-001 onto the CRM row's entity, and is withdrawn while both are gone: whoever is back first. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void a_row_a_correction_took_off_an_entity_does_not_come_back_to_it(boolean movedRowFirst) {
    file(CRM, "9001", "other@x");
    UUID contact = entity(CRM, "9001");
    file(ERP, "C-001", "a@x");
    resolver.assertSame(tenant, TYPE, ref(ERP, "C-001"), ref(CRM, "9001"), "integrator", null);
    pass.runReplay(tenant, "Gone2857");
    assertThat(entity(ERP, "C-001")).isEqualTo(contact);
    file(ERP);
    file(CRM);
    resolver.assertDistinct(tenant, TYPE, ref(ERP, "C-001"), ref(CRM, "9001"), "integrator", null);

    if (movedRowFirst) file(ERP, "C-001", "a@x");
    file(CRM, "9001", "other@x");
    if (!movedRowFirst) file(ERP, "C-001", "a@x");

    assertThat(entity(CRM, "9001")).isEqualTo(contact);
    assertThat(entity(ERP, "C-001")).isNotNull().isNotEqualTo(contact);
  }

  /** A source moved to another table: the rows of the new one join the entities first, and the ids stay. */
  @Test
  void an_entity_moved_to_another_table_keeps_its_ids() {
    file(ERP, "C-001", "a@x");
    UUID customer = entity(ERP, "C-001");
    sql("INSERT INTO connector." + CRM + " (tenant_id, no, email) VALUES (" + tenant + ", 'C-001', 'a@x')");

    declare(CRM);
    pass.runReplay(tenant, "Gone2857");

    assertThat(entity(CRM, "C-001")).isEqualTo(customer);
    assertThat(state(ERP, "C-001")).isEqualTo("gone");
  }

  /** Read by a pass, removed before its turn: it takes no place, back or new. */
  @Test
  void a_row_removed_during_the_pass_takes_no_place() {
    file(CRM, "9001", "a@x");
    file(CRM);
    var cascade = registry.findReloadingIfMissing(tenant, "Gone2857").resolution().cascade();

    resolver.resolve(tenant, TYPE, CRM, "9001", cascade, Map.of("number", "9001", "email", "a@x"), null, c -> false);
    resolver.resolve(tenant, TYPE, CRM, "9002", cascade, Map.of("number", "9002", "email", "b@x"), null, c -> false);

    assertThat(state(CRM, "9001")).isEqualTo("gone");
    assertThat(state(CRM, "9002")).isNull();
  }

  /** A pass that stopped after it freed a place leaves the others to the next one that frees any. */
  @Test
  void a_decision_left_over_is_taken_by_a_later_pass() {
    file(ERP, "C-001", "a@x", "C-002", "a@x", "C-009", "n@x");
    file(CRM, "9001", "a@x");
    sql("DELETE FROM connector." + ERP + " WHERE tenant_id = " + tenant + " AND no = 'C-002'");
    resolver.release(tenant, TYPE, null, c -> List.of(new EntityIdentityRepository.Address(ERP, "C-002")));
    assertThat(ambiguous()).containsExactly("9001");

    file(ERP, "C-001", "a@x");

    assertThat(ambiguous()).isEmpty();
  }

  @Test
  void a_correction_outlives_the_absence_of_its_row() {
    file(ERP, "C-001", "a@x");
    file(CRM, "9001", "other@x");
    resolver.assertSame(tenant, TYPE, ref(ERP, "C-001"), ref(CRM, "9001"), "integrator", null);
    file(CRM, "9002", "z@x");
    assertThat(state(CRM, "9001")).isEqualTo("gone");

    file(CRM, "9001", "other@x", "9002", "z@x");
    pass.runReplay(tenant, "Gone2857");

    assertThat(entity(CRM, "9001")).isEqualTo(entity(ERP, "C-001"));
  }

  /** {@code lm entity resolve} looks at every source, and at the identities of one the entity no longer reads. */
  @Test
  void a_replay_releases_what_no_run_reported() {
    file(ERP, "C-001", "a@x");
    file(CRM, "9001", "a@x");
    sql("DELETE FROM connector." + ERP + " WHERE tenant_id = " + tenant);

    pass.runReplay(tenant, "Gone2857");
    assertThat(state(ERP, "C-001")).isEqualTo("gone");
    assertThat(state(CRM, "9001")).isEqualTo("resolved");

    declare(ERP);
    pass.runReplay(tenant, "Gone2857");
    assertThat(state(CRM, "9001")).as("the entity no longer reads the CRM").isEqualTo("gone");
  }

  /** Another tenant's row under the same number is not this tenant's: it keeps nobody's place. */
  @Test
  void only_the_tenants_own_rows_count() {
    file(CRM, "9001", "a@x");
    sql("INSERT INTO connector." + CRM + " (tenant_id, no, email) VALUES (" + (tenant + 500_000) + ", '9001', 'a@x')");

    file(CRM, "9002", "b@x");

    assertThat(state(CRM, "9001")).isEqualTo("gone");
  }

  private void declare(String... sources) {
    StringBuilder yaml = new StringBuilder("kind: Entity\nname: Gone2857\nsources:\n");
    for (String s : sources) yaml.append("  - table: ").append(s).append("\n    map: { no: number, email: email }\n");
    yaml.append("resolution:\n  identity:\n");
    for (String s : sources) yaml.append("    ").append(s).append(": number\n");
    yaml.append("  cascade:\n    - id: email\n      exact: { fields: [email] }\n");
    registry.put(new EntityManifestParser().parse(yaml.toString()), null);
  }

  /** A run that reads {@code table}'s file, the {@code (no, email)} pairs given: rows gone are removed, new ones inserted. */
  private void file(String table, String... pairs) {
    Map<String, String> rows = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) rows.put(pairs[i], pairs[i + 1]);
    UUID connector = Jdbc.queryOne(adminDs, "connector", "INSERT INTO connector.connector (tenant_id, name, type_id) VALUES (?, ?, "
        + "'hello-world') RETURNING id", ps -> { ps.setLong(1, tenant); ps.setString(2, "g-" + UUID.randomUUID()); },
        rs -> rs.getObject(1, UUID.class)).orElseThrow();
    UUID run = Jdbc.queryOne(adminDs, "run", "INSERT INTO connector.connector_run (tenant_id, connector_id, status, sync_mode, "
        + "triggered_by) VALUES (?, ?, 'Completed', 'Incremental', 'manual') RETURNING id",
        ps -> { ps.setLong(1, tenant); ps.setObject(2, connector); }, rs -> rs.getObject(1, UUID.class)).orElseThrow();
    int removed = Jdbc.update(adminDs, "removed", "DELETE FROM connector." + table + " WHERE tenant_id = ? AND no <> ALL (?)",
        ps -> { ps.setLong(1, tenant); Jdbc.textArray(ps, 2, List.copyOf(rows.keySet())); });
    rows.forEach((no, email) -> Jdbc.update(adminDs, "row", "INSERT INTO connector." + table + " (tenant_id, _run_id, no, email) "
        + "SELECT ?, ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM connector." + table + " WHERE tenant_id = ? AND no = ?)", ps -> {
          ps.setLong(1, tenant); ps.setObject(2, run); ps.setString(3, no); ps.setString(4, email);
          ps.setLong(5, tenant); ps.setString(6, no);
        }));
    Jdbc.transaction(adminDs, "ledger", (Jdbc.TxBody) c -> RunMutations.record(c, tenant, run, "connector", table, 1, removed));
    pass.resolveEntityIncremental(tenant, registry.findReloadingIfMissing(tenant, "Gone2857"), run,
        Set.of("connector." + table));
  }

  private String one(String column, String table, String no) {
    return Jdbc.queryOne(adminDs, "one", "SELECT " + column + "::text FROM core.entity_identity WHERE tenant_id = ? AND "
        + "entity_type = ? AND source = ? AND source_id = ?", ps -> {
          ps.setLong(1, tenant); ps.setString(2, TYPE); ps.setString(3, table); ps.setString(4, no);
        }, rs -> rs.getString(1)).orElse(null);
  }

  private String state(String table, String no) {
    return one("state", table, no);
  }

  private UUID entity(String table, String no) {
    String id = one("entity_id", table, no);
    return id == null ? null : UUID.fromString(id);
  }

  private UUID ref(String table, String no) {
    return UUID.fromString(one("identity_ref", table, no));
  }

  private List<String> outcomes(String table, String no) {
    return identities.inTransaction(c -> identities.evidenceHistory(c, tenant, TYPE, table, no)).stream()
        .map(e -> e.outcome().sqlValue()).toList();
  }

  private List<String> ambiguous() {
    return identities.inTransaction(c -> identities.listAmbiguous(c, tenant, TYPE, 100, 0)).stream()
        .map(EntityIdentityRepository.AmbiguousIdentity::sourceId).toList();
  }

  private void sql(String s) {
    Jdbc.update(adminDs, "GoneRowResolutionIT", s, ps -> { });
  }
}

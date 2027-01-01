package io.lumnik.hub.ask;

import io.lumnik.extraction.spi.ask.SchemaCard;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class DomainGuardTest {

  private final DomainGuard guard = new DomainGuard();

  private static SchemaCard cardWithSegment() {
    return new SchemaCard("clients", List.of(
        new SchemaCard.Table("connector.v_customer", "customer", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null,
                List.of("GOLD", "SILVER", "BRONZE"))),
            null)));
  }

  @Test
  void flags_out_of_domain_equality_with_actionable_message() {
    Optional<DomainGuard.Violation> v = guard.check(
        "SELECT count(*) FROM connector.v_customer WHERE segment = 'PLATINUM'", cardWithSegment());
    assertThat(v).isPresent();
    assertThat(v.get().column()).isEqualTo("segment");
    assertThat(v.get().value()).isEqualTo("PLATINUM");
    assertThat(v.get().message()).contains("not a declared value").contains("GOLD").contains("manifest");
  }

  /**
   * #1338: a code column whose sources are numbers is now typed as one, so the model writes {@code code = 4},
   * not {@code code = '4'}. The domain must still hold — read in canonical text, {@code 2.0} being {@code 2}.
   */
  @Test
  void a_number_outside_a_declared_domain_is_flagged_too() {
    SchemaCard card = new SchemaCard("ops", List.of(
        new SchemaCard.Table("connector.v_ticket", "ticket", List.of(
            new SchemaCard.Column("code", "bigint", "code", null, null, List.of("1", "2", "3"))),
            null)));
    Optional<DomainGuard.Violation> v = guard.check("SELECT count(*) FROM connector.v_ticket WHERE code = 4", card);
    assertThat(v).isPresent();
    assertThat(v.get().value()).isEqualTo("4");
    assertThat(guard.check("SELECT count(*) FROM connector.v_ticket WHERE code = 2.0", card)).isEmpty();
    assertThat(guard.check("SELECT count(*) FROM connector.v_ticket WHERE code IN (1, 3)", card)).isEmpty();
  }

  /**
   * #2204: a metric's class column carries its labels as the domain, and the card lists it in the table's across. A
   * wrong label is refused as a label, sent to the metric's across; an entity column keeps the entity's sentence.
   */
  @Test
  void a_class_label_outside_the_labels_is_refused_as_a_label() {
    SchemaCard card = new SchemaCard("desk", List.of(
        new SchemaCard.Table("metric.products_abc", "products", List.of(
            new SchemaCard.Column("code", "text", "code"),
            new SchemaCard.Column("abc_class", "text", "abc_class", null, null, List.of("A", "B", "C")),
            new SchemaCard.Column("abc_class_count", "bigint", "abc_class_count")),
            null, List.of(), true, List.of(), List.of(), List.of("abc_class", "abc_class_count")),
        new SchemaCard.Table("connector.v_customer", "customer", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("GOLD", "SILVER"))),
            null)));
    DomainGuard.Violation label = guard.check("SELECT code FROM metric.products_abc WHERE abc_class = 'a'", card).orElseThrow();
    assertThat(label.message()).isEqualTo(AskSentences.outOfDomainLabel(null, "abc_class", "a", List.of("A", "B", "C")));
    DomainGuard.Violation entity = guard.check("SELECT 1 FROM connector.v_customer WHERE segment = 'X'", card).orElseThrow();
    assertThat(entity.message()).isEqualTo(AskSentences.outOfDomainValue(null, "segment", "X", List.of("GOLD", "SILVER")));
  }

  /** #2204 review: an entity column that shares a class column's name and domain keeps the entity's sentence. */
  @Test
  void a_name_an_entity_also_carries_is_no_label() {
    SchemaCard card = new SchemaCard("desk", List.of(
        new SchemaCard.Table("metric.customers_abc", "customers", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("GOLD", "SILVER"))),
            null, List.of(), true, List.of(), List.of(), List.of("segment")),
        new SchemaCard.Table("connector.v_customer", "customer", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("GOLD", "SILVER"))),
            null)));
    DomainGuard.Violation v = guard.check("SELECT 1 FROM connector.v_customer WHERE segment = 'X'", card).orElseThrow();
    assertThat(v.message()).isEqualTo(AskSentences.outOfDomainValue(null, "segment", "X", List.of("GOLD", "SILVER")));
  }

  @Test
  void a_pattern_match_is_not_an_equality_so_no_domain_applies() {
    assertThat(guard.check("SELECT 1 FROM connector.v_customer WHERE segment ILIKE '%plat%'", cardWithSegment())).isEmpty();
  }

  @Test
  void message_escapes_a_quote_in_the_value() {
    DomainGuard.Violation v = new DomainGuard.Violation("segment", "O'X", List.of("GOLD"), false);
    assertThat(v.message()).contains("'O''X'"); // SQL-style escaped — unambiguous, copy-pasteable
  }

  @Test
  void allows_in_domain_value() {
    assertThat(guard.check(
        "SELECT count(*) FROM connector.v_customer WHERE segment = 'GOLD'", cardWithSegment())).isEmpty();
  }

  @Test
  void flags_out_of_domain_inside_in_list() {
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE segment IN ('GOLD','PLATINUM')", cardWithSegment()))
        .isPresent();
  }

  @Test
  void allows_in_list_all_in_domain() {
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE segment IN ('GOLD','SILVER')", cardWithSegment())).isEmpty();
  }

  @Test
  void column_without_declared_values_is_never_flagged() {
    SchemaCard card = new SchemaCard("s", List.of(
        new SchemaCard.Table("connector.v_customer", "customer", List.of(
            new SchemaCard.Column("city", "text", "city")))));
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE city = 'Atlantis'", card)).isEmpty();
  }

  @Test
  void does_not_over_block_when_domain_column_name_is_inside_another_literal() {
    // A filter on a non-domain column whose VALUE text contains "segment = 'PLATINUM'". segment is
    // never actually filtered — refusing here would block a legitimate query (the worst outcome).
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE name = 'segment = ''PLATINUM'''", cardWithSegment()))
        .isEmpty();
  }

  @Test
  void handles_escaped_quote_in_the_literal_value() {
    Optional<DomainGuard.Violation> v = guard.check(
        "SELECT * FROM connector.v_customer WHERE segment = 'O''X'", cardWithSegment());
    assertThat(v).isPresent();
    assertThat(v.get().value()).isEqualTo("O'X"); // unescaped, exact
  }

  @Test
  void fails_open_on_non_clean_in_list_containing_a_function() {
    // Not a clean `col IN ('a','b')` list — a function nests inside the parens. Do not over-block.
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE segment IN ('GOLD', upper('PLATINUM'))", cardWithSegment()))
        .isEmpty();
  }

  /**
   * This test used to assert the opposite, and the javadoc gave the reason: "quoted-identifier filters
   * are deliberately not inspected — the SchemaCard advertises bare names". The card now advertises
   * QUOTED names, because that is the only form a model can copy for a column called
   * {@code c_bpartner.id} or {@code Partner Name}. So the sentence stopped being true, and with it the
   * fail-open stopped being a miss and became a hole: the guard that exists to stop "0 rows phrased as
   * a confident none" would no longer see the filters the model writes. A quoted identifier resolves to
   * the same column in Postgres, and both guards already fold case, so the honest move is to inspect it.
   */
  @Test
  void inspectsAQuotedIdentifier_becauseTheCardNowAdvertisesQuotedNames() {
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE \"segment\" = 'PLATINUM'", cardWithSegment()))
        .as("the model quotes what the card shows quoted; a guard blind to that is a wish")
        .isPresent();
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE \"segment\" IN ('PLATINUM')", cardWithSegment()))
        .isPresent();
  }

  /** A quoted name that merely CONTAINS the domain column's name is a different column: no domain. */
  @Test
  void aQuotedNameThatOnlyContainsTheColumnNameCarriesNoDomain() {
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE \"segment value\" = 'PLATINUM'", cardWithSegment()))
        .isEmpty();
  }

  @Test
  void fails_open_when_a_column_name_has_divergent_domains_across_tables() {
    // Two tables both declare `segment` with DIFFERENT domains. A bare `segment` can't be resolved to
    // a table without parsing FROM/aliases, so the guard must NOT enforce either (no over-block).
    SchemaCard card = new SchemaCard("clients", List.of(
        new SchemaCard.Table("connector.v_a", "a", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("GOLD", "SILVER"))), null),
        new SchemaCard.Table("connector.v_b", "b", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("BRONZE", "PLATINUM"))), null)));
    assertThat(guard.check("SELECT * FROM connector.v_a WHERE segment = 'GOLD'", card)).isEmpty();
  }

  @Test
  void still_enforces_when_a_name_has_one_identical_domain_across_tables() {
    SchemaCard card = new SchemaCard("clients", List.of(
        new SchemaCard.Table("connector.v_a", "a", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("GOLD", "SILVER"))), null),
        new SchemaCard.Table("connector.v_b", "b", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("GOLD", "SILVER"))), null)));
    assertThat(guard.check("SELECT * FROM connector.v_a WHERE segment = 'PLATINUM'", card)).isPresent();
  }

  /**
   * #2883: the demo desk: the Entity declares the values of segment, and a source table of the same scope has a column of
   * that name without any. A query that reads the Entity alone is judged on the Entity's.
   */
  @Test
  void the_table_the_query_reads_gives_the_values() {
    SchemaCard card = new SchemaCard("desk", List.of(
        new SchemaCard.Table("connector.v_acmecustomer", "AcmeCustomer", List.of(
            new SchemaCard.Column("segment", "text", "segment", null, null, List.of("GOLD", "SILVER", "BRONZE")))),
        new SchemaCard.Table("connector.t_acme_desk_erp", "erp", List.of(new SchemaCard.Column("segment", "text", "segment")))));
    String entity = "SELECT COUNT(*) FROM connector.v_acmecustomer ";
    for (String where : List.of("WHERE segment = 'PLATINUM'", "WHERE \"segment\" <> 'PLATINUM'",
        "WHERE segment IN ('GOLD','PLATINUM')", "WHERE segment IS DISTINCT FROM 'PLATINUM'", "c WHERE c.segment = 'PLATINUM'",
        "WHERE v_acmecustomer.segment = 'PLATINUM'"))
      assertThat(guard.check(entity + where, card)).as(where).map(DomainGuard.Violation::value).contains("PLATINUM");
    assertThat(guard.check(entity + "WHERE segment = 'GOLD'", card)).isEmpty();
    assertThat(guard.check("SELECT COUNT(*) FROM connector.t_acme_desk_erp WHERE segment = 'PLATINUM'", card))
        .as("the source table declares no value").isEmpty();
    assertThat(guard.check(entity + "v JOIN connector.t_acme_desk_erp e ON e.code = v.code WHERE segment = 'PLATINUM'", card))
        .as("two tables read, two answers").isEmpty();
  }

  @Test
  void fails_open_on_function_wrapped_column() {
    // lower(segment) = 'platinum' is ambiguous — we must NOT block it (better to miss than over-block).
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE lower(segment) = 'platinum'", cardWithSegment())).isEmpty();
  }

  @Test
  void does_not_overflow_the_stack_on_a_huge_string_literal() {
    // The literal-masking regex must consume a long value without per-character recursion in the engine
    // (S5998): the old `'((?:[^']|'')*)'` recursed once per char and overflowed the stack on big inputs.
    String huge = "x".repeat(200_000);
    assertThat(guard.check(
        "SELECT * FROM connector.v_customer WHERE segment = '" + huge + "'", cardWithSegment())).isPresent();
  }
}

package io.lumnik.hub.connector.mapping.writer;

import io.lumnik.hub.connector.mapping.spec.MappingTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #2131: PostgreSQL keeps 63 bytes of a name, so a declared index name is fitted in bytes, not characters. */
class DeclaredIndexNameTest {

  private static final MappingTarget.Table SUD = new MappingTarget.Table(
      "connector", "t_scenario_legacy_sud_a", true, MappingTarget.OnConflict.SKIP, List.of());
  private static final List<String> ACCENTED = List.of("Libellé", "Désignation", "Référence");

  @Test
  void two_tenants_of_an_accented_unique_index_get_two_names_within_63_bytes() {
    String one = DynamicTableWriter.declaredIndexName(SUD, ACCENTED, 1L);
    String eleven = DynamicTableWriter.declaredIndexName(SUD, ACCENTED, 11L);

    assertThat(bytes(one)).isLessThanOrEqualTo(63);
    assertThat(bytes(eleven)).isLessThanOrEqualTo(63);
    assertThat(one).endsWith("_1").isNotEqualTo(eleven);
    assertThat(eleven).endsWith("_11");
  }

  @Test
  void two_plain_indexes_sharing_their_first_63_bytes_get_two_names() {
    String a = DynamicTableWriter.plainIndexName(SUD, List.of("Libellé", "Désignation", "Référence_aa"));
    String b = DynamicTableWriter.plainIndexName(SUD, List.of("Libellé", "Désignation", "Référence_bb"));

    assertThat(bytes(a)).isLessThanOrEqualTo(63);
    assertThat(a).isNotEqualTo(b);
  }

  @Test
  void a_short_plain_name_is_kept_as_it_was() {
    assertThat(DynamicTableWriter.plainIndexName(SUD, List.of("code"))).isEqualTo("t_scenario_legacy_sud_a_idx_code");
  }

  /**
   * A cut never splits a character: 63 bytes less "_12" and "_" + 12 hex digits leave 47 bytes for the base, which
   * hold 23 two-byte letters, not 23 and a half.
   */
  @ParameterizedTest
  @ValueSource(ints = {40, 44, 48})
  void a_cut_name_ends_on_a_character(int length) {
    String name = SourceKeyIndex.fitted("é".repeat(length), "_12");

    assertThat(name).matches("é{23}_[0-9a-f]{12}_12");
    assertThat(bytes(name)).isEqualTo(62);
  }

  private static int bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }
}

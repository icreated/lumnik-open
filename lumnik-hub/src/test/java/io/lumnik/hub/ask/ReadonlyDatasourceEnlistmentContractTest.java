package io.lumnik.hub.ask;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No profile takes the {@code readonly} datasource, nor {@code ask}, out of the JTA transaction.
 *
 * <p>{@link io.lumnik.hub.sql.TenantRlsScope} names the tenant and empties the {@code search_path} with {@code SET LOCAL},
 * which lasts as long as the transaction: on a connection that does not follow it, each statement commits alone and the read
 * names no tenant. It happened for a day, in every profile (2026-08-11). Under {@code %test} it lasted until #2980: a reader
 * that had failed there asked its next question on a connection of its own, and in production on the one it had just
 * aborted.
 */
class ReadonlyDatasourceEnlistmentContractTest {

  @Test
  void noProfileDeclaresIt() throws Exception {
    List<String> declared = Files.readAllLines(Path.of("src/main/resources/application.properties")).stream().map(String::strip)
        .filter(l -> l.matches("(%[^.]+\\.)?quarkus\\.datasource\\.\"(readonly|ask)\"\\.jdbc\\.transactions\\s*[=:].*")).toList();
    assertThat(declared).isEmpty();
  }
}

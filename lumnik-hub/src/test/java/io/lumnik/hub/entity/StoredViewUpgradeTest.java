package io.lumnik.hub.entity;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/** #2789: which failures of the upgrade are the definition's own, and are not tried again before the next start. */
class StoredViewUpgradeTest {

  @ParameterizedTest
  @CsvSource({"42P01, true", "42703, true", "22P02, true", "0A000, true", "55P03, false", "40P01, false", "57014, false",
      "57P01, false", "53300, false", "08006, false", ", false"})
  void aDatabaseFailureIsTheDefinitionsOnlyWhenItSaysSo(String state, boolean own) {
    assertThat(StoredViewUpgrade.itsOwn(new IllegalStateException("wrapped", new SQLException("x", state)))).isEqualTo(own);
  }

  @Test
  void aRefusalOfTheHubsIsTheDefinitions() {
    assertThat(StoredViewUpgrade.itsOwn(new IllegalStateException("its view has other columns"))).isTrue();
    assertThat(StoredViewUpgrade.itsOwn(new IllegalArgumentException("kind must be 'Entity'"))).isTrue();
  }
}

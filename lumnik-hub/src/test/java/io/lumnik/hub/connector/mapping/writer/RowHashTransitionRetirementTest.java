package io.lumnik.hub.connector.mapping.writer;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * #2604, decided with Sergey: the row-hash compatibility transition (#2552's form 1, keyless probe and {@code moved()}
 * routing) exists in no release from v1.25 on. This test is the fuse: it reads the versions {@code CHANGELOG.md}
 * records and fails once one is 1.25.0 or later. It names {@link RowHasher#hashFormOne}, so it goes with the
 * transition, and leaves nothing behind.
 */
class RowHashTransitionRetirementTest {

  private static final String RETIRE = "v1.25 retires the row-hash compatibility transition: implement #2604";

  // A release's heading: "## v1.22.0 — 2026-12-18". "## Unreleased" and anything else is not one.
  private static final Pattern RELEASE = Pattern.compile("^## v(\\d+)\\.(\\d+)\\.\\d+\\b");

  @Test
  void no_release_from_v1_25_on_carries_the_transition() throws IOException {
    // The marker: the transition is here, form 1 and all. #2604 removes it, and this test with it.
    assertThat(RowHasher.hashFormOne(Map.of())).isNotBlank();
    if (retires(Files.readAllLines(Path.of("../CHANGELOG.md")))) fail(RETIRE);
  }

  @Test
  void the_fuse_reads_release_headings_only() {
    assertThat(retires(List.of("# Changelog", "## Unreleased", "## v1.24.9 — 2027-03-01", "## v1.23.0"))).isFalse();
    assertThat(retires(List.of("## v1.25.0 — 2027-04-01"))).isTrue();
    assertThat(retires(List.of("## v2.0.0"))).isTrue();
    assertThat(retires(List.of("Mentions v1.25.0 in a line", "### v1.25.0 is a sub-heading"))).isFalse();
  }

  /** Whether one of {@code changelog}'s release headings is v1.25.0 or later. */
  static boolean retires(List<String> changelog) {
    for (String line : changelog) {
      Matcher m = RELEASE.matcher(line);
      if (!m.find()) continue;
      int major = Integer.parseInt(m.group(1));
      int minor = Integer.parseInt(m.group(2));
      if (major > 1 || (major == 1 && minor >= 25)) return true;
    }
    return false;
  }
}

package io.lumnik.hub.export.run;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;

class ArtifactNameTest {

  static final Instant AT = Instant.parse("2026-09-24T04:05:06Z");

  @Test
  void dateToken() {
    assertThat(ArtifactName.resolve("customers-${date}.csv", AT)).isEqualTo("customers-2026-09-24.csv");
  }

  @Test
  void timestampToken() {
    assertThat(ArtifactName.resolve("c-${timestamp}.csv", AT)).isEqualTo("c-20260924T040506Z.csv");
  }

  @Test
  void bothTokens() {
    assertThat(ArtifactName.resolve("${date}/c-${timestamp}.csv", AT))
        .isEqualTo("2026-09-24/c-20260924T040506Z.csv");
  }

  @Test
  void noTokenIsVerbatim() {
    assertThat(ArtifactName.resolve("customers.csv", AT)).isEqualTo("customers.csv");
  }

  @Test
  void utcAroundMidnight() {
    Instant late = Instant.parse("2026-09-24T23:59:59Z");
    Instant early = Instant.parse("2026-09-25T00:00:00Z");
    assertThat(ArtifactName.resolve("${date}", late)).isEqualTo("2026-09-24");
    assertThat(ArtifactName.resolve("${date}", early)).isEqualTo("2026-09-25");
    assertThat(ArtifactName.resolve("${timestamp}", early)).isEqualTo("20260925T000000Z");
  }

  @Test
  void anUnknownTokenIsABug() {
    assertThatThrownBy(() -> ArtifactName.resolve("${user}.csv", AT))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void everyTokenTheRuleAcceptsResolves() {
    for (String token : ArtifactName.TOKENS) {
      String template = "c-${" + token + "}.csv";
      assertThat(ArtifactName.problem(template)).isEmpty();
      assertThat(ArtifactName.resolve(template, AT)).doesNotContain("${");
    }
  }

  @Test
  void theRuleRefusesUnknownAndUnterminatedTokens() {
    assertThat(ArtifactName.problem("${user}.csv")).contains("unrecognized substitution token"
        + " '${user}' — only ${date} and ${timestamp} are supported");
    assertThat(ArtifactName.problem("c-${date.csv")).contains("unterminated '${' — only"
        + " ${date} and ${timestamp} are supported substitution tokens");
    assertThat(ArtifactName.problem("plain.csv")).isEmpty();
  }

  // ── #2233: the subject tokens of an Export on a Workflow entry ──────────────────────────────

  @Test
  void aKeyIsEncodedAsOneSafeSegment() {
    assertThat(ArtifactName.encodeKey("WH/OUT/00042")).isEqualTo("WH%2FOUT%2F00042");
    assertThat(ArtifactName.encodeKey("a.b c%")).isEqualTo("a%2Eb%20c%25");
    assertThat(ArtifactName.encodeKey("\u00e9")).isEqualTo("%C3%A9");
    assertThat(ArtifactName.encodeKey("A-z_9")).isEqualTo("A-z_9");
    assertThat(ArtifactName.encodeKey("..\\x\n")).isEqualTo("%2E%2E%5Cx%0A");
  }

  @Test
  void anEntryResolvesItsDocumentAndItsSequence() {
    RunCause entered = new RunCause.Entered(5, "WH/OUT/1", 2, AT);
    assertThat(ArtifactName.resolve("/in/loading-${doc_key}-${entry_seq}-${date}.csv", AT, entered))
        .isEqualTo("/in/loading-WH%2FOUT%2F1-2-2026-09-24.csv");
  }

  @Test
  void aSubjectTokenWithoutAnEntryIsABug() {
    assertThatThrownBy(() -> ArtifactName.resolve("x-${doc_key}.csv", AT, new RunCause.Manual()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void theSubjectTokensBelongToAnEntryExport() {
    assertThat(ArtifactName.problem("x-${doc_key}.csv", ArtifactName.Kind.PLAIN)).get(STRING)
        .contains("${doc_key}").contains("spec.on");
    assertThat(ArtifactName.problem("x-${doc_key}-${entry_seq}.csv", ArtifactName.Kind.ENTRY)).isEmpty();
    assertThat(ArtifactName.problem("x-${nope}.csv", ArtifactName.Kind.ENTRY)).get(STRING).contains("${nope}");
  }

  @Test
  void anEntryNameCarriesBothSubjectTokens() {
    assertThat(ArtifactName.subjectMissing(List.of("/in/${doc_key}.csv"))).get(STRING).contains("${entry_seq}");
    assertThat(ArtifactName.subjectMissing(List.of("loading/${doc_key}", "${entry_seq}.csv"))).isEmpty();
  }

  @Test
  void aKeyIsShownWithoutItsControlCharacters() {
    assertThat(ArtifactName.shown("a\nb\u007f")).isEqualTo("a\\u000ab\\u007f");
    assertThat(ArtifactName.shown("WH/OUT/1")).isEqualTo("WH/OUT/1");
  }

  @Test
  void aNameThatDoesNotFitFailsTheDocument() {
    String key = ArtifactName.encodeKey("\u00e9".repeat(300));
    assertThatThrownBy(() -> ArtifactName.requireFits(Map.of("kind", "sftp", "path", "/in/" + key + ".csv")))
        .isInstanceOf(ExportRunFailure.class)
        .hasMessage("the artifact name for this document is too long: a segment of 1804 bytes in path — at most 255")
        .extracting(e -> ((ExportRunFailure) e).code()).isEqualTo(ExportFailureCode.DEFINITION);
    ArtifactName.requireFits(Map.of("kind", "sftp", "path", "/in/" + "k".repeat(40) + ".csv"));
  }

  /** S3 bounds the whole key, never one segment: a 300-byte file name under a short prefix is a valid key. */
  @Test
  void anS3SegmentLongerThan255BytesIsAcceptedWhileTheKeyFits() {
    String filename = "loading-" + "k".repeat(300) + "-1.csv";
    ArtifactName.requireFits(Map.of("kind", "s3", "prefix", "inbound", "filename", filename));
    ArtifactName.requireFits(Map.of("kind", "s3", "prefix", "p".repeat(300), "filename", "x.csv"));
  }

  @Test
  void anS3KeyHasALimitOfItsOwn() {
    String segment = "s".repeat(200);
    String prefix = String.join("/", Collections.nCopies(6, segment));
    assertThatThrownBy(() -> ArtifactName.requireFits(Map.of("kind", "s3", "prefix", prefix, "filename", "x.csv")))
        .isInstanceOf(ExportRunFailure.class)
        .hasMessage("the artifact name for this document is too long: an S3 key of 1211 bytes — at most 1024");
  }

    @Test
    void resolvesTheGenerationOfAMetricsResult() {
        assertThat(ArtifactName.resolve("/in/c-${generation}-${date}.csv", Instant.parse("2026-12-01T08:00:00Z"), 741L))
            .isEqualTo("/in/c-741-2026-12-01.csv");
    }
}

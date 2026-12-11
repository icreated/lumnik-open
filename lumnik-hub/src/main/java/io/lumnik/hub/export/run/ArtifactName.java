package io.lumnik.hub.export.run;

import io.lumnik.hub.export.destination.s3.S3FileDestinationFactory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The artifact-name token rule, in one place: which destination fields are templates
 * ({@link #TEMPLATED_FIELDS}), which tokens they may carry ({@link #TOKENS}: {@code ${date}} and
 * {@code ${timestamp}}; on an Export with {@code spec.on}, also {@link #SUBJECT}: {@code ${doc_key}}
 * and {@code ${entry_seq}}), the apply-time refusal of anything else ({@link #problem}) and the
 * run-time resolution against a run's artifact time, in UTC, and its cause ({@link #resolve}). A retry
 * resolves against the same instant, so it publishes the same name. The parser refuses any other token
 * through {@link #problem}, so meeting one in {@link #resolve} is a bug, not an input error.
 *
 * <p>A document key comes from the ERP: in a name it is {@link #encodeKey encoded} into one safe segment,
 * and a reason or a log shows it {@link #shown escaped} (spec 2026-11-30 §11).
 */
public final class ArtifactName {

  public static final String DATE = "date";
  public static final String TIMESTAMP = "timestamp";
  public static final List<String> TOKENS = List.of(DATE, TIMESTAMP);
  public static final String DOC_KEY = "doc_key";
  public static final String ENTRY_SEQ = "entry_seq";
  /** The tokens of an entry's subject, accepted only on an Export with {@code spec.on} (#2233). */
  public static final List<String> SUBJECT = List.of(DOC_KEY, ENTRY_SEQ);
  /** The result's id, accepted only on an Export of a metric (#2242), and required there: one name per result. */
  public static final String GENERATION = "generation";

  /**
   * What an Export's artifact name may say: a plain Export, one on a Workflow entry, one of a metric's result, one of
   * a scope's open decisions (#2294), which takes the plain tokens only.
   */
  public enum Kind { PLAIN, ENTRY, METRIC, DECISIONS }

  /** {@code ${doc_key}} as a template or a filter value writes it. */
  public static final String DOC_KEY_TOKEN = "${" + DOC_KEY + "}";

  /** The {@code spec.destination} fields a token may appear in: SFTP path, S3 prefix/filename. */
  public static final List<String> TEMPLATED_FIELDS = List.of("path", "prefix", "filename");

  private static final String SUPPORTED =
      TOKENS.stream().map(t -> "${" + t + "}").collect(Collectors.joining(" and "));
  private static final String SUPPORTED_ON_ENTRY =
      Stream.concat(TOKENS.stream(), SUBJECT.stream()).map(t -> "${" + t + "}").collect(Collectors.joining(", "));
  private static final Pattern TOKEN = Pattern.compile("\\$\\{([^}]*)}");
  private static final DateTimeFormatter DATE_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter TIMESTAMP_FORMAT =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  private ArtifactName() {}

  /** {@link #problem(String, Kind)} for a plain Export. */
  public static Optional<String> problem(String template) {
    return problem(template, Kind.PLAIN);
  }

  /**
   * Why {@code template} is not a valid artifact name, for the caller to prefix with the field's
   * path; empty when it is. An unrecognized closed token {@code ${xyz}} and an unterminated
   * {@code ${} alike are broken substitution attempts, not literal text a caller meant to write.
   * {@code entry}: the Export has {@code spec.on}, so the subject tokens are accepted too.
   */
  public static Optional<String> problem(String template, Kind kind) {
    boolean entry = kind == Kind.ENTRY;
    String supported = switch (kind) {
      case PLAIN, DECISIONS -> SUPPORTED;
      case ENTRY -> SUPPORTED_ON_ENTRY;
      case METRIC -> SUPPORTED + " and ${" + GENERATION + "}";
    };
    int i = 0;
    while ((i = template.indexOf("${", i)) >= 0) {
      int close = template.indexOf('}', i);
      if (close < 0)
        return Optional.of("unterminated '${' — only " + supported
            + " are supported substitution tokens");
      String tokenName = template.substring(i + 2, close);
      if (SUBJECT.contains(tokenName) && !entry)
        return Optional.of("${" + tokenName + "} is accepted only on an Export with spec.on");
      if (GENERATION.equals(tokenName) && kind != Kind.METRIC)
        return Optional.of("${" + GENERATION + "} is accepted only on an Export of a metric");
      if (!TOKENS.contains(tokenName) && !SUBJECT.contains(tokenName) && !GENERATION.equals(tokenName))
        return Optional.of("unrecognized substitution token '${" + tokenName + "}' — only "
            + supported + " are supported");
      i = close + 1;
    }
    return Optional.empty();
  }

  /**
   * Why the templated fields of one entry Export's destination, taken together, do not name one file per entry;
   * empty when both subject tokens appear in them.
   */
  public static Optional<String> subjectMissing(List<String> templates) {
    String joined = String.join("", templates);
    if (SUBJECT.stream().allMatch(t -> joined.contains("${" + t + "}"))) return Optional.empty();
    return Optional.of("an Export with spec.on must carry both ${doc_key} and ${entry_seq} in its artifact name"
        + " — one name per entry");
  }

  /** Why the templated fields of an Export of a metric do not name one file per result; empty when they do. */
  public static Optional<String> generationMissing(List<String> templates) {
    if (String.join("", templates).contains("${" + GENERATION + "}")) return Optional.empty();
    return Optional.of("an Export of a metric must carry ${" + GENERATION + "} in its artifact name — one name per result");
  }

  /**
   * Why the templated fields of an Export of decisions do not name one file per run (#2294); empty when they carry
   * {@code ${timestamp}}, the run's artifact time, which a retry keeps.
   */
  public static Optional<String> timestampMissing(List<String> templates) {
    if (String.join("", templates).contains("${" + TIMESTAMP + "}")) return Optional.empty();
    return Optional.of("an Export of decisions must carry ${" + TIMESTAMP + "} in its artifact name — one name per run");
  }

  /**
   * A document key as one safe segment: its UTF-8 bytes, {@code A-Z a-z 0-9 _ -} as they are, every other byte
   * {@code %HH} in upper-case hex, no Unicode normalisation. No separator, no {@code ..}, and a {@code %} already in
   * a key never collides with an encoded byte.
   */
  public static String encodeKey(String key) {
    StringBuilder out = new StringBuilder();
    for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xFF;
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-')
        out.append((char) c);
      else
        out.append('%').append(HEX.toHexDigits(b));
    }
    return out.toString();
  }

  /** A key as a reason or a log may show it: every control character escaped as a backslash, u and four hex digits. */
  public static String shown(String key) {
    StringBuilder out = new StringBuilder();
    key.chars().forEach(c -> {
      if (Character.isISOControl(c)) out.append(String.format("\\u%04x", c));
      else out.append((char) c);
    });
    return out.toString();
  }

  /** The most bytes one {@code /} segment of an SFTP path may have: what the server's file system takes. */
  static final int MAX_SEGMENT_BYTES = 255;
  /** The most bytes an S3 object key may have — the whole key: S3 knows no segment. */
  static final int MAX_S3_KEY_BYTES = 1024;

  /**
   * An entry run's resolved destination fits its transport (#2233): every {@code /} segment of an SFTP {@code path}
   * at most {@value #MAX_SEGMENT_BYTES} UTF-8 bytes; an S3 key — {@code prefix} and {@code filename} as the
   * destination joins them — at most {@value #MAX_S3_KEY_BYTES}, whatever its segments. An encoded key can triple a
   * name, so a name past the limit is that document's failure, said plainly, not a transport's message about a path.
   */
  public static void requireFits(Map<String, Object> cfg) {
    if ("sftp".equals(cfg.get("kind")) && cfg.get("path") instanceof String path) {
      for (String segment : path.split("/")) {
        int bytes = segment.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_SEGMENT_BYTES)
          throw new ExportRunFailure(ExportFailureCode.DEFINITION, "the artifact name for this document is too long: "
              + "a segment of " + bytes + " bytes in path — at most " + MAX_SEGMENT_BYTES);
      }
    }
    if ("s3".equals(cfg.get("kind")) && cfg.get("filename") instanceof String filename) {
      String key = S3FileDestinationFactory.resolveKey(cfg.get("prefix") instanceof String p ? p : "", filename);
      int bytes = key.getBytes(StandardCharsets.UTF_8).length;
      if (bytes > MAX_S3_KEY_BYTES)
        throw new ExportRunFailure(ExportFailureCode.DEFINITION, "the artifact name for this document is too long: "
            + "an S3 key of " + bytes + " bytes — at most " + MAX_S3_KEY_BYTES);
    }
  }

  /** {@link #resolve(String, Instant, RunCause)} for a run without a subject. */
  public static String resolve(String template, Instant at) {
    return resolve(template, at, new RunCause.Manual());
  }

  /** A metric's artifact name (#2242): the date tokens at the result's {@code computed_at}, and its id. */
  public static String resolve(String template, Instant at, long generation) {
    return resolve(template.replace("${" + GENERATION + "}", Long.toString(generation)), at);
  }

  /** The name {@code template} gives a run at {@code at}, the subject tokens read from an {@link RunCause.Entered}. */
  public static String resolve(String template, Instant at, RunCause cause) {
    Matcher m = TOKEN.matcher(template);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String value = switch (m.group(1)) {
        case DATE -> DATE_FORMAT.format(at);
        case TIMESTAMP -> TIMESTAMP_FORMAT.format(at);
        case DOC_KEY -> encodeKey(entered(cause, m.group(1)).docKey());
        case ENTRY_SEQ -> Long.toString(entered(cause, m.group(1)).entrySeq());
        default -> throw new IllegalStateException("unknown artifact-name token ${" + m.group(1) + "}");
      };
      m.appendReplacement(out, Matcher.quoteReplacement(value));
    }
    m.appendTail(out);
    return out.toString();
  }

  /** The parser accepts a subject token only with {@code spec.on}, so a run without an entry meeting one is a bug. */
  private static RunCause.Entered entered(RunCause cause, String token) {
    if (cause instanceof RunCause.Entered e) return e;
    throw new IllegalStateException("${" + token + "} resolves only for an entry run");
  }
}

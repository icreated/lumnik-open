package io.lumnik.hub.connector.csv;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.text.Text;
import io.lumnik.hub.connector.transport.FileDescriptor;

import java.nio.charset.Charset;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/**
 * Resume cursor for the CSV file connector.
 *
 * <p>Legacy JSON shape (always valid):
 * {@code {"file":"/imports/x.csv","rowsProcessed":42}} — on resume the connector re-opens the
 * file and skips {@code rowsProcessed} events (the skip-parse path).
 *
 * <p>Extended shape (lot-5b, the byte-offset variant this record's original javadoc promised):
 * the same two fields plus an optional checkpoint —
 * {@code anchorByte}/{@code charDelta} (a {@link CheckpointingReader.Checkpoint}: byte-seek to
 * the anchor, skip the char delta), {@code lineBase} (physical lines before the anchor record,
 * so DLQ line numbers stay file-absolute in resumed windows), {@code headers} (the stripped
 * column names, so a resumed window can parse mid-file without the header line) and
 * {@code version} (the bytes the checkpoint was taken against) and {@code encoding} (the charset its characters were
 * counted in: a build that guesses the file otherwise must not resume on that count, #2712) and {@code delimiter} (the one
 * that split {@code headers}, for the same reason, #2699).
 *
 * <p>Every position mid-file names the {@code run} that wrote it (#2716): the run that meets another's position is on
 * its first read, and asks whether the file may be resumed at all. It also keeps a file read again from its first row
 * from storing the very position it found, which the engine reads as a run that does not move. Compatibility is bidirectional by construction: a legacy
 * cursor deserializes with the checkpoint fields {@code null} and {@link #hasCheckpoint()}
 * false → fallback path; an extended cursor still carries valid legacy fields, so an old build
 * (or a fallback window) reads {@code file}/{@code rowsProcessed} and skip-parses correctly.
 * No migration in either direction.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CsvCursor(String file, long rowsProcessed,
                        Long anchorByte, Long charDelta, Long lineBase,
                        List<String> headers, Version version, Boolean complete, String encoding,
                        String delimiter, String run) {

  /**
   * The version token: identifies the bytes the checkpoint describes. {@code lastModified} is
   * ISO-8601 ({@link Instant#toString()}) — a string, not epoch millis, because file mtimes can
   * carry sub-millisecond precision and a truncating round-trip would fail {@link #matches}
   * forever (a permanent, silent fallback).
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Version(long size, String lastModified, String etag, String sha256) {

    public Version(long size, String lastModified, String etag) {
      this(size, lastModified, etag, null);
    }

    public static Version of(FileDescriptor d) {
      return of(d, null);
    }

    /** The token of a file read to its end, with its content's fingerprint (#1371; null when unreadable). */
    public static Version of(FileDescriptor d, String sha256) {
      return new Version(d.size(), d.lastModified().toString(), d.etag(), sha256);
    }

    /** True when {@code current} still has the bytes this token was taken against. */
    public boolean matches(FileDescriptor current) {
      if (current == null || lastModified == null) return false;
      Instant lm;
      try {
        lm = Instant.parse(lastModified);
      } catch (Exception corruptToken) {
        return false;
      }
      // Delegate to the single truth for "same bytes" (size + mtime + etag-when-both-present).
      return new FileDescriptor(current.path(), size, lm, etag).sameVersion(current);
    }

    /**
     * {@link #matches(FileDescriptor)}, and the same bytes when this token carries a fingerprint (#1371):
     * size and mtime survive a copy that keeps them. {@code sha256} is asked only once the stat matches;
     * a token from before fingerprints carries none and is judged on its stat alone.
     */
    public boolean matches(FileDescriptor current, Supplier<String> currentSha256) {
      return matches(current) && (sha256 == null || sha256.equals(currentSha256.get()));
    }
  }

  /** A position with no version or run: a file's start, or one stored before #2716. */
  public CsvCursor(String file, long rowsProcessed) {
    this(file, rowsProcessed, null, null, null, null, null);
  }

  /** The shape every cursor had before {@code complete} existed: a position inside a file. */
  public CsvCursor(String file, long rowsProcessed, Long anchorByte, Long charDelta, Long lineBase,
                   List<String> headers, Version version) {
    this(file, rowsProcessed, anchorByte, charDelta, lineBase, headers, version, null, null, null, null);
  }

  /**
   * The end of a run that read every listed file: {@code file} is the last one, {@code
   * rowsProcessed} its row count and {@code version} its bytes as they stood when it was read.
   * The next run skips the file while those bytes are unchanged and reads it again in full when
   * they are not (a file replaced in place, or one that grew), the table deduplicating what it
   * holds. Naming a file that is gone, the next run goes on with the files sorting after it,
   * because the file is known to have been read in full.
   */
  public static CsvCursor finished(String file, long rowsProcessed, Version version) {
    return new CsvCursor(file, rowsProcessed, null, null, null, null, version, true, null, null, null);
  }

  /** True for a cursor written by {@link #finished}: its file was read to the end. */
  public boolean fullyRead() {
    return Boolean.TRUE.equals(complete);
  }

  /**
   * True when this cursor carries a complete, sane checkpoint: all fields present, coordinates
   * non-negative, and the anchor strictly inside the recorded file size (an anchor at or past
   * EOF cannot name a record start — a corrupt cursor must fall back, never "resume" onto an
   * empty stream and report the file done).
   */
  public boolean hasCheckpoint() {
    return anchorByte != null && anchorByte >= 0
        && charDelta != null && charDelta >= 0
        && lineBase != null && lineBase >= 0
        && headers != null && !headers.isEmpty()
        && version != null
        && anchorByte < version.size();
  }

  /** Whether the checkpoint's characters were counted in {@code charset}; a cursor that does not say cannot tell. */
  public boolean countedIn(Charset charset) {
    return charset.name().equals(encoding);
  }

  /**
   * Whether the stored column names were split on {@code delimiter}. A cursor that does not say was written before
   * #2699: a name that holds the delimiter was split on another.
   */
  public boolean splitOn(char delimiter) {
    return this.delimiter != null ? this.delimiter.equals(String.valueOf(delimiter))
        : headers == null || headers.stream().noneMatch(name -> name.indexOf(delimiter) >= 0);
  }

  // Tolerant reads: the persisted node also carries "type":"CsvFile", and a build must never
  // explode on fields added after it shipped — unknown properties are the compatibility seam.
  private static final ObjectMapper M = Mappers.tolerant().build();

  public String toJson() {
    try {
      return M.writeValueAsString(this);
    } catch (Exception e) {
      throw new RuntimeException("CsvCursor serialize: " + e.getMessage(), e);
    }
  }

  public static CsvCursor fromJson(String json) {
    if (Text.blank(json)) return empty();
    try {
      return M.readValue(json, CsvCursor.class);
    } catch (Exception e) {
      throw new RuntimeException("CsvCursor deserialize: " + e.getMessage(), e);
    }
  }

  public static CsvCursor empty() {
    return new CsvCursor("", 0);
  }
}

package io.lumnik.hub.connector.csv;

import io.lumnik.hub.connector.api.types.ConnectorCursor;
import io.lumnik.hub.connector.api.types.MalformedRecord;
import io.lumnik.hub.connector.api.types.ReadResult;
import io.lumnik.hub.connector.exceptions.AuthoredRunFailure;
import io.lumnik.hub.connector.exceptions.ConfigValidationException;
import io.lumnik.hub.connector.transport.LocalRoot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * #2656: a local file is named to the tenant as its manifest writes it, relative to its folder of the hub's local
 * root. The hub's own path is the server's layout: the local root and the tenant id it names a folder after never
 * reach a dead letter or a run's message.
 */
class CsvLocalFileNamesTest {

  private static final CsvFileConnectorType.ParserOverrides DEFAULTS =
      new CsvFileConnectorType.ParserOverrides(',', StandardCharsets.UTF_8,
          true, true, List.of("", "NULL", "null", "#N/A"), null);

  @TempDir Path tmp;

  /** Tenant 1's folder of a root at {@code tmp}, with an {@code orders} folder in it. */
  private LocalRoot tenant() throws IOException {
    Files.createDirectories(tmp.resolve("1/orders"));
    return LocalRoot.at(tmp).forTenant(1);
  }

  /** A reader built as the connector builds it: the manifest's path resolved under the tenant's folder. */
  private static CsvFileConnectorType.CsvGlobCursorReader reader(LocalRoot root, String path) {
    return new CsvFileConnectorType.CsvGlobCursorReader(root, root.resolve(path), DEFAULTS, false, false);
  }

  @Test
  void aMalformedRowNamesItsFileAsTheManifestWritesIt() throws Exception {
    LocalRoot root = tenant();
    Files.writeString(tmp.resolve("1/orders/data.csv"), "a,b,c\n1,2,3\nONLY_ONE\n7,8,9\n");
    var reader = reader(root, "orders/data.csv");

    reader.read(500, ConnectorCursor.empty(), ReaderTestContexts.newRun());

    assertThat(reader.drainMalformed()).singleElement().extracting(MalformedRecord::file)
        .isEqualTo("orders/data.csv");
  }

  /** A charset the reader cannot checkpoint (IBM850) reads by the plain path: its malformed rows are named the same. */
  @Test
  void aMalformedRowReadByThePlainPathNamesItsFileTheSame() throws Exception {
    LocalRoot root = tenant();
    Files.write(tmp.resolve("1/orders/dos.csv"), "a,b,c\n1,2,3\nONLY_ONE\n7,8,9\n".getBytes(Charset.forName("IBM850")));
    var dos = new CsvFileConnectorType.ParserOverrides(',', Charset.forName("IBM850"),
        true, true, List.of("", "NULL", "null", "#N/A"), null);
    var reader = new CsvFileConnectorType.CsvGlobCursorReader(root, root.resolve("orders/dos.csv"), dos, false, false);

    reader.read(500, ConnectorCursor.empty(), ReaderTestContexts.newRun());

    assertThat(reader.drainMalformed()).singleElement().extracting(MalformedRecord::file)
        .isEqualTo("orders/dos.csv");
  }

  @Test
  void anUnreadableFileIsNamedAsTheManifestWritesItAndSaysWhy() throws Exception {
    LocalRoot root = tenant();
    Path file = Files.writeString(tmp.resolve("1/orders/data.csv"), "a,b\n1,2\n");
    Files.setPosixFilePermissions(file, Set.of());
    try {
      assumeFalse(Files.isReadable(file), "a process that reads every file (root) cannot be refused one");
      var reader = reader(root, "orders/data.csv");

      // An AuthoredRunFailure: the run stores this message as written, never its cause's, which is the absolute path.
      assertThatThrownBy(() -> reader.read(500, ConnectorCursor.empty(), ReaderTestContexts.newRun()))
          .isInstanceOf(AuthoredRunFailure.class)
          .hasMessage("csv-file: orders/data.csv could not be read: the hub may not read it");
    } finally {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
  }

  /**
   * #2683: a refusal the hub already worded (a headerless parser without its columns) passes through as written, never
   * masked by the generic "could not be read" — the run says the one an operator acts on.
   */
  @Test
  void aRefusalTheHubWordedPassesThroughNeverMasked() throws Exception {
    LocalRoot root = tenant();
    Files.writeString(tmp.resolve("1/orders/headerless.csv"), "1,2,3\n");
    var headerless = new CsvFileConnectorType.ParserOverrides(',', StandardCharsets.UTF_8, false, true, List.of(""), null);
    var reader = new CsvFileConnectorType.CsvGlobCursorReader(root, root.resolve("orders/headerless.csv"), headerless, false, false);

    Throwable failed = catchThrowable(() -> reader.read(500, ConnectorCursor.empty(), ReaderTestContexts.newRun()));

    assertThat(failed).isInstanceOf(ConfigValidationException.class).hasMessageContaining("requires an explicit 'columns' list");
  }

  /**
   * A header the parser refuses is said by the file's name and what is wrong with its header (#2683) — the same sentence
   * a remote file gets, never Commons CSV's text, which quotes the header's names. Authored: the run stores it as written.
   */
  @Test
  void aHeaderTheParserRefusesIsSaidByTheFileNameNeverItsNames() throws Exception {
    LocalRoot root = tenant();
    Files.writeString(tmp.resolve("1/orders/blank.csv"), "alpha,beta,\n1,2,3\n");
    var reader = reader(root, "orders/blank.csv");

    Throwable failed = catchThrowable(() -> reader.read(500, ConnectorCursor.empty(), ReaderTestContexts.newRun()));

    assertThat(failed).isInstanceOf(AuthoredRunFailure.class)
        .hasMessage("csv-file: orders/blank.csv: its header row has an empty column name");
    assertThat(failed.getMessage()).doesNotContain("alpha").doesNotContain(tmp.toString());
  }

  @Test
  void aListingThatFailsNamesThePathAsTheManifestWritesIt() throws Exception {
    LocalRoot root = tenant();
    Files.createDirectories(tmp.resolve("1/orders/a"));

    assertThatThrownBy(() -> reader(root, "orders/*/x.csv").read(500, ConnectorCursor.empty(), ReaderTestContexts.newRun()))
        .isInstanceOf(AuthoredRunFailure.class)
        .hasMessage("csv-file: the files of orders/*/x.csv could not be listed");
  }

  @Test
  void aFolderTheHubMayNotListSaysWhy() throws Exception {
    LocalRoot root = tenant();
    Path orders = tmp.resolve("1/orders");
    Files.setPosixFilePermissions(orders, Set.of());
    try {
      assumeFalse(Files.isReadable(orders), "a process that reads every folder (root) cannot be refused one");

      assertThatThrownBy(() -> reader(root, "orders/*.csv").read(500, ConnectorCursor.empty(), ReaderTestContexts.newRun()))
          .isInstanceOf(AuthoredRunFailure.class)
          .hasMessage("csv-file: the files of orders/*.csv could not be listed: the hub may not read it");
    } finally {
      Files.setPosixFilePermissions(orders, PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test
  void aCursorWhoseFileIsGoneNamesItAsTheManifestWritesIt() throws Exception {
    LocalRoot root = tenant();
    Path first = Files.writeString(tmp.resolve("1/orders/a.csv"), "a,b\n1,2\n3,4\n5,6\n");
    var reader = reader(root, "orders/*.csv");
    ReadResult<Map<String, Object>> half = reader.read(1, ConnectorCursor.empty(), ReaderTestContexts.newRun());
    ConnectorCursor mid = ((ReadResult.HasMore<Map<String, Object>>) half).nextCursor();
    Files.delete(first);
    Files.writeString(tmp.resolve("1/orders/b.csv"), "a,b\n7,8\n");

    assertThatThrownBy(() -> reader(root, "orders/*.csv").read(1, mid, ReaderTestContexts.newRun()))
        .hasMessageStartingWith("The cursor's file orders/a.csv is gone")
        .message().doesNotContain(tmp.toString()).doesNotContain(tmp.toRealPath().toString());
  }
}

package io.lumnik.hub.export.run;

import io.lumnik.common.error.Throwables;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.connector.rest.Snippets;
import io.lumnik.hub.connector.transport.s3.S3Failure;
import io.lumnik.hub.export.AuthoredFailure;
import io.lumnik.hub.sql.SqlFailureText;
import software.amazon.awssdk.core.exception.SdkException;

import java.sql.SQLException;
import java.util.List;

/**
 * The {@code failure_reason} of a failed run: a sentence safe to store and show. Our own messages
 * (an {@link AuthoredFailure}: a destination's, a formatter's, the runner's) travel as written; a
 * third-party message (an SDK, a JSch session) can quote a URL, a key or a header, so it is said in words, never by
 * its class (#2658): for AWS, a service's status and error code an operator actually acts on, a client failure by its
 * kind; anything else, an internal step.
 * SQL goes through the shared withheld-class rule. The runner logs the whole exception before calling this.
 */
public final class ExportFailureText {

  private ExportFailureText() {}

  public static String of(Throwable failure) {
    List<Throwable> chain = Throwables.causeChain(failure);
    for (Throwable t : chain) {
      if (t instanceof AuthoredFailure)
        return Snippets.bound(t.getMessage());
    }
    for (Throwable t : chain) {
      if (t instanceof SQLException) return Snippets.bound(SqlFailureText.withCause(failure));
    }
    for (Throwable t : chain) {
      if (t instanceof SdkException aws) return Snippets.bound(S3Failure.describe(aws));
    }
    return Jdbc.INTERNAL_STEP;
  }
}

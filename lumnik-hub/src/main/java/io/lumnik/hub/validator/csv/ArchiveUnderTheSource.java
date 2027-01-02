package io.lumnik.hub.validator.csv;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.connector.transport.AfterProcessAction;
import io.lumnik.hub.connector.transport.ArchiveReadAgainException;
import io.lumnik.hub.connector.transport.FileDescriptor;
import io.lumnik.hub.connector.transport.s3.S3FileSource;
import io.lumnik.hub.connector.transport.sftp.SftpFileSource;
import io.lumnik.hub.json.JsonNodes;
import io.lumnik.hub.validator.ValidationError;
import io.lumnik.hub.validator.ValidationError.Severity;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

/**
 * #2888: a file archived where the run lists its source is a new file there: read again, and archived again under a longer
 * name, until the name is too long. Asked of the transport ({@link S3FileSource#lists}, {@link SftpFileSource#lists}): a name
 * the source lists, archived, and listed or not.
 */
final class ArchiveUnderTheSource {

    private ArchiveUnderTheSource() {}

    static List<ValidationError> refused(JsonNode spec) {
        if (AfterProcessAction.parse(spec.path("after_process").asText()) != AfterProcessAction.MOVE) return List.of();
        JsonNode transport = spec.path("transport");
        return switch (transport.path("kind").asText()) {
            case "s3" -> s3(transport);
            case "sftp" -> sftp(spec, transport);
            default -> List.of();
        };
    }

    private static List<ValidationError> s3(JsonNode transport) {
        String bucket = transport.path("bucket").asText();
        String prefix = text(transport, "prefix", "");
        String suffix = text(transport, "suffix", "");
        String archive = text(transport, "archive_prefix", S3FileSource.ARCHIVE_PREFIX);
        // a prefix may end inside a name, in its extension too: the archive's date goes before the last dot, in the prefix or after
        boolean readAgain = Stream.of("x", ".x").map(rest -> archive + file(prefix + rest + suffix).archivedName())
            .anyMatch(key -> S3FileSource.lists(prefix, suffix, key));
        if (!text(transport, "archive_bucket", bucket).equals(bucket) || !readAgain) return List.of();
        return List.of(new ValidationError("spec.transport.archive_prefix", Severity.ERROR, ArchiveReadAgainException.MESSAGE, List.of(
            "Read one folder and archive beside it: prefix: exports/ with archive_prefix: archive/",
            "Or archive into another bucket: archive_bucket: <name>")));
    }

    private static List<ValidationError> sftp(JsonNode spec, JsonNode transport) {
        boolean inTransport = transport.hasNonNull("archive_path");
        String archive = text(inTransport ? transport : spec, "archive_path", SftpFileSource.ARCHIVE_PATH);
        String glob = transport.path("path").asText();
        if (!SftpFileSource.lists(glob, SftpFileSource.archivedPath(archive, file(glob.replace('*', 'x').replace('?', 'x'))))) return List.of();
        return List.of(new ValidationError(inTransport ? "spec.transport.archive_path" : "spec.archive_path", Severity.ERROR,
            ArchiveReadAgainException.MESSAGE, List.of("Archive into another folder: archive_path: "
                + Path.of(archive).normalize().resolve("archive") + "/")));
    }

    private static FileDescriptor file(String path) {
        return new FileDescriptor(path, 1, Instant.EPOCH, null);
    }

    private static String text(JsonNode block, String key, String otherwise) {
        JsonNode value = block.path(key);
        return JsonNodes.absent(value) ? otherwise : value.asText();
    }
}

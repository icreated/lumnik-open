package io.lumnik.hub.connector.transport;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The files of one local folder, inside {@code lumnik.csv.local-root} (#2001): the folder is refused when the source is
 * built, a file whose link leads out of the root is not listed, and an {@code archive_path} must lie inside it too.
 */
public class LocalFileSource implements FileSource, SeekableSource {

    private final LocalRoot root;
    private final Path baseDir;
    private final PathMatcher matcher;
    /** The one file an exact path names, {@code null} for a glob: read alone, never by listing its folder (#2358). */
    private final Path exact;

    /** @throws io.lumnik.hub.connector.exceptions.ConfigValidationException when the folder lies outside {@code root} */
    public LocalFileSource(LocalRoot root, String pathGlob) {
        this.root = root;
        int globIdx = pathGlob.indexOf('*');
        if (globIdx < 0) {
            Path full = Paths.get(pathGlob);
            this.baseDir = full.getParent() != null ? full.getParent() : Paths.get(".");
            String fileName = full.getFileName().toString();
            this.matcher = p -> p.getFileName().toString().equals(fileName);
            this.exact = baseDir.resolve(fileName);
        } else {
            this.baseDir = Paths.get(pathGlob.substring(0, globIdx)).normalize();
            String pattern = pathGlob.substring(globIdx);
            PathMatcher m = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
            this.matcher = p -> m.matches(p.getFileName());
            this.exact = null;
        }
        root.confine(baseDir);
    }

    @Override
    public Stream<FileDescriptor> listSince(Instant cursor) {
        if (!Files.isDirectory(baseDir)) return Stream.empty();
        try (Stream<Path> paths = exact != null ? alone(exact) : Files.list(baseDir)) {
            return paths
                .flatMap(p -> listed(p).stream())
                .filter(d -> !d.lastModified().isBefore(cursor))   // >= cursor: inclusive boundary (callers dedup via FileProcessingCursor)
                .sorted(Comparator.comparing(FileDescriptor::lastModified))
                .toList()
                .stream();
        } catch (IOException e) {
            throw new RuntimeException("LocalFileSource.list failed for " + baseDir, e);
        }
    }

    /**
     * The exact path's file as a one-entry listing, none when it does not exist. Any other failure (a folder that cannot
     * be entered) is the listing's own: a closed folder never reads as "no new file".
     */
    private static Stream<Path> alone(Path file) throws IOException {
        try {
            Files.readAttributes(file, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            return Stream.empty();
        }
        return Stream.of(file);
    }

    /** Only a direct child of {@code baseDir} can be listed — the same path string the listing builds. */
    @Override
    public Optional<FileDescriptor> stat(String path) {
        Path name = Paths.get(path).getFileName();
        if (name == null) return Optional.empty();
        Path child = baseDir.resolve(name);
        return child.toAbsolutePath().toString().equals(path) ? listed(child) : Optional.empty();
    }

    /**
     * The listing's filters, shared with {@link #stat}: a non-empty regular file matching the glob. The name is matched
     * first: it costs no system call, and a folder's other entries are never stat'ed.
     */
    private Optional<FileDescriptor> listed(Path p) {
        if (!matcher.matches(p) || !Files.isRegularFile(p) || !root.holds(p)) return Optional.empty();
        FileDescriptor d = toDescriptor(p);
        return d.size() > 0 ? Optional.of(d) : Optional.empty();
    }

    private FileDescriptor toDescriptor(Path p) {
        try {
            return new FileDescriptor(
                p.toAbsolutePath().toString(),
                Files.size(p),
                Files.getLastModifiedTime(p).toInstant(),
                null
            );
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public InputStream open(FileDescriptor file) {
        try {
            return Files.newInputStream(held(file));
        } catch (IOException e) {
            throw new RuntimeException("LocalFileSource.open failed for " + file.path(), e);
        }
    }

    /**
     * Real positioned seek via {@link SeekableByteChannel#position}, not a read-and-discard
     * loop over the skipped prefix — the channel jumps straight to {@code byteOffset}.
     */
    @Override
    public InputStream openAt(FileDescriptor file, long byteOffset) {
        if (byteOffset < 0) {
            throw new IllegalArgumentException(
                "LocalFileSource.openAt: negative offset " + byteOffset + " for " + file.path());
        }
        try {
            SeekableByteChannel channel = Files.newByteChannel(held(file), StandardOpenOption.READ);
            channel.position(byteOffset);
            return Channels.newInputStream(channel);
        } catch (IOException e) {
            throw new RuntimeException(
                "LocalFileSource.openAt failed for " + file.path() + " at offset " + byteOffset, e);
        }
    }

    @Override
    public void markProcessed(FileDescriptor file, AfterProcessAction action, Map<String, Object> cfg) {
        Path p = held(file);
        try {
            switch (action) {
                case LEAVE -> {}
                case DELETE -> Files.deleteIfExists(p);
                case MOVE -> {
                    String archive = (String) cfg.getOrDefault("archive_path", baseDir.resolve("archive").toString());
                    // Its own name and mtime, as sftp and s3 (#1382): REPLACE_EXISTING would overwrite an earlier one.
                    Path dest = root.confine(Paths.get(archive)).resolve(file.archivedName());
                    Files.createDirectories(dest.getParent());
                    Files.move(p, dest, StandardCopyOption.REPLACE_EXISTING);
                }
                case CUSTOM_KOTLIN -> throw new IllegalStateException(
                    "CUSTOM_KOTLIN must be handled by the connector runtime, not the FileSource");
            }
        } catch (IOException e) {
            throw new RuntimeException("LocalFileSource.markProcessed failed for " + file.path(), e);
        }
    }

    /** The file a descriptor names, refused unless it lies inside the root: a read or a move never trusts where it came from. */
    private Path held(FileDescriptor file) {
        return root.confine(Paths.get(file.path()));
    }
}

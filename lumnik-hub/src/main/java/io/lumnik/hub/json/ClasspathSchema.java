package io.lumnik.hub.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.path.PathType;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * A JSON Schema (draft 7) the hub reads from its classpath, and the errors it finds in a document, each at its place:
 * {@code $.module: integer found, string expected}. The one class that names the schema library, so its next line
 * (3.x, on Jackson 3) changes one file (#2500).
 *
 * <p>The place is written here, from the error's instance location: the library's 2.0 line dropped it from an error's
 * message, and writes it as a JSON pointer ({@code /module}, the document an empty string) unless asked for the
 * legacy form its 1.x line wrote ({@code $.module}, the document {@code $}).
 */
public final class ClasspathSchema {

    private static final SchemaRegistry DRAFT_7 = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_7,
        registry -> registry.schemaRegistryConfig(SchemaRegistryConfig.builder().pathType(PathType.LEGACY).build()));

    private final Schema schema;

    private ClasspathSchema(Schema schema) {
        this.schema = schema;
    }

    /** The schema at {@code resource}, read through the thread's class loader. */
    public static ClasspathSchema load(String resource) {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException(resource + " not on classpath");
            return new ClasspathSchema(DRAFT_7.getSchema(JsonNodes.mapper().readTree(in)));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load " + resource, e);
        }
    }

    /** Every error the schema finds in {@code document}, each as {@code <place>: <message>}; empty when it holds. */
    public List<String> errors(JsonNode document) {
        return schema.validate(document).stream().map(e -> e.getInstanceLocation() + ": " + e.getMessage()).toList();
    }

    /**
     * Refuses {@code document} when the schema finds an error: {@code Invalid <what>:} then each error on its own line,
     * the words a module author reads when the hub refuses to start on their manifest.
     */
    public void requireValid(JsonNode document, String what) {
        List<String> errors = errors(document);
        if (!errors.isEmpty()) throw new IllegalStateException("Invalid " + what + ":\n  " + String.join("\n  ", errors));
    }
}

package io.lumnik.hub.json;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.lumnik.hub.manifest.HubYaml;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2500: each error a manifest's schema finds names its place, as the 1.x line of the library wrote it ({@code $} for
 * the document, {@code $.module} for a field). The 2.0 line drops the place from an error's message, and writes it as a
 * pointer ({@code /module}) unless asked. The text after the place is the library's, in the JVM's language: not pinned.
 */
class ClasspathSchemaTest {

    private static final YAMLMapper YAML = HubYaml.mapper();   // how every manifest is read
    private static final String EVENTS = "META-INF/schemas/events-schema.json";

    @Test
    void each_error_names_its_place() throws Exception {
        List<String> errors = ClasspathSchema.load(EVENTS).errors(YAML.readTree("{module: 3, events: [], extra: 1}"));
        assertThat(errors).hasSize(2)
            .anyMatch(error -> error.startsWith("$.module: "))
            .anyMatch(error -> error.startsWith("$: ") && error.contains("'extra'"));
    }

    @Test
    void a_refusal_says_what_was_refused_then_each_error_on_its_own_line() throws Exception {
        assertThatThrownBy(() -> ClasspathSchema.load(EVENTS).requireValid(YAML.readTree("{module: 3, events: []}"),
                "events.yaml at jar:x!/META-INF/events.yaml"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageStartingWith("Invalid events.yaml at jar:x!/META-INF/events.yaml:\n  $.module: ");
    }

    @Test
    void a_document_the_schema_holds_has_no_error() throws Exception {
        assertThat(ClasspathSchema.load(EVENTS).errors(YAML.readTree("{module: x, events: []}"))).isEmpty();
    }

    @Test
    void a_schema_missing_from_the_classpath_is_named() {
        assertThatThrownBy(() -> ClasspathSchema.load("META-INF/schemas/no-such-schema.json"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("META-INF/schemas/no-such-schema.json not on classpath");
    }
}

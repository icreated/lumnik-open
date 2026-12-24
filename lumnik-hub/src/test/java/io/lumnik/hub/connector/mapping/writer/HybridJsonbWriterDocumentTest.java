package io.lumnik.hub.connector.mapping.writer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #2120, #2613: a JSON column's text is read whole, or not at all. Text after the value makes it unreadable rather
 * than a document cut short.
 */
class HybridJsonbWriterDocumentTest {

    @Test
    void a_json_text_is_a_document() {
        assertThat(HybridJsonbWriter.parsedDocument("{\"name\": {\"en_US\": \"Desk\"}}"))
            .isNotNull().isNotSameAs(HybridJsonbWriter.UNREADABLE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\": 1} x", "{\"a\": 1} {}", "[1] 2", "1 2"})
    void text_after_the_value_makes_it_unreadable(String text) {
        assertThat(HybridJsonbWriter.parsedDocument(text)).isSameAs(HybridJsonbWriter.UNREADABLE);
    }
}

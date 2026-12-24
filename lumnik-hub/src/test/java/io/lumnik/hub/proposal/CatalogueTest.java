package io.lumnik.hub.proposal;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import org.junit.jupiter.api.Test;

import java.io.UncheckedIOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CatalogueTest {

    /** #2498: the catalogue lock reads strictly: a key the model does not declare is refused, never dropped. */
    @Test
    void aKeyTheCatalogueDoesNotDeclareIsRefused() {
        assertThat(Catalogue.parse("{\"catalogue\":\"c\",\"questions\":[],\"rules\":[]}").catalogue()).isEqualTo("c");
        assertThatThrownBy(() -> Catalogue.parse("{\"catalogue\":\"c\",\"questions\":[],\"rules\":[],\"zz\":1}"))
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(UnrecognizedPropertyException.class);
    }
}

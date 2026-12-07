package io.lumnik.hub.validator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #2274: a delivery is expected of a file connector only. A queried source's coverage is when lumnik asked, not when
 * the source produced, so expecting it would be an assurance lumnik cannot give.
 */
@QuarkusTest
class ExpectsOnlyOnFilesTest {

    @Inject ConnectorValidationService service;
    @Inject ObjectMapper mapper;

    private JsonNode load(String name) throws Exception {
        try (InputStream is = getClass().getResourceAsStream("/validator/" + name)) {
            return mapper.valueToTree(new Yaml().load(is));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"jdbc-multi-table-valid.yaml", "rest-valid.yaml"})   // kafka (Pro): KafkaConnectorValidatorTest
    void a_queried_source_refuses_expects_saying_why(String manifest) throws Exception {
        ObjectNode doc = (ObjectNode) load(manifest);
        assertTrue(service.validate(doc).isValid(), "the fixture is valid without expects");
        ((ObjectNode) doc.path("spec")).putObject("expects").put("every", "day").put("by", "07:00");

        ValidationResult r = service.validate(doc);

        assertEquals(1, r.errors().size(), () -> r.errors().toString());
        ValidationError e = r.errors().get(0);
        assertEquals("spec.expects", e.path());
        assertTrue(e.message().contains("file connector only"), e.message());
        assertTrue(r.warnings().stream().noneMatch(w -> w.path().equals("spec.expects")),
            () -> "one mistake, one line: " + r.warnings());
    }
}
